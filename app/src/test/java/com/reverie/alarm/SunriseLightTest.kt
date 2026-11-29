package com.reverie.alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/** 起床燈：亮度曲線、下一次要漸亮的鬧鐘 */
class SunriseLightTest {
    private fun ms(s: String) = LocalDateTime.parse(s).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private fun spec(key: String, at: String, min: Int = 10, stage: String = "WAKE") =
        AlarmSpec(key = key, triggerLocal = at, label = "", stage = stage, stageLabel = "", sunriseMin = min)

    @Test fun brightnessRisesFromDimmestToBrightestWithoutGoingDown() {
        assertEquals(1, sunriseLevel(0f, 100))
        assertEquals(100, sunriseLevel(1f, 100))
        assertEquals(1, sunriseLevel(-1f, 100))
        assertEquals(100, sunriseLevel(5f, 100))
        var last = 0
        for (i in 0..1000) {
            val v = sunriseLevel(i / 1000f, 100)
            assertTrue(v >= last && v in 1..100)
            last = v
        }
        assertTrue("前半段要偏暗", sunriseLevel(0.5f, 100) < 30)
    }

    @Test fun torchWithoutLevelsIsAlwaysOne() {
        assertEquals(1, sunriseLevel(0.7f, 1))
        assertEquals(1, sunriseLevel(0.7f, 0))
    }

    @Test fun picksTheEarliestFutureStart() {
        val now = ms("2026-12-01T17:00")
        val list = listOf(spec("alarm-b", "2026-12-02T17:40"), spec("alarm-a", "2026-12-01T17:40"), spec("alarm-c", "2026-12-01T18:00", stage = "LEAVE"))
        assertEquals("alarm-a", SunriseLight.nextOf(list, now)!!.key)
        assertEquals(ms("2026-12-01T17:30"), SunriseLight.startMillis(list[1]))
    }

    @Test fun startedOrRepeatedAlarmsAreNotScheduledAgain() {
        val now = ms("2026-12-01T17:35")
        val list = listOf(
            spec("alarm-a", "2026-12-01T17:40"),
            spec("snooze:alarm-a", "2026-12-01T18:30"),
            spec("wakecheck:alarm-a", "2026-12-01T18:30"),
            spec("alarm-off", "2026-12-01T18:30", min = 0),
            spec("alarm-bad", "not a date")
        )
        assertNull(SunriseLight.nextOf(list, now))
        assertEquals("alarm-d", SunriseLight.nextOf(list + spec("alarm-d", "2026-12-03T06:00"), now)!!.key)
    }

    @Test fun wakeCheckKeepsTheLightSetting() {
        val c = WakeCheck.next(spec("alarm-a", "2026-12-01T17:40").copy(wakeCheckMin = 5), LocalDateTime.parse("2026-12-01T17:41"))!!
        assertEquals(10, c.sunriseMin)
    }
}
