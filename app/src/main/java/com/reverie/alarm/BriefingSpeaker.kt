package com.reverie.alarm

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.Locale

// ============================================================================
// 用手機內建的語音念日報（不連網、不上傳任何資料給 App 以外的服務）
//   - 走「鬧鐘音量」：早上媒體音量常常是 0，剛剛的鬧鐘聽得到，日報就聽得到
//   - 一句一句念，index 是正在念的那一句（畫面跟著顯示字幕）
//   - 通話中不念；手機沒有中文語音時只顯示畫面
// ============================================================================
class BriefingSpeaker(context: Context) {

    enum class State { IDLE, PREPARING, SPEAKING, DONE, UNAVAILABLE }

    var state by mutableStateOf(State.IDLE)
        private set
    /** 正在念第幾句（-1 代表沒在念） */
    var index by mutableIntStateOf(-1)
        private set

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var tts: TextToSpeech? = null
    private var ready = false
    private var pending: List<String>? = null
    private var released = false
    /** 每次重念加 1：上一輪的回呼晚到時忽略 */
    private var round = 0

    private val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(attrs)
        .setOnAudioFocusChangeListener({ change -> if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) stop() }, main)
        .build()

    fun speak(lines: List<String>) {
        if (released || lines.isEmpty()) return
        if (audio.mode != AudioManager.MODE_NORMAL) { // 通話或來電中
            state = State.IDLE
            return
        }
        if (state == State.UNAVAILABLE) return
        stop()
        state = State.PREPARING
        pending = lines
        if (ready) start()
        else if (tts == null) tts = TextToSpeech(app) { status -> main.post { onInit(status) } }
        // 語音引擎沒有回應時不要一直卡在「準備中」
        val mine = round
        main.postDelayed({ if (!released && round == mine && state == State.PREPARING) fail("語音引擎沒有回應") }, 8_000)
    }

    private fun onInit(status: Int) {
        val t = tts
        if (released || t == null) return
        if (status != TextToSpeech.SUCCESS) return fail("語音引擎啟動失敗（$status）")
        val wanted = if (I18n.isEn) listOf(Locale.US, Locale.ENGLISH) else listOf(Locale.TAIWAN, Locale.CHINESE)
        val lang = wanted.firstOrNull { runCatching { t.setLanguage(it) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED) >= TextToSpeech.LANG_AVAILABLE }
            ?: return fail("沒有安裝對應語言的語音")
        t.setAudioAttributes(attrs)
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) = on(id) { i, _ -> state = State.SPEAKING; index = i }
            override fun onDone(id: String) = on(id) { i, last -> if (i == last) finish() }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String) = on(id) { _, _ -> fail("語音播放失敗") }
            override fun onError(id: String, code: Int) = on(id) { _, _ -> fail("語音播放失敗（$code）") }
        })
        ready = true
        AppLog.i("Briefing", "語音就緒：$lang")
        start()
    }

    /** id 是「第幾輪:第幾句:最後一句」 */
    private fun on(id: String, block: (Int, Int) -> Unit) {
        val p = id.split(':').mapNotNull { it.toIntOrNull() }
        if (p.size == 3) main.post { if (!released && p[0] == round) block(p[1], p[2]) }
    }

    private fun start() {
        val t = tts ?: return
        val lines = pending ?: return
        pending = null
        if (audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_FAILED) { state = State.IDLE; return }
        lines.forEachIndexed { i, s ->
            t.speak(s, if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, Bundle(), "$round:$i:${lines.lastIndex}")
        }
    }

    private fun finish() {
        state = State.DONE
        index = -1
        audio.abandonAudioFocusRequest(focus)
    }

    private fun fail(why: String) {
        AppLog.w("Briefing", "不能語音播報：$why")
        runCatching { tts?.stop() }
        state = State.UNAVAILABLE
        index = -1
        pending = null
        audio.abandonAudioFocusRequest(focus)
    }

    /** 停止念；之後可以再 speak */
    fun stop() {
        round++
        pending = null
        runCatching { tts?.stop() }
        audio.abandonAudioFocusRequest(focus)
        index = -1
        if (state != State.UNAVAILABLE) state = State.IDLE
    }

    fun release() {
        if (released) return
        stop()
        released = true
        runCatching { tts?.shutdown() }
        tts = null
    }
}
