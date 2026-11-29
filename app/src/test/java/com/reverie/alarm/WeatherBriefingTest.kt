package com.reverie.alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime

/** 今日氣溫日報的內容 */
class WeatherBriefingTest {

    private val day0 = LocalDate.of(2026, 11, 30)
    private val place = TW_PLACES.first { it.county == "新北市" }

    private fun data(
        temp: (LocalDateTime) -> Double = { 20.0 },
        pop: (LocalDateTime) -> Int = { 10 },
        yesterdayMax: Double? = 22.0,
        uv: Double = 3.0,
        alerts: List<WxAlert> = emptyList(),
        currentTemp: Double = 18.0,
        feels: Double = 18.0
    ): WeatherData {
        val first = if (yesterdayMax != null) -1L else 0L
        val days = (first..3L).map {
            DayWx(day0.plusDays(it), 3, if (it == -1L) yesterdayMax!! else 25.0 + it, 15.0 + it, 10, null, null, uv)
        }
        val start = day0.plusDays(first).atStartOfDay()
        val hours = (0L until 24L * days.size).map { h ->
            val t = start.plusHours(h)
            HourWx(t, temp(t), pop(t), 3, t.hour in 6..17)
        }
        return WeatherData(place, 0L, CurrentWx(currentTemp, feels, 70, 3, 5.0, true), hours, days, alerts)
    }

    private fun at(h: Int, m: Int = 0) = day0.atTime(h, m)

    @Test fun morning_reportsTodayAndComparesWithYesterday() {
        val b = buildBriefing(data(), at(6, 30), at(6, 25))!!
        assertFalse(b.evening)
        assertEquals(25, b.high); assertEquals(15, b.low)
        assertEquals(3, b.vsYesterday)
        assertEquals("早安，今天是 11月30日，星期一。", b.speech[0])
        assertEquals("新北市現在陰天，氣溫 18 度。", b.speech[1])
        assertEquals("今天最高 25 度，最低 15 度，比昨天高 3 度。", b.speech[2])
    }

    @Test fun oldCacheWithoutYesterday_skipsComparison() {
        val b = buildBriefing(data(yesterdayMax = null), at(6), at(6))!!
        assertNull(b.vsYesterday)
        assertEquals("今天最高 25 度，最低 15 度。", b.speech[2])
    }

    @Test fun staleData_usesHourlyForecastNotOldObservation() {
        val b = buildBriefing(data(temp = { 12.0 }, currentTemp = 28.0, feels = 30.0), at(6), at(1))!!
        assertEquals(12, b.nowTemp)
        assertNull(b.feels)
    }

    @Test fun evening_nightShiftGetsTonightAndTomorrow() {
        val b = buildBriefing(data(temp = { if (it.hour < 7) 13.0 else 19.0 }), at(19), at(19))!!
        assertTrue(b.evening)
        assertEquals(26, b.high); assertEquals(16, b.low)
        assertNull(b.vsYesterday)
        assertTrue(b.speech.any { it == "今晚到明天清晨，最低 13 度。" })
        assertTrue(b.speech.any { it.startsWith("明天陰天，最高 26 度") })
    }

    @Test fun rainAlreadyOver_doesNotRemindUmbrella() {
        val b = buildBriefing(data(pop = { if (it.toLocalDate() == day0 && it.hour < 10) 90 else 0 }), at(12), at(12))!!
        assertTrue(b.tips.none { it.kind == BriefingTipKind.UMBRELLA })
    }

    @Test fun rainAhead_namesThePeriod() {
        val b = buildBriefing(data(pop = { if (it.hour == 15) 80 else 0 }), at(7), at(7))!!
        assertEquals("下午降雨機率 80%，記得帶傘", b.tips.first { it.kind == BriefingTipKind.UMBRELLA }.text)
        val tomorrow = buildBriefing(data(pop = { if (it.toLocalDate() != day0 && it.hour == 3) 40 else 0 }), at(19), at(19))!!
        assertEquals("明天凌晨降雨機率 40%，可以帶把傘備用", tomorrow.tips.first { it.kind == BriefingTipKind.UMBRELLA }.text)
    }

    @Test fun clothesGapAndSun() {
        val b = buildBriefing(data(temp = { if (it.hour in 11..15) 24.0 else 9.0 }, uv = 9.0), at(6), at(6))!!
        assertTrue(b.tips.first { it.kind == BriefingTipKind.CLOTHES }.text.contains("厚外套"))
        assertTrue(b.tips.any { it.kind == BriefingTipKind.GAP && it.text.contains("15") })
        assertTrue(b.tips.any { it.kind == BriefingTipKind.SUN })
        assertTrue(buildBriefing(data(uv = 9.0), at(16), at(16))!!.tips.none { it.kind == BriefingTipKind.SUN })
    }

    @Test fun alertsAreReadExpiredOnesAreNot() {
        val live = WxAlert("強風", "", "中央氣象署", at(23), headline = "陸上強風特報(黃色燈號)", color = "黃色")
        val old = WxAlert("降雨", "", "中央氣象署", at(1), headline = "大雨特報", color = "黃色")
        val b = buildBriefing(data(alerts = listOf(live, old)), at(6), at(6))!!
        assertEquals("新北市目前有陸上強風特報（黃色燈號）", b.tips.single { it.kind == BriefingTipKind.ALERT }.text)
    }

    @Test fun belowZeroAndOutOfRange() {
        assertTrue(buildBriefing(data(currentTemp = -3.0, feels = -3.0), at(6), at(6))!!.speech[1].contains("零下 3 度"))
        assertNull(buildBriefing(data(), day0.plusDays(30).atTime(6, 0), at(6)))
        assertNotNull(buildBriefing(data(), at(23, 59), at(23, 50)))
    }

    @Test fun whichAlarmsGetABriefing() {
        assertTrue(shouldBrief("wake", "WAKE")); assertTrue(shouldBrief("wake", "CUSTOM")); assertFalse(shouldBrief("wake", "LEAVE"))
        assertTrue(shouldBrief("all", "LEAVE")); assertFalse(shouldBrief("all", "TIMER")); assertFalse(shouldBrief("off", "WAKE"))
    }
}
