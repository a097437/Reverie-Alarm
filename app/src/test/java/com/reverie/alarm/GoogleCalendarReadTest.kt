package com.reverie.alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/** 把 Google 行程排進 App 的日期與時間軸 */
class GoogleCalendarReadTest {
    private val zone = ZoneId.of("Asia/Taipei")
    private val d1 = LocalDate.of(2026, 12, 1)

    private fun timed(s: LocalDateTime, e: LocalDateTime, title: String = "x") =
        gcalItem(1, title, "", "", 0, false, s.atZone(zone).toInstant().toEpochMilli(), e.atZone(zone).toInstant().toEpochMilli(), zone)

    private fun allDay(from: LocalDate, toExclusive: LocalDate, title: String = "x") = gcalItem(
        2, title, "", "", 0, true,
        from.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(), toExclusive.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(), zone
    )

    @Test fun allDayStaysOnItsOwnDate() {
        assertEquals(listOf(d1), gcalDays(allDay(d1, d1.plusDays(1))))
        assertEquals(listOf(d1, d1.plusDays(1), d1.plusDays(2)), gcalDays(allDay(d1, d1.plusDays(3))))
    }

    @Test fun lateNightEventIsListedOnStartDayButDrawnOnBoth() {
        val i = timed(d1.atTime(23, 2), d1.plusDays(1).atTime(0, 2))
        assertEquals(listOf(d1), gcalDays(i))
        assertEquals(23 * 60 + 2 to 24 * 60, gcalPiece(i, d1))
        assertEquals(0 to 2, gcalPiece(i, d1.plusDays(1)))
        assertNull(gcalPiece(i, d1.plusDays(2)))
        assertNull(gcalPiece(i, d1.minusDays(1)))
    }

    @Test fun endingAtMidnightDoesNotReachNextDay() {
        val i = timed(d1.atTime(20, 0), d1.plusDays(1).atStartOfDay())
        assertNull(gcalPiece(i, d1.plusDays(1)))
        assertEquals(20 * 60 to 24 * 60, gcalPiece(i, d1))
    }

    @Test fun zeroLengthEventIsStillShown() {
        val i = timed(d1.atTime(9, 0), d1.atTime(9, 0))
        assertEquals(listOf(d1), gcalDays(i))
        assertEquals(540 to 541, gcalPiece(i, d1))
    }

    @Test fun multiDayTimedEventGoesToAllDayRow() {
        val i = timed(d1.atTime(10, 0), d1.plusDays(2).atTime(9, 0))
        assertTrue(i.spansDays)
        assertEquals(3, gcalDays(i).size)
        assertNull(gcalPiece(i, d1))
    }

    @Test fun dayListPutsAllDayFirstThenTime() {
        val map = gcalByDate(listOf(timed(d1.atTime(15, 0), d1.atTime(16, 0), "晚"), timed(d1.atTime(8, 0), d1.atTime(9, 0), "早"), allDay(d1, d1.plusDays(1), "全天")))
        assertEquals(listOf("全天", "早", "晚"), map.getValue(d1).map { it.title })
    }

    @Test fun brokenEndBeforeStartDoesNotCrash() {
        val i = timed(d1.atTime(9, 0), d1.atTime(8, 0))
        assertEquals(listOf(d1), gcalDays(i))
        assertEquals(540 to 541, gcalPiece(i, d1))
    }
}
