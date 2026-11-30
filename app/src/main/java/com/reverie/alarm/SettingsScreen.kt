package com.reverie.alarm

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

// ============================================================================
// 設定（全螢幕）：首頁是分組清單，每一項點進去是自己的子頁
//   - 首頁每一列的說明直接寫目前的設定值，不用點進去就知道
//   - 進子頁由右滑入；子頁上往右拖可以 1:1 跟手拖回首頁，返回鍵也是先回首頁
// ============================================================================

enum class SettingsPage { APPEARANCE, MOTION, LANGUAGE, CALENDAR, RINGING, SAFEGUARD, BRIEFING, BACKUP }

/** 放開手指時要不要回首頁：往右甩、或拖過一定比例（[shown]＝子頁還露出多少，1＝全部） */
fun settingsShouldGoBack(shown: Float, velocity: Float, minFling: Float): Boolean = when {
    velocity >= minFling -> true
    velocity <= -minFling -> false
    else -> 1f - shown >= SNAP_THRESHOLD
}

private class SettingsNav(private val scope: CoroutineScope) {
    /** 目前畫出來的子頁（滑出動畫走完才變 null） */
    var page by mutableStateOf<SettingsPage?>(null)
        private set
    /** 子頁是不是打開的（決定返回鍵做什麼） */
    var isOpen by mutableStateOf(false)
        private set
    /** 0＝首頁、1＝子頁完全蓋住首頁 */
    var shown by mutableFloatStateOf(0f)
        private set
    private var job: Job? = null

    fun open(target: SettingsPage) {
        page = target
        isOpen = true
        job?.cancel()
        job = scope.launch {
            // 子頁第一次組合比較重，先等兩幀再開始滑，動畫開頭才不會被跳過
            withFrameNanos { }
            withFrameNanos { }
            settle(1f, 0f)
        }
    }

    fun back(velocity: Float = 0f) {
        isOpen = false
        job?.cancel()
        job = scope.launch {
            settle(0f, velocity)
            page = null
        }
    }

    fun drag(fraction: Float) {
        job?.cancel()
        shown = (shown - fraction).coerceIn(0f, 1f)
    }

    /** [velocity] 往右為正（頁寬／秒） */
    fun release(velocity: Float, minFling: Float) {
        if (settingsShouldGoBack(shown, velocity, minFling)) back(-velocity)
        else {
            isOpen = true
            job?.cancel()
            job = scope.launch { settle(1f, -velocity) }
        }
    }

    private suspend fun settle(target: Float, velocity: Float) {
        val spec = spring(Spring.DampingRatioNoBouncy, STIFFNESS, visibilityThreshold = 0.0005f)
        animate(shown, target, snapVelocity(velocity, target - shown, STIFFNESS), spec) { v, _ -> shown = v.coerceIn(0f, 1f) }
        shown = target
    }

    private companion object { const val STIFFNESS = 420f }
}

private val BACKUP_STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("MM/dd HH:mm")

