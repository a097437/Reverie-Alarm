package com.reverie.alarm

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth

// ============================================================================
// 班表圖片：把整個月的班表畫成一張圖，分享（LINE 等）或存到相簿
// 只畫日期、班別、上下班時間與國定假日；備註、附件、鬧鐘、Google 行程都不會出現在圖上
// 直接用 Canvas 畫成固定尺寸，和手機螢幕大小、字級、背景星星無關
// ============================================================================

data class ShareOptions(
    val light: Boolean = true,
    val showTime: Boolean = true,
    val showHoliday: Boolean = true,
    /** 標題旁的名字（可以空白） */
    val name: String = ""
)

/** 圖上的時間：整點只寫小時，例如 19–07、08:30–17 */
fun shareTimeText(start: LocalTime, end: LocalTime): String {
    fun t(x: LocalTime) = if (x.minute == 0) "%02d".format(x.hour) else "%02d:%02d".format(x.hour, x.minute)
    return "${t(start)}–${t(end)}"
}

/** 圖下方的統計：班別 → 天數，多的在前 */
fun shareCounts(ym: YearMonth, byDate: Map<LocalDate, ShiftEvent>): List<Pair<ShiftEvent, Int>> =
    (1..ym.lengthOfMonth()).mapNotNull { byDate[ym.atDay(it)] }
        .groupBy { it.title }
        .map { (_, v) -> v.first() to v.size }
        .sortedByDescending { it.second }

private const val W = 1080
private const val PAD = 44f
private const val GAP = 8f
private const val CELL_H = 150f

fun renderMonthImage(
    ym: YearMonth,
    byDate: Map<LocalDate, ShiftEvent>,
    weekStartsOnMonday: Boolean,
    policy: HolidayPolicy,
    accent: Color,
    opt: ShareOptions
): Bitmap {
    val bg = if (opt.light) Color(0xFFFAF8F5) else Color(0xFF17171F)
    val card = if (opt.light) Color.White else Color(0xFF22222D)
    val text = if (opt.light) Color(0xFF1F2937) else Color(0xFFF1F5F9)
    val muted = if (opt.light) Color(0xFF6B7280) else Color(0xFFA1A1AA)
    val red = Color(0xFFE11D48).readableOn(card, 4.5)
    val blue = Color(0xFF3B82F6).readableOn(card, 4.5)

    val first = ym.atDay(1)
    val lead = if (weekStartsOnMonday) first.dayOfWeek.value - 1 else first.dayOfWeek.value % 7
    val rows = (lead + ym.lengthOfMonth() + 6) / 7
    val counts = shareCounts(ym, byDate)
    val headerH = 176f
    val weekH = 56f
    val gridTop = headerH + weekH
    val gridH = rows * CELL_H + (rows - 1) * GAP
    val legendRows = ((counts.size + 3) / 4).coerceAtLeast(1)
    val height = (gridTop + gridH + 34f + legendRows * 58f + 70f).toInt()

    val bmp = Bitmap.createBitmap(W, height, Bitmap.Config.ARGB_8888)
    val c = Canvas(bmp)
    c.drawColor(bg.toArgb())
    val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    fun draw(s: String, x: Float, y: Float, size: Float, color: Color, bold: Boolean = true, align: Paint.Align = Paint.Align.LEFT, maxW: Float = Float.MAX_VALUE) {
        p.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        p.textSize = size
        p.color = color.toArgb()
        p.textAlign = align
        // 太寬就縮字，縮到 60% 還放不下才截斷
        val w = p.measureText(s)
        if (w > maxW) p.textSize = size * (maxW / w).coerceAtLeast(0.6f)
        val shown = if (p.measureText(s) > maxW) s.substring(0, p.breakText(s, true, maxW - p.measureText("…"), null)) + "…" else s
        c.drawText(shown, x, y, p)
    }
    fun box(l: Float, t: Float, r: Float, b: Float, color: Color, radius: Float) {
        p.color = color.toArgb()
        p.style = Paint.Style.FILL
        c.drawRoundRect(RectF(l, t, r, b), radius, radius, p)
    }

    // ---- 標題 ----
    val title = if (I18n.isEn) I18n.yearMonth(ym) else "${ym.year}年 ${ym.monthValue}月"
    val name = opt.name.trim()
    draw(title, PAD, 88f, 60f, text, maxW = W - PAD * 2)
    draw(if (name.isEmpty()) tr("班表") else tr("{0} 的班表", name), PAD, 142f, 34f, accent.readableOn(bg, 4.5), maxW = W - PAD * 2)

    // ---- 星期 ----
    val cw = (W - PAD * 2 - GAP * 6) / 7f
    val days = if (weekStartsOnMonday) DayOfWeek.entries.toList() else listOf(DayOfWeek.SUNDAY) + DayOfWeek.entries.dropLast(1)
    days.forEachIndexed { i, d ->
        val color = when (d) { DayOfWeek.SUNDAY -> red; DayOfWeek.SATURDAY -> blue; else -> muted }
        draw(I18n.weekdayNarrow(d), PAD + i * (cw + GAP) + cw / 2, headerH + 38f, 28f, color, align = Paint.Align.CENTER)
    }

    // ---- 格子 ----
    for (n in 1..ym.lengthOfMonth()) {
        val date = ym.atDay(n)
        val idx = lead + n - 1
        val l = PAD + (idx % 7) * (cw + GAP)
        val t = gridTop + (idx / 7) * (CELL_H + GAP)
        val ev = byDate[date]
        val holiday = if (opt.showHoliday) policy.holidayOn(date) else null
        val tile = if (ev != null) mixColor(ev.type.accentDot, if (opt.light) 0.20f else 0.30f, card) else card
        box(l, t, l + cw, t + CELL_H, tile, 24f)
        val cx = l + cw / 2
        val numColor = when {
            holiday != null || date.dayOfWeek == DayOfWeek.SUNDAY -> red.readableOn(tile, 4.5)
            date.dayOfWeek == DayOfWeek.SATURDAY -> blue.readableOn(tile, 4.5)
            else -> text.readableOn(tile, 4.5)
        }
        draw(n.toString(), cx, t + 50f, 40f, numColor, align = Paint.Align.CENTER)
        if (ev != null) {
            val showTime = opt.showTime && ev.type != ShiftType.OFF
            val label = ev.type.accentDot.readableOn(tile, 4.5)
            draw(shortShiftName(ev.title), cx, t + if (showTime) 92f else 104f, 30f, label, align = Paint.Align.CENTER, maxW = cw - 14f)
            if (showTime) draw(shareTimeText(ev.startTime, ev.endTime), cx, t + 128f, 23f, muted.readableOn(tile, 4.5), bold = false, align = Paint.Align.CENTER, maxW = cw - 12f)
        } else if (holiday != null) {
            draw(tr(holiday.short), cx, t + 104f, 28f, red.readableOn(tile, 4.5), align = Paint.Align.CENTER, maxW = cw - 14f)
        }
    }

    // ---- 統計 ----
    var y = gridTop + gridH + 34f
    if (counts.isEmpty()) {
        draw(tr("這個月還沒有排班"), PAD, y + 36f, 28f, muted)
    } else {
        val colW = (W - PAD * 2) / 4f
        counts.forEachIndexed { i, (ev, count) ->
            val x = PAD + (i % 4) * colW
            val top = y + (i / 4) * 58f
            box(x, top + 12f, x + 26f, top + 38f, ev.type.accentDot, 8f)
            draw(tr("{0} {1} 天", shortShiftName(ev.title), count), x + 38f, top + 35f, 28f, text, maxW = colW - 48f)
        }
        y += (legendRows - 1) * 58f
    }
    draw("Reverie Alarm", W - PAD, height - 32f, 24f, muted, bold = false, align = Paint.Align.RIGHT)
    return bmp
}

