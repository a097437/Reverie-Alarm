package com.reverie.alarm

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.pow
import kotlin.math.roundToInt

// ============================================================================
// 起床燈：起床鬧鐘響之前，手電筒從最暗慢慢變到最亮
//   - 只排「下一個」起床鬧鐘的開燈時間（Android 每個 App 的系統鬧鐘有數量上限），響過或改過再排下一個
//   - 漸亮由前景服務負責（螢幕關著也會跑）；鬧鐘響的時候維持最亮，貪睡或關掉鬧鐘就關燈
//   - 使用者自己關掉手電筒、開相機、或本來就開著手電筒 → 這一次不再動它
//   - 手電筒不能調亮度的手機（Android 13 以下或硬體不支援）：不漸亮，響鈴時直接開燈
// 開關手電筒不需要相機權限；App 被結束時系統會自己關燈，不會忘了關
// ============================================================================

/** 漸亮到第幾段：人眼對暗處敏感，所以一開始變很慢、後面變快 */
fun sunriseLevel(fraction: Float, max: Int): Int =
    if (max <= 1) 1 else 1 + ((max - 1) * fraction.coerceIn(0f, 1f).toDouble().pow(2.2)).roundToInt()

/** 手電筒：只有這裡會開關它 */
object Torch {
    class Info(val id: String, val maxLevel: Int)

    private val main = Handler(Looper.getMainLooper())
    private var cached: Info? = null
    private var looked = false

    /** 現在是不是我們開著的 */
    @Volatile var lit = false
        private set
    private var level = 0
    /** 系統回報過「已經亮了」：之後變暗才算是別人關的 */
    private var seenOn = false
    private var callback: CameraManager.TorchCallback? = null
    /** 別人（系統的手電筒按鈕、相機）把燈關了 */
    private var onTakenAway: (() -> Unit)? = null

    private fun manager(context: Context) = context.applicationContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    /** 這支手機的手電筒；沒有是 null */
    @Synchronized
    fun info(context: Context): Info? {
        if (looked) return cached
        looked = true
        cached = runCatching {
            val m = manager(context)
            m.cameraIdList.map { it to m.getCameraCharacteristics(it) }
                .filter { (_, c) -> c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
                // 後鏡頭的優先；沒有才用前鏡頭的
                .sortedByDescending { (_, c) -> c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
                .firstOrNull()
                ?.let { (id, c) -> Info(id, if (Build.VERSION.SDK_INT >= 33) c.get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL) ?: 1 else 1) }
        }.onFailure {
            looked = false // 相機服務暫時連不上：下次再試
            AppLog.w("Light", "查詢手電筒失敗", it)
        }.getOrNull()
        return cached
    }

    fun canDim(context: Context): Boolean = (info(context)?.maxLevel ?: 0) > 1

    /**
     * 開始接管手電筒：先確認沒有人在用。[ready] 帶「可不可以用」回來一次；
     * 之後被別人關掉時呼叫 [takenAway]。都在主執行緒
     */
    fun begin(context: Context, takenAway: () -> Unit, ready: (Boolean) -> Unit) {
        val t = info(context) ?: return ready(false)
        release(context)
        onTakenAway = takenAway
        var first = true
        val cb = object : CameraManager.TorchCallback() {
            override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                if (cameraId != t.id || callback !== this) return
                if (first) {
                    first = false
                    ready(!enabled) // 本來就開著：使用者正在用，不動它
                    return
                }
                if (enabled) seenOn = true
                else if (lit && seenOn) lost()
            }

            override fun onTorchModeUnavailable(cameraId: String) {
                if (cameraId != t.id || callback !== this) return
                if (first) {
                    first = false
                    ready(false)
                } else if (lit) lost()
            }
        }
        callback = cb
        runCatching { manager(context).registerTorchCallback(cb, main) }.onFailure {
            callback = null
            ready(false)
        }
    }

    private fun lost() {
        lit = false
        seenOn = false
        level = 0
        onTakenAway?.invoke()
    }

