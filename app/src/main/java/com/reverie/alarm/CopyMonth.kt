package com.reverie.alarm

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.LocalDate
import java.time.YearMonth

// ============================================================================
// 複製上個月的班表
//   - 對齊星期：同一個星期幾（往前 4 週；月底幾天往前 5 週），適合每週固定的班
//   - 對齊日期：同一個日期（1 號 → 1 號）
//   - 只排今天以後；已經有班的日子預設不動；見紅休會略過放假的國定假日（和批次排班一樣）
//   - 上下班時間和鬧鐘照「目前的」班別模板：模板改過時間之後，不會把上個月的舊時間帶過來；
//     沒有同名模板的班才照抄那天的時間
//   - 備註和附件不複製
// ============================================================================

enum class CopyMode { WEEKDAY, DATE }

/** [target] 這天要複製上個月的哪一天；上個月沒有對應的日子是 null */
fun copySourceDate(target: LocalDate, mode: CopyMode): LocalDate? {
    val source = YearMonth.from(target).minusMonths(1)
    return when (mode) {
        CopyMode.DATE -> if (target.dayOfMonth <= source.lengthOfMonth()) source.atDay(target.dayOfMonth) else null
        CopyMode.WEEKDAY -> listOf(28L, 35L).map { target.minusDays(it) }.firstOrNull { YearMonth.from(it) == source }
    }
}

class CopyPlan(
    /** 日期 → 要照抄的班（上個月那天） */
    val items: Map<LocalDate, ShiftEvent>,
    val kept: Int,
    val holidays: Int,
    val past: Int
)

/**
 * @param byDate 日期 → 那天的班
 * @param copyable 這筆可不可以複製（日程、行程不算班）
 * @param resolve 換成目前班別模板的時間
 * @param overwrite 已經有班的日子也換掉
 */
fun copyMonthPlan(
    target: YearMonth,
    mode: CopyMode,
    byDate: Map<LocalDate, ShiftEvent>,
    today: LocalDate,
    overwrite: Boolean,
    skipsHoliday: (LocalDate) -> Boolean,
    copyable: (ShiftEvent) -> Boolean,
    resolve: (ShiftEvent) -> ShiftEvent = { it }
): CopyPlan {
    val items = LinkedHashMap<LocalDate, ShiftEvent>()
    var kept = 0
    var holidays = 0
    var past = 0
    for (n in 1..target.lengthOfMonth()) {
        val d = target.atDay(n)
        val src = copySourceDate(d, mode)?.let { byDate[it] }?.takeIf(copyable)?.let(resolve) ?: continue
        val old = byDate[d]
        when {
            d.isBefore(today) -> past++
            // 一模一樣就不動，免得把調整過的鬧鐘重排
            old != null && old.title == src.title && old.startTime == src.startTime && old.endTime == src.endTime -> kept++
            old != null && !overwrite -> kept++
            src.type.isWorkShift && skipsHoliday(d) -> holidays++
            else -> items[d] = src
        }
    }
    return CopyPlan(items, kept, holidays, past)
}

/** 打開時預設排哪個月：正在看的月份已經排了一半以上（或是過去的月份）就改成下個月 */
fun defaultCopyTarget(viewing: YearMonth, byDate: Map<LocalDate, ShiftEvent>, today: LocalDate): YearMonth {
    val base = maxOf(viewing, YearMonth.from(today))
    val filled = (1..base.lengthOfMonth()).count { byDate[base.atDay(it)] != null }
    return if (filled * 2 >= base.lengthOfMonth()) base.plusMonths(1) else base
}

