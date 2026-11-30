package com.reverie.alarm

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import kotlin.math.roundToInt

// ============================================================================
// 月曆卡片（月視圖）：星期列＋日期格子＋本月統計，同一張卡片
//   - 日期格子不鋪底色，班別是數字下方的彩色字，放假的日子加底色標籤；選取的日子才是實心色塊
//   - 每一格由上往下三層：數字／班別（或假日、Google 行程）／小圖示（天氣、鬧鐘、備註…），沒有內容的層就不組
//
// 效能重點（120Hz 每一幀只有 8.3ms）：
//   - 每一格的資料用查表取得（日期 → 班別、有鬧鐘的日期…），不在每一格掃整份清單
//   - DayCell 是獨立、可以被跳過的元件：點一個日期時，只有新舊兩格重組，不是整個月三頁一起重組
//   - java.time 類別在 compose-stability.conf 標成穩定，LocalDate／YearMonth 參數用 equals 比較
// ============================================================================

// ---- 卡片尺寸（dp） ----
const val CAL_CELL_HEIGHT = 56
const val CAL_ROW_GAP = 2
const val CAL_COL_GAP = 4
/** 格子與卡片邊緣、上下分隔線之間的距離 */
const val CAL_GRID_PAD = 6
const val CAL_HEADER_HEIGHT = 33
const val CAL_FOOTER_HEIGHT = 34

/** 一格的高度：舒適大字時多一點，數字、班別、小圖示才不會擠在一起 */
fun calendarCellHeight(fontScale: Float = UiScale.fontScale): Float = CAL_CELL_HEIGHT + (fontScale - 1f).coerceIn(0f, 0.5f) * 30f

/** 這個月 1 號前面空幾格 */
fun leadingDays(ym: YearMonth, weekStartsOnMonday: Boolean): Int =
    ym.atDay(1).dayOfWeek.value.let { if (weekStartsOnMonday) it - 1 else it % 7 }

/** 整張月曆卡片的高度：換月時在兩個月的列數之間平滑變化 */
fun calendarCardHeight(rows: Int, fontScale: Float = UiScale.fontScale): Dp =
    (CAL_HEADER_HEIGHT + CAL_FOOTER_HEIGHT + CAL_GRID_PAD * 2 + rows * calendarCellHeight(fontScale) + (rows - 1) * CAL_ROW_GAP).dp

/** 日期 → 那天的排班（同一天有多筆時取第一筆，和原本 firstOrNull 一樣） */
fun firstEventByDate(events: List<ShiftEvent>): Map<LocalDate, ShiftEvent> {
    val map = HashMap<LocalDate, ShiftEvent>(events.size * 2)
    for (e in events) map.putIfAbsent(e.date, e)
    return map
}

/** 有開啟鬧鐘的日期 */
fun activeAlarmDatesOf(alarms: List<ShiftAlarm>): Set<LocalDate> {
    val set = HashSet<LocalDate>()
    for (a in alarms) if (a.enabled) set.add(a.date)
    return set
}

// ---- 本月統計（月曆卡片最下面、側邊選單共用） ----

/**
 * @param counts 有排到的班別與天數，依固定順序
 * @param minutes 上班的總分鐘數（「日程」是行程，不算）
 */
data class MonthSummary(val counts: List<Pair<ShiftType, Int>>, val minutes: Int) {
    fun days(type: ShiftType): Int = counts.firstOrNull { it.first == type }?.second ?: 0
}

private val SUMMARY_ORDER = listOf(ShiftType.EARLY, ShiftType.EVENING, ShiftType.NIGHT, ShiftType.CUSTOM, ShiftType.OFF)

/** 上班到下班幾分鐘（下班不晚於上班＝跨到隔天） */
fun shiftMinutes(ev: ShiftEvent): Int {
    val s = ev.startTime.toSecondOfDay() / 60
    val e = ev.endTime.toSecondOfDay() / 60
    return if (e <= s) 24 * 60 - s + e else e - s
}

