package com.reverie.alarm

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.collectLatest
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

// ============================================================================
// 週視圖／日視圖（Google 日曆風格）
//   - 左邊 0～24 點時間軸，班別依上下班時間畫成色塊；跨夜班拆成「今天到 24:00」和「隔天 0:00 起」兩段
//   - 鬧鐘標在響鈴時間（起床紅、出門琥珀），今天有一條紅色「現在」線
//   - 休假放在最上面的「全天」列
//   - 左右滑動切換上一週／下一週（上一天／下一天），上下捲動看一整天
//   - 點日期標題切到那天的日視圖；點時間格或色塊打開那天的編輯
// ============================================================================

private const val CENTER_PAGE = 10_000
private val HM = DateTimeFormatter.ofPattern("HH:mm")

/** 時間軸上的一塊班別（跨夜班會拆成兩塊）或 Google 行程，兩者擇一 */
private data class TimeBlock(
    val event: ShiftEvent?,
    val startMin: Int,
    val endMin: Int,
    /** 承接前一天的跨夜班 */
    val continued: Boolean,
    /** 會延續到隔天 */
    val continues: Boolean,
    var lane: Int = 0,
    var lanes: Int = 1,
    val google: GCalItem? = null
)

/** 太短的 Google 行程也要看得到、按得到 */
private const val MIN_GOOGLE_MINUTES = 25

private fun minutesOf(t: java.time.LocalTime) = t.hour * 60 + t.minute

/** 日期 → 那天的排班（保留原本順序）；資料變了才重建 */
private fun eventsByDateOf(events: List<ShiftEvent>): Map<LocalDate, List<ShiftEvent>> = events.groupBy { it.date }

private fun blocksFor(date: LocalDate, byDate: Map<LocalDate, List<ShiftEvent>>, google: Map<LocalDate, List<GCalItem>>): List<TimeBlock> {
    val out = mutableListOf<TimeBlock>()
    byDate[date].orEmpty().filter { it.type != ShiftType.OFF }.forEach { ev ->
        val s = minutesOf(ev.startTime); val e = minutesOf(ev.endTime)
        out += if (e > s) TimeBlock(ev, s, e, continued = false, continues = false)
        else TimeBlock(ev, s, 24 * 60, continued = false, continues = e > 0)
    }
    byDate[date.minusDays(1)].orEmpty().filter { it.type != ShiftType.OFF }.forEach { ev ->
        val s = minutesOf(ev.startTime); val e = minutesOf(ev.endTime)
        if (e <= s && e > 0) out += TimeBlock(ev, 0, e, continued = true, continues = false)
    }
    // Google 行程：今天的，加上前一天跨到今天的
    (google[date.minusDays(1)].orEmpty() + google[date].orEmpty()).distinct().forEach { g ->
        val (s, e) = gcalPiece(g, date) ?: return@forEach
        out += TimeBlock(
            null, s.coerceAtMost(24 * 60 - MIN_GOOGLE_MINUTES), e.coerceAtLeast((s + MIN_GOOGLE_MINUTES).coerceAtMost(24 * 60)),
            continued = g.start.toLocalDate() < date, continues = g.end > date.plusDays(1).atStartOfDay(), google = g
        )
    }
    // 重疊的色塊並排
    val sorted = out.sortedBy { it.startMin }
    val laneEnds = mutableListOf<Int>()
    sorted.forEach { b ->
        val lane = laneEnds.indexOfFirst { it <= b.startMin }.let { if (it == -1) { laneEnds += 0; laneEnds.lastIndex } else it }
        laneEnds[lane] = b.endMin
        b.lane = lane
    }
    sorted.forEach { it.lanes = laneEnds.size.coerceAtLeast(1) }
    return sorted
}

private fun alarmColor(stage: AlarmStage): Color = when (stage) {
    AlarmStage.WAKE -> ROSE
    AlarmStage.LEAVE -> AMBER
    AlarmStage.CUSTOM -> Color(0xFF38BDF8)
}

/**
 * @param weekMode true＝週視圖（7 欄）、false＝日視圖（1 欄）
 * @param onDateChange 滑到別的週／日時回報（App 據此更新選取日期與頂部月份）
 * @param onOpenDay 週視圖點日期標題 → 切到那天的日視圖
 * @param onEditDate 點時間格或色塊 → 編輯那天（唯讀時只會選取日期）
 */