@Composable
fun SettingsScreen(
    prefs: AppPreferences,
    palette: ThemePalette,
    onUpdate: (AppPreferences) -> Unit,
    onExportBackup: () -> Unit,
    onImportBackup: () -> Unit,
    /** 自動備份：目前的資料、還原選到的備份檔 */
    snapshot: () -> PersistSnapshot,
    onRestoreBackup: (android.net.Uri) -> Unit,
    /** 前一晚提醒：現在檢查一次，回傳有沒有發出通知 */
    onTestEveningGuard: suspend () -> Boolean = { false },
    onOpenHolidays: () -> Unit,
    onOpenAlarmCheck: () -> Unit,
    onOpenAbout: () -> Unit,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val nav = remember { SettingsNav(scope) }
    val homeScroll = rememberScrollState()
    var hexTarget by remember { mutableStateOf<String?>(null) } // "accent" / "cell"

    MotionFullscreen(onDismiss = { if (nav.isOpen) nav.back() else onDismiss() }) {
        DialogSystemBars(palette.isDark)
        KeepHighRefreshRate()
        BoxWithConstraints(Modifier.fillMaxSize().background(palette.bgBase)) {
            val widthPx = with(LocalDensity.current) { maxWidth.toPx() }.coerceAtLeast(1f)
            val minFling = with(LocalDensity.current) { 320.dp.toPx() } / widthPx

            // ---- 首頁 ----
            Box(
                Modifier
                    .fillMaxSize()
                    .graphicsLayer { translationX = -nav.shown * widthPx * 0.22f }
                    .drawWithContent {
                        if (nav.shown < 1f) {
                            drawContent()
                            if (nav.shown > 0f) drawRect(Color.Black, alpha = 0.28f * nav.shown)
                        }
                    }
                    .then(if (nav.isOpen) Modifier.clearAndSetSemantics { } else Modifier)
            ) {
                SettingsFrame(tr("設定"), palette, big = true, scroll = homeScroll, onBack = onDismiss) {
                    SettingsHome(prefs, palette, nav::open, onOpenHolidays, onOpenAlarmCheck, onOpenAbout)
                }
            }

            // ---- 子頁 ----
            nav.page?.let { page ->
                Box(
                    Modifier
                        .fillMaxSize()
                        .graphicsLayer { translationX = (1f - nav.shown) * widthPx }
                        .background(palette.bgBase)
                        // 吃掉點擊，不要點到下面的首頁
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { }
                        .draggable(
                            orientation = Orientation.Horizontal,
                            state = rememberDraggableState { d -> nav.drag(d / widthPx) },
                            onDragStopped = { v -> nav.release(v / widthPx, minFling) }
                        )
                ) {
                    key(page) {
                        SettingsFrame(pageTitle(page), palette, scroll = rememberScrollState(), onBack = { nav.back() }) {
                            when (page) {
                                SettingsPage.APPEARANCE -> AppearancePage(prefs, palette, onUpdate) { hexTarget = it }
                                SettingsPage.MOTION -> MotionPage(prefs, palette, onUpdate)
                                SettingsPage.LANGUAGE -> LanguagePage(palette)
                                SettingsPage.CALENDAR -> CalendarTextPage(prefs, palette, onUpdate)
                                SettingsPage.RINGING -> RingingPage(prefs, palette, onUpdate)
                                SettingsPage.SAFEGUARD -> SafeguardPage(prefs, palette, onUpdate, onTestEveningGuard)
                                SettingsPage.BRIEFING -> BriefingPage(prefs, palette, onUpdate)
                                SettingsPage.BACKUP -> BackupPage(prefs, palette, onUpdate, snapshot, onRestoreBackup, onExportBackup, onImportBackup)
                            }
                        }
                    }
                }
            }
        }
        // 設定頁是獨立視窗，提示氣泡要在這裡再放一份才看得到（備份完成、還原後的「復原」）
        TopToastHost(palette)
    }

    // 退場動畫期間 hexTarget 已是 null，用最後一次的值撐住內容
    var lastHexTarget by remember { mutableStateOf("accent") }
    hexTarget?.let { lastHexTarget = it }
    MotionHost(hexTarget != null) {
        val target = lastHexTarget
        ColorWheelDialog(
            title = if (target == "accent") tr("自訂強調色") else tr("自訂日曆底色"),
            initialHex = if (target == "accent") prefs.customAccentHex.ifBlank { "#5B7C99" } else prefs.customGridBgHex.ifBlank { "#131A2A" },
            forCalendarCell = target != "accent",
            palette = palette,
            onConfirm = { hex ->
                onUpdate(if (target == "accent") prefs.copy(customAccentHex = hex) else prefs.copy(customGridBgHex = hex))
                hexTarget = null
            },
            onDismiss = { hexTarget = null }
        )
    }
}

private fun pageTitle(page: SettingsPage): String = when (page) {
    SettingsPage.APPEARANCE -> tr("視覺外觀與莫蘭迪主題")
    SettingsPage.MOTION -> tr("介面動態效果")
    SettingsPage.LANGUAGE -> LANGUAGE_TITLE
    SettingsPage.CALENDAR -> tr("日曆與字體")
    SettingsPage.RINGING -> tr("響鈴與防賴床")
    SettingsPage.SAFEGUARD -> tr("休假防呆與提醒")
    SettingsPage.BRIEFING -> tr("氣溫日報")
    SettingsPage.BACKUP -> tr("資料備份與還原")
}

/** 兩種文字都寫，切錯語言也找得到 */
private const val LANGUAGE_TITLE = "語言 · Language"

// ============================================================================
// 首頁
// ============================================================================

