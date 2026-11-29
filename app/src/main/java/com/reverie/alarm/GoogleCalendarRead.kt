package com.reverie.alarm

import android.Manifest
import android.accounts.Account
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

// ============================================================================
// 把 Google 日曆的行程顯示在班表上（只讀：Google → App）
//
//   - 讀手機系統日曆裡「登入的 Google 帳號」的行程；不寫回、不存檔、不上傳、不會出現在公開班表
//   - App 自己同步過去的班（有自己帳號標記的）不顯示，免得和班表重複
//   - 手機的日曆資料一有變動就自動更新
// ============================================================================

/** 一筆 Google 行程（重複行程已展開成每一次） */
data class GCalItem(
    val eventId: Long, val title: String, val location: String, val calendarName: String, val color: Int,
    val allDay: Boolean, val beginMs: Long, val endMs: Long,
    /** 當地時間；整天行程是日期的午夜 */
    val start: LocalDateTime, val end: LocalDateTime
) {
    /** 整天，或長達一天以上：放在「全天」列 */
    val spansDays: Boolean get() = allDay || ChronoUnit.HOURS.between(start, end) >= 24
}

/** 可以選擇要不要顯示的日曆 */
data class GCalSource(val id: Long, val name: String, val color: Int, val on: Boolean)

fun gcalItem(
    eventId: Long, title: String, location: String, calendarName: String, color: Int,
    allDay: Boolean, beginMs: Long, endMs: Long, zone: ZoneId
): GCalItem {
    // 整天的行程存的是 UTC 的午夜，用當地時區換算會差一天
    val z = if (allDay) ZoneOffset.UTC else zone
    val s = LocalDateTime.ofInstant(Instant.ofEpochMilli(beginMs), z)
    val e = LocalDateTime.ofInstant(Instant.ofEpochMilli(maxOf(endMs, beginMs)), z)
    return GCalItem(eventId, title, location, calendarName, color, allDay, beginMs, endMs, s, e)
}

/** 要列在哪幾天：跨夜但不到一天的只列開始那天（和 Google 日曆一樣） */
fun gcalDays(item: GCalItem): List<LocalDate> {
    val first = item.start.toLocalDate()
    if (!item.spansDays) return listOf(first)
    // 結束時間不含：到隔天 0:00 為止的不算隔天
    val last = item.end.minusNanos(1).toLocalDate().coerceAtLeast(first)
    return (0..ChronoUnit.DAYS.between(first, last).coerceAtMost(400)).map { first.plusDays(it) }
}

/** 在某一天的時間軸上佔哪一段（分鐘）；那天沒有就回傳 null */
fun gcalPiece(item: GCalItem, date: LocalDate): Pair<Int, Int>? {
    if (item.spansDays) return null
    val day = date.atStartOfDay()
    val s = ChronoUnit.MINUTES.between(day, item.start).toInt()
    val e = maxOf(ChronoUnit.MINUTES.between(day, item.end).toInt(), s + 1)
    if (s >= 24 * 60 || e <= 0) return null
    return s.coerceAtLeast(0) to e.coerceAtMost(24 * 60)
}

/** 日期 → 那天的行程（全天的排前面，再依時間） */
fun gcalByDate(items: List<GCalItem>): Map<LocalDate, List<GCalItem>> {
    val map = HashMap<LocalDate, MutableList<GCalItem>>()
    items.sortedWith(compareBy({ !it.spansDays }, { it.start }, { it.title }))
        .forEach { i -> gcalDays(i).forEach { d -> map.getOrPut(d) { mutableListOf() } += i } }
    return map
}

object GoogleCalendarRead {
    private const val PREFS = "reverie_gcal"
    private const val GOOGLE = "com.google"
    /** App 開著時多久向 Google 要一次最新行程 */
    const val PULL_EVERY_MS = 60_000L
    private const val PULL_MIN_GAP_MS = 10_000L

    /** 日期 → 行程（沒登入、沒權限、關閉時是空的） */
    var byDate by mutableStateOf<Map<LocalDate, List<GCalItem>>>(emptyMap())
        private set
    /** 選項改了、或要求重新讀取 */
    var version by mutableIntStateOf(0)
        private set
    private var lastPull = 0L

    fun reload() { version++ }

