package com.reverie.alarm

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.YearMonth
import kotlin.math.abs

// ============================================================================
// 頂部列：☰  2026年12月 ▾                         [批次] [⋮]
//   - 排班日曆：大字年月。點一下選年月（裡面有「回到今天」）；左右滑切換上一期／下一期（月曆本身也可以滑）
//   - 其他分頁和年月無關，改成大字的分頁名稱；AI 快速排班右邊留著「沒講月份時排到哪個月」
//   - 沒有分隔線：底色由上往下淡出，接到背景與星星
// ============================================================================

/** 底部分頁的順序 */
const val TAB_CALENDAR = 0
const val TAB_AI = 4

@Composable
fun AppTopBar(
    tab: Int,
    yearMonth: YearMonth,
    viewMode: CalendarViewMode,
    /** 用函式傳入、打開選單才讀：點日期時頂部列不用重組 */
    selectedDate: () -> LocalDate,
    showBatchButton: Boolean,
    batchMode: Boolean,
    safeguardAlert: Boolean,
    theme: ThemePalette,
    showMoreMenu: Boolean,
    onToggleMoreMenu: (Boolean) -> Unit,
    onOpenDrawer: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onToday: () -> Unit,
    onPickMonth: (YearMonth) -> Unit,
    onToggleBatch: () -> Unit,
    onSelectView: (CalendarViewMode) -> Unit,
    onSearch: () -> Unit,
    onAddShift: () -> Unit,
    onAddAlarm: () -> Unit,
    /** 複製上個月的班表、分享班表圖片（看別人的班表時是 null，不顯示） */
    onCopyMonth: (() -> Unit)? = null,
    onShareImage: (() -> Unit)? = null
) {
    var showMonthPicker by remember { mutableStateOf(false) }
    MotionHost(showMonthPicker) {
        MonthPickerDialog(
            current = yearMonth, theme = theme,
            onDismiss = { showMonthPicker = false },
            onToday = { showMonthPicker = false; onToday() },
            onPick = { showMonthPicker = false; onPickMonth(it) }
        )
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Brush.verticalGradient(listOf(theme.bgElevated.copy(alpha = 0.6f), theme.bgElevated.copy(alpha = 0f))))
            .statusBarsPadding()
            .height(60.dp)
            .padding(start = 6.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box {
            BarIcon(Tabler.Menu2, tr("開啟左側收納選單"), theme.textMain, onClick = onOpenDrawer)
            if (safeguardAlert) {
                Box(Modifier.align(Alignment.TopEnd).padding(top = 9.dp, end = 8.dp).size(9.dp).clip(CircleShape).background(AMBER))
            }
        }
        // 中間整段跟著分頁換：標題和它自己的按鈕一起淡入淡出
        AnimatedContent(
            targetState = tab,
            transitionSpec = {
                val dir = if (targetState > initialState) 1 else -1
                (slideInHorizontally(tween(260, easing = Motion.EnterEasing)) { w -> dir * w / 8 } + fadeIn(tween(220, delayMillis = 40))) togetherWith
                    (slideOutHorizontally(tween(180, easing = Motion.ExitEasing)) { w -> -dir * w / 10 } + fadeOut(tween(130))) using
                    SizeTransform(clip = false)
            },
            contentAlignment = Alignment.CenterStart,
            modifier = Modifier.weight(1f),
            label = "topBar"
        ) { t ->
            Row(Modifier.fillMaxWidth().height(60.dp), verticalAlignment = Alignment.CenterVertically) {
                when (t) {
                    TAB_CALENDAR -> {
                        // 年視圖：標題只顯示年份
                        MonthTitle(yearMonth, viewMode == CalendarViewMode.YEAR, theme, onPrev, onNext, Modifier.weight(1f)) { showMonthPicker = true }
                        if (showBatchButton) {
                            BarIcon(
                                Tabler.Bolt, tr("批次一鍵排班"), if (batchMode) AMBER.readableOn(mixColor(AMBER, 0.24f, theme.bgBase), 4.5) else theme.textMain,
                                bg = if (batchMode) AMBER.copy(alpha = 0.24f) else Color.Transparent, onClick = onToggleBatch
                            )
                        }
                    }
                    TAB_AI -> {
                        PageTitle(tabTitle(t), theme, Modifier.weight(1f))
                        MonthChip(yearMonth, theme) { showMonthPicker = true }
                    }
                    else -> PageTitle(tabTitle(t), theme, Modifier.weight(1f))
                }
            }
        }
        Spacer(Modifier.width(2.dp))
        Box {
            BarIcon(Tabler.DotsVertical, tr("開啟更多操作選單"), theme.textMain, width = 40.dp) { onToggleMoreMenu(true) }
            MotionDropdownMenu(
                expanded = showMoreMenu,
                onDismissRequest = { onToggleMoreMenu(false) },
                palette = theme
            ) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("快速建立與檢索"), fontSize = 12.sp, fontWeight = FontWeight.ExtraBold, color = theme.textMuted, modifier = Modifier.weight(1f))
                    Text(
                        selectedDate().let { "%02d-%02d".format(it.monthValue, it.dayOfMonth) },
                        fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = theme.accent
                    )
                }
                // 排班日曆：年／月／週／日視圖直接切換，不用打開側邊選單
                if (tab == TAB_CALENDAR) {
                    Box(Modifier.padding(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 6.dp)) {
                        SegmentedPicker(VIEW_ORDER.map { it.name to viewShortName(it) }, viewMode.name, theme) {
                            onToggleMoreMenu(false)
                            onSelectView(CalendarViewMode.valueOf(it))
                        }
                    }
                }
                MenuEntry(Tabler.Search, Color(0xFF38BDF8), tr("搜尋日程與鬧鐘"), tr("關鍵字篩選班別、備註與提醒"), theme) { onToggleMoreMenu(false); onSearch() }
                HorizontalDivider(color = theme.borderColor, modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
                MenuEntry(Tabler.Plus, theme.accent, tr("新增排班／日程"), tr("套用班別模板、備註與附件"), theme, solid = true) { onToggleMoreMenu(false); onAddShift() }
                MenuEntry(Tabler.Alarm, theme.accent, tr("新增日期鬧鐘"), tr("指定日曆日期精準強效提醒"), theme) { onToggleMoreMenu(false); onAddAlarm() }
                if (onCopyMonth != null || onShareImage != null) HorizontalDivider(color = theme.borderColor, modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
                onCopyMonth?.let { MenuEntry(Tabler.Copy, AMBER, tr("複製上個月的班表"), tr("先預覽再套用，可以復原"), theme) { onToggleMoreMenu(false); it() } }
                onShareImage?.let { MenuEntry(Tabler.Photo, EMERALD, tr("分享班表圖片"), tr("整月存成一張圖傳給家人"), theme) { onToggleMoreMenu(false); it() } }
            }
        }
    }
}

