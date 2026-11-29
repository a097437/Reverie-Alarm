package com.reverie.alarm

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.random.Random

// ============================================================================
// 清醒確認：關掉起床鬧鐘之後，確認你真的醒了
//   1. 關掉起床鬧鐘 → 馬上排好「再響一次」（關掉後 N 分鐘＋2 分鐘），和一般鬧鐘一樣準時、重開機也在
//   2. N 分鐘後跳通知「你醒了嗎？」，2 分鐘內按「我醒了」就取消
//   3. 沒按就用同一個鈴聲再響（不能貪睡），關掉後再確認一次，最多 3 輪
// 「再響一次」先排好，通知只是取消它的機會：通知沒跳出來也一定會響，不會變成沒人叫
// 出門倒數鬧鐘被關掉＝你已經起來了，還沒做的確認就取消
// ============================================================================
object WakeCheck {
    const val PREFIX = "wakecheck:"
    const val MAX_ROUNDS = 3
    /** 通知跳出來之後，多久沒按就再響 */
    const val CONFIRM_SECONDS = 120L
    /** 設定可以選的分鐘數（0＝關閉） */
    val MINUTES = listOf(0, 3, 5, 10)

    private const val CHANNEL = "reverie_wake_check_v1"
    private const val NOTIFY_ID = 7601
    private const val ACTION_ASK = "com.reverie.alarm.wake.ASK"
    private const val ACTION_AWAKE = "com.reverie.alarm.wake.AWAKE"
    private val HMS: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

    // ------------------------------------------------------------------ 規則（不碰系統，方便測試）

    /** 關掉 [spec] 之後要不要確認：回傳「沒按就再響」的鬧鐘，不用確認是 null */
    fun next(spec: AlarmSpec, now: LocalDateTime): AlarmSpec? {
        if (spec.stage != AlarmStage.WAKE.name || spec.wakeCheckMin <= 0 || spec.checkRound >= MAX_ROUNDS) return null
        if (spec.key.startsWith("preview-")) return null // 試響
        return spec.copy(
            key = PREFIX + spec.baseKey,
            triggerLocal = now.withNano(0).plusMinutes(spec.wakeCheckMin.toLong()).plusSeconds(CONFIRM_SECONDS).toString(),
            snoozeUsed = spec.maxSnooze, // 再響的這次不能貪睡
            checkRound = spec.checkRound + 1
        )
    }

    /** 這個「再響」的鬧鐘，要在什麼時候先問「你醒了嗎？」 */
    fun askAt(check: AlarmSpec): LocalDateTime = check.triggerDateTime().minusSeconds(CONFIRM_SECONDS)

    /** 關掉這個鬧鐘時，還沒做的確認要不要取消：起床或出門的鬧鐘才算（試響、測試、計時不算） */
    fun supersedes(spec: AlarmSpec): Boolean =
        !spec.key.startsWith("preview-") && (spec.stage == AlarmStage.WAKE.name || spec.stage == AlarmStage.LEAVE.name)

    // ------------------------------------------------------------------ 流程

    /** 使用者關掉了 [spec] */
    fun onDismissed(context: Context, spec: AlarmSpec) {
        if (supersedes(spec)) cancelAll(context)
        val check = next(spec, LocalDateTime.now()) ?: return
        AlarmEngine.schedule(context, check)
        scheduleAsk(context, check)
        AppLog.i("Wake", "清醒確認第 ${check.checkRound} 輪：${askAt(check)} 問，沒按 ${check.triggerLocal} 再響")
    }

    /** 開機、更新後：還沒問的重新排好（「再響一次」由 AlarmEngine 重新排程） */
    fun restore(context: Context) {
        val check = pending(context) ?: return
        val now = LocalDateTime.now()
        if (!check.triggerDateTime().isAfter(now)) return
        if (askAt(check).isAfter(now)) scheduleAsk(context, check) else ask(context)
    }

    /** 再響的鬧鐘開始響了：通知收掉 */
    fun onRinging(context: Context, spec: AlarmSpec) {
        if (spec.isWakeCheck) cancelNotice(context)
    }

    private fun pending(context: Context): AlarmSpec? =
        AlarmEngine.allSpecs(context).filter { it.isWakeCheck }.minByOrNull { it.triggerLocal }

