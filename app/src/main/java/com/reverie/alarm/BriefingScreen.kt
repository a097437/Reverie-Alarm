package com.reverie.alarm

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

// ============================================================================
// 關掉鬧鐘後的「今日氣溫日報」
//   - 顯示現在氣溫、高低溫、和昨天比、接下來 24 小時的氣溫曲線與提醒，同時用語音念
//   - 念完 25 秒沒有碰螢幕就自動關閉（不會一直亮著耗電）
//   - 又有別的鬧鐘響時立刻停止
// ============================================================================

private const val REFRESH_WAIT_MS = 5_000L
private const val IDLE_CLOSE_MS = 25_000L

private val WHITE = Color.White
private val SOFT = Color.White.copy(alpha = 0.78f)
private val PANEL = Color.White.copy(alpha = 0.13f)

@Composable
fun BriefingScreen(voice: Boolean, onClose: () -> Unit) {
    val context = LocalContext.current
    val speaker = remember { BriefingSpeaker(context) }
    DisposableEffect(Unit) { onDispose { speaker.release() } }

    var briefing by remember { mutableStateOf<WeatherBriefing?>(null) }
    var fetched by remember { mutableStateOf<LocalDateTime?>(null) }
    var loading by remember { mutableStateOf(true) }
    var touches by remember { mutableIntStateOf(0) }

    LaunchedEffect(Unit) {
        // 響鈴時就開始更新天氣了；還沒好就再等一下，等不到（沒網路）就用手機裡的預報
        withTimeoutOrNull(REFRESH_WAIT_MS) {
            if (WeatherRepo.loading) while (WeatherRepo.loading) delay(100)
            else if (WeatherRepo.isStale()) WeatherRepo.refresh(context.applicationContext)
        }
        val d = WeatherRepo.data?.takeIf { it.place == WeatherRepo.place }
        val at = d?.let { LocalDateTime.ofInstant(Instant.ofEpochMilli(it.fetchedAt), ZoneId.systemDefault()) }
        briefing = if (d != null && at != null) buildBriefing(d, LocalDateTime.now(), at) else null
        fetched = at
        loading = false
        AppLog.i("Briefing", if (briefing == null) "沒有可用的天氣資料" else "顯示日報（資料時間 $at，語音=$voice）")
        briefing?.let { if (voice) { delay(400); speaker.speak(it.speech) } }
    }

    // 沒在念、也沒碰螢幕 → 自動關閉
    val busy = loading || speaker.state == BriefingSpeaker.State.PREPARING || speaker.state == BriefingSpeaker.State.SPEAKING
    LaunchedEffect(busy, touches) {
        if (!busy) { delay(IDLE_CLOSE_MS); onClose() }
    }

    // 又有鬧鐘響 → 停止播報（剛關掉的那個要先等服務收尾，所以先看到「沒在響」才開始注意）
    LaunchedEffect(Unit) {
        while (AlarmRingService.ringingKey != null) delay(200)
        while (AlarmRingService.ringingKey == null) delay(300)
        speaker.stop()
        // 新的響鈴畫面會直接換掉這個畫面（這段就跟著取消）；只跳橫幅的情況才由這裡關。
        // 不能馬上關：會把剛要跳出來的響鈴畫面一起關掉
        delay(3_000)
        onClose()
    }

    val b = briefing
    val sky = if (b?.isDay != false) listOf(Color(0xFF1F5F99), Color(0xFF28507F), Color(0xFF1B2A49))
    else listOf(Color(0xFF2A2A5C), Color(0xFF1F2147), Color(0xFF12142B))
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(sky))
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent(PointerEventPass.Initial)
                        touches++
                    }
                }
            }
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 22.dp, vertical = 16.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(tr(if (b?.evening == true) "今晚與明日氣溫" else "今日氣溫日報"), color = WHITE, fontSize = 20.sp, fontWeight = FontWeight.Black)
                val now = LocalDateTime.now()
                Text(
                    listOfNotNull(b?.placeName, "${I18n.monthDay(now.toLocalDate())} ${I18n.weekday(now.dayOfWeek)}").joinToString("・"),
                    color = SOFT, fontSize = 13.sp, fontWeight = FontWeight.Bold
                )
            }
            if (b != null) VoiceButton(speaker) {
                if (speaker.state == BriefingSpeaker.State.SPEAKING || speaker.state == BriefingSpeaker.State.PREPARING) speaker.stop() else speaker.speak(b.speech)
            }
        }

        Column(
            modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            when {
                loading -> {
                    Spacer(Modifier.height(120.dp))
                    Text(tr("正在取得最新天氣…"), color = SOFT, fontSize = 16.sp)
                }
                b == null -> {
                    Spacer(Modifier.height(120.dp))
                    Text(tr("現在沒有可用的天氣資料，請確認網路連線"), color = SOFT, fontSize = 16.sp, textAlign = TextAlign.Center)
                }
                else -> BriefingBody(b, fetched)
            }
        }

        if (b != null) Caption(b, speaker)
        Spacer(Modifier.height(12.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(50))
                .background(Color.White.copy(alpha = 0.92f))
                .clickable { speaker.stop(); onClose() }
                .padding(vertical = 15.dp),
            contentAlignment = Alignment.Center
        ) { Text(tr("完成"), color = Color(0xFF1B2A49), fontSize = 18.sp, fontWeight = FontWeight.Black) }
    }
}

@Composable
private fun VoiceButton(speaker: BriefingSpeaker, onClick: () -> Unit) {
    if (speaker.state == BriefingSpeaker.State.UNAVAILABLE) return
    val on = speaker.state == BriefingSpeaker.State.SPEAKING || speaker.state == BriefingSpeaker.State.PREPARING
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.clip(RoundedCornerShape(50)).background(PANEL).clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 9.dp)
    ) {
        Icon(if (on) Tabler.PlayerStop else Tabler.Volume, contentDescription = null, tint = WHITE, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text(if (on) tr("停止播報") else tr("播報"), color = WHITE, fontSize = 13.sp, fontWeight = FontWeight.Bold)
    }
}

