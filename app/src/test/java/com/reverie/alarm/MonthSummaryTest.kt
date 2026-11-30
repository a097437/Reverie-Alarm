package com.reverie.alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth

/** 月曆卡片：本月統計、卡片高度 */
class MonthSummaryTest {
    private val dec = YearMonth.of(2026, 12)

    private fun ev(day: LocalDate, type: ShiftType, from: LocalTime = LocalTime.of(19, 0), to: LocalTime = LocalTime.of(7, 0)) =
        ShiftEvent(date = day, title = type.displayName, type = type, startTime = from, endTime = to)

    @Test fun countsOnlyThisMonthInAFixedOrder() {
        val list = listOf(
            ev(dec.atDay(4), ShiftType.OFF), ev(dec.atDay(1), ShiftType.NIGHT), ev(dec.atEndOfMonth(), ShiftType.NIGHT),
            ev(dec.atDay(2), ShiftType.EARLY), ev(dec.minusMonths(1).atEndOfMonth(), ShiftType.NIGHT), ev(dec.plusMonths(1).atDay(1), ShiftType.EVENING)
        )
        val s = monthSummary(dec, list)
        assertEquals(listOf(ShiftType.EARLY to 1, ShiftType.NIGHT to 2, ShiftType.OFF to 1), s.counts)
        assertEquals(2, s.days(ShiftType.NIGHT))
        assertEquals(0, s.days(ShiftType.EVENING))
    }

    @Test fun hoursCountOvernightShiftsButNotDaysOffOrPersonalEvents() {
        val list = listOf(
            ev(dec.atDay(1), ShiftType.NIGHT),
            ev(dec.atDay(2), ShiftType.EARLY, LocalTime.of(8, 0), LocalTime.of(16, 30)),
            ev(dec.atDay(3), ShiftType.OFF, LocalTime.MIN, LocalTime.of(23, 59)),
            ev(dec.atDay(4), ShiftType.CUSTOM, LocalTime.of(10, 0), LocalTime.of(11, 0))
        )
        assertEquals(12 * 60 + 8 * 60 + 30, monthSummary(dec, list).minutes)
    }

    @Test fun endingAtMidnightIsAnOvernightShift() {
        assertEquals(8 * 60, shiftMinutes(ev(dec.atDay(1), ShiftType.EVENING, LocalTime.of(16, 0), LocalTime.MIDNIGHT)))
    }

    @Test fun emptyMonth() {
        val s = monthSummary(dec, emptyList())
        assertTrue(s.counts.isEmpty())
        assertEquals(0, s.minutes)
    }

    @Test fun hoursTextDropsTheDecimalWhenWhole() {
        assertEquals("264", hoursText(264 * 60))
        assertEquals("7.5", hoursText(450))
    }

    /** 分頁器用這個高度排版：要剛好放得下星期列、每一列格子和統計 */
    @Test fun cardHeightFitsEveryRow() {
        for (scale in listOf(1f, 1.1f)) for (rows in 4..6) {
            val grid = rows * calendarCellHeight(scale) + (rows - 1) * CAL_ROW_GAP
            assertEquals(CAL_HEADER_HEIGHT + CAL_GRID_PAD + grid + CAL_GRID_PAD + CAL_FOOTER_HEIGHT, calendarCardHeight(rows, scale).value, 0.01f)
        }
    }

    @Test fun cellsGrowOnlyWithLargerText() {
        assertEquals(CAL_CELL_HEIGHT.toFloat(), calendarCellHeight(1f), 0.001f)
        assertEquals(CAL_CELL_HEIGHT.toFloat(), calendarCellHeight(0.9f), 0.001f)
        assertEquals(CAL_CELL_HEIGHT + 3f, calendarCellHeight(1.1f), 0.01f)
    }
}