@Composable
private fun SettingsHome(
    prefs: AppPreferences,
    palette: ThemePalette,
    open: (SettingsPage) -> Unit,
    onOpenHolidays: () -> Unit,
    onOpenAlarmCheck: () -> Unit,
    onOpenAbout: () -> Unit
) {
    SettingsGroup(tr("一般"), palette) {
        SettingsRow(Tabler.Palette, pageTitle(SettingsPage.APPEARANCE), appearanceSummary(prefs), palette) { open(SettingsPage.APPEARANCE) }
        RowDivider(palette)
        SettingsRow(Tabler.Sparkles, pageTitle(SettingsPage.MOTION), motionSummary(prefs), palette) { open(SettingsPage.MOTION) }
        RowDivider(palette)
        SettingsRow(
            Tabler.Language, LANGUAGE_TITLE, null, palette,
            value = when (I18n.choice) { "zh" -> "繁體中文"; "en" -> "English"; else -> tr("跟隨系統") }
        ) { open(SettingsPage.LANGUAGE) }
        RowDivider(palette)
        SettingsRow(Tabler.CalendarMonth, pageTitle(SettingsPage.CALENDAR), calendarSummary(prefs), palette) { open(SettingsPage.CALENDAR) }
    }
    SettingsGroup(tr("鬧鐘與提醒"), palette) {
        SettingsRow(Tabler.BellRinging, pageTitle(SettingsPage.RINGING), ringingSummary(prefs), palette) { open(SettingsPage.RINGING) }
        RowDivider(palette)
        SettingsRow(Tabler.ShieldCheck, pageTitle(SettingsPage.SAFEGUARD), safeguardSummary(prefs), palette) { open(SettingsPage.SAFEGUARD) }
        RowDivider(palette)
        SettingsRow(Tabler.TemperatureSun, pageTitle(SettingsPage.BRIEFING), briefingSummary(prefs), palette) { open(SettingsPage.BRIEFING) }
        RowDivider(palette)
        SettingsRow(Tabler.Flag, tr("國定假日"), holidaySummary(prefs.holidayPolicy()), palette, onClick = onOpenHolidays)
        RowDivider(palette)
        SettingsRow(Tabler.Alarm, tr("鬧鐘權限檢查與測試"), tr("確認鎖屏、省電模式下也會準時響"), palette, onClick = onOpenAlarmCheck)
    }
    SettingsGroup(tr("資料與關於"), palette) {
        SettingsRow(Tabler.Database, pageTitle(SettingsPage.BACKUP), backupSummary(prefs), palette) { open(SettingsPage.BACKUP) }
        RowDivider(palette)
        SettingsRow(
            Tabler.InfoCircle, tr("關於應用"),
            UpdateChecker.newer?.let { tr("有新版本 {0}", it.version) } ?: if (prefs.autoCheckUpdate) tr("自動檢查更新已開啟") else tr("手動檢查更新模式"),
            palette, value = APP_VERSION, valueMono = true, onClick = onOpenAbout
        )
    }
}

private fun join(vararg parts: String): String = parts.joinToString(" · ")

private fun appearanceSummary(p: AppPreferences): String = join(
    when (p.colorMode) { "light" -> tr("淺色"); "system" -> tr("跟隨系統"); else -> tr("深色") },
    swatchName(MORANDI_SWATCHES, p.customAccentHex.ifBlank { "#5B7C99" }),
    if (!p.backgroundStars) tr("不顯示星星") else when (p.starDensity) {
        "sparse" -> tr("星星稀疏"); "dense" -> tr("星星繁多"); else -> tr("星星適中")
    }
)

private fun swatchName(swatches: List<NamedSwatch>, hex: String): String =
    swatches.firstOrNull { it.hex.equals(hex, ignoreCase = true) }?.name ?: hex.uppercase()

private fun motionSummary(p: AppPreferences): String =
    if (!p.animationsEnabled) tr("動畫已關閉")
    else tr("動畫速度：{0}", when (p.animationSpeed) { "fast" -> tr("輕快"); "slow" -> tr("舒緩"); else -> tr("標準") })

private fun calendarSummary(p: AppPreferences): String = join(
    if (p.weekStartsOnMonday) tr("每週從週一開始") else tr("每週從週日開始"),
    if (p.fontScale > 1.04f) tr("舒適大字") else tr("標準字級")
)

private fun ringingSummary(p: AppPreferences): String {
    val parts = mutableListOf(if (p.maxSnoozeCount <= 0) tr("禁止貪睡") else tr("貪睡 {0} 次", p.maxSnoozeCount))
    if (p.wakeCheckMinutes > 0) parts += tr("清醒確認")
    if (p.wakeChallenge > 0) parts += tr("解題關閉")
    if (p.sunriseMinutes > 0) parts += tr("起床燈 {0} 分鐘", p.sunriseMinutes)
    if (parts.size == 1) parts += tr("往上滑關閉")
    return parts.joinToString(" · ")
}

private fun safeguardSummary(p: AppPreferences): String = join(
    if (p.autoHolidaySafeguard) tr("休假防呆已開啟") else tr("休假防呆已關閉"),
    if (p.eveningGuard) tr("前一晚 {0} 提醒", p.eveningGuardTime) else tr("前一晚不提醒")
)

private fun briefingSummary(p: AppPreferences): String = when (p.briefingMode) {
    "off" -> tr("不播報")
    else -> join(
        if (p.briefingMode == "all") tr("所有鬧鐘") else tr("起床鬧鐘"),
        if (p.briefingVoice) tr("語音播報") else tr("只顯示畫面")
    )
}