// ---------------------------------------------------------------- 分享與存檔

object ShareSchedule {
    private const val PREFS = "reverie_share"

    fun load(context: Context): ShareOptions {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return ShareOptions(p.getBoolean("light", true), p.getBoolean("time", true), p.getBoolean("holiday", true), p.getString("name", "") ?: "")
    }

    fun save(context: Context, o: ShareOptions) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("light", o.light).putBoolean("time", o.showTime).putBoolean("holiday", o.showHoliday).putString("name", o.name)
            .apply()
    }

    private fun fileName(ym: YearMonth) = "ReverieAlarm_$ym.png"

    /** 寫到暫存資料夾，交給系統分享選單（只把這一個檔的讀取權限給選到的 App） */
    suspend fun share(context: Context, bmp: Bitmap, ym: YearMonth) {
        val uri = withContext(Dispatchers.IO) {
            val dir = File(context.cacheDir, "share").apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val f = File(dir, fileName(ym))
            f.outputStream().use { if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, it)) throw IOException("compress") }
            FileProvider.getUriForFile(context, context.packageName + ".fileprovider", f)
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(null, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(send, tr("分享班表圖片")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    val gallerySupported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    /** 存到相簿的「Reverie Alarm」（Android 10 以上，不用任何權限） */
    @RequiresApi(Build.VERSION_CODES.Q)
    suspend fun saveToGallery(context: Context, bmp: Bitmap, ym: YearMonth) = withContext(Dispatchers.IO) {
        val cr = context.contentResolver
        val uri = cr.insert(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName(ym))
                put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Reverie Alarm")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        ) ?: throw IOException("insert")
        try {
            cr.openOutputStream(uri)?.use { if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, it)) throw IOException("compress") }
                ?: throw IOException("open")
            cr.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            runCatching { cr.delete(uri, null, null) }
            throw e
        }
    }
}

