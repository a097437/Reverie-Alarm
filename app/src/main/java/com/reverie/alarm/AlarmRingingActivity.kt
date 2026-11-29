package com.reverie.alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter

// ============================================================================
// 全螢幕響鈴畫面（對應網頁版的「強效鬧鐘響鈴視窗」）
// 畫面本身不播聲音，聲音由 AlarmRingService 負責；按鈕只是通知服務貪睡或關閉
// ============================================================================
class AlarmRingingActivity : ComponentActivity() {

    private val closeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // 剛按關閉、正要播日報：這個廣播是「鈴聲停了」，不能把日報也關掉
            if (!afterDismiss) finishAndRemoveTask()
        }
    }

    /** 鬧鐘已經關掉（等著播日報，或正在播） */
    private var afterDismiss = false
    private var prefs: Deferred<AppPreferences>? = null

    companion object {
        private const val EXTRA_PREVIEW = "briefing_preview"
        private const val EXTRA_VOICE = "briefing_voice"
        private const val STATE_AFTER = "after_dismiss"

        /** 設定裡的「預覽日報」；有鬧鐘在響時不開 */
        fun preview(context: Context, voice: Boolean) {
            if (AlarmRingService.ringingKey != null) return
            context.startActivity(
                Intent(context, AlarmRingingActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(EXTRA_PREVIEW, true).putExtra(EXTRA_VOICE, voice)
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        I18n.ensure(applicationContext)
        wakeScreen()

        ContextCompat.registerReceiver(
            this, closeReceiver,
            IntentFilter(AlarmRingService.ACTION_CLOSE_UI),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        // 響鈴時按返回鍵不會誤關（必須按貪睡或關閉）；看日報時可以直接返回
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (afterDismiss) finishAndRemoveTask() }
        })

        // 鬧鐘已經關掉之後畫面被系統重建：不能再跳一次響鈴畫面
        if (savedInstanceState?.getBoolean(STATE_AFTER) == true) {
            afterDismiss = true
            finishAndRemoveTask()
            return
        }
        showSpec(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_AFTER, afterDismiss)
        super.onSaveInstanceState(outState)
    }

    override fun onStop() {
        super.onStop()
        // 看日報時關螢幕或離開 → 停止播報
        if (afterDismiss && !isChangingConfigurations) finishAndRemoveTask()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        showSpec(intent)
    }

    private fun showSpec(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_PREVIEW, false) == true) {
            showBriefing(intent.getBooleanExtra(EXTRA_VOICE, true))
            return
        }
        afterDismiss = false
        val spec = AlarmEngine.specFromJson(intent?.getStringExtra(AlarmEngine.EXTRA_SPEC_JSON))
        if (spec == null) {
            finish()
            return
        }
        // 趁響鈴時先更新天氣、讀好設定，關掉鬧鐘時日報馬上就有新的資料
        prefs = lifecycleScope.async { runCatching { EveningGuard.currentPrefs(applicationContext) }.getOrDefault(AppPreferences()) }
        lifecycleScope.launch {
            if (!shouldBrief(prefs?.await()?.briefingMode ?: "off", spec.stage)) return@launch
            WeatherRepo.load(applicationContext)
            WeatherRepo.refresh(applicationContext)
        }
        setContent {
            // 換成另一個鬧鐘時要重新開始，不能沿用上一個「已經滑走」的狀態
            androidx.compose.runtime.key(spec.key, spec.triggerLocal) {
                RingingScreen(
                    spec = spec,
                    onSnooze = { if (send(AlarmRingService.ACTION_SNOOZE)) finishAndRemoveTask() },
                    onDismiss = { dismissThenBrief(spec) }
                )
            }
        }
    }

    /** 關掉鬧鐘（鈴聲立刻停），設定有開就接著播今日氣溫日報，否則關掉畫面 */
    private fun dismissThenBrief(spec: AlarmSpec) {
        afterDismiss = true
        send(AlarmRingService.ACTION_DISMISS)
        lifecycleScope.launch {
            val p = withTimeoutOrNull(800) { prefs?.await() }
            WeatherRepo.load(applicationContext)
            // 等設定的這一下子又有鬧鐘響了：畫面已經換成新的鬧鐘，不要動它
            if (!afterDismiss) return@launch
            if (p != null && shouldBrief(p.briefingMode, spec.stage) && WeatherRepo.place != null) showBriefing(p.briefingVoice)
            else finishAndRemoveTask()
        }
    }

    private fun showBriefing(voice: Boolean) {
        afterDismiss = true
        setContent { BriefingScreen(voice) { finishAndRemoveTask() } }
    }

    /** 通知服務貪睡／關閉。畫面由這裡直接關，不只靠服務的廣播（漏接時畫面會留著關不掉） */
    private fun send(action: String): Boolean = runCatching { AlarmRingService.sendAction(this, action) }.onFailure {
        AppLog.w("Ring", "通知響鈴服務失敗", it)
        if (action == AlarmRingService.ACTION_DISMISS) stopService(Intent(this, AlarmRingService::class.java))
    }.isSuccess

    private fun wakeScreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        // 不強制解鎖：在鎖屏上就能直接貪睡或關閉
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(closeReceiver) }
        super.onDestroy()
    }
}
