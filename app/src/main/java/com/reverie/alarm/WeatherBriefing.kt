package com.reverie.alarm

import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.math.abs
import kotlin.math.roundToInt

// ============================================================================
// 今日氣溫日報的內容（純計算，不碰畫面與語音，方便測試）
//   - 白天：今天的高低溫、和昨天比、接下來各時段的氣溫與降雨
//   - 傍晚 18 點以後（夜班的起床時間）：改報今晚到明早，以及明天的高低溫
//   - 穿衣、帶傘、防曬的建議只看「接下來 14 小時」，已經過去的時段不算
// 預報是逐時資料，所以資料就算是幾小時前抓的，也會用「現在這個小時」的預報值
// ============================================================================

/** 日報圖上的一個點（每 3 小時） */
data class BriefingPoint(val time: LocalDateTime, val temp: Int, val pop: Int, val code: Int, val isDay: Boolean)

enum class BriefingTipKind { ALERT, UMBRELLA, CLOTHES, GAP, SUN }

data class BriefingTip(val kind: BriefingTipKind, val text: String)

data class WeatherBriefing(
    val placeName: String,
    val nowTemp: Int,
    /** 體感溫度；資料太舊時沒有 */
    val feels: Int?,
    val code: Int,
    val isDay: Boolean,
    /** true＝晚上的版本（報今晚到明天） */
    val evening: Boolean,
    val high: Int,
    val low: Int,
    /** 今天最高溫比昨天高（正）或低（負）幾度；沒有昨天的資料是 null */
    val vsYesterday: Int?,
    val points: List<BriefingPoint>,
    val tips: List<BriefingTip>,
    /** 要念的句子，一句一句念 */
    val speech: List<String>
)

/** 資料新到可以直接用「目前觀測」的氣溫；更舊就用逐時預報 */
private const val CURRENT_VALID_MIN = 60L
private const val TIP_HOURS = 14L
private const val EVENING_HOUR = 18

private fun degrees(t: Int): String = if (t < 0) tr("零下 {0} 度", abs(t)) else tr("{0} 度", t)

private fun partOfDay(hour: Int): String = when (hour) {
    in 0..5 -> tr("凌晨")
    in 6..11 -> tr("早上")
    in 12..17 -> if (I18n.isEn) "afternoon" else "下午" // 對照表的「下午」是時間選擇用的 PM
    else -> tr("晚上")
}

private fun timeName(t: LocalDateTime, today: LocalDate): String =
    if (t.toLocalDate() == today) partOfDay(t.hour) else tr("明天{0}", partOfDay(t.hour))

private fun greeting(hour: Int): String = when (hour) {
    in 5..10 -> tr("早安")
    in 11..16 -> tr("午安")
    else -> tr("晚上好")
}

private fun clothes(min: Int, max: Int): String = when {
    min <= 10 -> tr("很冷，請穿厚外套，注意保暖")
    min <= 15 -> tr("偏冷，建議穿厚外套")
    min <= 19 -> tr("有點涼，建議穿外套")
    min <= 23 -> tr("早晚微涼，建議帶薄外套")
    max >= 33 -> tr("很熱，穿透氣的短袖，記得多喝水")
    else -> tr("溫度舒適，穿短袖就可以")
}

/**
 * 做一份日報；資料沒有涵蓋現在（太舊、換地區還沒更新）就回傳 null
 * @param fetchedAt 資料的抓取時間
 */