@Composable
fun TimeGridCalendar(
    weekMode: Boolean,
    selectedDate: LocalDate,
    weekStartsOnMonday: Boolean,
    events: List<ShiftEvent>,
    alarms: List<ShiftAlarm>,
    holidayPolicy: HolidayPolicy,
    theme: ThemePalette,
    onDateChange: (LocalDate) -> Unit,
    onOpenDay: (LocalDate) -> Unit,
    onEditDate: (LocalDate) -> Unit,
    google: Map<LocalDate, List<GCalItem>> = emptyMap()
) {
    // 「現在」對齊整分鐘更新；整個視圖只在「日期」變了才重組，紅色現在線由 NowLine 自己讀
    val nowState = rememberMinuteNowState()
    val today by remember { derivedStateOf { nowState.value.toLocalDate() } }
    val firstDow = if (weekStartsOnMonday) DayOfWeek.MONDAY else DayOfWeek.SUNDAY
    fun weekStartOf(d: LocalDate): LocalDate = d.minusDays(((d.dayOfWeek.value - firstDow.value + 7) % 7).toLong())

    // 查表：資料變了才重建（events／alarms 是 SnapshotStateList 時，derivedStateOf 會跟著內容更新）
    val eventsByDate by remember(events) { derivedStateOf { eventsByDateOf(events) } }
    val alarmsByDate by remember(alarms) { derivedStateOf { alarms.filter { it.enabled }.groupBy { it.date } } }

    // 每一頁＝一週或一天；以第一次打開時的日期為基準
    val anchor = remember(weekMode, weekStartsOnMonday) { if (weekMode) weekStartOf(selectedDate) else selectedDate }
    fun pageStart(page: Int): LocalDate =
        if (weekMode) anchor.plusWeeks((page - CENTER_PAGE).toLong()) else anchor.plusDays((page - CENTER_PAGE).toLong())
    fun pageOf(d: LocalDate): Int =
        CENTER_PAGE + (if (weekMode) ChronoUnit.WEEKS.between(anchor, weekStartOf(d)) else ChronoUnit.DAYS.between(anchor, d)).toInt()

    // 手感和月曆換月、底部分頁同一套（SnapPager.kt）：放開決定換頁的那一刻就回報日期（週視圖保留原本是星期幾）；
    // 頂部箭頭、「今」等改了日期 → 滑過去，太遠就直接跳。
    // 週／日視圖的頁碼基準不同，要各用各的分頁器，否則互切時會停在錯的日期
    val snap = key(weekMode, weekStartsOnMonday) {
        rememberSnapPager(pageCount = CENTER_PAGE * 2, page = { pageOf(selectedDate) }, slideMs = 360, slideWithin = 2) { page ->
            val start = pageStart(page)
            onDateChange(if (weekMode) start.plusDays(((selectedDate.dayOfWeek.value - firstDow.value + 7) % 7).toLong()) else start)
        }
    }
    val pager = snap.pager

    val hourH: Dp = if (weekMode) 52.dp else 64.dp
    val gutter = 44.dp
    val density = LocalDensity.current
    // 各頁共用同一個上下捲動位置（翻頁時停在同一個時段），一開始捲到現在或最早的班前一小時。
    // 這個值只在協程裡讀寫、不在組合階段讀：上下捲動時不會讓頁面每一幀重組
    val sharedScroll = remember(weekMode) {
        val now = nowState.value
        val days = if (weekMode) (0..6).map { pageStart(pageOf(selectedDate)).plusDays(it.toLong()) } else listOf(selectedDate)
        val startHour = if (now.toLocalDate() in days) now.hour - 1
        else days.flatMap { blocksFor(it, eventsByDate, google) }.minOfOrNull { it.startMin / 60 }?.minus(1) ?: 6
        mutableIntStateOf(with(density) { (hourH * startHour.coerceIn(0, 20)).roundToPx() })
    }

    Column(Modifier.fillMaxSize()) {
        // ---------------- 導覽列：‹ 日期範圍 › 今天 ----------------
        val shownStart = if (weekMode) weekStartOf(selectedDate) else selectedDate
        fun step(n: Long) = onDateChange(if (weekMode) selectedDate.plusWeeks(n) else selectedDate.plusDays(n))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)
        ) {
            Icon(
                Tabler.ChevronLeft, contentDescription = tr("上一頁"), tint = theme.textMain,
                modifier = Modifier.size(36.dp).clip(CircleShape).clickable { step(-1) }.padding(8.dp)
            )
            Text(
                if (weekMode) rangeLabel(shownStart, shownStart.plusDays(6)) else dayLabel(shownStart),
                fontSize = 14.sp, fontWeight = FontWeight.Black, color = theme.textMain,
                modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            Icon(
                Tabler.ChevronRight, contentDescription = tr("下一頁"), tint = theme.textMain,
                modifier = Modifier.size(36.dp).clip(CircleShape).clickable { step(1) }.padding(8.dp)
            )
            Spacer(Modifier.width(4.dp))
            Text(
                tr("今天"), fontSize = 12.sp, fontWeight = FontWeight.Bold, color = theme.accentText,
                modifier = Modifier.clip(RoundedCornerShape(10.dp)).border(1.dp, theme.borderColor, RoundedCornerShape(10.dp))
                    .clickable { onDateChange(today) }.padding(horizontal = 10.dp, vertical = 5.dp)
            )
        }

        HorizontalPager(
            state = pager, modifier = Modifier.fillMaxSize(), beyondViewportPageCount = 1,
            flingBehavior = snap.fling, key = { it }
        ) { page ->
            val days = remember(page, anchor) {
                val start = pageStart(page)
                if (weekMode) (0..6).map { start.plusDays(it.toLong()) } else listOf(start)
            }
            val scroll = rememberScrollState(initial = Snapshot.withoutReadObservation { sharedScroll.intValue })
            LaunchedEffect(page) {
                snapshotFlow { pager.currentPage == page }.collectLatest { isCurrent ->
                    if (isCurrent) {
                        // 目前這一頁：把上下捲動位置記下來，給左右兩頁接著用
                        snapshotFlow { scroll.value }.collect { sharedScroll.intValue = it }
                    } else {
                        // 旁邊的頁：開始左右滑的那一刻，捲到和目前那一頁同一個時段（只做一次，不是每一幀）
                        snapshotFlow { pager.isScrollInProgress }.collect { scrolling ->
                            if (scrolling && scroll.value != sharedScroll.intValue) scroll.scrollTo(sharedScroll.intValue)
                        }
                    }
                }
            }
            Column(Modifier.fillMaxSize()) {
                DayHeaders(days, weekMode, today, selectedDate, eventsByDate, holidayPolicy, gutter, theme, onOpenDay)
                AllDayRow(days, eventsByDate, google, holidayPolicy, gutter, theme, onEditDate)
                HorizontalDivider(color = theme.borderColor)
                Box(Modifier.fillMaxSize().verticalScroll(scroll)) {
                    Row(Modifier.fillMaxWidth().height(hourH * 24)) {
                        HourGutter(hourH, gutter, theme)
                        Box(Modifier.weight(1f).fillMaxHeight()) {
                            GridLines(days.size, hourH, theme)
                            Row(Modifier.fillMaxSize()) {
                                days.forEach { d ->
                                    DayColumn(
                                        date = d, compact = weekMode, eventsByDate = eventsByDate, google = google,
                                        alarms = alarmsByDate[d].orEmpty(),
                                        now = nowState, hourH = hourH, theme = theme,
                                        modifier = Modifier.weight(1f).fillMaxHeight(),
                                        onEditDate = onEditDate
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun rangeLabel(a: LocalDate, b: LocalDate): String =
    if (I18n.isEn) "${I18n.yearMonth(java.time.YearMonth.from(a))} ${a.dayOfMonth} – ${if (a.month == b.month) "" else b.monthValue.toString() + "/"}${b.dayOfMonth}"
    else "${a.year}年${a.monthValue}月${a.dayOfMonth}日 – ${if (a.month == b.month) "" else "${b.monthValue}月"}${b.dayOfMonth}日"

private fun dayLabel(d: LocalDate): String =
    if (I18n.isEn) "${I18n.weekday(d.dayOfWeek)}, ${I18n.yearMonth(java.time.YearMonth.from(d))} ${d.dayOfMonth}"
    else "${d.year}年${d.monthValue}月${d.dayOfMonth}日 ${I18n.weekday(d.dayOfWeek)}"

@Composable
private fun DayHeaders(
    days: List<LocalDate>, weekMode: Boolean, today: LocalDate, selected: LocalDate, eventsByDate: Map<LocalDate, List<ShiftEvent>>,
    holidayPolicy: HolidayPolicy, gutter: Dp, theme: ThemePalette, onOpenDay: (LocalDate) -> Unit
) {
    Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Spacer(Modifier.width(gutter))
        days.forEach { d ->
            val isToday = d == today
            val holiday = holidayPolicy.holidayOn(d)
            val weekendColor = when {
                holiday != null || d.dayOfWeek == DayOfWeek.SUNDAY -> ROSE.readable(4.5)
                d.dayOfWeek == DayOfWeek.SATURDAY -> Color(0xFF3B82F6).readable(4.5)
                else -> theme.textMuted
            }
            Column(
                horizontalAlignment = if (weekMode) Alignment.CenterHorizontally else Alignment.Start,
                modifier = Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).clickable(enabled = weekMode) { onOpenDay(d) }.padding(vertical = 4.dp, horizontal = if (weekMode) 0.dp else 8.dp)
            ) {
                Text(
                    if (weekMode) I18n.weekdayNarrow(d.dayOfWeek) else I18n.weekday(d.dayOfWeek),
                    fontSize = 11.sp, fontWeight = FontWeight.Bold, color = if (isToday) theme.accentText else weekendColor
                )
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.padding(top = 2.dp).size(if (weekMode) 30.dp else 40.dp).clip(CircleShape)
                        .background(if (isToday) theme.accent else Color.Transparent)
                        .border(if (!isToday && d == selected && weekMode) 1.5.dp else 0.dp, if (d == selected) theme.accent else Color.Transparent, CircleShape)
                ) {
                    Text(
                        "${d.dayOfMonth}", fontSize = if (weekMode) 15.sp else 20.sp, fontWeight = FontWeight.Black,
                        color = if (isToday) Color.White else theme.textMain
                    )
                }
                if (!weekMode) {
                    val status = DayResolver.resolveDay(d, eventsByDate[d]?.firstOrNull(), holidayPolicy)
                    val ev = status.event
                    val line = when {
                        ev != null && ev.type == ShiftType.OFF -> tr("{0} · 全天休假", tr(ev.title))
                        ev != null -> "${tr(ev.title)} · ${ev.startTime.format(HM)}–${ev.endTime.format(HM)}"
                        status.kind == DayKind.HOLIDAY_OFF -> tr("國定假日放假")
                        else -> tr("尚未排班")
                    }
                    Text(
                        if (holiday != null) "$line · ${tr(holiday.name)}" else line,
                        fontSize = 12.sp, color = theme.textMuted, modifier = Modifier.padding(top = 2.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun AllDayRow(days: List<LocalDate>, eventsByDate: Map<LocalDate, List<ShiftEvent>>, google: Map<LocalDate, List<GCalItem>>, holidayPolicy: HolidayPolicy, gutter: Dp, theme: ThemePalette, onEditDate: (LocalDate) -> Unit) {
    val offs = days.map { d -> eventsByDate[d]?.firstOrNull { it.type == ShiftType.OFF } }
    // 沒有排休假的國定假日：全天列顯示假日名稱（紅色，只是標示）
    val holidays = days.mapIndexed { i, d -> if (offs[i] == null) holidayPolicy.holidayOn(d) else null }
    val context = LocalContext.current
    val googles = days.map { d -> google[d].orEmpty().filter { it.spansDays }.take(3) }
    if (offs.all { it == null } && holidays.all { it == null } && googles.all { it.isEmpty() }) return
    Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(tr("全天"), fontSize = 10.sp, color = theme.textMuted, modifier = Modifier.width(gutter).padding(start = 6.dp))
        days.forEachIndexed { i, d ->
            Column(Modifier.weight(1f).padding(horizontal = 1.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val ev = offs[i]
                val h = holidays[i]
                if (ev != null || h != null) {
                    Text(
                        if (ev != null) tr(ev.title) else tr(h!!.short),
                        fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp))
                            .background(if (ev != null) ShiftType.OFF.accentDot.copy(alpha = 0.9f) else ROSE.darkenForWhiteText().copy(alpha = 0.9f))
                            .clickable { onEditDate(d) }.padding(horizontal = 4.dp, vertical = 3.dp)
                    )
                }
                googles[i].forEach { g ->
                    Text(
                        gcalTitle(g), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).background(Color(g.color).copy(alpha = 1f).darkenForWhiteText())
                            .clickable { GoogleCalendarRead.open(context, g) }.padding(horizontal = 4.dp, vertical = 3.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun HourGutter(hourH: Dp, gutter: Dp, theme: ThemePalette) {
    Box(Modifier.width(gutter).fillMaxHeight()) {
        for (h in 1..23) {
            Text(
                "%02d:00".format(h), fontSize = 10.sp, color = theme.textMuted,
                modifier = Modifier.offset(y = hourH * h - 7.dp).padding(start = 4.dp)
            )
        }
    }
}

@Composable
private fun GridLines(columns: Int, hourH: Dp, theme: ThemePalette) {
    val line = theme.borderColor
    Canvas(Modifier.fillMaxSize()) {
        val hp = hourH.toPx()
        for (h in 0..24) drawLine(line, Offset(0f, h * hp), Offset(size.width, h * hp), strokeWidth = 1f)
        val cw = size.width / columns
        for (c in 0..columns) drawLine(line, Offset(c * cw, 0f), Offset(c * cw, size.height), strokeWidth = 1f)
    }
}

@Composable
private fun DayColumn(
    date: LocalDate, compact: Boolean, eventsByDate: Map<LocalDate, List<ShiftEvent>>, alarms: List<ShiftAlarm>,
    now: State<LocalDateTime>, hourH: Dp, theme: ThemePalette, modifier: Modifier, onEditDate: (LocalDate) -> Unit,
    google: Map<LocalDate, List<GCalItem>> = emptyMap()
) {
    val context = LocalContext.current
    // 查表換新（資料改了）才重算；以前用整份清單當 key，清單內容改了色塊也不會更新
    val blocks = remember(date, eventsByDate, google) { blocksFor(date, eventsByDate, google) }
    val minH = hourH / 60
    BoxWithConstraints(modifier.clickable { onEditDate(date) }) {
        val colW = maxWidth
        // ---- 班別色塊 ----
        blocks.forEach { b ->
            val w = colW / b.lanes
            val ev = b.event
            val g = b.google
            val color = ev?.type?.accentDot ?: Color(g!!.color).copy(alpha = 1f).darkenForWhiteText()
            Column(
                modifier = Modifier
                    .offset(x = w * b.lane, y = minH * b.startMin)
                    .width(w).height((minH * (b.endMin - b.startMin)).coerceAtLeast(18.dp))
                    .padding(horizontal = 1.5.dp, vertical = 1.dp)
                    .clip(RoundedCornerShape(if (compact) 6.dp else 8.dp))
                    .background(color.copy(alpha = if (b.continued) 0.55f else 0.88f))
                    .clickable { if (ev != null) onEditDate(ev.date) else GoogleCalendarRead.open(context, g!!) }
                    .padding(horizontal = if (compact) 3.dp else 8.dp, vertical = 3.dp)
            ) {
                Text(
                    (if (b.continued) "↳ " else "") + (if (ev != null) tr(ev.title) else gcalTitle(g!!)), fontSize = if (compact) 11.sp else 13.sp,
                    fontWeight = FontWeight.Black, color = Color.White, maxLines = if (compact) 2 else 1, overflow = TextOverflow.Ellipsis, lineHeight = 13.sp
                )
                val from = ev?.startTime ?: g!!.start.toLocalTime()
                val to = ev?.endTime ?: g!!.end.toLocalTime()
                val timeText = when {
                    b.continued -> tr("～{0}", to.format(HM))
                    compact -> from.format(HM)
                    b.continues -> tr("{0}–隔日 {1}", from.format(HM), to.format(HM))
                    else -> "${from.format(HM)}–${to.format(HM)}"
                }
                Text(timeText, fontSize = if (compact) 9.sp else 11.sp, color = Color.White.copy(alpha = 0.9f), maxLines = 1)
                if (!compact && !b.continued && ev != null && ev.note.isNotBlank()) {
                    Text(ev.note.lines().first(), fontSize = 11.sp, color = Color.White.copy(alpha = 0.85f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        // ---- 鬧鐘：響鈴時間的一條線＋小鈴鐺 ----
        alarms.forEach { al ->
            val y = minH * minutesOf(al.triggerTime)
            val c = alarmColor(al.stage)
            Box(Modifier.offset(y = y).fillMaxWidth().height(2.dp).background(c))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.offset(x = 1.dp, y = y - (if (compact) 7.dp else 10.dp))
                    .clip(RoundedCornerShape(50)).background(c).padding(horizontal = if (compact) 3.dp else 7.dp, vertical = 1.dp)
            ) {
                Icon(Tabler.Bell, contentDescription = tr("鬧鐘"), tint = Color.White, modifier = Modifier.size(if (compact) 10.dp else 13.dp))
                if (!compact) {
                    Spacer(Modifier.width(4.dp))
                    Text("${al.triggerTime.format(HM)} ${tr(al.stage.label)}", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1)
                }
            }
        }
        // ---- 現在時間（每分鐘動一次，只有這條線重組） ----
        NowLine(date, now, minH)
    }
}

@Composable
private fun NowLine(date: LocalDate, now: State<LocalDateTime>, minH: Dp) {
    val n = now.value
    if (date != n.toLocalDate()) return
    val y = minH * (n.hour * 60 + n.minute)
    Box(Modifier.offset(y = y - 1.dp).fillMaxWidth().height(2.dp).background(ROSE))
    Box(Modifier.offset(x = (-4).dp, y = y - 5.dp).size(10.dp).clip(CircleShape).background(ROSE))
}