fun monthSummary(ym: YearMonth, events: List<ShiftEvent>): MonthSummary {
    val first = ym.atDay(1)
    val last = ym.atEndOfMonth()
    val days = IntArray(ShiftType.entries.size)
    var minutes = 0
    for (e in events) {
        if (e.date < first || e.date > last) continue
        days[e.type.ordinal]++
        if (e.type.isWorkShift) minutes += shiftMinutes(e)
    }
    return MonthSummary(SUMMARY_ORDER.filter { days[it.ordinal] > 0 }.map { it to days[it.ordinal] }, minutes)
}

/** 「264」「7.5」 */
fun hoursText(minutes: Int): String = if (minutes % 60 == 0) (minutes / 60).toString() else String.format(java.util.Locale.US, "%.1f", minutes / 60.0)

// ============================================================================
// 星期列、本月統計
// ============================================================================

/** 卡片裡的分隔線：左右內縮，顏色跟著卡片底色深淺 */
private fun Modifier.cardLine(theme: ThemePalette, bottom: Boolean): Modifier = drawBehind {
    val inset = 14.dp.toPx()
    val y = if (bottom) size.height else 0f
    drawLine(theme.calCellText.copy(alpha = 0.12f), Offset(inset, y), Offset(size.width - inset, y), 1.dp.toPx())
}

/** 星期列：和日期格子在同一張卡片裡，換月時不跟著滑 */
@Composable
fun CalendarWeekHeader(weekStartsOnMonday: Boolean, cardBg: Color, theme: ThemePalette, modifier: Modifier = Modifier) {
    // 存星期幾本身（不是文字），週末上色不受語言影響
    val days = if (weekStartsOnMonday) DayOfWeek.entries.toList() else listOf(DayOfWeek.SUNDAY) + DayOfWeek.entries.dropLast(1)
    Row(
        modifier = modifier.fillMaxWidth().height(CAL_HEADER_HEIGHT.dp).cardLine(theme, bottom = true).padding(horizontal = CAL_GRID_PAD.dp),
        horizontalArrangement = Arrangement.spacedBy(CAL_COL_GAP.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        days.forEach { dow ->
            Text(
                text = I18n.weekdayNarrow(dow),
                modifier = Modifier.weight(1f),
                textAlign = TextAlign.Center,
                color = when (dow) {
                    DayOfWeek.SUNDAY -> ROSE.readableOn(cardBg, 4.5)
                    DayOfWeek.SATURDAY -> Color(0xFF3B82F6).readableOn(cardBg, 4.5)
                    else -> mixColor(theme.calCellText, 0.72f, cardBg).readableOn(cardBg, 4.5)
                },
                fontSize = 13.sp,
                fontWeight = FontWeight.ExtraBold
            )
        }
    }
}

/**
 * 卡片最下面：這個月各班別幾天、總工時。
 * 月份用函式傳入，換月時只有這一列重組
 */
@Composable
fun CalendarMonthFooter(yearMonth: () -> YearMonth, events: List<ShiftEvent>, cardBg: Color, theme: ThemePalette, modifier: Modifier = Modifier) {
    val ym = yearMonth()
    // events 是 SnapshotStateList 時，內容改了會自動重算
    val summary by remember(events, ym) { derivedStateOf { monthSummary(ym, events) } }
    val main = theme.calCellText.readableOn(cardBg, 4.5)
    val muted = mixColor(theme.calCellText, 0.68f, cardBg).readableOn(cardBg, 4.5)
    val density = LocalDensity.current
    val roomy = LocalWindowInfo.current.containerSize.width / (density.density * density.fontScale) >= 340f
    Crossfade(
        targetState = summary,
        animationSpec = tween(200),
        modifier = modifier.fillMaxWidth().height(CAL_FOOTER_HEIGHT.dp).cardLine(theme, bottom = false),
        label = "monthSummary"
    ) { s ->
        Row(Modifier.fillMaxSize().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            if (s.counts.isEmpty()) {
                Text(tr("這個月還沒有排班"), fontSize = 12.sp, fontWeight = FontWeight.Bold, color = muted)
            } else {
                // 班別種類少、螢幕放得下時寫出名稱，否則只放圖示和天數
                val named = s.counts.size <= 3 && roomy
                s.counts.forEach { (type, n) ->
                    SummaryItem(type.icon(), type.accentDot.readableOn(cardBg, 3.6), shortShiftName(type.displayName), named, n.toString(), main, muted)
                }
                if (s.minutes > 0) {
                    val hours = hoursText(s.minutes)
                    SummaryItem(Tabler.Clock, muted, tr("工時"), named, if (named) hours else "${hours}h", main, muted)
                }
            }
        }
    }
}

@Composable
private fun SummaryItem(icon: ImageVector, tint: Color, name: String, showName: Boolean, value: String, main: Color, muted: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = if (showName) null else name, tint = tint, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(4.dp))
        if (showName) {
            Text(name, fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = muted, maxLines = 1, softWrap = false)
            Spacer(Modifier.width(4.dp))
        }
        Text(value, fontSize = 13.sp, fontWeight = FontWeight.Black, color = main, maxLines = 1, softWrap = false)
    }
}