    fun granted(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    private fun sp(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = sp(context).getBoolean("show", true)
    fun setEnabled(context: Context, on: Boolean) { sp(context).edit().putBoolean("show", on).apply(); reload() }

    fun setSource(context: Context, id: Long, on: Boolean) {
        val choice = HashSet(sp(context).getStringSet("show_cal", null).orEmpty())
        choice.removeAll(setOf("$id:1", "$id:0"))
        choice += if (on) "$id:1" else "$id:0"
        sp(context).edit().putStringSet("show_cal", choice).apply()
        reload()
    }

    /** 這個帳號有同步到手機的日曆。預設顯示自己的和共用可編輯的；訂閱的（例如節日）預設不顯示 */
    suspend fun sources(context: Context, email: String): List<GCalSource> = withContext(Dispatchers.IO) { sourcesNow(context, email) }

    private fun sourcesNow(context: Context, email: String): List<GCalSource> {
        val choice = sp(context).getStringSet("show_cal", null).orEmpty()
        val out = mutableListOf<Pair<Boolean, GCalSource>>()
        context.contentResolver.query(
            Calendars.CONTENT_URI,
            arrayOf(Calendars._ID, Calendars.CALENDAR_DISPLAY_NAME, Calendars.CALENDAR_COLOR, Calendars.VISIBLE, Calendars.CALENDAR_ACCESS_LEVEL, Calendars.IS_PRIMARY),
            "${Calendars.ACCOUNT_TYPE}=? AND ${Calendars.ACCOUNT_NAME}=? COLLATE NOCASE AND ${Calendars.SYNC_EVENTS}=1",
            arrayOf(GOOGLE, email), null
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val on = when {
                    "$id:1" in choice -> true
                    "$id:0" in choice -> false
                    else -> c.getInt(3) == 1 && c.getInt(4) >= Calendars.CAL_ACCESS_CONTRIBUTOR
                }
                out += (c.getInt(5) == 1) to GCalSource(id, c.getString(1).orEmpty(), c.getInt(2), on)
            }
        }
        return out.sortedByDescending { it.first }.map { it.second }
    }

    /** 重新讀取某一年（前後多讀一點，跨年滑動時也看得到） */
    suspend fun load(context: Context, user: CloudUser?, year: Int) {
        if (user == null || !granted(context) || !enabled(context)) { byDate = emptyMap(); return }
        val map = withContext(Dispatchers.IO) { gcalByDate(query(context, user, LocalDate.of(year - 1, 12, 1), LocalDate.of(year + 1, 3, 1))) }
        // 大多數時候沒有變：在背景比對，不讓月曆白白重畫
        val old = byDate
        if (withContext(Dispatchers.Default) { map != old }) byDate = map
    }

    private fun query(context: Context, user: CloudUser, from: LocalDate, to: LocalDate): List<GCalItem> {
        val sources = sourcesNow(context, user.email).filter { it.on }.associateBy { it.id }
        if (sources.isEmpty()) return emptyList()
        val zone = ZoneId.systemDefault()
        val tag = calOwnerTag(user.uid)
        val uri = Instances.CONTENT_URI.buildUpon().also {
            ContentUris.appendId(it, from.atStartOfDay(zone).toInstant().toEpochMilli())
            ContentUris.appendId(it, to.atStartOfDay(zone).toInstant().toEpochMilli())
        }.build()
        val out = mutableListOf<GCalItem>()
        context.contentResolver.query(
            uri,
            arrayOf(
                Instances.EVENT_ID, Instances.CALENDAR_ID, Instances.TITLE, Instances.EVENT_LOCATION, Instances.DISPLAY_COLOR,
                Instances.ALL_DAY, Instances.BEGIN, Instances.END, Instances.DESCRIPTION, Instances.STATUS, Instances.SELF_ATTENDEE_STATUS
            ),
            "${Instances.CALENDAR_ID} IN (${sources.keys.joinToString(",")})", null, "${Instances.BEGIN} ASC"
        )?.use { c ->
            while (c.moveToNext()) {
                val src = sources[c.getLong(1)] ?: continue
                // 已取消的、自己回覆不參加的
                if (!c.isNull(9) && c.getInt(9) == Events.STATUS_CANCELED) continue
                if (c.getInt(10) == CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED) continue
                // App 自己同步過去的班
                if (calKeyOf(c.getString(8), tag) != null) continue
                out += gcalItem(
                    c.getLong(0), c.getString(2)?.trim().orEmpty(), c.getString(3)?.trim().orEmpty(), src.name,
                    if (c.isNull(4)) src.color else c.getInt(4), c.getInt(5) == 1, c.getLong(6), c.getLong(7), zone
                )
            }
        }
        return out
    }

    /** 請手機向 Google 抓最新的行程；自動呼叫時有最短間隔，並尊重使用者的同步設定 */
    fun pull(email: String, manual: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!manual && now - lastPull < PULL_MIN_GAP_MS) return
        lastPull = now
        runCatching {
            ContentResolver.requestSync(Account(email, GOOGLE), CalendarContract.AUTHORITY, Bundle().apply {
                if (manual) {
                    putBoolean(ContentResolver.SYNC_EXTRAS_MANUAL, true)
                    putBoolean(ContentResolver.SYNC_EXTRAS_EXPEDITED, true)
                }
            })
        }.onFailure { AppLog.w("GCal", "要求更新 Google 日曆失敗", it) }
    }

