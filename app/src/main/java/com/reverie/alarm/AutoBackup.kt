package com.reverie.alarm

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.security.MessageDigest
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.temporal.TemporalAdjusters

// ============================================================================
// 自動備份
//   - 離開 App 時，資料和上次備份不一樣才備份；每天（或每週）一個檔，同一天內的修改覆蓋同一個檔
//   - 手機：「下載／Reverie Alarm」資料夾，保留最近幾份；移除 App 後檔案還在（Android 10 以上，不用任何權限）
//   - 另外可以選一個自己的位置（例如 Google 雲端硬碟），由系統的檔案選擇器授權，只覆蓋那一個檔
//   - 內容和「匯出備份檔」一樣（班表、鬧鐘、備註、模板、設定），不含登入的 Email；附件與音樂只記位置，不含檔案本身
//   - 班表和鬧鐘都是空的時候不備份，避免把好的備份蓋成空的
// ============================================================================

/** 備份檔內容（匯出與自動備份共用） */
fun PersistSnapshot.toBackup(now: LocalDateTime): FullBackupPayload = FullBackupPayload(
    exportedAt = now.toString(),
    themeName = themeName,
    events = events.map { ev ->
        SavedShiftRecord(
            dateStr = ev.date.toString(),
            templateId = ev.type.name,
            title = ev.title,
            startTime = ev.startTime.toString(),
            endTime = ev.endTime.toString(),
            colorHex = 0L,
            isOvernight = ev.endTime.isBefore(ev.startTime),
            note = ev.note
        )
    },
    alarms = alarms.map { al ->
        SavedAlarmItem(
            id = al.requestCode,
            label = "${al.date}|${al.stage.name}|${al.label}",
            hour = al.triggerTime.hour,
            minute = al.triggerTime.minute,
            enabled = al.enabled,
            ringtoneUri = al.ringtoneUri,
            ringtoneName = al.ringtoneName,
            maxSnoozeCount = al.maxSnoozeCount
        )
    },
    templates = templates.map { tpl ->
        SavedShiftTemplate(
            id = tpl.id,
            name = "${tpl.type.name}|${tpl.title}|${tpl.wakeOffsetMinutes}|${tpl.leaveOffsetMinutes}",
            startTime = tpl.startTime.toString(),
            endTime = tpl.endTime.toString(),
            colorHex = 0L,
            isOvernight = tpl.isOff
        )
    },
    preferences = prefs,
    ringtoneLibrary = ringtones,
    // 不含登入的 Email，也不含訂閱對象的班表（那是別人的資料，還原後會重新同步）
    partnerSync = partner.copy(googleAccountEmail = null, subscriptions = null),
    eventsV2 = events.map { it.toDto() },
    alarmsV2 = alarms.map { it.toDto() }
)

// ---------------------------------------------------------------- 規則（不碰系統，方便測試）

const val BACKUP_PREFIX = "ReverieAlarm_Auto_"

/** 這次要寫的檔名：每天一個，或每週一個（用那週的星期一）；關閉是 null */
fun autoBackupName(mode: String, today: LocalDate): String? = when (mode) {
    "daily" -> "$BACKUP_PREFIX$today.json"
    "weekly" -> "$BACKUP_PREFIX${today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))}.json"
    else -> null
}

/** 檔名裡的日期；不是自動備份檔是 null（系統遇到同名檔會加上 (1)，也認得） */
fun autoBackupDate(name: String): LocalDate? =
    name.takeIf { it.startsWith(BACKUP_PREFIX) && it.endsWith(".json") }
        ?.removePrefix(BACKUP_PREFIX)?.take(10)
        ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

/** 保留最新的 [keep] 份，回傳要刪掉的檔名 */
fun autoBackupsToDelete(names: List<String>, keep: Int): List<String> =
    names.filter { autoBackupDate(it) != null }
        .sortedWith(compareByDescending<String> { autoBackupDate(it) }.thenByDescending { it })
        .drop(keep)

