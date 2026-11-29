package com.reverie.alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * 班表同步到 Google 日曆。最重要的：絕不碰別人的事件、重複同步不會多出來。
 */
class GoogleCalendarSyncTest {

    private val zone = ZoneId.of("Asia/Taipei")
    private val today = LocalDate.of(2026, 11, 29)
    private val tag = calOwnerTag("uid-me")
    private val all = ShiftType.entries.toSet()

    private fun ev(d: LocalDate, type: ShiftType = ShiftType.NIGHT, s: Int = 22, e: Int = 6, title: String = type.displayName, note: String = "", id: String = "$d$type") =
        ShiftEvent(id, d, title, type, LocalTime.of(s, 0), LocalTime.of(e, 0), note)

    private fun desired(list: List<ShiftEvent>, types: Set<ShiftType> = all, range: CalRange = CalRange.FUTURE, notes: Boolean = false) =
        calDesired(list, types, range, today, zone, tag, notes)

    private fun rows(list: List<CalEntry>, cal: Long = 1L, from: Long = 100L) = list.mapIndexed { i, e -> CalRow(from + i, cal, e) }

    @Test fun nightShiftCrossesMidnight() {
        val e = desired(listOf(ev(today))).single()
        assertEquals("夜班", e.title)
        assertEquals(LocalDateTime.of(2026, 11, 29, 22, 0), LocalDateTime.ofInstant(Instant.ofEpochMilli(e.startMs), zone))
        assertEquals(LocalDateTime.of(2026, 11, 30, 6, 0), LocalDateTime.ofInstant(Instant.ofEpochMilli(e.endMs), zone))
        assertFalse(e.allDay)
    }

    @Test fun dayOffIsAllDayInUtc() {
        val e = desired(listOf(ev(today, ShiftType.OFF, 0, 0))).single()
        assertTrue(e.allDay)
        assertEquals(today.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(), e.startMs)
        assertEquals(24 * 3600_000L, e.endMs - e.startMs)
    }

    @Test fun scheduleWithoutLengthGetsOneHour() {
        val e = desired(listOf(ev(today, ShiftType.CUSTOM, 9, 9))).single()
        assertEquals(3600_000L, e.endMs - e.startMs)
    }

    @Test fun rangeAndTypesAreSelective() {
        val list = listOf(
            ev(LocalDate.of(2026, 10, 31)), ev(LocalDate.of(2026, 11, 1)), ev(LocalDate.of(2026, 12, 5), ShiftType.OFF, 0, 0), ev(LocalDate.of(2027, 1, 2))
        )
        assertEquals(1, desired(list, range = CalRange.MONTH).size)
        assertEquals(1, desired(list, range = CalRange.NEXT).size)
        assertEquals(3, desired(list, range = CalRange.FUTURE).size)
        assertEquals(2, desired(list, types = setOf(ShiftType.NIGHT)).size)
        assertTrue(desired(list, types = emptySet()).isEmpty())
    }

    @Test fun notesStayPrivateUnlessChosen() {
        val list = listOf(ev(today, note = "私人備註"))
        assertFalse(desired(list).single().description.contains("私人備註"))
        assertTrue(desired(list, notes = true).single().description.startsWith("私人備註"))
    }

    @Test fun syncingTwiceChangesNothing() {
        val d = desired(listOf(ev(today), ev(today.plusDays(1), ShiftType.OFF, 0, 0)))
        val first = calPlan(d, emptyList(), 1L, CalRange.FUTURE, today)
        assertEquals(2, first.inserts.size)
        val again = calPlan(d, rows(d), 1L, CalRange.FUTURE, today)
        assertEquals(0, again.changes); assertEquals(2, again.unchanged)
    }

    @Test fun changedShiftUpdatesSameEvent() {
        val old = desired(listOf(ev(today)))
        val new = desired(listOf(ev(today, ShiftType.EARLY, 7, 15)))
        val p = calPlan(new, rows(old), 1L, CalRange.FUTURE, today)
        assertEquals(listOf(100L), p.updates.map { it.first })
        assertTrue(p.inserts.isEmpty() && p.deletes.isEmpty())
    }

    @Test fun removedOrDeselectedShiftIsDeleted_butOnlyInsideRange() {
        val past = desired(listOf(ev(today))).single().let { it.copy(key = "2026-10-01/0") }
        val now = desired(listOf(ev(today)))
        val p = calPlan(emptyList(), rows(now + past), 1L, CalRange.FUTURE, today)
        assertEquals(listOf(100L), p.deletes) // 10 月的不在範圍內，留著
    }

    @Test fun switchingCalendarMovesEvents() {
        val d = desired(listOf(ev(today)))
        val p = calPlan(d, rows(d, cal = 1L), 2L, CalRange.FUTURE, today)
        assertEquals(1, p.inserts.size); assertEquals(listOf(100L), p.deletes)
    }

    @Test fun duplicatesKeepOnlyOne() {
        val d = desired(listOf(ev(today)))
        val p = calPlan(d, rows(d) + rows(d, from = 200L), 1L, CalRange.FUTURE, today)
        assertEquals(listOf(200L), p.deletes); assertEquals(1, p.unchanged)
    }

    @Test fun twoEntriesOnOneDayKeepTheirOwnKeys() {
        val list = listOf(ev(today, ShiftType.CUSTOM, 9, 10, "看牙醫"), ev(today))
        assertEquals(listOf("2026-11-29/0", "2026-11-29/1"), desired(list).map { it.key })
        assertEquals("2026-11-29/1", desired(list, types = setOf(ShiftType.NIGHT)).single().key)
    }

    @Test fun neverTouchesOtherPeoplesEvents() {
        val mine = desired(listOf(ev(today, note = "x")), notes = true).single().description
        assertEquals("2026-11-29/0", calKeyOf(mine, tag))
        assertNull(calKeyOf(mine, calOwnerTag("uid-partner")))
        assertNull(calKeyOf("和朋友吃飯", tag))
        assertNull(calKeyOf(null, tag))
        // 備註裡假造的標記不算，以最後一行為準
        val forged = desired(listOf(ev(today, note = "ReverieAlarm#2020-01-01/0@$tag")), notes = true).single().description
        assertEquals("2026-11-29/0", calKeyOf(forged, tag))
    }
}