@Composable
private fun backupSummary(p: AppPreferences): String {
    val context = LocalContext.current
    AutoBackup.version // 備份完成時重新讀取
    val mode = when (p.autoBackup) { "off" -> tr("不自動備份"); "weekly" -> tr("每週一份"); else -> tr("每天一份") }
    val last = maxOf(AutoBackup.lastTime(context), AutoBackup.cloudTime(context))
    return when {
        AutoBackup.lastError(context) != null || AutoBackup.cloudError(context) != null -> join(mode, tr("上次備份失敗"))
        last > 0 -> join(mode, tr("上次 {0}", Instant.ofEpochMilli(last).atZone(ZoneId.systemDefault()).format(BACKUP_STAMP)))
        else -> mode
    }
}

// ============================================================================
// 版面元件
// ============================================================================

/** 頂部返回鍵＋標題，內容可捲動 */
@Composable
private fun SettingsFrame(
    title: String,
    palette: ThemePalette,
    scroll: androidx.compose.foundation.ScrollState,
    big: Boolean = false,
    onBack: () -> Unit,
    content: @Composable () -> Unit
) {
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(palette.bgCard)
                    .border(1.dp, palette.borderColor, RoundedCornerShape(16.dp))
                    .clickable { onBack() },
                contentAlignment = Alignment.Center
            ) { Icon(Tabler.ArrowLeft, contentDescription = tr("返回"), tint = palette.textMain, modifier = Modifier.size(22.dp)) }
            Spacer(Modifier.width(14.dp))
            Text(
                title, fontSize = if (big) 24.sp else 18.sp, fontWeight = FontWeight.Black, color = palette.textMain,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scroll)
                .padding(horizontal = 16.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            content()
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun SettingsGroup(title: String, palette: ThemePalette, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            title, fontSize = 15.sp, fontWeight = FontWeight.Black, color = palette.accentText,
            modifier = Modifier.padding(start = 12.dp, top = 8.dp)
        )
        Surface(
            shape = RoundedCornerShape(26.dp),
            color = palette.bgCard,
            border = BorderStroke(1.dp, palette.borderColor),
            modifier = Modifier.fillMaxWidth()
        ) { Column(Modifier.padding(vertical = 4.dp)) { content() } }
    }
}

@Composable
private fun RowDivider(palette: ThemePalette) {
    HorizontalDivider(color = palette.borderColor.copy(alpha = 0.6f), modifier = Modifier.padding(start = 74.dp, end = 18.dp))
}

@Composable
private fun SettingsRow(
    icon: ImageVector,
    title: String,
    sub: String?,
    palette: ThemePalette,
    value: String? = null,
    valueMono: Boolean = false,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier.size(44.dp).clip(RoundedCornerShape(15.dp)).background(palette.accent.copy(alpha = 0.22f)),
            contentAlignment = Alignment.Center
        ) { Icon(icon, contentDescription = null, tint = palette.accentText.readableOn(mixColor(palette.accent, 0.22f, palette.bgCard)), modifier = Modifier.size(22.dp)) }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontSize = 16.sp, lineHeight = 21.sp, fontWeight = FontWeight.ExtraBold, color = palette.textMain)
            if (sub != null) Text(sub, fontSize = 12.5.sp, lineHeight = 17.sp, color = palette.textMuted)
        }
        if (value != null) {
            Spacer(Modifier.width(8.dp))
            Text(
                value, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = palette.textMuted, maxLines = 1,
                fontFamily = if (valueMono) FontFamily.Monospace else null
            )
        }
        Spacer(Modifier.width(6.dp))
        Icon(Tabler.ChevronRight, contentDescription = null, tint = palette.textMuted, modifier = Modifier.size(20.dp))
    }
}

/** 子頁裡的一塊設定 */
@Composable
private fun SettingsCard(title: String?, palette: ThemePalette, trailing: String? = null, content: @Composable () -> Unit) {
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = palette.bgElevated,
        border = BorderStroke(1.dp, palette.borderColor),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (title != null) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(title, fontSize = 14.sp, fontWeight = FontWeight.Black, color = palette.accentText.readableOn(palette.bgElevated), modifier = Modifier.weight(1f))
                if (trailing != null) Text(trailing, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = palette.textMuted)
            }
            content()
        }
    }
}

@Composable
private fun Label(text: String, palette: ThemePalette) {
    Text(text, fontSize = 12.5.sp, lineHeight = 17.sp, fontWeight = FontWeight.Bold, color = palette.textMuted)
}

@Composable
private fun Hint(text: String, palette: ThemePalette) {
    Text(text, fontSize = 11.5.sp, lineHeight = 16.sp, color = palette.textMuted)
}