// ============================================================================
// 日期格子
// ============================================================================

@Composable
fun MonthGrid(
    ym: YearMonth,
    weekStartsOnMonday: Boolean,
    today: LocalDate,
    selectedDate: LocalDate,
    eventByDate: Map<LocalDate, ShiftEvent>,
    activeAlarmDates: Set<LocalDate>,
    batchSelected: Set<LocalDate>,
    partnerOff: Set<LocalDate>,
    holidayPolicy: HolidayPolicy,
    weather: WeatherData?,
    fontScale: Float,
    theme: ThemePalette,
    effectiveAccent: Color,
    effectiveCardBg: Color,
    onDateClick: (LocalDate) -> Unit,
    google: Map<LocalDate, List<GCalItem>> = emptyMap()
) {
    val firstDayOfMonth = ym.atDay(1)
    val leadingEmpty = leadingDays(ym, weekStartsOnMonday)
    val daysInMonth = ym.lengthOfMonth()
    val rows = (leadingEmpty + daysInMonth + 6) / 7
    Column(verticalArrangement = Arrangement.spacedBy(CAL_ROW_GAP.dp), modifier = Modifier.fillMaxWidth()) {
        for (r in 0 until rows) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(CAL_COL_GAP.dp)) {
                for (c in 0 until 7) {
                    val index = r * 7 + c
                    val dayNum = index - leadingEmpty + 1
                    val inMonth = dayNum in 1..daysInMonth
                    // 上／下個月的日子也畫出來（淡化、不能點），月曆看起來比較完整
                    val cellDate = firstDayOfMonth.plusDays((index - leadingEmpty).toLong())
                    val ev = eventByDate[cellDate]
                    val holiday = if (inMonth) holidayPolicy.holidayOn(cellDate) else null
                    // 我這天放假（我排的休假，或見紅休的國定假日）＋對方也休
                    val isMutualOff = inMonth && cellDate in partnerOff &&
                        DayResolver.resolveDay(cellDate, ev, holidayPolicy).isOff
                    // 未來幾天的天氣小圖示
                    val wxCode = if (inMonth && !isMutualOff && !cellDate.isBefore(today)) weather?.day(cellDate)?.code else null
                    DayCell(
                        date = cellDate,
                        inMonth = inMonth,
                        event = ev,
                        // 國定假日：紅字＋假日名稱（有排班時名稱讓給班別，以排班為準）
                        holiday = holiday,
                        holidayOff = holiday != null && ev == null && holidayPolicy.isDayOff(cellDate),
                        isToday = inMonth && cellDate == today,
                        isSelected = inMonth && cellDate == selectedDate,
                        isBatchSel = inMonth && cellDate in batchSelected,
                        hasActiveAlarm = inMonth && cellDate in activeAlarmDates,
                        isMutualOff = isMutualOff,
                        weatherCode = wxCode,
                        google = google[cellDate]?.firstOrNull(),
                        fontScale = fontScale,
                        theme = theme,
                        effectiveAccent = effectiveAccent,
                        effectiveCardBg = effectiveCardBg,
                        onDateClick = onDateClick,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

private val CellShape = RoundedCornerShape(15.dp)
private val ChipShape = RoundedCornerShape(6.dp)

@Composable
private fun DayCell(
    date: LocalDate,
    inMonth: Boolean,
    event: ShiftEvent?,
    holiday: Holiday?,
    /** 見紅休：這個國定假日放假（沒排班時） */
    holidayOff: Boolean,
    isToday: Boolean,
    isSelected: Boolean,
    isBatchSel: Boolean,
    hasActiveAlarm: Boolean,
    isMutualOff: Boolean,
    weatherCode: Int?,
    /** 當天第一筆 Google 行程 */
    google: GCalItem?,
    fontScale: Float,
    theme: ThemePalette,
    effectiveAccent: Color,
    effectiveCardBg: Color,
    onDateClick: (LocalDate) -> Unit,
    modifier: Modifier = Modifier
) {
    val hasNote = event != null && (event.note.isNotBlank() || event.attachments.isNotEmpty())
    val cardBg = effectiveCardBg
    val light = theme.isCalCellLight

    // 底塊：選取 = 主題色實心；批次勾選 = 琥珀；今天 = 淡淡的主題色；其他日子不鋪底
    val tileBg = when {
        isSelected -> effectiveAccent.darkenForWhiteText()
        isBatchSel -> mixColor(AMBER, 0.20f, cardBg)
        isToday -> mixColor(effectiveAccent, if (light) 0.16f else 0.24f, cardBg)
        else -> Color.Transparent
    }
    val surfaceBg = if (tileBg == Color.Transparent) cardBg else tileBg
    val dow = date.dayOfWeek
    val numberColor = when {
        isSelected -> Color.White
        isToday -> effectiveAccent.readableOn(surfaceBg, 4.5)
        holiday != null || dow == DayOfWeek.SUNDAY -> ROSE.readableOn(surfaceBg, 4.5)
        dow == DayOfWeek.SATURDAY -> Color(0xFF3B82F6).readableOn(surfaceBg, 4.5)
        else -> theme.calCellText.readableOn(surfaceBg, 4.5)
    }
    val ring = when {
        isBatchSel -> AMBER
        isMutualOff && !isSelected -> EMERALD.readableOn(cardBg, 3.0)
        else -> Color.Transparent
    }
    val bounce by rememberBounceScale(
        key = event?.let { "${it.id}|${it.title}|${it.type}" },
        resetKey = date
    )

    Box(
        modifier = modifier
            .height(calendarCellHeight().dp)
            .graphicsLayer {
                alpha = if (inMonth) 1f else 0.32f
                if (inMonth) { scaleX = bounce; scaleY = bounce }
            }
            .clip(CellShape)
            .background(tileBg)
            .then(if (ring != Color.Transparent) Modifier.border(1.5.dp, ring, CellShape) else Modifier)
            .then(if (inMonth) Modifier.clickable { onDateClick(date) } else Modifier),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(top = 2.dp)) {
            Text(
                text = date.dayOfMonth.toString(),
                color = numberColor,
                fontSize = (19 * fontScale).sp,
                fontWeight = if (isSelected || isToday) FontWeight.Black else FontWeight.Bold,
                lineHeight = (21 * fontScale).sp
            )
            // 數字下方：班別；沒排班的國定假日寫假日名稱；再來是 Google 行程。
            // 放假的日子（排的休假、見紅休的國定假日）加底色標籤，一眼看得出哪幾天放假
            val label = event?.title?.let { shortShiftName(it) } ?: holiday?.let { tr(it.short) } ?: google?.let { gcalTitle(it) }
            if (label != null) {
                val dayOff = if (event != null) event.type == ShiftType.OFF else holidayOff
                val chipBg = when {
                    !dayOff -> Color.Transparent
                    isSelected -> Color.Black.copy(alpha = 0.18f)
                    else -> mixColor(event?.type?.accentDot ?: ROSE, if (light) 0.16f else 0.28f, surfaceBg)
                }
                val textBg = if (dayOff && !isSelected) chipBg else surfaceBg
                Text(
                    text = label,
                    color = when {
                        isSelected -> Color.White
                        event != null -> event.type.chipText(light).readableOn(textBg, 4.5)
                        holiday != null -> ROSE.readableOn(textBg, 4.5)
                        else -> googleColor(google).readableOn(textBg, 4.5)
                    },
                    fontSize = (11 * fontScale).sp,
                    fontWeight = FontWeight.ExtraBold,
                    lineHeight = (13 * fontScale).sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .padding(start = 1.dp, top = 1.dp, end = 1.dp)
                        .background(chipBg, ChipShape)
                        .padding(horizontal = if (dayOff) chipSidePad(label) else 1.dp, vertical = 0.5.dp)
                )
            }
        }
        // 小圖示固定在格子底部（不跟著文字高度走，各家手機的字型行高不同）：
        // 共同休假或天氣、鬧鐘、備註／附件、Google 行程（名稱讓給班別或假日時）
        val googleDot = google != null && (event != null || holiday != null)
        if (isMutualOff || weatherCode != null || hasActiveAlarm || hasNote || googleDot) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(3.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 2.5.dp).height(11.dp)
            ) {
                if (isMutualOff) MarkIcon(Tabler.Hearts, tr("共同休假"), if (isSelected) Color.White else EMERALD.readableOn(surfaceBg, 3.0))
                if (weatherCode != null) MarkIcon(wxIcon(weatherCode), wxText(weatherCode), if (isSelected) Color.White else Color(0xFF38BDF8).readableOn(surfaceBg, 3.0))
                if (hasActiveAlarm) MarkIcon(Tabler.Bell, tr("有鬧鐘"), if (isSelected) Color.White else mixColor(theme.calCellText, 0.58f, surfaceBg).readableOn(surfaceBg, 3.0))
                if (hasNote) Dot(if (isSelected) Color.White else Color(0xFF7DD3FC).readableOn(surfaceBg, 3.0), 4)
                if (googleDot) Dot(if (isSelected) Color.White else googleColor(google).readableOn(surfaceBg, 3.0), 5)
            }
        }
    }
}

/** 標籤左右留白：字多就收窄，三個中文字（小年夜）才放得下 */
private fun chipSidePad(label: String): Dp = when {
    label.length <= 2 || (label.length == 3 && label[0].code < 128) -> 5.dp
    label.length == 3 -> 3.dp
    else -> 1.dp
}

private fun googleColor(item: GCalItem?): Color = item?.let { Color(it.color).copy(alpha = 1f) } ?: Color.Transparent

@Composable
private fun MarkIcon(icon: ImageVector, label: String, tint: Color) {
    Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(10.5.dp))
}