@Composable
fun ShareScheduleDialog(
    viewing: YearMonth,
    byDate: Map<LocalDate, ShiftEvent>,
    weekStartsOnMonday: Boolean,
    holidayPolicy: HolidayPolicy,
    theme: ThemePalette,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var ym by remember { mutableStateOf(viewing) }
    var opt by remember { mutableStateOf(ShareSchedule.load(context)) }
    var busy by remember { mutableStateOf(false) }
    fun change(o: ShareOptions) {
        opt = o
        ShareSchedule.save(context, o)
    }
    val bmp by produceState<Bitmap?>(null, ym, opt, byDate) {
        value = withContext(Dispatchers.Default) {
            runCatching { renderMonthImage(ym, byDate, weekStartsOnMonday, holidayPolicy, theme.accentRaw, opt) }
                .onFailure { AppLog.w("Share", "畫班表圖片失敗", it) }.getOrNull()
        }
    }
    fun act(block: suspend (Bitmap) -> Unit) {
        val b = bmp ?: return
        if (busy) return
        busy = true
        scope.launch {
            runCatching { block(b) }.onFailure {
                AppLog.w("Share", "分享班表圖片失敗", it)
                AppToast.show(tr("❌ 沒有成功，請再試一次"))
            }
            busy = false
        }
    }

    MotionAlertDialog(
        onDismissRequest = onDismiss,
        containerColor = theme.bgCard,
        text = {
            TopToastHost(theme) // 視窗蓋住主畫面的提示，這裡也要顯示
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Icon(
                        Tabler.ChevronLeft, contentDescription = tr("上個月"), tint = theme.textMain,
                        modifier = Modifier.size(38.dp).clip(CircleShape).background(theme.bgElevated).clickable { ym = ym.minusMonths(1) }.padding(9.dp)
                    )
                    Text(
                        I18n.yearMonth(ym), fontSize = 18.sp, fontWeight = FontWeight.Black, color = theme.textMain,
                        textAlign = TextAlign.Center, modifier = Modifier.weight(1f)
                    )
                    Icon(
                        Tabler.ChevronRight, contentDescription = tr("下個月"), tint = theme.textMain,
                        modifier = Modifier.size(38.dp).clip(CircleShape).background(theme.bgElevated).clickable { ym = ym.plusMonths(1) }.padding(9.dp)
                    )
                }
                val shown = bmp
                if (shown != null) {
                    Image(
                        shown.asImageBitmap(), contentDescription = tr("班表圖片預覽"), contentScale = ContentScale.FillWidth,
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                    )
                } else Box(Modifier.fillMaxWidth().height(260.dp))
                SegmentedPicker(
                    listOf("light" to tr("☀️ 淺色"), "dark" to tr("🌙 深色")),
                    if (opt.light) "light" else "dark", theme
                ) { change(opt.copy(light = it == "light")) }
                ToggleRow(tr("顯示上下班時間"), tr("關掉就只有班別名稱"), opt.showTime, theme) { change(opt.copy(showTime = it)) }
                ToggleRow(tr("顯示國定假日"), tr("沒排班的國定假日寫上名稱"), opt.showHoliday, theme) { change(opt.copy(showHoliday = it)) }
                OutlinedTextField(
                    value = opt.name,
                    onValueChange = { v -> change(opt.copy(name = v.filter { !it.isISOControl() }.take(12))) },
                    label = { Text(tr("圖上的名字（可以不填）"), fontSize = 11.sp) },
                    singleLine = true,
                    textStyle = TextStyle(fontSize = 14.sp, color = theme.textMain),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = theme.accent, unfocusedBorderColor = theme.borderColor,
                        focusedLabelColor = theme.accentText, unfocusedLabelColor = theme.textMuted, cursorColor = theme.accentText
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                Text(tr("圖上只有日期、班別、時間與國定假日；備註、附件、鬧鐘與 Google 行程都不會出現。"), fontSize = 10.sp, color = theme.textMuted)
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
                if (ShareSchedule.gallerySupported && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) WebButton(
                    tr("存到相簿"), theme, modifier = Modifier.weight(1f), filled = false, icon = Tabler.Download, fontSize = 14.sp, radius = 50.dp, vertical = 13.dp, enabled = !busy
                ) {
                    act {
                        ShareSchedule.saveToGallery(context, it, ym)
                        AppToast.show(tr("✅ 已存到相簿"))
                    }
                }
                WebButton(
                    tr("分享"), theme, modifier = Modifier.weight(1f), icon = Tabler.Send, fontSize = 14.sp, radius = 50.dp, vertical = 13.dp, enabled = !busy
                ) { act { ShareSchedule.share(context, it, ym) } }
            }
        }
    )
}