@Composable
private fun SettingToggle(title: String, sub: String, checked: Boolean, palette: ThemePalette, onToggle: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontSize = 14.sp, lineHeight = 19.sp, fontWeight = FontWeight.Bold, color = palette.textMain)
            Hint(sub, palette)
        }
        Spacer(Modifier.width(10.dp))
        Switch(checked = checked, onCheckedChange = onToggle, colors = SwitchDefaults.colors(checkedTrackColor = palette.accent))
    }
}

@Composable
private fun PillChip(text: String, palette: ThemePalette, active: Boolean = false, icon: ImageVector? = null, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (active) palette.accent else palette.bgCard)
            .border(1.dp, palette.borderColor, RoundedCornerShape(50))
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = palette.accentText, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(4.dp))
        }
        Text(text, fontSize = 12.sp, fontWeight = FontWeight.ExtraBold, color = if (active) Color.White else palette.textMain)
    }
}

// ============================================================================
// 子頁
// ============================================================================

@Composable
private fun AppearancePage(prefs: AppPreferences, palette: ThemePalette, onUpdate: (AppPreferences) -> Unit, onCustomColor: (String) -> Unit) {
    SettingsCard(tr("明暗與背景"), palette) {
        Label(tr("色彩外觀模式"), palette)
        SegmentedPicker(
            listOf("light" to tr("☀️ 淺色護眼"), "dark" to tr("🌙 深色質感"), "system" to tr("📱 跟隨系統")),
            prefs.colorMode, palette
        ) { onUpdate(prefs.copy(colorMode = it)) }

        Label(tr("對比度等級"), palette)
        SegmentedPicker(
            listOf("soft" to tr("柔和低眩光"), "standard" to tr("標準均衡"), "high" to tr("清晰高對比")),
            prefs.contrast, palette
        ) { onUpdate(prefs.copy(contrast = it)) }

        Label(tr("背景基底風格"), palette)
        val surfaces = listOf("tinted" to tr("霧面主題微醺"), "graphite" to tr("純淨石墨灰"), "warm" to tr("暖沙燕麥紙感"), "crisp" to tr("極簡高對比"))
        surfaces.chunked(2).forEach { rowItems ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                rowItems.forEach { (id, label) ->
                    val active = prefs.surfaceStyle == id
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (active) palette.accent.copy(alpha = 0.18f) else palette.bgCard)
                            .border(if (active) 2.dp else 1.dp, if (active) palette.accent else palette.borderColor, RoundedCornerShape(12.dp))
                            .clickable { onUpdate(prefs.copy(surfaceStyle = id)) }
                            .padding(horizontal = 12.dp, vertical = 11.dp)
                    ) {
                        Text(label, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = if (active) palette.accentText.readableOn(mixColor(palette.accent, 0.18f, palette.bgElevated)) else palette.textMain)
                    }
                }
            }
        }
    }

    val accentHex = prefs.customAccentHex.ifBlank { "#5B7C99" }
    SettingsCard(tr("主題色"), palette, trailing = swatchLabel(MORANDI_SWATCHES, accentHex)) {
        Label(tr("18 款莫蘭迪色盤，最後一個是色環自訂"), palette)
        SwatchGrid(
            swatches = MORANDI_SWATCHES,
            selectedHex = accentHex,
            ringColor = if (palette.isDark) Color.White else palette.textMain,
            onPick = { onUpdate(prefs.copy(customAccentHex = it)) },
            onCustom = { onCustomColor("accent") }
        )
    }

    val followTheme = prefs.customGridBgHex.isBlank()
    SettingsCard(
        tr("日曆網格底色"), palette,
        trailing = if (followTheme) tr("跟隨主題") else swatchLabel(CALENDAR_CELL_SWATCHES, prefs.customGridBgHex)
    ) {
        Label(tr("12 款底色，最後一個是色環自訂，文字會自動調整深淺"), palette)
        Row { PillChip(tr("跟隨主題"), palette, active = followTheme) { onUpdate(prefs.copy(customGridBgHex = "")) } }
        SwatchGrid(
            swatches = CALENDAR_CELL_SWATCHES,
            selectedHex = prefs.customGridBgHex,
            ringColor = Color(0xFFFBBF24),
            onPick = { onUpdate(prefs.copy(customGridBgHex = it)) },
            onCustom = { onCustomColor("cell") }
        )
    }

    SettingsCard(tr("背景星星"), palette) {
        SettingToggle(
            tr("顯示背景星星"),
            tr("背景隨機散布小星星，會輕輕閃爍；關掉「介面過渡動畫」時星星不閃"),
            prefs.backgroundStars, palette
        ) { onUpdate(prefs.copy(backgroundStars = it)) }
        if (prefs.backgroundStars) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { Label(tr("星星數量"), palette) }
                PillChip(tr("換一批"), palette, icon = Tabler.Sparkles) { onUpdate(prefs.copy(starSeed = prefs.starSeed + 1)) }
            }
            SegmentedPicker(
                listOf("sparse" to tr("稀疏"), "normal" to tr("適中"), "dense" to tr("繁星")),
                prefs.starDensity, palette
            ) { onUpdate(prefs.copy(starDensity = it)) }
        }
    }
}