@Composable
private fun Dot(color: Color, size: Int) {
    Box(Modifier.size(size.dp).clip(CircleShape).background(color))
}

// ============================================================================
// 點日期時浮出的「編輯」膠囊
//   - 直接畫在月曆卡片裡，不另開視窗：開視窗那一幀要 30 多毫秒，點日期會頓一下
//   - 捲動、換月時跟著格子走
// ============================================================================

/**
 * @param date 目前要顯示膠囊的日期（null＝收起）
 * @param roomAbove 卡片上緣離清單可視範圍上緣多遠（px，捲上去時是負的）：上方放不下就改放格子下方
 */
@Composable
fun EditCapsuleLayer(
    date: LocalDate?,
    weekStartsOnMonday: Boolean,
    pager: PagerState,
    roomAbove: () -> Float,
    theme: ThemePalette,
    onEdit: () -> Unit
) {
    // 幾個位置輪流用：換一個日期時，舊的在原地收起、新的在新位置浮出。
    // 一般陣列不是 Compose 狀態，收起的動畫期間留住日期用
    val slots = remember { arrayOfNulls<LocalDate>(CAPSULE_SLOTS) }
    val current = remember { IntArray(1) }
    if (date != null && slots[current[0]] != date) {
        current[0] = (current[0] + 1) % CAPSULE_SLOTS
        slots[current[0]] = date
    }
    for (i in 0 until CAPSULE_SLOTS) {
        MotionHost(date != null && i == current[0]) {
            slots[i]?.let { EditCapsule(it, weekStartsOnMonday, pager, roomAbove, theme, onEdit) }
        }
    }
}