/** 內容指紋：不看匯出時間，只看資料有沒有變 */
fun backupFingerprint(gson: Gson, payload: FullBackupPayload): String =
    MessageDigest.getInstance("SHA-256")
        .digest(gson.toJson(payload.copy(exportedAt = "")).toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

// ---------------------------------------------------------------- 備份

/** 手機裡的一份自動備份 */
class BackupFile(val uri: Uri, val name: String, val modifiedMs: Long, val bytes: Long)

object AutoBackup {
    private const val KEEP = 7
    private const val PREFS = "reverie_backup"
    private const val KEY_HASH = "hash"
    private const val KEY_TIME = "time"
    private const val KEY_ERROR = "error"
    private const val KEY_CLOUD_URI = "cloud_uri"
    private const val KEY_CLOUD_NAME = "cloud_name"
    private const val KEY_CLOUD_HASH = "cloud_hash"
    private const val KEY_CLOUD_TIME = "cloud_time"
    private const val KEY_CLOUD_ERROR = "cloud_error"
    const val FOLDER = "Reverie Alarm"

    private val gson = Gson()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()

    /** 備份狀態變了就加 1，設定頁跟著更新 */
    var version by mutableIntStateOf(0)
        private set

    private fun sp(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 手機資料夾要 Android 10 以上；更舊的只能用自己選的位置 */
    val folderSupported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    fun lastTime(context: Context): Long = sp(context).getLong(KEY_TIME, 0L)
    fun lastError(context: Context): String? = sp(context).getString(KEY_ERROR, null)
    fun cloudName(context: Context): String? = sp(context).getString(KEY_CLOUD_NAME, null)
    fun cloudTime(context: Context): Long = sp(context).getLong(KEY_CLOUD_TIME, 0L)
    fun cloudError(context: Context): String? = sp(context).getString(KEY_CLOUD_ERROR, null)

    /** 離開 App 時呼叫：資料變了才備份 */
    fun runIfChanged(context: Context, snapshot: PersistSnapshot?) {
        val s = snapshot ?: return
        val app = context.applicationContext
        scope.launch { runCatching { run(app, s, force = false) }.onFailure { AppLog.w("Backup", "自動備份失敗", it) } }
    }

    /** 「立即備份」：回傳有沒有全部成功 */
    suspend fun runNow(context: Context, snapshot: PersistSnapshot): Boolean = run(context.applicationContext, snapshot, force = true)

    private suspend fun run(context: Context, s: PersistSnapshot, force: Boolean): Boolean = lock.withLock {
        val name = autoBackupName(if (force && s.prefs.autoBackup == "off") "daily" else s.prefs.autoBackup, LocalDate.now())
            ?: return@withLock false
        if (s.events.isEmpty() && s.alarms.isEmpty()) return@withLock false
        val payload = s.toBackup(LocalDateTime.now())
        val hash = backupFingerprint(gson, payload)
        val p = sp(context)
        val bytes by lazy { gson.toJson(payload).toByteArray(Charsets.UTF_8) }
        var ok = true

        if (folderSupported && (force || p.getString(KEY_HASH, null) != hash)) {
            val r = runCatching { writeToFolder(context, name, bytes) }
            p.edit().apply {
                if (r.isSuccess) putString(KEY_HASH, hash).putLong(KEY_TIME, System.currentTimeMillis()).remove(KEY_ERROR)
                else putString(KEY_ERROR, r.exceptionOrNull()?.message ?: "?")
            }.apply()
            r.onSuccess { AppLog.i("Backup", "已備份到手機：$name（${bytes.size / 1024} KB）") }
                .onFailure { ok = false; AppLog.w("Backup", "備份到手機失敗", it) }
        }
        val cloud = p.getString(KEY_CLOUD_URI, null)?.let(Uri::parse)
        if (cloud != null && (force || p.getString(KEY_CLOUD_HASH, null) != hash)) {
            val r = runCatching { writeTo(context, cloud, bytes) }
            p.edit().apply {
                if (r.isSuccess) putString(KEY_CLOUD_HASH, hash).putLong(KEY_CLOUD_TIME, System.currentTimeMillis()).remove(KEY_CLOUD_ERROR)
                else putString(KEY_CLOUD_ERROR, r.exceptionOrNull()?.message ?: "?")
            }.apply()
            r.onSuccess { AppLog.i("Backup", "已備份到自選位置（${bytes.size / 1024} KB）") }
                .onFailure { ok = false; AppLog.w("Backup", "備份到自選位置失敗", it) }
        }
        version++
        ok && (folderSupported || cloud != null)
    }

    private fun writeTo(context: Context, uri: Uri, bytes: ByteArray) {
        // "wt"＝寫入前先清空；少數檔案提供者不支援，退回 "rwt"
        val out = runCatching { context.contentResolver.openOutputStream(uri, "wt") }
            .recoverCatching { context.contentResolver.openOutputStream(uri, "rwt") }
            .getOrThrow() ?: throw IOException(tr("無法寫入檔案"))
        out.use { it.write(bytes) }
    }

    // ---------------- 手機的「下載／Reverie Alarm」（只看得到自己寫的檔） ----------------

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun writeToFolder(context: Context, name: String, bytes: ByteArray) {
        val cr = context.contentResolver
        // 用日期認：重新安裝過時同名檔會被系統改成「… (1).json」，之後要繼續更新同一個
        val existing = list(context).firstOrNull { autoBackupDate(it.name) == autoBackupDate(name) }
        if (existing != null) {
            writeTo(context, existing.uri, bytes)
        } else {
            val uri = cr.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
            ) ?: throw IOException(tr("無法寫入檔案"))
            try {
                writeTo(context, uri, bytes)
                cr.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            } catch (e: Exception) {
                runCatching { cr.delete(uri, null, null) } // 寫到一半的檔不要留著
                throw e
            }
        }
        val files = list(context)
        autoBackupsToDelete(files.map { it.name }, KEEP).forEach { old ->
            files.firstOrNull { it.name == old }?.let { f -> runCatching { cr.delete(f.uri, null, null) } }
        }
    }

    /** 手機裡的自動備份，新的在前 */
    fun list(context: Context): List<BackupFile> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return emptyList()
        val out = mutableListOf<BackupFile>()
        runCatching {
            context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(
                    MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.SIZE
                ),
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND ${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ?",
                arrayOf("${Environment.DIRECTORY_DOWNLOADS}/$FOLDER%", context.packageName),
                null
            )?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1) ?: continue
                    if (autoBackupDate(name) == null) continue
                    out += BackupFile(
                        ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0)),
                        name, c.getLong(2) * 1000L, c.getLong(3)
                    )
                }
            }
        }.onFailure { AppLog.w("Backup", "讀取備份清單失敗", it) }
        return out.sortedWith(compareByDescending<BackupFile> { autoBackupDate(it.name) }.thenByDescending { it.name })
    }

    // ---------------- 自己選的位置（系統檔案選擇器，例如 Google 雲端硬碟） ----------------

    /** 使用者選好了要寫入的檔案；記住權限，之後自動覆蓋這個檔 */
    fun setCloud(context: Context, uri: Uri): Boolean {
        val r = runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
        if (r.isFailure) {
            AppLog.w("Backup", "自選位置不能長期寫入", r.exceptionOrNull())
            return false
        }
        clearCloud(context, except = uri)
        sp(context).edit()
            .putString(KEY_CLOUD_URI, uri.toString())
            .putString(KEY_CLOUD_NAME, displayName(context, uri))
            .remove(KEY_CLOUD_HASH).remove(KEY_CLOUD_TIME).remove(KEY_CLOUD_ERROR)
            .apply()
        version++
        return true
    }

    /** 不再寫入自選位置（已經寫好的檔案不會刪） */
    fun clearCloud(context: Context, except: Uri? = null) {
        sp(context).getString(KEY_CLOUD_URI, null)?.let(Uri::parse)?.takeIf { it != except }?.let { old ->
            runCatching {
                context.contentResolver.releasePersistableUriPermission(
                    old, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
        }
        sp(context).edit()
            .remove(KEY_CLOUD_URI).remove(KEY_CLOUD_NAME).remove(KEY_CLOUD_HASH).remove(KEY_CLOUD_TIME).remove(KEY_CLOUD_ERROR)
            .apply()
        version++
    }

    private fun displayName(context: Context, uri: Uri): String {
        val name = runCatching {
            context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull() ?: "backup.json"
        val where = when (uri.authority) {
            "com.google.android.apps.docs.storage" -> tr("Google 雲端硬碟")
            "com.android.providers.downloads.documents", "com.android.externalstorage.documents" -> tr("手機")
            else -> null
        }
        return if (where != null) "$where · $name" else name
    }
}