@Composable
private fun MotionPage(prefs: AppPreferences, palette: ThemePalette, onUpdate: (AppPreferences) -> Unit) {
    SettingsCard(null, palette) {
        SettingToggle(
            tr("介面過渡動畫"),
            tr("彈窗滑入滑出、選單展開、提示氣泡、班別套用回彈"),
            prefs.animationsEnabled, palette
        ) { onUpdate(prefs.copy(animationsEnabled = it)) }
        Label(tr("動畫速度"), palette)
        Box(Modifier.graphicsLayer { alpha = if (prefs.animationsEnabled) 1f else 0.4f }) {
            SegmentedPicker(
                listOf("fast" to tr("輕快"), "normal" to tr("標準"), "slow" to tr("舒緩")),
                prefs.animationSpeed, palette
            ) { if (prefs.animationsEnabled) onUpdate(prefs.copy(animationSpeed = it)) }
        }
    }
}

@Composable
private fun LanguagePage(palette: ThemePalette) {
    val context = LocalContext.current
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = palette.bgElevated,
        border = BorderStroke(1.dp, palette.borderColor),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(vertical = 4.dp)) {
            // 語言名稱都用各自的文字顯示，切錯了也看得懂怎麼切回來
            listOf("system" to "跟隨系統 · System", "zh" to "繁體中文", "en" to "English").forEachIndexed { i, (id, name) ->
                if (i > 0) HorizontalDivider(color = palette.borderColor.copy(alpha = 0.6f), modifier = Modifier.padding(horizontal = 18.dp))
                val active = I18n.choice == id
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { I18n.setChoice(context, id) }
                        .padding(horizontal = 18.dp, vertical = 17.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        name, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                        color = if (active) palette.accentText.readableOn(palette.bgElevated) else palette.textMain, modifier = Modifier.weight(1f)
                    )
                    if (active) Icon(Tabler.Check, contentDescription = null, tint = palette.accentText, modifier = Modifier.size(20.dp))
                }
            }
        }
    }
}

@Composable
private fun CalendarTextPage(prefs: AppPreferences, palette: ThemePalette, onUpdate: (AppPreferences) -> Unit) {
    SettingsCard(null, palette) {
        Label(tr("每週起始日"), palette)
        SegmentedPicker(
            listOf("sun" to tr("週日開始"), "mon" to tr("週一開始")),
            if (prefs.weekStartsOnMonday) "mon" else "sun", palette
        ) { onUpdate(prefs.copy(weekStartsOnMonday = it == "mon")) }
        Label(tr("介面文字縮放"), palette)
        SegmentedPicker(
            listOf("normal" to tr("標準字級"), "large" to tr("舒適大字")),
            if (prefs.fontScale > 1.04f) "large" else "normal", palette
        ) { onUpdate(prefs.copy(fontScale = if (it == "large") 1.1f else 1.0f)) }
    }
}

// 響鈴規則（提前幾分鐘改在各班別模板設定）
@Composable
private fun RingingPage(prefs: AppPreferences, palette: ThemePalette, onUpdate: (AppPreferences) -> Unit) {
    SettingsCard(tr("貪睡"), palette) {
        Label(tr("貪睡次數上限（用完後就不能再按貪睡）"), palette)
        SegmentedPicker(
            listOf("0" to tr("禁止"), "1" to tr("1 次"), "2" to tr("2 次"), "3" to tr("3 次")),
            prefs.maxSnoozeCount.toString(), palette
        ) { onUpdate(prefs.copy(maxSnoozeCount = it.toInt())) }
        SettingToggle(tr("第二段「出門倒數」禁止貪睡"), tr("確保準時踏出家門，不因貪睡遲到"), prefs.noSnoozeOnLeave, palette) {
            onUpdate(prefs.copy(noSnoozeOnLeave = it))
        }
    }
    SettingsCard(tr("確認起床"), palette) {
        Label(tr("關閉起床鬧鐘的方式"), palette)
        SegmentedPicker(
            listOf("0" to tr("往上滑"), "1" to tr("再答簡單題"), "2" to tr("再答進階題")),
            prefs.wakeChallenge.toString(), palette
        ) { onUpdate(prefs.copy(wakeChallenge = it.toInt())) }
        Label(tr("清醒確認（關掉起床鬧鐘後，過幾分鐘問你醒了沒）"), palette)
        SegmentedPicker(
            WakeCheck.MINUTES.map { it.toString() to if (it == 0) tr("不確認") else tr("{0} 分鐘", it) },
            prefs.wakeCheckMinutes.toString(), palette
        ) { onUpdate(prefs.copy(wakeCheckMinutes = it.toInt())) }
        if (prefs.wakeCheckMinutes > 0) {
            Hint(tr("時間到會跳通知，2 分鐘內沒按「我醒了」就再響一次，最多 {0} 次。關掉出門倒數鬧鐘也算醒了。", WakeCheck.MAX_ROUNDS), palette)
        }
    }
    SettingsCard(tr("燈光與音量"), palette) {
        SunriseSetting(prefs, palette, onUpdate)
        SettingToggle(tr("漸進式音量增強（由小到大喚醒）"), tr("響鈴前 12 秒平滑提升音量，避免驚嚇"), prefs.fadeInVolume, palette) {
            onUpdate(prefs.copy(fadeInVolume = it))
        }
    }
}