/** 字幕：正在念的那一句 */
@Composable
private fun Caption(b: WeatherBriefing, speaker: BriefingSpeaker) {
    val text = when {
        speaker.state == BriefingSpeaker.State.UNAVAILABLE -> tr("這支手機沒有可用的語音，只顯示文字日報")
        speaker.state == BriefingSpeaker.State.PREPARING -> tr("準備播報…")
        else -> b.speech.getOrNull(speaker.index) ?: return
    }
    Text(
        text, color = WHITE, fontSize = 16.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, lineHeight = 23.sp,
        modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp).padding(top = 8.dp)
    )
}

@Composable
private fun BriefingBody(b: WeatherBriefing, fetched: LocalDateTime?) {
    Spacer(Modifier.height(18.dp))
    Icon(wxIcon(b.code, b.isDay), contentDescription = null, tint = WHITE, modifier = Modifier.size(58.dp))
    Text(b.nowTemp.toString() + "°", color = WHITE, fontSize = 88.sp, fontWeight = FontWeight.Light, lineHeight = 96.sp)
    Text(
        listOfNotNull(wxText(b.code), b.feels?.let { tr("體感 {0}", "$it°") }).joinToString("・"),
        color = WHITE, fontSize = 18.sp, fontWeight = FontWeight.Bold
    )
    Spacer(Modifier.height(14.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Pill(tr(if (b.evening) "明天最高 {0}" else "最高 {0}", "${b.high}°"))
        Pill(tr(if (b.evening) "明天最低 {0}" else "最低 {0}", "${b.low}°"))
        b.vsYesterday?.let {
            Pill(
                when {
                    it >= 2 -> tr("比昨天高 {0}", "$it°")
                    it <= -2 -> tr("比昨天低 {0}", "${-it}°")
                    else -> tr("和昨天差不多")
                }
            )
        }
    }
    if (b.points.size >= 3) {
        Spacer(Modifier.height(16.dp))
        TempCurve(b.points)
    }
    Spacer(Modifier.height(12.dp))
    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        b.tips.forEach { tip ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(PANEL).padding(horizontal = 14.dp, vertical = 11.dp)
            ) {
                val tint = if (tip.kind == BriefingTipKind.ALERT) Color(0xFFFFD54A) else WHITE
                Icon(tipIcon(tip.kind), contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Text(tip.text, color = tint, fontSize = 15.sp, fontWeight = FontWeight.Bold, lineHeight = 21.sp)
            }
        }
    }
    fetched?.let {
        Text(
            tr("天氣資料更新於 {0}", it.format(DateTimeFormatter.ofPattern(if (it.toLocalDate() == LocalDateTime.now().toLocalDate()) "HH:mm" else "M/d HH:mm"))),
            color = Color.White.copy(alpha = 0.6f), fontSize = 11.sp, modifier = Modifier.padding(vertical = 10.dp)
        )
    }
}

private fun tipIcon(k: BriefingTipKind) = when (k) {
    BriefingTipKind.ALERT -> Tabler.AlertTriangle
    BriefingTipKind.UMBRELLA -> Tabler.Umbrella
    BriefingTipKind.CLOTHES -> Tabler.Temperature
    BriefingTipKind.GAP -> Tabler.Wind
    BriefingTipKind.SUN -> Tabler.SunHigh
}

@Composable
private fun Pill(text: String) {
    Text(
        text, color = WHITE, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1,
        modifier = Modifier.clip(RoundedCornerShape(50)).background(PANEL).padding(horizontal = 12.dp, vertical = 6.dp)
    )
}

/** 接下來 24 小時（每 3 小時一點）的氣溫曲線 */
@Composable
private fun TempCurve(points: List<BriefingPoint>) {
    val lo = points.minOf { it.temp }
    val hi = points.maxOf { it.temp }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(PANEL).padding(vertical = 12.dp)) {
        Row(Modifier.fillMaxWidth()) {
            points.forEach {
                Text("${it.temp}°", color = WHITE, fontSize = 13.sp, fontWeight = FontWeight.Black, textAlign = TextAlign.Center, modifier = Modifier.weight(1f))
            }
        }
        Canvas(Modifier.fillMaxWidth().height(54.dp).padding(vertical = 8.dp)) {
            val step = size.width / points.size
            val span = (hi - lo).coerceAtLeast(1)
            val pts = points.mapIndexed { i, p -> Offset(step * (i + 0.5f), size.height * (1f - (p.temp - lo).toFloat() / span)) }
            val path = Path().apply {
                moveTo(pts[0].x, pts[0].y)
                for (i in 1 until pts.size) {
                    val mx = (pts[i - 1].x + pts[i].x) / 2
                    cubicTo(mx, pts[i - 1].y, mx, pts[i].y, pts[i].x, pts[i].y)
                }
            }
            drawPath(path, Color(0xFFFFD98A), style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round))
            pts.forEach { drawCircle(Color.White, 3.dp.toPx(), it) }
        }
        Row(Modifier.fillMaxWidth()) {
            points.forEachIndexed { i, p ->
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.weight(1f)) {
                    Icon(wxIcon(p.code, p.isDay), contentDescription = null, tint = SOFT, modifier = Modifier.size(16.dp))
                    Text("${p.pop}%", color = if (p.pop >= 50) Color(0xFF9BDCFF) else SOFT, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    Text(if (i == 0) tr("現在") else "%02d".format(p.time.hour), color = SOFT, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}