    /** 到 Google 日曆打開這筆行程 */
    fun open(context: Context, item: GCalItem) {
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, ContentUris.withAppendedId(Events.CONTENT_URI, item.eventId))
                    .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, item.beginMs)
                    .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, item.endMs)
            )
        }.onFailure { AppToast.show(tr("找不到可以開啟行程的日曆 App")) }
    }
}

/** 放在主畫面：登入、權限、年份或手機日曆有變動時重新讀取 */
@Composable
fun GoogleCalendarReadEffect(user: CloudUser?, yearMonth: () -> YearMonth) {
    val context = LocalContext.current.applicationContext
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    var changed by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycle, user?.email, GoogleCalendarRead.version) {
        var registered = false
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { changed++ }
        }
        val ob = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME && user != null) {
                changed++
                if (GoogleCalendarRead.granted(context)) {
                    if (!registered) registered = runCatching {
                        context.contentResolver.registerContentObserver(CalendarContract.CONTENT_URI, true, observer)
                    }.isSuccess
                }
            }
        }
        lifecycle.addObserver(ob)
        onDispose {
            lifecycle.removeObserver(ob)
            if (registered) context.contentResolver.unregisterContentObserver(observer)
        }
    }
    // Google 不一定會馬上把修改、刪除推到手機：畫面開著時主動問，回到 App 時也立刻問一次；離開 App 就停
    LaunchedEffect(lifecycle, user?.email) {
        val email = user?.email ?: return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                if (GoogleCalendarRead.granted(context) && GoogleCalendarRead.enabled(context)) GoogleCalendarRead.pull(email)
                delay(GoogleCalendarRead.PULL_EVERY_MS)
            }
        }
    }
    // 只有跨年才重新讀；換月時不會讓主畫面跟著重組
    val year by remember { derivedStateOf { yearMonth().year } }
    LaunchedEffect(user, year, changed, GoogleCalendarRead.version) {
        delay(250) // 同步時會連續通知很多次，等它停
        try {
            GoogleCalendarRead.load(context, user, year)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.w("GCal", "讀取 Google 行程失敗", e)
        }
    }
}

private val HHMM = DateTimeFormatter.ofPattern("HH:mm")
private val MDHM = DateTimeFormatter.ofPattern("M/d HH:mm")

fun gcalTitle(item: GCalItem): String = item.title.ifEmpty { tr("無標題") }

fun gcalTimeText(item: GCalItem): String = when {
    item.allDay -> tr("全天")
    item.spansDays -> "${item.start.format(MDHM)}–${item.end.format(MDHM)}"
    item.end == item.start -> item.start.format(HHMM)
    item.end.toLocalDate() != item.start.toLocalDate() && item.end.toLocalTime() != LocalTime.MIDNIGHT ->
        tr("{0}–隔日 {1}", item.start.format(HHMM), item.end.format(HHMM))
    else -> "${item.start.format(HHMM)}–${item.end.format(HHMM)}"
}

/** 當日摘要卡裡的 Google 行程清單；點一下到 Google 日曆打開 */
@Composable
fun GoogleDayList(items: List<GCalItem>, theme: ThemePalette) {
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Tabler.CalendarMonth, contentDescription = null, tint = theme.textMuted, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(4.dp))
            Text(tr("Google 行程（{0}）", items.size), color = theme.textMain.copy(alpha = 0.85f), fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
        items.forEach { item ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(theme.bgElevated)
                    .border(1.dp, theme.borderColor, RoundedCornerShape(18.dp))
                    .clickable { GoogleCalendarRead.open(context, item) }
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            ) {
                Box(Modifier.width(4.dp).height(32.dp).clip(RoundedCornerShape(2.dp)).background(Color(item.color).copy(alpha = 1f)))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(gcalTitle(item), color = theme.textMain, fontSize = 13.sp, fontWeight = FontWeight.ExtraBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(
                        listOf(gcalTimeText(item), item.location, item.calendarName).filter { it.isNotEmpty() }.joinToString(" · "),
                        color = theme.textMuted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                }
                Icon(Tabler.ChevronRight, contentDescription = tr("在 Google 日曆開啟"), tint = theme.textMuted, modifier = Modifier.size(16.dp))
            }
        }
    }
}
