package com.reverie.alarm

import android.Manifest
import android.accounts.Account
import android.content.ContentProviderOperation
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset

// ============================================================================
// 把班表同步到登入的 Google 帳號的日曆（單向：App → Google 日曆，按了才同步）
//
//   - 寫進手機系統日曆裡「同一個 Google 帳號」的日曆，由 Google 自己的同步上傳到雲端；
//     App 不經手任何 Google 日曆的權杖
//   - 每個事件的說明最後有一行標記：ReverieAlarm#日期/第幾筆@帳號代碼
//     只會修改、刪除有「自己帳號代碼」標記的事件；使用者自己的行程、家人用同一個日曆同步的班都不會碰
//   - 靠標記比對，不另外存對照表：重裝 App、換手機再同步也不會重複新增
//   - 鬧鐘、圖片、附件不會寫進日曆；備註預設不寫（日曆可能和別人共用）
//   - 事件不設提醒，避免和 App 的鬧鐘重複響
// ============================================================================

/** 要同步的範圍 */
enum class CalRange { MONTH, NEXT, FUTURE;

    fun contains(d: LocalDate, today: LocalDate): Boolean {
        val m = YearMonth.from(d)
        val cur = YearMonth.from(today)
        return when (this) {
            MONTH -> m == cur
            NEXT -> m == cur.plusMonths(1)
            FUTURE -> m >= cur
        }
    }
}

/** 日曆上應該有的一個事件 */
data class CalEntry(val key: String, val title: String, val allDay: Boolean, val startMs: Long, val endMs: Long, val description: String)

/** 日曆上現有、由這個帳號同步的一個事件 */
data class CalRow(val id: Long, val calendarId: Long, val entry: CalEntry)

data class CalPlan(val inserts: List<CalEntry>, val updates: List<Pair<Long, CalEntry>>, val deletes: List<Long>, val unchanged: Int) {
    val changes: Int get() = inserts.size + updates.size + deletes.size
}

data class CalTarget(val id: Long, val name: String, val primary: Boolean)

private val MARK = Regex("""ReverieAlarm#(\d{4}-\d{2}-\d{2}/\d+)@([0-9a-f]{8})""")

/** 帳號代碼：從登入帳號算出的 8 碼，看不出是誰，只用來分辨是誰同步的 */
fun calOwnerTag(uid: String): String =
    MessageDigest.getInstance("SHA-256").digest(uid.toByteArray()).take(4).joinToString("") { "%02x".format(it) }

/** 說明裡的標記（備註寫在前面，所以看最後一個）；不是這個帳號同步的回傳 null */
fun calKeyOf(description: String?, ownerTag: String): String? =
    MARK.findAll(description.orEmpty()).lastOrNull()?.takeIf { it.groupValues[2] == ownerTag }?.groupValues?.get(1)

private fun dateOfKey(key: String): LocalDate? = runCatching { LocalDate.parse(key.substringBefore('/')) }.getOrNull()

/** 依選項算出日曆上應該有哪些事件 */
fun calDesired(
    events: List<ShiftEvent>, types: Set<ShiftType>, range: CalRange, today: LocalDate,
    zone: ZoneId, ownerTag: String, includeNotes: Boolean
): List<CalEntry> = events.filter { range.contains(it.date, today) }
    .groupBy { it.date }.toSortedMap()
    .flatMap { (date, list) ->
        // 第幾筆用當天全部的班來編，勾選不同班別時編號才不會亂跳
        list.sortedWith(compareBy({ it.startTime }, { it.title }, { it.id })).mapIndexedNotNull { i, ev ->
            if (ev.type !in types) return@mapIndexedNotNull null
            val key = "$date/$i"
            val allDay = ev.type == ShiftType.OFF
            val (start, end) = if (allDay) {
                // 整天的事件依系統規定用 UTC 的午夜
                date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() to
                    date.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
            } else {
                val s = LocalDateTime.of(date, ev.startTime)
                val e = when {
                    ev.endTime.isAfter(ev.startTime) -> LocalDateTime.of(date, ev.endTime)
                    ev.type == ShiftType.CUSTOM && ev.endTime == ev.startTime -> s.plusHours(1) // 日程沒有長度：給一小時
                    else -> LocalDateTime.of(date.plusDays(1), ev.endTime) // 跨夜班
                }
                s.atZone(zone).toInstant().toEpochMilli() to e.atZone(zone).toInstant().toEpochMilli()
            }
            val note = ev.note.trim().takeIf { includeNotes && it.isNotEmpty() }
            CalEntry(
                key = key, title = tr(ev.title), allDay = allDay, startMs = start, endMs = end,
                description = listOfNotNull(note, tr("由 Reverie Alarm 同步，請不要刪除這一行") + " ReverieAlarm#$key@$ownerTag").joinToString("\n\n")
            )
        }
    }

