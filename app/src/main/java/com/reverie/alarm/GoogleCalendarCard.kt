package com.reverie.alarm

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** 共享帳號頁的「同步到 Google 日曆」：登入 Google 後才會出現 */
@Composable
fun GoogleCalendarCard(events: List<ShiftEvent>, user: CloudUser, theme: ThemePalette) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var options by remember { mutableStateOf(GoogleCalendarSync.loadOptions(context)) }
    var granted by remember { mutableStateOf(GoogleCalendarSync.granted(context)) }
    /** null＝還在讀 */
    var calendars by remember { mutableStateOf<List<CalTarget>?>(null) }
    var plan by remember { mutableStateOf<CalPlan?>(null) }
    var last by remember { mutableLongStateOf(GoogleCalendarSync.lastSync(context)) }
    var working by remember { mutableStateOf(false) }
    var showGoogle by remember { mutableStateOf(GoogleCalendarRead.enabled(context)) }
    var sources by remember { mutableStateOf<List<GCalSource>>(emptyList()) }
    var confirmRemove by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }

    fun change(o: GoogleCalendarSync.Options) {
        options = o
        GoogleCalendarSync.saveOptions(context, o)
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = GoogleCalendarSync.granted(context)
        GoogleCalendarRead.reload()
        if (!granted) {
            val act = context as? Activity
            val blocked = act != null && GoogleCalendarSync.PERMISSIONS.none { p -> ActivityCompat.shouldShowRequestPermissionRationale(act, p) }
            AppToast.show(tr("沒有日曆權限，無法同步"))
            // 已經選「不再詢問」：系統不會再跳視窗，帶去設定頁
            if (blocked) runCatching {
                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
            }
        }
    }

    // 從系統設定開好權限、或從 Google 日曆回來：重新讀一次
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val ob = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME) { granted = GoogleCalendarSync.granted(context); reload++ }
        }
        lifecycle.addObserver(ob)
        onDispose { lifecycle.removeObserver(ob) }
    }

    LaunchedEffect(granted, user.email, reload) {
        if (!granted) { calendars = null; return@LaunchedEffect }
        val list = runCatching { GoogleCalendarSync.calendars(context, user.email) }
            .onFailure { if (it is CancellationException) throw it; AppLog.w("GCal", "讀取日曆清單失敗", it) }.getOrDefault(emptyList())
        calendars = list
        // 沒選過，或選的日曆已經不在：用主要日曆
        if (list.isNotEmpty() && list.none { it.id == options.calendarId }) change(options.copy(calendarId = list.first().id))
    }

    LaunchedEffect(granted, user.email, reload) {
        if (granted) sources = runCatching { GoogleCalendarRead.sources(context, user.email) }
            .onFailure { if (it is CancellationException) throw it; AppLog.w("GCal", "讀取日曆清單失敗", it) }.getOrDefault(emptyList())
    }

    val snapshot = events.toList()
    LaunchedEffect(snapshot, options, calendars, last, reload) {
        plan = null
        val list = calendars ?: return@LaunchedEffect
        if (list.none { it.id == options.calendarId } || snapshot.isEmpty()) return@LaunchedEffect
        delay(200)
        plan = runCatching { GoogleCalendarSync.preview(context, snapshot, options, user, list) }
            .onFailure { if (it is CancellationException) throw it; AppLog.w("GCal", "預覽失敗", it) }.getOrNull()
    }

    fun run(block: suspend () -> String) {
        if (working) return
        working = true
        scope.launch {
            val msg = try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w("GCal", "同步失敗", e)
                tr("❌ 同步失敗：{0}", e.message ?: e.javaClass.simpleName)
            } finally {
                working = false
            }
            last = GoogleCalendarSync.lastSync(context)
            reload++
            AppToast.show(msg)
        }
    }

    WebCard(theme, radius = 26.dp, padding = 16.dp) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Tabler.CalendarMonth, contentDescription = null, tint = theme.accentText, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(tr("Google 日曆"), fontSize = 14.sp, fontWeight = FontWeight.Black, color = theme.accentText, modifier = Modifier.weight(1f))
                if (last > 0) Text(
                    tr("上次 {0}", Instant.ofEpochMilli(last).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("M/d HH:mm"))),
                    fontSize = 11.sp, color = theme.textMuted
                )
            }
            // ---- Google → App：顯示行程 ----
            if (granted) {
                ToggleRow(tr("在班表顯示 Google 行程"), tr("只顯示在這支手機，不會修改行程，也不會分享給別人"), showGoogle, theme) {
                    showGoogle = it
                    GoogleCalendarRead.setEnabled(context, it)
                }
                if (showGoogle && sources.isNotEmpty()) {
                    sources.forEach { s ->
                        CalendarRow(s.name, s.on, theme, enabled = true, dot = Color(s.color).copy(alpha = 1f)) {
                            GoogleCalendarRead.setSource(context, s.id, !s.on)
                            reload++
                        }
                    }
                    TextButton(onClick = {
                        GoogleCalendarRead.pull(user.email, manual = true)
                        AppToast.show(tr("已請 Google 日曆更新，行程會自動出現"))
                    }, modifier = Modifier.fillMaxWidth()) {
                        Text(tr("剛新增的沒出現？立即更新"), fontSize = 12.sp, color = theme.accentText, fontWeight = FontWeight.Bold)
                    }
                }
                HorizontalDivider(color = theme.borderColor.copy(alpha = 0.7f))
                Text(tr("把班表寫到 Google 日曆"), fontSize = 13.sp, fontWeight = FontWeight.Black, color = theme.textMain)
            } else Text(
                tr("允許後可以在班表看到 Google 行程，也能把班表寫到 Google 日曆。"),
                fontSize = 12.sp, color = theme.textMain.copy(alpha = 0.85f), lineHeight = 18.sp
            )
            Text(
                tr("把選好的班表寫進你的 Google 日曆。按了才會同步，只會動 App 自己建立的事件；鬧鐘、圖片和附件不會寫進去。"),
                fontSize = 12.sp, color = theme.textMain.copy(alpha = 0.85f), lineHeight = 18.sp
            )
            val list = calendars
            when {
                !granted -> WebButton(
                    tr("允許存取日曆"), theme, Modifier.fillMaxWidth(), icon = Tabler.CalendarMonth, fontSize = 14.sp, vertical = 13.dp
                ) { permission.launch(GoogleCalendarSync.PERMISSIONS) }
                list == null -> Text(tr("正在讀取日曆…"), fontSize = 12.sp, color = theme.textMuted)
                list.isEmpty() -> {
                    Text(
                        tr("這支手機上找不到這個帳號的 Google 日曆。請到系統設定新增這個 Google 帳號，並打開「日曆」同步。"),
                        fontSize = 12.sp, color = AMBER.readable(), lineHeight = 18.sp
                    )
                    WebButton(tr("重新讀取"), theme, filled = false, icon = Tabler.Refresh) { reload++ }
                }
                else -> {
                    if (list.size > 1) {
                        Label(tr("同步到哪個日曆"), theme)
                        list.forEach { c ->
                            CalendarRow(if (c.primary) tr("{0}（主要日曆）", c.name) else c.name, c.id == options.calendarId, theme, enabled = !working) { change(options.copy(calendarId = c.id)) }
                        }
                    } else Label(tr("同步到：{0}", list.first().name), theme)

                    Label(tr("要同步的班別"), theme)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                        ShiftType.entries.forEach { t ->
                            val on = t in options.types
                            PickChip(tr(t.displayName), on, theme, Modifier.weight(1f), enabled = !working) {
                                change(options.copy(types = if (on) options.types - t else options.types + t))
                            }
                        }
                    }

                    Label(tr("範圍"), theme)
                    val month = YearMonth.from(LocalDate.now())
                    SegmentedPicker(
                        listOf(
                            CalRange.MONTH.name to I18n.yearMonth(month).substringAfter(' '),
                            CalRange.NEXT.name to I18n.yearMonth(month.plusMonths(1)).substringAfter(' '),
                            CalRange.FUTURE.name to tr("本月起全部")
                        ).let { l -> if (I18n.isEn) listOf(l[0].copy(second = I18n.monthName(month.monthValue)), l[1].copy(second = I18n.monthName(month.plusMonths(1).monthValue)), l[2]) else l },
                        options.range.name, theme
                    ) { v -> if (!working) change(options.copy(range = CalRange.valueOf(v))) }

                    ToggleRow(tr("包含備註"), tr("日曆如果和別人共用，對方也看得到備註"), options.includeNotes, theme) {
                        if (!working) change(options.copy(includeNotes = it))
                    }

                    val p = plan
                    Text(
                        when {
                            snapshot.isEmpty() -> tr("班表是空的，沒有東西可以同步")
                            p == null -> tr("正在比對…")
                            p.changes == 0 && p.unchanged == 0 -> tr("這個範圍 App 裡沒有班，沒有東西要寫入")
                            p.changes == 0 -> tr("已經是最新的（共 {0} 筆）", p.unchanged)
                            else -> listOfNotNull(
                                tr("新增 {0}", p.inserts.size).takeIf { p.inserts.isNotEmpty() },
                                tr("更新 {0}", p.updates.size).takeIf { p.updates.isNotEmpty() },
                                tr("移除 {0}", p.deletes.size).takeIf { p.deletes.isNotEmpty() },
                                tr("不變 {0}", p.unchanged).takeIf { p.unchanged > 0 }
                            ).joinToString(if (I18n.isEn) ", " else "、")
                        },
                        fontSize = 13.sp, fontWeight = FontWeight.Bold, color = theme.textMain
                    )
                    WebButton(
                        if (working) tr("同步中…") else tr("一鍵同步"), theme, Modifier.fillMaxWidth(), icon = Tabler.Refresh, fontSize = 15.sp, vertical = 14.dp,
                        enabled = !working && p != null && p.changes > 0
                    ) {
                        run {
                            val r = GoogleCalendarSync.sync(context, snapshot, options, user, list)
                            tr("✅ 已同步到 Google 日曆：新增 {0}、更新 {1}、移除 {2}", r.inserts.size, r.updates.size, r.deletes.size)
                        }
                    }
                    TextButton(onClick = { confirmRemove = true }, enabled = !working, modifier = Modifier.fillMaxWidth()) {
                        Text(tr("移除已同步的全部事件"), fontSize = 12.sp, color = theme.textMuted)
                    }
                }
            }
        }
    }

    MotionHost(confirmRemove) {
        MotionAlertDialog(
            onDismissRequest = { confirmRemove = false },
            containerColor = theme.bgCard,
            title = { Text(tr("移除已同步的全部事件？"), fontSize = 18.sp, fontWeight = FontWeight.Black, color = theme.textMain) },
            text = {
                Text(
                    tr("會從 Google 日曆刪除 App 建立的所有班表事件。App 裡的班表、鬧鐘，以及你自己的行程都不會受影響。"),
                    fontSize = 13.sp, color = theme.textMain, lineHeight = 20.sp
                )
            },
            dismissButton = { TextButton(onClick = { confirmRemove = false }) { Text(tr("取消"), color = theme.textMuted) } },
            confirmButton = {
                TextButton(onClick = {
                    confirmRemove = false
                    run { tr("已從 Google 日曆移除 {0} 筆", GoogleCalendarSync.removeAll(context, user, calendars.orEmpty())) }
                }) { Text(tr("移除"), color = ROSE.readable(), fontWeight = FontWeight.Black) }
            }
        )
    }
}