private val VIEW_ORDER = listOf(CalendarViewMode.YEAR, CalendarViewMode.MONTH, CalendarViewMode.WEEK, CalendarViewMode.DAY)

private fun viewShortName(mode: CalendarViewMode): String = when (mode) {
    CalendarViewMode.YEAR -> tr("年")
    CalendarViewMode.MONTH -> tr("月")
    CalendarViewMode.WEEK -> tr("週")
    CalendarViewMode.DAY -> tr("日")
}

private fun tabTitle(tab: Int): String = when (tab) {
    1 -> tr("兩段鬧鐘")
    2 -> tr("班別模板")
    3 -> tr("工具")
    TAB_AI -> tr("AI快速排班")
    else -> tr("排班日曆")
}

/** 頂部列的圖示按鈕：沒有外框，按下才有圓形水波 */
@Composable
private fun BarIcon(icon: ImageVector, label: String, tint: Color, bg: Color = Color.Transparent, width: Dp = 44.dp, onClick: () -> Unit) {
    Box(
        Modifier.width(width).height(44.dp).clip(CircleShape).background(bg).clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) { Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(24.dp)) }
}

private val TITLE_SIZE = TextAutoSize.StepBased(minFontSize = 13.sp, maxFontSize = 26.sp, stepSize = 1.sp)

/** 螢幕窄或字級放大時自動縮小，不會擠掉右邊的按鈕 */
@Composable
private fun TitleText(text: String, theme: ThemePalette, modifier: Modifier = Modifier) {
    Text(text, autoSize = TITLE_SIZE, lineHeight = 32.sp, fontWeight = FontWeight.Black, color = theme.textMain, maxLines = 1, softWrap = false, modifier = modifier)
}

@Composable
private fun PageTitle(text: String, theme: ThemePalette, modifier: Modifier = Modifier) {
    TitleText(text, theme, modifier.padding(start = 6.dp, end = 8.dp))
}