/** 起床燈：起床前手電筒漸亮幾分鐘、試一次 */
@Composable
private fun SunriseSetting(prefs: AppPreferences, palette: ThemePalette, onUpdate: (AppPreferences) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var testing by remember { mutableStateOf(false) }
    // 查詢手電筒會連到相機服務，放到背景
    val torch by produceState<Result<Torch.Info?>?>(null) {
        value = Result.success(withContext(Dispatchers.IO) { Torch.info(context) })
    }
    Label(tr("起床燈（起床鬧鐘響之前，手電筒慢慢變亮）"), palette)
    SegmentedPicker(
        SunriseLight.MINUTES.map { it.toString() to if (it == 0) tr("不開燈") else tr("{0} 分鐘", it) },
        prefs.sunriseMinutes.toString(), palette
    ) { onUpdate(prefs.copy(sunriseMinutes = it.toInt())) }
    val found = torch
    if (prefs.sunriseMinutes > 0 && found != null) {
        val t = found.getOrNull()
        Hint(
            when {
                t == null -> tr("找不到手電筒，這支手機用不了起床燈")
                t.maxLevel <= 1 -> tr("這支手機的手電筒不能調亮度：不會漸亮，鬧鐘響的時候直接開燈")
                else -> tr("手機背面朝上放著效果最好。響鈴時維持最亮，貪睡或關掉鬧鐘就關燈；漸亮時自己關掉手電筒，這次就不再開")
            },
            palette
        )
        if (t != null && t.maxLevel > 1) Row {
            WebButton(
                if (testing) tr("漸亮中…") else tr("試一次（10 秒）"), palette,
                filled = false, icon = Tabler.Bulb, fontSize = 12.sp, vertical = 8.dp, enabled = !testing
            ) {
                testing = true
                scope.launch {
                    try {
                        if (!SunriseLight.preview(context)) AppToast.show(tr("手電筒或相機正在使用，等一下再試"))
                    } finally {
                        testing = false
                    }
                }
            }
        }
    }
}