@Composable
private fun Label(text: String, theme: ThemePalette) {
    Text(text, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = theme.textMuted)
}

@Composable
private fun PickChip(text: String, on: Boolean, theme: ThemePalette, modifier: Modifier, enabled: Boolean, onClick: () -> Unit) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(if (on) theme.accent.darkenForWhiteText() else theme.bgElevated)
            .border(1.dp, if (on) Color.Transparent else theme.borderColor, RoundedCornerShape(50))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 9.dp),
        contentAlignment = Alignment.Center
    ) { Text(text, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = if (on) Color.White else theme.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis) }
}

@Composable
private fun CalendarRow(name: String, on: Boolean, theme: ThemePalette, enabled: Boolean, dot: Color? = null, onClick: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (on) theme.accent.copy(alpha = 0.16f) else theme.bgElevated)
            .border(1.dp, if (on) theme.accent else theme.borderColor, RoundedCornerShape(14.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        if (dot != null) {
            Box(Modifier.size(10.dp).clip(RoundedCornerShape(50)).background(dot))
            Spacer(Modifier.width(8.dp))
        }
        Text(
            name, fontSize = 13.sp, fontWeight = FontWeight.Bold,
            color = theme.textMain, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
        )
        if (on) Icon(Tabler.Check, contentDescription = null, tint = theme.accentText, modifier = Modifier.size(18.dp))
    }
}