    /** 設定亮度（1..maxLevel）；不能調亮度的手機就是全亮 */
    fun set(context: Context, value: Int): Boolean {
        val t = info(context) ?: return false
        val v = value.coerceIn(1, t.maxLevel.coerceAtLeast(1))
        if (lit && v == level) return true
        return runCatching {
            if (Build.VERSION.SDK_INT >= 33 && t.maxLevel > 1) manager(context).turnOnTorchWithStrengthLevel(t.id, v)
            else manager(context).setTorchMode(t.id, true)
            lit = true
            level = v
        }.onFailure { AppLog.w("Light", "開手電筒失敗（可能相機正在使用）", it) }.isSuccess
    }

    /** 關燈並放手（不是我們開的就不動） */
    fun release(context: Context) {
        val wasLit = lit
        lit = false
        seenOn = false
        level = 0
        onTakenAway = null
        callback?.let { runCatching { manager(context).unregisterTorchCallback(it) } }
        callback = null
        if (wasLit) info(context)?.let { t -> runCatching { manager(context).setTorchMode(t.id, false) } }
    }
}

object SunriseLight {
    /** 設定可以選的分鐘數（0＝關閉） */
    val MINUTES = listOf(0, 5, 10, 15)

    private const val ACTION_BEGIN = "com.reverie.alarm.light.BEGIN"
    private const val CODE = 7701

    /** 這些鬧鐘的燈，使用者這一次自己關過：響鈴時也不要再開 */
    private val refused = java.util.Collections.synchronizedSet(HashSet<String>())

    // ------------------------------------------------------------------ 規則（不碰系統，方便測試）

    private fun AlarmSpec.hasSunrise() = stage == AlarmStage.WAKE.name && sunriseMin > 0

    /** 開始漸亮的時間（毫秒） */
    fun startMillis(spec: AlarmSpec): Long = spec.triggerMillis() - spec.sunriseMin * 60_000L

    /** 下一個要漸亮的起床鬧鐘：貪睡和清醒確認的再響不算；開燈時間已經過了的不算 */
    fun nextOf(specs: List<AlarmSpec>, nowMillis: Long): AlarmSpec? =
        specs.filter { it.hasSunrise() && !it.isSnoozeEntry && !it.isWakeCheck }
            .filter { s -> runCatching { startMillis(s) > nowMillis }.getOrDefault(false) }
            .minByOrNull { startMillis(it) }

    // ------------------------------------------------------------------ 排程