@Composable
private fun SafeguardPage(prefs: AppPreferences, palette: ThemePalette, onUpdate: (AppPreferences) -> Unit, onTestEveningGuard: suspend () -> Boolean) {
    val scope = rememberCoroutineScope()
    var result by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }
    SettingsCard(null, palette) {
        SettingToggle(tr("休假日／國定假日鬧鐘防呆偵測"), tr("自動偵測隔日休假卻忘記關閉的上班鬧鐘"), prefs.autoHolidaySafeguard, palette) {
            onUpdate(prefs.copy(autoHolidaySafeguard = it))
        }
    }
    SettingsCard(null, palette) {
        SettingToggle(
            tr("前一晚自動提醒"),
            tr("每天晚上檢查明天，有忘了關的上班鬧鐘才發通知，不用打開 App"),
            prefs.eveningGuard, palette
        ) { onUpdate(prefs.copy(eveningGuard = it)) }
        if (prefs.eveningGuard) {
            Label(tr("提醒時間"), palette)
            SegmentedPicker(
                listOf("20:00", "21:00", "22:00", "23:00").map { it to it },
                prefs.eveningGuardTime, palette
            ) { onUpdate(prefs.copy(eveningGuardTime = it)) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                WebButton(
                    if (checking) tr("檢查中…") else tr("現在檢查一次"), palette,
                    filled = false, icon = Tabler.Bell, fontSize = 12.sp, vertical = 8.dp, enabled = !checking
                ) {
                    checking = true
                    result = null
                    scope.launch {
                        val posted = runCatching { onTestEveningGuard() }.getOrDefault(false)
                        result = if (posted) tr("已發出通知，下拉通知列看看") else tr("明天沒有要提醒的事")
                        checking = false
                    }
                }
                result?.let {
                    Spacer(Modifier.width(10.dp))
                    Text(it, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = palette.textMuted, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun BriefingPage(prefs: AppPreferences, palette: ThemePalette, onUpdate: (AppPreferences) -> Unit) {
    val context = LocalContext.current
    SettingsCard(null, palette) {
        Label(tr("往上滑關掉鬧鐘後，顯示並播報今天的氣溫、降雨與穿衣提醒"), palette)
        SegmentedPicker(
            listOf("off" to tr("不播報"), "wake" to tr("起床鬧鐘"), "all" to tr("所有鬧鐘")),
            prefs.briefingMode, palette
        ) { onUpdate(prefs.copy(briefingMode = it)) }
        if (prefs.briefingMode != "off") {
            SettingToggle(tr("語音播報"), tr("用手機內建的語音念出來，音量跟著鬧鐘音量"), prefs.briefingVoice, palette) {
                onUpdate(prefs.copy(briefingVoice = it))
            }
            Row {
                WebButton(tr("預覽日報"), palette, filled = false, icon = Tabler.Volume, fontSize = 12.sp, vertical = 8.dp) {
                    WeatherRepo.load(context.applicationContext)
                    if (WeatherRepo.place == null) AppToast.show(tr("請先到「工具 › 天氣」選擇地區")) else AlarmRingingActivity.preview(context, prefs.briefingVoice)
                }
            }
        }
    }
}

@Composable
private fun BackupPage(
    prefs: AppPreferences,
    palette: ThemePalette,
    onUpdate: (AppPreferences) -> Unit,
    snapshot: () -> PersistSnapshot,
    onRestoreBackup: (android.net.Uri) -> Unit,
    onExportBackup: () -> Unit,
    onImportBackup: () -> Unit
) {
    SettingsCard(null, palette) { AutoBackupSection(prefs, palette, onUpdate, snapshot, onRestoreBackup) }
    SettingsCard(tr("手動備份"), palette) {
        Label(tr("手動匯出或還原（換手機、給別人）"), palette)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(palette.accent)
                    .clickable { onExportBackup() }
                    .padding(vertical = 11.dp),
                contentAlignment = Alignment.Center
            ) { IconText(tr("⬇️ 匯出備份檔 (.json)"), fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color.White) }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(palette.bgCard)
                    .border(1.dp, palette.borderColor, RoundedCornerShape(12.dp))
                    .clickable { onImportBackup() }
                    .padding(vertical = 11.dp),
                contentAlignment = Alignment.Center
            ) { IconText(tr("⬆️ 還原備份檔"), fontSize = 12.sp, fontWeight = FontWeight.Bold, color = palette.textMain) }
        }
    }
}

// ============================================================================
// 色盤
// ============================================================================

@Composable
private fun SwatchDot(hex: String, selected: Boolean, ringColor: Color, slot: Dp, onClick: () -> Unit) {
    val c = parseHexColorOrNull(hex) ?: Color.Gray
    Box(
        modifier = Modifier
            .size(if (selected) slot - 2.dp else slot - 6.dp)
            .clip(CircleShape)
            .background(c)
            .border(if (selected) 3.dp else 1.dp, if (selected) ringColor else Color.Gray.copy(alpha = 0.4f), CircleShape)
            .clickable { onClick() }
    )
}

/**
 * 色盤：預設色＋（自訂的顏色）＋色環按鈕，每列放得下幾個就放幾個。
 * 選的顏色不在預設裡時，色環按鈕前面會多一個圓點顯示目前的自訂色。
 */
@Composable
private fun SwatchGrid(
    swatches: List<NamedSwatch>,
    selectedHex: String,
    ringColor: Color,
    onPick: (String) -> Unit,
    onCustom: () -> Unit
) {
    val custom = selectedHex.takeIf { h -> h.isNotBlank() && swatches.none { it.hex.equals(h, ignoreCase = true) } }
    // null = 色環按鈕
    val items: List<String?> = swatches.map { it.hex } + listOfNotNull(custom) + listOf(null)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val slot = 38.dp
        val gap = 6.dp
        val perRow = ((maxWidth + gap) / (slot + gap)).toInt().coerceAtLeast(4)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items.chunked(perRow).forEach { rowItems ->
                Row(horizontalArrangement = Arrangement.spacedBy(gap), verticalAlignment = Alignment.CenterVertically) {
                    rowItems.forEach { hex ->
                        Box(Modifier.size(slot), contentAlignment = Alignment.Center) {
                            if (hex == null) ColorWheelButton(slot - 4.dp, onCustom)
                            else SwatchDot(hex, hex.equals(selectedHex, ignoreCase = true), ringColor, slot) { onPick(hex) }
                        }
                    }
                }
            }
        }
    }
}
