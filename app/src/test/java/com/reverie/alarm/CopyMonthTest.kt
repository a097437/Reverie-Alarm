package com.reverie.alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth

/** 複製上個月的班表、班表圖片上的文字 */
class CopyMonthTest {
    private val dec = YearMonth.of(2026, 12)
    private val nov = YearMonth.of(2026, 11)
    private val today = LocalDate.of(2026, 11, 30)

    private fun ev(d: LocalDate, title: String = "夜班", type: ShiftType = ShiftType.NIGHT) =
        ShiftEvent(date = d, title = title, type = type, startTime = LocalTime.of(19, 0), endTime = LocalTime.of(7, 0))

    private fun plan(
        byDate: Map<LocalDate, ShiftEvent>, mode: CopyMode = CopyMode.DATE, overwrite: Boolean = false,
        now: LocalDate = today, skip: (LocalDate) -> Boolean = { false }
    ) = copyMonthPlan(dec, mode, byDate, now, overwrite, skip, { it.type != ShiftType.CUSTOM })

    @Test fun weekdayModeAlwaysLandsOnTheSameWeekdayOfTheSourceMonth() {
        for (y in 2024..2030) for (m in 1..12) {
            val t = YearMonth.of(y, m)
            for (n in 1..t.lengthOfMonth()) {
                val d = t.atDay(n)
                val s = copySourceDate(d, CopyMode.WEEKDAY)!!
                assertEquals(d.dayOfWeek, s.dayOfWeek)
                assertEquals(t.minusMonths(1), YearMonth.from(s))
            }
        }
    }

    @Test fun dateModeHasNoSourceForMissingDays() {
        assertEquals(LocalDate.of(2026, 11, 30), copySourceDate(dec.atDay(30), CopyMode.DATE))
        assertNull(copySourceDate(dec.atDay(31), CopyMode.DATE))
        assertNull(copySourceDate(LocalDate.of(2027, 3, 29), CopyMode.DATE))
    }

    @Test fun existingDaysAreKeptUnlessOverwriting() {
        val by = mapOf(nov.atDay(5) to ev(nov.atDay(5)), dec.atDay(5) to ev(dec.atDay(5), "休假", ShiftType.OFF))
        assertEquals(0, plan(by).items.size)
        assertEquals(1, plan(by).kept)
        assertEquals(setOf(dec.atDay(5)), plan(by, overwrite = true).items.keys)
    }

    @Test fun identicalShiftIsNotTouchedEvenWhenOverwriting() {
        val by = mapOf(nov.atDay(5) to ev(nov.atDay(5)), dec.atDay(5) to ev(dec.atDay(5)))
        val p = plan(by, overwrite = true)
        assertTrue(p.items.isEmpty())
        assertEquals(1, p.kept)
    }

    @Test fun timesComeFromTheCurrentTemplate() {
        val old = ev(nov.atDay(5)).copy(startTime = LocalTime.of(0, 0), endTime = LocalTime.of(8, 0))
        val p = copyMonthPlan(dec, CopyMode.DATE, mapOf(nov.atDay(5) to old), today, false, { false }, { true }) {
            it.copy(startTime = LocalTime.of(19, 0), endTime = LocalTime.of(7, 0))
        }
        assertEquals(LocalTime.of(19, 0), p.items.getValue(dec.atDay(5)).startTime)
        assertEquals("照原本那天找鬧鐘", old.id, p.items.getValue(dec.atDay(5)).id)
    }

    @Test fun pastDaysAndPersonalEventsAreNotCopied() {
        val by = mapOf(
            nov.atDay(3) to ev(nov.atDay(3)), nov.atDay(20) to ev(nov.atDay(20)),
            nov.atDay(21) to ev(nov.atDay(21), "看牙", ShiftType.CUSTOM)
        )
        val p = plan(by, now = dec.atDay(10))
        assertEquals(setOf(dec.atDay(20)), p.items.keys)
        assertEquals(1, p.past)
    }

    @Test fun holidaysSkipOnlyWorkShifts() {
        val by = mapOf(nov.atDay(25) to ev(nov.atDay(25)), nov.atDay(26) to ev(nov.atDay(26), "休假", ShiftType.OFF))
        val p = plan(by, skip = { true })
        assertEquals(1, p.holidays)
        assertEquals(setOf(dec.atDay(26)), p.items.keys)
    }

    @Test fun defaultTargetMovesToNextMonthWhenMostlyFilled() {
        val full = (1..30).associate { nov.atDay(it) to ev(nov.atDay(it)) }
        assertEquals(dec, defaultCopyTarget(nov, full, today))
        assertEquals(dec, defaultCopyTarget(dec, full, today))
        assertEquals(nov, defaultCopyTarget(nov, emptyMap(), today))
        assertEquals("過去的月份從本月算起", dec, defaultCopyTarget(YearMonth.of(2026, 3), full, today))
    }

    @Test fun shareTextIsCompact() {
        assertEquals("19–07", shareTimeText(LocalTime.of(19, 0), LocalTime.of(7, 0)))
        assertEquals("08:30–17", shareTimeText(LocalTime.of(8, 30), LocalTime.of(17, 0)))
    }

    @Test fun shareCountsSortByDays() {
        val by = (1..5).associate { dec.atDay(it) to ev(dec.atDay(it)) } + (6..7).associate { dec.atDay(it) to ev(dec.atDay(it), "休假", ShiftType.OFF) }
        assertEquals(listOf("夜班" to 5, "休假" to 2), shareCounts(dec, by).map { (e, n) -> e.title to n })
    }
}