/** 預覽後確認才套用 */
@Composable
fun CopyMonthDialog(
    viewing: YearMonth,
    byDate: Map<LocalDate, ShiftEvent>,
    today: LocalDate,
    weekStartsOnMonday: Boolean,
    holidayPolicy: HolidayPolicy,
    copyable: (ShiftEvent) -> Boolean,
    resolve: (ShiftEvent) -> ShiftEvent,
    theme: ThemePalette,
    onApply: (YearMonth, CopyPlan) -> Unit,
    onDismiss: () -> Unit
) {
    var target by remember { mutableStateOf(defaultCopyTarget(viewing, byDate, today)) }
    var mode by remember { mutableStateOf(CopyMode.WEEKDAY) }
    var overwrite by remember { mutableStateOf(false) }
    val plan = remember(target, mode, overwrite, byDate, today) {
        copyMonthPlan(target, mode, byDate, today, overwrite, { holidayPolicy.skipsShiftOn(it) }, copyable, resolve)
    }
    val source = target.minusMonths(1)
    val sourceCount = remember(source, byDate) { (1..source.lengthOfMonth()).count { byDate[source.atDay(it)]?.let(copyable) == true } }

    MotionAlertDialog(
        onDismissRequest = onDismiss,
        containerColor = theme.bgCard,
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(tr("複製上個月的班表"), fontSize = 20.sp, fontWeight = FontWeight.Black, color = theme.textMain)
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    val canPrev = target > YearMonth.from(today)
                    Icon(
                        Tabler.ChevronLeft, contentDescription = tr("上個月"), tint = theme.textMain.copy(alpha = if (canPrev) 1f else 0.3f),
                        modifier = Modifier.size(38.dp).clip(CircleShape).background(theme.bgElevated).clickable(enabled = canPrev) { target = target.minusMonths(1) }.padding(9.dp)
                    )
                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            tr("{0} → {1}", I18n.yearMonth(source), I18n.yearMonth(target)),
                            fontSize = 14.sp, fontWeight = FontWeight.Black, color = theme.textMain, textAlign = TextAlign.Center
                        )
                        Text(tr("來源有 {0} 天班", sourceCount), fontSize = 11.sp, color = theme.textMuted)
                    }
                    Icon(
                        Tabler.ChevronRight, contentDescription = tr("下個月"), tint = theme.textMain,
                        modifier = Modifier.size(38.dp).clip(CircleShape).background(theme.bgElevated).clickable { target = target.plusMonths(1) }.padding(9.dp)
                    )
                }
                SegmentedPicker(
                    listOf(CopyMode.WEEKDAY.name to tr("對齊星期"), CopyMode.DATE.name to tr("對齊日期")),
                    mode.name, theme
                ) { mode = CopyMode.valueOf(it) }
                Text(
                    if (mode == CopyMode.WEEKDAY) tr("上個月的週一排到這個月的週一，以此類推") else tr("上個月 1 號排到這個月 1 號，以此類推"),
                    fontSize = 11.sp, color = theme.textMuted
                )
                PreviewGrid(target, byDate, plan, weekStartsOnMonday, theme)
                ToggleRow(tr("覆蓋已經排好的日子"), tr("換掉那天的班和鬧鐘；備註與附件會留著"), overwrite, theme) { overwrite = it }
                // 每種班有幾天、幾點到幾點（休假不寫時間）
                val counts = plan.items.values.groupBy { it.title }.entries.joinToString(tr("、")) { (title, list) ->
                    val times = list.map { shareTimeText(it.startTime, it.endTime) }.distinct()
                    val t = if (list.first().type == ShiftType.OFF || times.size > 2) "" else tr("（{0}）", times.joinToString("／"))
                    "${tr(title)} ${list.size}$t"
                }
                val extra = listOfNotNull(
                    plan.kept.takeIf { it > 0 }?.let { tr("{0} 天已有班不動", it) },
                    plan.holidays.takeIf { it > 0 }?.let { tr("{0} 天國定假日略過", it) },
                    plan.past.takeIf { it > 0 }?.let { tr("{0} 天已經過了", it) }
                ).joinToString(tr("、"))
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(theme.bgElevated).padding(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    Text(
                        if (plan.items.isEmpty()) tr("沒有可以排入的日子") else tr("會排入 {0} 天：{1}", plan.items.size, counts),
                        fontSize = 13.sp, fontWeight = FontWeight.ExtraBold, color = theme.textMain
                    )
                    if (plan.items.isNotEmpty()) Text(tr("上下班時間與鬧鐘照目前的班別模板"), fontSize = 11.sp, color = theme.textMuted)
                    if (extra.isNotEmpty()) Text(extra, fontSize = 11.sp, color = theme.textMuted)
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
                WebButton(tr("取消"), theme, modifier = Modifier.weight(1f), filled = false, fontSize = 14.sp, radius = 50.dp, vertical = 13.dp, onClick = onDismiss)
                WebButton(
                    tr("套用"), theme, modifier = Modifier.weight(1f), fontSize = 14.sp, radius = 50.dp, vertical = 13.dp,
                    enabled = plan.items.isNotEmpty()
                ) { onApply(target, plan) }
            }
        }
    )
}

/** 小月曆：會排入的日子用班別色實心，原本就有的淡淡的 */
@Composable
private fun PreviewGrid(target: YearMonth, byDate: Map<LocalDate, ShiftEvent>, plan: CopyPlan, weekStartsOnMonday: Boolean, theme: ThemePalette) {
    val first = target.atDay(1)
    val lead = if (weekStartsOnMonday) first.dayOfWeek.value - 1 else first.dayOfWeek.value % 7
    val rows = (lead + target.lengthOfMonth() + 6) / 7
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        for (r in 0 until rows) Row(horizontalArrangement = Arrangement.spacedBy(3.dp), modifier = Modifier.fillMaxWidth()) {
            for (c in 0 until 7) {
                val n = r * 7 + c - lead + 1
                if (n !in 1..target.lengthOfMonth()) {
                    Box(Modifier.weight(1f).height(36.dp))
                    continue
                }
                val d = target.atDay(n)
                val copied = plan.items[d]
                val ev = copied ?: byDate[d]
                val bg = when {
                    copied != null -> copied.type.accentDot.darkenForWhiteText()
                    ev != null -> mixColor(ev.type.accentDot, 0.16f, theme.bgCard)
                    else -> theme.bgElevated
                }
                val fg = if (copied != null) Color.White else theme.textMuted.readableOn(bg, 4.5)
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .height(36.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(bg)
                        .border(if (copied == null && ev != null) 1.dp else 0.dp, if (copied == null && ev != null) theme.borderColor else Color.Transparent, RoundedCornerShape(9.dp)),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(n.toString(), fontSize = 11.sp, lineHeight = 13.sp, fontWeight = FontWeight.Bold, color = fg)
                    Text(
                        ev?.let { shortShiftName(it.title) } ?: " ",
                        fontSize = 9.sp, lineHeight = 11.sp, fontWeight = FontWeight.Bold, color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}