fun buildBriefing(data: WeatherData, now: LocalDateTime, fetchedAt: LocalDateTime): WeatherBriefing? {
    val today = now.toLocalDate()
    val hourNow = data.hourAt(now) ?: return null
    val day = data.day(today) ?: return null
    val fresh = abs(Duration.between(fetchedAt, now).toMinutes()) <= CURRENT_VALID_MIN
    val nowTemp = (if (fresh) data.current.temp else hourNow.temp).roundToInt()
    val feels = if (fresh) data.current.feels.roundToInt() else null
    val code = if (fresh) data.current.code else hourNow.code
    val isDay = if (fresh) data.current.isDay else hourNow.isDay

    val startHour = now.withMinute(0).withSecond(0).withNano(0)
    val ahead = data.hours.filter { !it.time.isBefore(startHour) && !it.time.isAfter(startHour.plusHours(TIP_HOURS)) }
    val evening = now.hour >= EVENING_HOUR
    val tomorrow = data.day(today.plusDays(1))
    // 晚上報「今晚到明早」：今晚最低看接下來的預報，高溫看明天
    val shown = if (evening && tomorrow != null) tomorrow else day
    val high = shown.tMax.roundToInt()
    val low = shown.tMin.roundToInt()
    val vsYesterday = if (evening) null else data.day(today.minusDays(1))?.let { (day.tMax - it.tMax).roundToInt() }

    val points = (0..7).mapNotNull { i -> data.hourAt(startHour.plusHours(i * 3L)) }
        .map { BriefingPoint(it.time, it.temp.roundToInt(), it.pop, it.code, it.isDay) }

    // ---------------- 提醒 ----------------
    val tips = mutableListOf<BriefingTip>()
    val alertNames = data.alerts.filter { it.expires == null || it.expires.isAfter(now) }
        .map { (if (I18n.isEn) trAlert(it.name) else it.name) to it.color }.distinct()
    if (alertNames.isNotEmpty()) {
        val names = alertNames.joinToString(if (I18n.isEn) ", " else "、") { (n, c) -> if (c.isBlank()) n else n + (if (I18n.isEn) " (${tr("${c}燈號")})" else "（${c}燈號）") }
        tips += BriefingTip(BriefingTipKind.ALERT, tr("{0}目前有{1}", tr(data.place.county), names))
    }
    val wettest = ahead.maxByOrNull { it.pop }
    if (wettest != null && wettest.pop >= 30) {
        val whenText = if (wettest.time == startHour) tr("現在") else timeName(wettest.time, today)
        tips += BriefingTip(
            BriefingTipKind.UMBRELLA,
            if (wettest.pop >= 50) tr("{0}降雨機率 {1}%，記得帶傘", whenText, wettest.pop)
            else tr("{0}降雨機率 {1}%，可以帶把傘備用", whenText, wettest.pop)
        )
    }
    val minAhead = ahead.minOfOrNull { it.temp }?.roundToInt() ?: nowTemp
    val maxAhead = ahead.maxOfOrNull { it.temp }?.roundToInt() ?: nowTemp
    tips += BriefingTip(BriefingTipKind.CLOTHES, clothes(minAhead, maxAhead))
    if (maxAhead - minAhead >= 8) tips += BriefingTip(BriefingTipKind.GAP, tr("溫差有 {0} 度，建議洋蔥式穿搭", maxAhead - minAhead))
    if (now.hour < 15 && day.uv >= 8) tips += BriefingTip(BriefingTipKind.SUN, tr("紫外線很強（指數 {0}），記得防曬", day.uv.roundToInt()))

    // ---------------- 要念的句子 ----------------
    val speech = mutableListOf<String>()
    speech += tr("{0}，今天是 {1}，{2}。", greeting(now.hour), I18n.monthDay(today), if (I18n.isEn) I18n.weekday(today.dayOfWeek) else "星期" + I18n.weekday(today.dayOfWeek).removePrefix("週"))
    speech += if (feels != null && abs(feels - nowTemp) >= 2)
        tr("{0}現在{1}，氣溫 {2}，體感 {3}。", tr(data.place.county), wxText(code), degrees(nowTemp), degrees(feels))
    else tr("{0}現在{1}，氣溫 {2}。", tr(data.place.county), wxText(code), degrees(nowTemp))
    if (evening && tomorrow != null) {
        val night = ahead.filter { it.time.isBefore(today.plusDays(1).atTime(7, 0)) }.minOfOrNull { it.temp }?.roundToInt()
        if (night != null) speech += tr("今晚到明天清晨，最低 {0}。", degrees(night))
        speech += tr("明天{0}，最高 {1}，最低 {2}。", wxText(tomorrow.code), degrees(high), degrees(low))
    } else {
        val compare = when {
            vsYesterday == null -> ""
            vsYesterday >= 2 -> tr("，比昨天高 {0}", degrees(vsYesterday))
            vsYesterday <= -2 -> tr("，比昨天低 {0}", degrees(-vsYesterday))
            else -> tr("，和昨天差不多")
        }
        speech += tr("今天最高 {0}，最低 {1}{2}。", degrees(high), degrees(low), compare)
    }
    tips.forEach { speech += it.text + if (I18n.isEn) "." else "。" }

    return WeatherBriefing(
        placeName = tr(data.place.county), nowTemp = nowTemp, feels = feels, code = code, isDay = isDay, evening = evening,
        high = high, low = low, vsYesterday = vsYesterday, points = points, tips = tips, speech = speech
    )
}

/** 這個鬧鐘關掉後要不要播日報（計時器一律不播） */
fun shouldBrief(mode: String, stage: String): Boolean = when {
    stage == "TIMER" -> false
    mode == "all" -> true
    mode == "wake" -> stage != "LEAVE"
    else -> false
}