@Composable
private fun MonthTitle(
    yearMonth: YearMonth,
    yearOnly: Boolean,
    theme: ThemePalette,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenPicker: () -> Unit
) {
    val threshold = with(LocalDensity.current) { 36.dp.toPx() }
    /** 畫面上的位移；[moved] 只算這一次手勢，連續快滑時才不會被上一次的回彈影響 */
    var drag by remember { mutableFloatStateOf(0f) }
    val moved = remember { FloatArray(1) }
    val scope = rememberCoroutineScope()
    val settling = remember { arrayOfNulls<Job>(1) }
    val prev by rememberUpdatedState(onPrev)
    val next by rememberUpdatedState(onNext)
    val prevLabel = tr("上一期")
    val nextLabel = tr("下一期")
    Row(
        modifier = modifier
            .fillMaxHeight()
            .draggable(
                orientation = Orientation.Horizontal,
                state = rememberDraggableState { d ->
                    drag += d
                    moved[0] += d
                },
                onDragStarted = {
                    settling[0]?.cancel()
                    moved[0] = 0f
                },
                onDragStopped = { velocity ->
                    when {
                        moved[0] < -threshold || velocity < -900f -> next()
                        moved[0] > threshold || velocity > 900f -> prev()
                    }
                    settling[0] = scope.launch { animate(drag, 0f, animationSpec = spring(stiffness = 500f)) { v, _ -> drag = v } }
                }
            ),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier
                .graphicsLayer {
                    // 繪製階段才讀 drag：拖曳時不重組
                    translationX = drag * 0.45f
                    alpha = 1f - (abs(drag) / (threshold * 5f)).coerceAtMost(0.45f)
                }
                .clip(RoundedCornerShape(14.dp))
                .clickable(onClickLabel = tr("選擇年月"), onClick = onOpenPicker)
                // 箭頭拿掉了，讀螢幕軟體用「動作」切換上一期／下一期
                .semantics {
                    customActions = listOf(
                        CustomAccessibilityAction(prevLabel) { prev(); true },
                        CustomAccessibilityAction(nextLabel) { next(); true }
                    )
                }
                .padding(start = 6.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AnimatedContent(
                targetState = yearMonth to yearOnly,
                transitionSpec = {
                    val forward = targetState.first > initialState.first
                    val enter = slideInHorizontally(tween(260, easing = Motion.EnterEasing)) { w -> if (forward) w / 2 else -w / 2 } + fadeIn(tween(220))
                    val exit = slideOutHorizontally(tween(200)) { w -> if (forward) -w / 2 else w / 2 } + fadeOut(tween(160))
                    (enter togetherWith exit).using(SizeTransform(clip = false))
                },
                modifier = Modifier.weight(1f, fill = false),
                label = "yearMonth"
            ) { (ym, onlyYear) ->
                TitleText(if (onlyYear) tr("{0}年", ym.year) else tr("{0}年{1}月", ym.year, ym.monthValue), theme)
            }
            Icon(
                Tabler.ChevronDown, contentDescription = tr("選擇年月"), tint = theme.textMuted,
                modifier = Modifier.padding(start = 4.dp).size(18.dp)
            )
        }
    }
}

/** AI 快速排班：沒講月份時排到哪個月，點一下可以改 */
@Composable
private fun MonthChip(yearMonth: YearMonth, theme: ThemePalette, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(theme.accent.copy(alpha = 0.20f))
            .border(1.dp, theme.accent.copy(alpha = 0.35f), RoundedCornerShape(50))
            .clickable(onClickLabel = tr("選擇年月"), onClick = onClick)
            .padding(start = 10.dp, end = 8.dp, top = 7.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val color = theme.accentText.readableOn(mixColor(theme.accent, 0.20f, theme.bgBase), 4.5)
        Icon(Tabler.CalendarMonth, contentDescription = null, tint = color, modifier = Modifier.size(15.dp))
        Spacer(Modifier.width(5.dp))
        Text(tr("{0}年{1}月", yearMonth.year, yearMonth.monthValue), fontSize = 13.sp, fontWeight = FontWeight.ExtraBold, color = color, maxLines = 1, softWrap = false)
        Icon(Tabler.ChevronDown, contentDescription = null, tint = color, modifier = Modifier.padding(start = 2.dp).size(13.dp))
    }
}

@Composable
private fun MenuEntry(icon: ImageVector, color: Color, title: String, sub: String, theme: ThemePalette, solid: Boolean = false, onClick: () -> Unit) {
    DropdownMenuItem(
        onClick = onClick,
        leadingIcon = {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (solid) color else color.copy(alpha = 0.15f))
                    .border(1.dp, if (solid) Color.Transparent else color.copy(alpha = 0.35f), RoundedCornerShape(14.dp)),
                contentAlignment = Alignment.Center
            ) { Icon(icon, contentDescription = null, tint = if (solid) Color.White else color, modifier = Modifier.size(21.dp)) }
        },
        text = {
            Column(Modifier.padding(vertical = 6.dp)) {
                Text(title, fontSize = 15.sp, fontWeight = FontWeight.Black, color = theme.textMain)
                Text(sub, fontSize = 12.sp, color = theme.textMuted, maxLines = 1)
            }
        }
    )
}