    private fun pending(context: Context, key: String): PendingIntent =
        PendingIntent.getBroadcast(
            context, CODE,
            Intent(context, SunriseReceiver::class.java).setAction(ACTION_BEGIN).putExtra(AlarmEngine.EXTRA_KEY, key),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    /** 排好下一次漸亮；鬧鐘清單改變、響過、開機後都要呼叫 */
    fun scheduleNext(context: Context) {
        val am = AlarmEngine.alarmManager(context)
        val next = nextOf(AlarmEngine.allSpecs(context), System.currentTimeMillis())
        if (next == null || !Torch.canDim(context)) {
            am.cancel(pending(context, ""))
            return
        }
        val pi = pending(context, next.key)
        val at = startMillis(next)
        try {
            if (AlarmEngine.canScheduleExact(context)) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        } catch (e: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        }
    }

    internal fun onTime(context: Context, key: String?) {
        val spec = key?.let { AlarmEngine.getSpec(context, it) }
        val now = System.currentTimeMillis()
        // 鬧鐘已經被刪掉、關掉或改時間：不開燈
        if (spec != null && spec.hasSunrise() && now >= startMillis(spec) - 90_000L && now < spec.triggerMillis()) {
            refused.remove(spec.baseKey)
            runCatching { SunriseService.start(context, spec) }.onFailure { AppLog.w("Light", "無法開始漸亮", it) }
        }
        scheduleNext(context)
    }

    // ------------------------------------------------------------------ 響鈴

    /** 燈現在歸響鈴管（響鈴停了要關）；漸亮中的燈歸 SunriseService 管 */
    private var ringOwnsLight = false

    /** 鬧鐘開始響：起床鬧鐘維持最亮；別的鬧鐘（計時、獨立鬧鐘）不動正在漸亮的燈 */
    fun onRinging(context: Context, spec: AlarmSpec) {
        if (!spec.hasSunrise()) {
            if (ringOwnsLight) Torch.release(context)
            ringOwnsLight = false
            return
        }
        // 這個鬧鐘的燈被關過：不開，也不動別的起床鬧鐘正在漸亮的燈
        if (spec.baseKey in refused || Torch.info(context) == null) {
            if (ringOwnsLight) Torch.release(context)
            ringOwnsLight = false
            return
        }
        SunriseService.handover()
        ringOwnsLight = true
        when {
            Torch.lit -> Torch.set(context, Int.MAX_VALUE)
            else -> Torch.begin(context, takenAway = { refuse(spec) }) { free ->
                // 回來的時候可能已經關掉鬧鐘了
                if (free && ringOwnsLight && AlarmRingService.ringingKey == spec.key) Torch.set(context, Int.MAX_VALUE)
            }
        }
    }

    /** 貪睡、關掉或自動停止：關燈 */
    fun onRingStopped(context: Context) {
        if (ringOwnsLight) Torch.release(context)
        ringOwnsLight = false
    }

    /** 設定裡的「試一次」：10 秒從最暗到最亮再關掉；手電筒正在用就回傳 false */
    suspend fun preview(context: Context): Boolean {
        if (AlarmRingService.ringingKey != null || SunriseService.active) return false
        try {
            val free = kotlinx.coroutines.suspendCancellableCoroutine<Boolean> { c ->
                Torch.begin(context, takenAway = { }) { if (c.isActive) c.resumeWith(Result.success(it)) }
            }
            if (!free) return false
            val max = Torch.info(context)?.maxLevel ?: 1
            for (i in 0..100) {
                // 途中鬧鐘響了，或被使用者關掉：馬上停
                if (AlarmRingService.ringingKey != null || (i > 5 && !Torch.lit)) return true
                Torch.set(context, sunriseLevel(i / 100f, max))
                kotlinx.coroutines.delay(100)
            }
            return true
        } finally {
            if (!ringOwnsLight && !SunriseService.active) Torch.release(context)
        }
    }

    /** 使用者關掉這次的燈（通知上的「關燈」、系統手電筒按鈕、開相機） */
    fun refuse(spec: AlarmSpec) {
        refused += spec.baseKey
        AppLog.i("Light", "這次起床的燈被關掉了，不再開")
    }
}

class SunriseReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        I18n.ensure(app)
        runCatching { SunriseLight.onTime(app, intent.getStringExtra(AlarmEngine.EXTRA_KEY)) }
            .onFailure { AppLog.w("Light", "起床燈排程處理失敗", it) }
    }
}

// ============================================================================
// 漸亮的前景服務：從開燈時間跑到鬧鐘響，交給響鈴服務
// ============================================================================
class SunriseService : Service() {