/**
 * 比對後決定新增、更新、刪除。只處理範圍內的；選了別的日曆時，舊日曆上的會移除
 */
fun calPlan(desired: List<CalEntry>, existing: List<CalRow>, calendarId: Long, range: CalRange, today: LocalDate): CalPlan {
    val inRange = existing.filter { r -> dateOfKey(r.entry.key)?.let { range.contains(it, today) } == true }
    val (here, elsewhere) = inRange.partition { it.calendarId == calendarId }
    val deletes = elsewhere.map { it.id }.toMutableList()
    val byKey = HashMap<String, CalRow>()
    here.sortedBy { it.id }.forEach { r -> if (byKey.putIfAbsent(r.entry.key, r) != null) deletes += r.id } // 重複的只留一個
    val inserts = mutableListOf<CalEntry>()
    val updates = mutableListOf<Pair<Long, CalEntry>>()
    var same = 0
    desired.forEach { d ->
        val row = byKey.remove(d.key)
        when {
            row == null -> inserts += d
            row.entry.copy(description = row.entry.description.trim()) == d.copy(description = d.description.trim()) -> same++
            else -> updates += row.id to d
        }
    }
    byKey.values.forEach { deletes += it.id }
    return CalPlan(inserts, updates, deletes, same)
}

object GoogleCalendarSync {
    private const val PREFS = "reverie_gcal"
    private const val GOOGLE = "com.google"
    private const val CHUNK = 50
    val PERMISSIONS = arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)

    private val lock = Mutex()

    data class Options(
        val types: Set<ShiftType> = ShiftType.entries.toSet(),
        val range: CalRange = CalRange.FUTURE,
        val includeNotes: Boolean = false,
        val calendarId: Long = -1L
    )

    fun loadOptions(context: Context): Options {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return Options(
            types = sp.getStringSet("types", null)?.mapNotNull { n -> ShiftType.entries.firstOrNull { it.name == n } }?.toSet() ?: ShiftType.entries.toSet(),
            range = CalRange.entries.firstOrNull { it.name == sp.getString("range", null) } ?: CalRange.FUTURE,
            includeNotes = sp.getBoolean("notes", false),
            calendarId = sp.getLong("calendar", -1L)
        )
    }

    fun saveOptions(context: Context, o: Options) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putStringSet("types", o.types.map { it.name }.toSet()).putString("range", o.range.name)
            .putBoolean("notes", o.includeNotes).putLong("calendar", o.calendarId).apply()
    }

    fun lastSync(context: Context): Long = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("last", 0L)

    fun granted(context: Context): Boolean =
        PERMISSIONS.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }

    /** 登入的 Google 帳號底下可以寫入的日曆（主要日曆排最前面） */
    suspend fun calendars(context: Context, email: String): List<CalTarget> = withContext(Dispatchers.IO) {
        val out = mutableListOf<CalTarget>()
        context.contentResolver.query(
            Calendars.CONTENT_URI,
            arrayOf(Calendars._ID, Calendars.CALENDAR_DISPLAY_NAME, Calendars.IS_PRIMARY, Calendars.OWNER_ACCOUNT),
            "${Calendars.ACCOUNT_TYPE}=? AND ${Calendars.ACCOUNT_NAME}=? COLLATE NOCASE AND ${Calendars.CALENDAR_ACCESS_LEVEL}>=?",
            arrayOf(GOOGLE, email, Calendars.CAL_ACCESS_CONTRIBUTOR.toString()), null
        )?.use { c ->
            while (c.moveToNext()) {
                val primary = c.getInt(2) == 1 || c.getString(3).orEmpty().equals(email, true)
                out += CalTarget(c.getLong(0), c.getString(1).orEmpty(), primary)
            }
        }
        out.sortedByDescending { it.primary }
    }

    /** 這個帳號的日曆上，由這個登入者同步過的事件 */
    private fun existing(context: Context, calendarIds: Set<Long>, ownerTag: String): List<CalRow> {
        val out = mutableListOf<CalRow>()
        context.contentResolver.query(
            Events.CONTENT_URI,
            arrayOf(Events._ID, Events.CALENDAR_ID, Events.TITLE, Events.ALL_DAY, Events.DTSTART, Events.DTEND, Events.DESCRIPTION),
            // 重複事件一定不是這裡建立的，不碰
            "${Events.DELETED}=0 AND ${Events.RRULE} IS NULL AND ${Events.DESCRIPTION} LIKE ?",
            arrayOf("%ReverieAlarm#%@$ownerTag%"), null
        )?.use { c ->
            while (c.moveToNext()) {
                if (c.getLong(1) !in calendarIds) continue
                val desc = c.getString(6).orEmpty()
                val key = calKeyOf(desc, ownerTag) ?: continue
                out += CalRow(c.getLong(0), c.getLong(1), CalEntry(key, c.getString(2).orEmpty(), c.getInt(3) == 1, c.getLong(4), c.getLong(5), desc))
            }
        }
        return out
    }

    private fun planNow(context: Context, events: List<ShiftEvent>, o: Options, user: CloudUser, calendars: List<CalTarget>): CalPlan {
        val tag = calOwnerTag(user.uid)
        val today = LocalDate.now()
        val desired = calDesired(events, o.types, o.range, today, ZoneId.systemDefault(), tag, o.includeNotes)
        return calPlan(desired, existing(context, calendars.map { it.id }.toSet(), tag), o.calendarId, o.range, today)
    }

    /** 預覽：按下去會新增、更新、移除幾筆 */
    suspend fun preview(context: Context, events: List<ShiftEvent>, o: Options, user: CloudUser, calendars: List<CalTarget>): CalPlan =
        withContext(Dispatchers.IO) { planNow(context, events, o, user, calendars) }

    /** 一鍵同步 */
    suspend fun sync(context: Context, events: List<ShiftEvent>, o: Options, user: CloudUser, calendars: List<CalTarget>): CalPlan = lock.withLock {
        withContext(Dispatchers.IO) {
            require(calendars.any { it.id == o.calendarId }) { tr("找不到要同步的日曆，請重新選擇") }
            val plan = planNow(context, events, o, user, calendars)
            val ops = ArrayList<ContentProviderOperation>()
            plan.inserts.forEach { e ->
                ops += ContentProviderOperation.newInsert(Events.CONTENT_URI).withValues(values(e).apply { put(Events.CALENDAR_ID, o.calendarId) }).build()
            }
            plan.updates.forEach { (id, e) ->
                ops += ContentProviderOperation.newUpdate(ContentUris.withAppendedId(Events.CONTENT_URI, id)).withValues(values(e)).build()
            }
            plan.deletes.forEach { ops += ContentProviderOperation.newDelete(ContentUris.withAppendedId(Events.CONTENT_URI, it)).build() }
            apply(context, ops)
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong("last", System.currentTimeMillis()).apply()
            requestUpload(user.email)
            AppLog.i("GCal", "同步完成：新增 ${plan.inserts.size}、更新 ${plan.updates.size}、移除 ${plan.deletes.size}、不變 ${plan.unchanged}")
            plan
        }
    }

    /** 移除這個帳號同步過的全部事件（不分範圍），回傳移除幾筆 */
    suspend fun removeAll(context: Context, user: CloudUser, calendars: List<CalTarget>): Int = lock.withLock {
        withContext(Dispatchers.IO) {
            val rows = existing(context, calendars.map { it.id }.toSet(), calOwnerTag(user.uid))
            apply(context, rows.map { ContentProviderOperation.newDelete(ContentUris.withAppendedId(Events.CONTENT_URI, it.id)).build() })
            requestUpload(user.email)
            AppLog.i("GCal", "已移除 ${rows.size} 筆同步的事件")
            rows.size
        }
    }

    private fun apply(context: Context, ops: List<ContentProviderOperation>) {
        ops.chunked(CHUNK).forEach { context.contentResolver.applyBatch(CalendarContract.AUTHORITY, ArrayList(it)) }
    }

    private fun values(e: CalEntry) = ContentValues().apply {
        put(Events.TITLE, e.title)
        put(Events.DESCRIPTION, e.description)
        put(Events.DTSTART, e.startMs)
        put(Events.DTEND, e.endMs)
        put(Events.ALL_DAY, if (e.allDay) 1 else 0)
        put(Events.EVENT_TIMEZONE, if (e.allDay) "UTC" else ZoneId.systemDefault().id)
        // 休假不佔用時間，別人看你的日曆時不會顯示成忙碌
        put(Events.AVAILABILITY, if (e.allDay) Events.AVAILABILITY_FREE else Events.AVAILABILITY_BUSY)
        put(Events.HAS_ALARM, 0)
    }

    /** 請 Google 日曆馬上上傳（沒有網路時，之後會自動補上） */
    private fun requestUpload(email: String) {
        runCatching {
            ContentResolver.requestSync(
                Account(email, GOOGLE), CalendarContract.AUTHORITY,
                Bundle().apply {
                    putBoolean(ContentResolver.SYNC_EXTRAS_MANUAL, true)
                    putBoolean(ContentResolver.SYNC_EXTRAS_EXPEDITED, true)
                }
            )
        }.onFailure { AppLog.w("GCal", "要求 Google 日曆上傳失敗", it) }
    }
}