private const val CAPSULE_SLOTS = 3

@Composable
private fun EditCapsule(
    date: LocalDate,
    weekStartsOnMonday: Boolean,
    pager: PagerState,
    roomAbove: () -> Float,
    theme: ThemePalette,
    onEdit: () -> Unit
) {
    // 進場：由下往上浮出放大；退場：向下微縮並淡出（MotionHost 控制）
    val appear by overlayProgress(enterMs = 260, exitMs = 200)
    val closing = overlayClosing()
    Row(
        modifier = Modifier
            .layout { measurable, constraints ->
                val p = measurable.measure(Constraints())
                layout(p.width, p.height) {
                    val ym = YearMonth.from(date)
                    val index = leadingDays(ym, weekStartsOnMonday) + date.dayOfMonth - 1
                    val row = index / 7
                    val pad = CAL_GRID_PAD.dp.toPx()
                    val colGap = CAL_COL_GAP.dp.toPx()
                    val cellW = (constraints.maxWidth - pad * 2 - colGap * 6) / 7f
                    val cellH = calendarCellHeight().dp.toPx()
                    val cellTop = (CAL_HEADER_HEIGHT + CAL_GRID_PAD).dp.toPx() + row * (cellH + CAL_ROW_GAP.dp.toPx())
                    val gap = 6.dp.toPx()
                    val edge = 4.dp.toPx()
                    val x = (pad + (index % 7) * (cellW + colGap) + cellW / 2 - p.width / 2f)
                        .coerceIn(edge, (constraints.maxWidth - p.width - edge).coerceAtLeast(edge))
                    val above = cellTop - p.height - gap
                    // 第一排、或上面被捲到看不見：放到格子下方
                    val y = if (row > 0 && roomAbove() + above >= 0f) above else cellTop + cellH + gap
                    val page = pageOfMonth(ym)
                    val pageWidth = constraints.maxWidth - pad * 2 + (CAL_GRID_PAD * 2 + CAL_COL_GAP).dp.toPx()
                    p.placeWithLayer(x.roundToInt(), y.roundToInt()) {
                        alpha = appear
                        val s = 0.6f + 0.4f * appear
                        scaleX = s
                        scaleY = s
                        // 換月時跟著那一頁一起滑走（只在圖層讀，拖曳時不重組）
                        translationX = ((page - pager.currentPage) - pager.currentPageOffsetFraction) * pageWidth
                        translationY = (1f - appear) * 18.dp.toPx()
                    }
                }
            }
            .padding(4.dp) // 給陰影留空間
            .shadow(
                elevation = 10.dp,
                shape = CircleShape,
                ambientColor = Color.Black.copy(alpha = if (theme.isDark) 0.6f else 0.25f),
                spotColor = Color.Black.copy(alpha = if (theme.isDark) 0.7f else 0.35f)
            )
            .clip(CircleShape)
            .background(theme.accent)
            .border(1.dp, Color.White.copy(alpha = 0.28f), CircleShape)
            .clickable(enabled = !closing) { onEdit() }
            .padding(horizontal = 16.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(Tabler.Pencil, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(tr("編輯"), fontSize = 14.sp, fontWeight = FontWeight.Black, color = Color.White)
    }
}