    companion object {
        private const val ACTION_START = "com.reverie.alarm.light.START"
        private const val ACTION_OFF = "com.reverie.alarm.light.OFF"
        private const val CHANNEL = "reverie_sunrise_v1"
        private const val NOTIFICATION_ID = 7702
        private const val TICK_MS = 1_000L
        /** 鬧鐘時間過了還沒響（例如被系統延後）最多再等這麼久 */
        private const val GRACE_MS = 60_000L

        @Volatile private var running: SunriseService? = null

        fun start(context: Context, spec: AlarmSpec) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, SunriseService::class.java).setAction(ACTION_START)
                    .putExtra(AlarmEngine.EXTRA_SPEC_JSON, AlarmEngine.specToJson(spec))
            )
        }

        /** 正在漸亮 */
        val active: Boolean get() = running != null

        /** 起床鬧鐘響了：服務結束，燈不關（交給響鈴）。還沒真的開始的不用停，它會自己發現鬧鐘在響 */
        fun handover() {
            running?.let {
                it.keepLight = true
                it.stopSelf()
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var spec: AlarmSpec? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var keepLight = false
    private var ticks = 0

    private val tick = object : Runnable {
        override fun run() {
            val s = spec ?: return
            val now = System.currentTimeMillis()
            val end = s.triggerMillis()
            // 漸亮途中鬧鐘被關掉、刪掉、改時間，或設定裡關掉起床燈 → 關燈（快響的那幾秒不檢查：響之前會先從清單移除）
            val latest = if (ticks++ % 5 == 0 && now < end - 5_000L) AlarmEngine.getSpec(applicationContext, s.key)?.takeIf { it.sunriseMin > 0 } else s
            if (latest?.triggerLocal != s.triggerLocal) {
                AppLog.i("Light", "鬧鐘或起床燈已取消、改時間，關燈")
                stopSelf()
                return
            }
            if (now > end + GRACE_MS) {
                AppLog.w("Light", "鬧鐘沒有響，關燈")
                stopSelf()
                return
            }
            val max = Torch.info(applicationContext)?.maxLevel ?: 1
            val start = SunriseLight.startMillis(s)
            if (!Torch.set(applicationContext, sunriseLevel((now - start).toFloat() / (end - start).coerceAtLeast(1L), max))) {
                SunriseLight.refuse(s)
                stopSelf()
                return
            }
            handler.postDelayed(this, TICK_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        I18n.ensure(applicationContext)
        when (intent?.action) {
            ACTION_START -> {
                val s = AlarmEngine.specFromJson(intent.getStringExtra(AlarmEngine.EXTRA_SPEC_JSON))
                // 前一個起床鬧鐘的漸亮還沒結束：不重來（燈會忽然變暗），後面那個響的時候直接最亮
                val current = spec
                if (current != null && System.currentTimeMillis() < current.triggerMillis()) return START_NOT_STICKY
                showNotification(s)
                // 已經有鬧鐘在響：不跟它搶
                if (s == null || AlarmRingService.ringingKey != null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startRamp(s)
            }
            ACTION_OFF -> {
                spec?.let { SunriseLight.refuse(it) }
                stopSelf()
            }
            else -> if (spec == null) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startRamp(s: AlarmSpec) {
        handler.removeCallbacksAndMessages(null)
        spec = s
        running = this
        keepLight = false
        ticks = 0
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock?.let { runCatching { it.release() } }
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ReverieAlarm:sunrise").apply {
            setReferenceCounted(false)
            acquire((s.triggerMillis() - System.currentTimeMillis()).coerceAtLeast(0L) + GRACE_MS + 10_000L)
        }
        Torch.begin(
            applicationContext,
            takenAway = {
                SunriseLight.refuse(s)
                stopSelf()
            }
        ) { free ->
            if (running !== this || spec !== s) return@begin
            if (!free) {
                AppLog.i("Light", "手電筒或相機正在使用，這次不漸亮")
                SunriseLight.refuse(s)
                stopSelf()
            } else {
                AppLog.i("Light", "開始漸亮：${s.sunriseMin} 分鐘後 ${s.triggerLocal} 響")
                handler.post(tick)
            }
        }
    }

    private fun showNotification(s: AlarmSpec?) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, tr("起床燈"), NotificationManager.IMPORTANCE_LOW).apply {
                    description = tr("起床前手電筒慢慢變亮")
                    setSound(null, null)
                }
            )
        }
        val time = s?.let { runCatching { it.triggerDateTime().format(DateTimeFormatter.ofPattern("HH:mm")) }.getOrNull() }.orEmpty()
        val off = PendingIntent.getService(
            this, 7703, Intent(this, SunriseService::class.java).setAction(ACTION_OFF),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(tr("起床燈漸亮中"))
            .setContentText(tr("{0} 起床；關燈不會影響鬧鐘", time))
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setSilent(true)
            .addAction(0, tr("關燈"), off)
            .build()
        // 鬧鐘 App 的背景服務類型（有精準鬧鐘權限才能用）
        if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
        else startForeground(NOTIFICATION_ID, n)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (running === this) running = null
        if (!keepLight) Torch.release(applicationContext)
        wakeLock?.let { runCatching { it.release() } }
        wakeLock = null
        super.onDestroy()
    }
}
