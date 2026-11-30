package com.reverie.alarm

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("MM/dd HH:mm")
private fun stamp(ms: Long): String = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(STAMP)

/** 設定裡的「自動備份」：頻率、立即備份、最近的備份（可還原）、另外存一份到自己選的位置 */
@Composable
fun AutoBackupSection(
    prefs: AppPreferences,
    palette: ThemePalette,
    onUpdate: (AppPreferences) -> Unit,
    /** 目前的資料 */
    snapshot: () -> PersistSnapshot,
    /** 還原這個備份檔 */
    onRestore: (Uri) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val version = AutoBackup.version
    var busy by remember { mutableStateOf(false) }
    var showList by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<BackupFile?>(null) }
    val files by produceState(emptyList<BackupFile>(), version, showList) {
        value = withContext(Dispatchers.IO) { AutoBackup.list(context) }
    }

    fun backupNow() {
        if (busy) return
        val s = snapshot()
        if (s.events.isEmpty() && s.alarms.isEmpty()) {
            AppToast.show(tr("還沒有班表和鬧鐘，不需要備份"))
            return
        }
        busy = true
        scope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching { AutoBackup.runNow(context, s) }.getOrDefault(false) }
            busy = false
            AppToast.show(if (ok) tr("✅ 備份完成") else tr("❌ 備份失敗，請看下方的說明"))
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            if (AutoBackup.setCloud(context, uri)) backupNow()
            else AppToast.show(tr("❌ 這個位置不能自動寫入，請換一個"))
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(tr("自動備份（離開 App 時，資料有變才備份）"), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = palette.textMuted)
        SegmentedPicker(
            listOf("off" to tr("不備份"), "daily" to tr("每天一份"), "weekly" to tr("每週一份")),
            prefs.autoBackup, palette
        ) { onUpdate(prefs.copy(autoBackup = it)) }

        // ---- 手機資料夾 ----
        val last = AutoBackup.lastTime(context)
        val err = AutoBackup.lastError(context)
        Text(
            when {
                !AutoBackup.folderSupported -> tr("這支手機的 Android 版本較舊，請用下面的「另外存一份」選擇位置")
                err != null -> tr("上次備份失敗：{0}", err)
                last > 0 -> tr("手機「下載／{0}」· 上次 {1} · 保留最近 7 份", AutoBackup.FOLDER, stamp(last))
                else -> tr("存在手機「下載／{0}」，保留最近 7 份；移除 App 檔案還在", AutoBackup.FOLDER)
            },
            fontSize = 11.sp, lineHeight = 16.sp, color = if (err != null) ROSE.readableOn(palette.bgElevated, 4.5) else palette.textMuted
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            WebButton(
                if (busy) tr("備份中…") else tr("立即備份"), palette, modifier = Modifier.weight(1f), filled = false,
                icon = Tabler.Database, vertical = 10.dp, enabled = !busy
            ) { backupNow() }
            if (AutoBackup.folderSupported) WebButton(
                tr("從自動備份還原"), palette, modifier = Modifier.weight(1f), filled = false,
                icon = Tabler.Refresh, vertical = 10.dp
            ) { showList = !showList }
        }
        if (showList) {
            if (files.isEmpty()) {
                Text(
                    tr("這裡還沒有備份。重新安裝過 App 的話，請用下面的「還原備份檔」到「下載／{0}」挑選", AutoBackup.FOLDER),
                    fontSize = 11.sp, color = palette.textMuted
                )
            }
            files.forEach { f ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(palette.bgCard)
                        .border(1.dp, palette.borderColor, RoundedCornerShape(12.dp))
                        .clickable { confirm = f }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            autoBackupDate(f.name)?.let { holidayDateLabel(it) } ?: f.name,
                            fontSize = 13.sp, fontWeight = FontWeight.ExtraBold, color = palette.textMain
                        )
                        Text(tr("最後更新 {0} · {1} KB", stamp(f.modifiedMs), (f.bytes / 1024).coerceAtLeast(1)), fontSize = 11.sp, color = palette.textMuted)
                    }
                    Text(tr("還原"), fontSize = 12.sp, fontWeight = FontWeight.Black, color = palette.accentText)
                }
            }
        }

        // ---- 自選位置 ----
        val cloud = AutoBackup.cloudName(context)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(palette.bgCard)
                .border(1.dp, palette.borderColor, RoundedCornerShape(12.dp))
                .clickable(enabled = !busy) { picker.launch("ReverieAlarm_Backup.json") }
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Tabler.Cloud, contentDescription = null, tint = palette.accentText, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    if (cloud == null) tr("另外存一份到 Google 雲端硬碟") else cloud,
                    fontSize = 12.sp, fontWeight = FontWeight.ExtraBold, color = palette.textMain, maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                )
                val cErr = AutoBackup.cloudError(context)
                val cTime = AutoBackup.cloudTime(context)
                Text(
                    when {
                        cloud == null -> tr("在選擇畫面挑「雲端硬碟」再按儲存；手機遺失也找得回來")
                        cErr != null -> tr("上次備份失敗：{0}", cErr)
                        cTime > 0 -> tr("上次 {0}，每次備份都會更新這個檔", stamp(cTime))
                        else -> tr("每次備份都會更新這個檔")
                    },
                    fontSize = 10.sp, lineHeight = 15.sp, color = if (cloud != null && cErr != null) ROSE.readableOn(palette.bgCard, 4.5) else palette.textMuted
                )
            }
            if (cloud != null) {
                Spacer(Modifier.width(8.dp))
                Text(
                    tr("停用"), fontSize = 12.sp, fontWeight = FontWeight.Black, color = palette.textMuted,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { AutoBackup.clearCloud(context) }.padding(6.dp)
                )
            }
        }
        Text(tr("備份含備註與鬧鐘；附件與匯入的音樂只記位置，不含檔案本身。"), fontSize = 10.sp, lineHeight = 15.sp, color = palette.textMuted)
    }

    val holder = remember { arrayOfNulls<BackupFile>(1) }
    confirm?.let { holder[0] = it }
    MotionHost(confirm != null) {
        holder[0]?.let { f ->
            MotionAlertDialog(
                onDismissRequest = { confirm = null },
                containerColor = palette.bgCard,
                title = { Text(tr("還原這份備份？"), fontSize = 18.sp, fontWeight = FontWeight.Black, color = palette.textMain) },
                text = {
                    Text(
                        tr("目前的班表、鬧鐘、模板與設定會換成 {0} 的備份。還原後可以按「復原」換回來。", autoBackupDate(f.name)?.let { holidayDateLabel(it) } ?: f.name),
                        fontSize = 13.sp, lineHeight = 20.sp, color = palette.textMain
                    )
                },
                dismissButton = { TextButton(onClick = { confirm = null }) { Text(tr("取消"), color = palette.textMuted) } },
                confirmButton = {
                    TextButton(onClick = { confirm = null; onRestore(f.uri) }) {
                        Text(tr("還原"), color = palette.accentText, fontWeight = FontWeight.Black)
                    }
                }
            )
        }
    }
}