    private fun cancelAll(context: Context) {
        AlarmEngine.allSpecs(context).filter { it.isWakeCheck }.forEach { AlarmEngine.cancel(context, it.key) }
        AlarmEngine.alarmManager(context).cancel(broadcast(context, ACTION_ASK, 7610))
        cancelNotice(context)
    }

    private fun awake(context: Context) {
        val check = pending(context)
        cancelAll(context)
        if (check == null) return
        AppLog.i("Wake", "清醒確認：按了「我醒了」")
        Toast.makeText(context, tr("早安，今天也順利"), Toast.LENGTH_SHORT).show()
    }

    private fun scheduleAsk(context: Context, check: AlarmSpec) {
        val am = AlarmEngine.alarmManager(context)
        val pi = broadcast(context, ACTION_ASK, 7610)
        val millis = askAt(check).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        try {
            if (AlarmEngine.canScheduleExact(context)) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, millis, pi)
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, millis, pi)
        } catch (e: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, millis, pi)
        }
    }

    // ------------------------------------------------------------------ 通知

    private fun broadcast(context: Context, action: String, code: Int): PendingIntent =
        PendingIntent.getBroadcast(
            context, code, Intent(context, WakeCheckReceiver::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun ensureChannel(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL) != null) return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, tr("清醒確認"), NotificationManager.IMPORTANCE_HIGH).apply {
                description = tr("關掉起床鬧鐘後，確認你真的醒了")
                // 用鬧鐘音量、算鬧鐘類：靜音或勿擾（允許鬧鐘）時也聽得到
                setSound(
                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 400, 250, 400)
                lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            }
        )
    }

    /** 問「你醒了嗎？」；點通知或按鈕都算醒了 */
    @SuppressLint("MissingPermission") // 沒有通知權限就不問，時間到直接再響
    private fun ask(context: Context) {
        val check = pending(context) ?: return
        if (!check.triggerDateTime().isAfter(LocalDateTime.now())) return
        ensureChannel(context)
        val awake = broadcast(context, ACTION_AWAKE, 7611)
        val text = tr("沒按「我醒了」，{0} 會再響", check.triggerDateTime().format(HMS))
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(tr("你醒了嗎？"))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setWhen(check.triggerMillis())
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
            .setOngoing(true)
            .setTimeoutAfter((check.triggerMillis() - System.currentTimeMillis()).coerceAtLeast(1_000L))
            .setContentIntent(awake)
            .addAction(0, tr("我醒了"), awake)
            .build()
        runCatching {
            val nm = NotificationManagerCompat.from(context)
            if (nm.areNotificationsEnabled()) nm.notify(NOTIFY_ID, n)
            else AppLog.w("Wake", "沒有通知權限，時間到會直接再響")
        }.onFailure { AppLog.w("Wake", "清醒確認通知顯示失敗", it) }
    }

    private fun cancelNotice(context: Context) {
        runCatching { NotificationManagerCompat.from(context).cancel(NOTIFY_ID) }
    }

    internal fun handle(context: Context, action: String?) {
        when (action) {
            ACTION_ASK -> ask(context)
            ACTION_AWAKE -> awake(context)
        }
    }
}

class WakeCheckReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        I18n.ensure(app)
        runCatching { WakeCheck.handle(app, intent.action) }
            .onFailure { AppLog.w("Wake", "清醒確認處理失敗：${intent.action}", it) }
    }
}

// ============================================================================
// 解題關鬧鐘：往上滑之後要答對才會停（預設關閉；只用在起床鬧鐘）
// ============================================================================

/** 一題算術：[text] 是題目、[answer] 是答案（一定是正整數，最多三位數） */
data class WakeProblem(val text: String, val answer: Int)

/** @param level 1＝簡單（兩位數相加）、2＝進階（先乘後加） */
fun wakeProblem(level: Int, random: Random = Random.Default): WakeProblem =
    if (level >= 2) {
        val a = random.nextInt(12, 20)
        val b = random.nextInt(3, 10)
        val c = random.nextInt(11, 50)
        WakeProblem("$a × $b + $c", a * b + c)
    } else {
        val a = random.nextInt(12, 50)
        val b = random.nextInt(12, 50)
        WakeProblem("$a + $b", a + b)
    }
