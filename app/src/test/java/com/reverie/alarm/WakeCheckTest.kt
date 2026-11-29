package com.reverie.alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import kotlin.random.Random

/** 清醒確認與解題關鬧鐘的規則 */
class WakeCheckTest {
    private val now = LocalDateTime.of(2026, 12, 1, 17, 40, 12, 345)
    private fun spec(stage: String = "WAKE", key: String = "alarm-1", min: Int = 5, round: Int = 0) = AlarmSpec(
        key = key, triggerLocal = "2026-12-01T17:40", label = "夜班", stage = stage, stageLabel = "起床",
        maxSnooze = 2, wakeCheckMin = min, checkRound = round, challenge = 1
    )

    @Test fun wakeAlarmIsCheckedAfterMinutesPlusTwo() {
        val c = WakeCheck.next(spec(), now)!!
        assertEquals("wakecheck:alarm-1", c.key)
        assertEquals(LocalDateTime.of(2026, 12, 1, 17, 47, 12), c.triggerDateTime())
        assertEquals(LocalDateTime.of(2026, 12, 1, 17, 45, 12), WakeCheck.askAt(c))
        assertEquals(1, c.checkRound)
        assertEquals("再響也要解題", 1, c.challenge)
    }

    @Test fun reRingCannotSnooze() {
        assertEquals(0, WakeCheck.next(spec(), now)!!.remainingSnooze)
    }

    @Test fun snoozedAlarmKeepsItsBaseKey() {
        assertEquals("wakecheck:alarm-1", WakeCheck.next(spec(key = "snooze:alarm-1"), now)!!.key)
        assertEquals("alarm-1", spec(key = "wakecheck:alarm-1").baseKey)
        assertTrue(spec(key = "wakecheck:alarm-1").isWakeCheck)
    }

    @Test fun stopsAfterThreeRounds() {
        var s: AlarmSpec = spec()
        repeat(WakeCheck.MAX_ROUNDS) { s = WakeCheck.next(s, now)!! }
        assertEquals("wakecheck:alarm-1", s.key)
        assertNull(WakeCheck.next(s, now))
    }

    @Test fun onlyWakeAlarmsAndOnlyWhenEnabled() {
        assertNull(WakeCheck.next(spec(stage = "LEAVE"), now))
        assertNull(WakeCheck.next(spec(stage = "CUSTOM"), now))
        assertNull(WakeCheck.next(spec(stage = "TIMER"), now))
        assertNull(WakeCheck.next(spec(min = 0), now))
        assertNull("試響不確認", WakeCheck.next(spec(key = "preview-9"), now))
        assertNotNull(WakeCheck.next(spec(min = 3), now))
    }

    @Test fun leavingCancelsPendingCheckButPreviewDoesNot() {
        assertTrue(WakeCheck.supersedes(spec(stage = "LEAVE")))
        assertTrue(WakeCheck.supersedes(spec()))
        assertFalse(WakeCheck.supersedes(spec(stage = "TIMER")))
        assertFalse(WakeCheck.supersedes(spec(stage = "CUSTOM")))
        assertFalse(WakeCheck.supersedes(spec(key = "preview-1")))
    }

    @Test fun problemsHavePositiveAnswersWithinThreeDigits() {
        val r = Random(7)
        repeat(500) {
            for (level in 1..2) {
                val p = wakeProblem(level, r)
                assertTrue(p.text, p.answer in 10..999)
                val expected = if (level == 1) p.text.split(" + ").sumOf { it.toInt() }
                else { val (m, c) = p.text.split(" + "); val (a, b) = m.split(" × "); a.toInt() * b.toInt() + c.toInt() }
                assertEquals(p.text, expected, p.answer)
            }
        }
    }
}
