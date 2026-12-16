package com.family.home.voice

import android.content.Context
import android.media.MediaPlayer
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.content.Intent
import android.os.SystemClock
import android.widget.Toast
import com.family.home.R
import java.io.File
import java.util.Locale

/**
 * 播报。优先播家人录的 3 秒声音，没有就用系统 TTS 念称呼。
 * TTS 在 MIUI 上偶尔初始化慢，所以用一个队列撑着，初始化完再吐。
 */
object Speaker {

    private var tts: TextToSpeech? = null
    private var ready = false
    private var pending: String? = null
    private var app: Context? = null
    private var initializing = false
    private var generation = 0
    private var attempt = 0
    private var noticeAt = -10_000L
    private var state = R.string.speech_not_initialized
    private var lastFailure = R.string.speech_engine_failed
    private var engines = ArrayDeque<String?>()
    private var player: MediaPlayer? = null
    private var savedMediaVolume: Int? = null
    private var volumeSession = 0
    private val main = Handler(Looper.getMainLooper())
    private val audio = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    fun init(context: Context) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { init(context) }
            return
        }
        app = context.applicationContext
        if (ready || initializing) return
        val installed = runCatching {
            context.packageManager.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0)
                .map { it.serviceInfo.packageName }.distinct()
        }.getOrDefault(emptyList())
        engines = ArrayDeque<String?>().apply {
            addLast(null)
            installed.forEach { addLast(it) }
        }
        startEngine()
    }

    private fun startEngine() {
        val context = app ?: return
        runCatching { tts?.shutdown() }
        tts = null
        ready = false
        if (engines.isEmpty()) {
            initializing = false
            state = lastFailure
            if (pending != null) { pending = null; showFailure() }
            return
        }
        initializing = true
        state = R.string.speech_initializing
        val engine = engines.removeFirst()
        val current = ++attempt
        runCatching {
            tts = TextToSpeech(context, { status -> main.post { initialized(current, status) } }, engine)
        }.onFailure { lastFailure = R.string.speech_engine_failed; startEngine() }
        main.postDelayed({
            if (initializing && current == attempt) {
                lastFailure = R.string.speech_engine_failed
                startEngine()
            }
        }, 8_000L)
    }

    private fun initialized(current: Int, status: Int) {
        if (current != attempt || !initializing) return
        val engine = tts
        if (status != TextToSpeech.SUCCESS || engine == null) {
            lastFailure = R.string.speech_engine_failed
            startEngine()
            return
        }
        val language = runCatching { engine.setLanguage(Locale.SIMPLIFIED_CHINESE) }
            .getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
        if (language < TextToSpeech.LANG_AVAILABLE) {
            lastFailure = R.string.speech_chinese_missing
            startEngine()
            return
        }
        // 优先设备已有的离线中文声音，不能把引擎初始化成功误当作中文可朗读。
        runCatching {
            engine.voices?.firstOrNull {
                it.locale.language == Locale.CHINESE.language &&
                    it.locale.country == Locale.CHINA.country && !it.isNetworkConnectionRequired
            }?.let { engine.voice = it }
        }
        engine.setAudioAttributes(audio)
        engine.setSpeechRate(0.85f)
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) {
                main.post {
                    if (current == attempt && utteranceId == "familyhome-$generation") restoreMediaVolume()
                }
            }
            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                main.post {
                    if (current == attempt && utteranceId == "familyhome-$generation") restoreMediaVolume()
                }
            }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                main.post {
                    if (current == attempt && utteranceId == "familyhome-$generation") {
                        state = R.string.speech_engine_failed
                        ready = false
                        restoreMediaVolume()
                        showFailure()
                    }
                }
            }
        })
        ready = true
        initializing = false
        state = R.string.speech_ready
        val text = pending
        pending = null
        if (text != null) speakText(text)
    }

    /** 新的选中动作打断旧播报；初始化期间只保留最后选中的名称。 */
    fun say(text: String, voice: File? = null) {
        main.post {
            generation++
            val current = generation
            pending = null
            releasePlayer()
            tts?.stop()
            restoreMediaVolume()
            if (voice != null && voice.isFile) {
                runCatching {
                    player = MediaPlayer().apply {
                        setAudioAttributes(audio)
                        setDataSource(voice.absolutePath)
                        setOnPreparedListener {
                            if (current == generation) {
                                runCatching { maximizeMediaVolume(); it.start() }
                                    .onFailure { releasePlayer(); restoreMediaVolume(); speakText(text) }
                            }
                        }
                        setOnCompletionListener {
                            if (current == generation) { releasePlayer(); restoreMediaVolume(); speakText(text) }
                        }
                        setOnErrorListener { _, _, _ ->
                            if (current == generation) { releasePlayer(); restoreMediaVolume(); speakText(text) }
                            true
                        }
                        prepareAsync()
                    }
                }.onFailure { releasePlayer(); restoreMediaVolume(); speakText(text) }
            } else {
                speakText(text)
            }
        }
    }

    private fun speakText(text: String) {
        if (text.isBlank()) { restoreMediaVolume(); return }
        if (!ready) {
            restoreMediaVolume()
            if (initializing) pending = text else showFailure()
            return
        }
        maximizeMediaVolume()
        val result = runCatching { tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "familyhome-$generation") }
            .getOrNull()
        if (result != TextToSpeech.SUCCESS) {
            state = R.string.speech_engine_failed
            ready = false
            restoreMediaVolume()
            showFailure()
        }
    }

    /** 每段实际播放前调到最大，结束/失败/停止时恢复原媒体音量。 */
    private fun maximizeMediaVolume() {
        runCatching {
            val manager = app?.getSystemService(AudioManager::class.java) ?: return
            if (savedMediaVolume == null) savedMediaVolume = manager.getStreamVolume(AudioManager.STREAM_MUSIC)
            manager.setStreamVolume(AudioManager.STREAM_MUSIC, manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC), 0)
            val current = generation
            val session = ++volumeSession
            // 个别引擎异常时不回调完成，最长 30 秒恢复音量，避免一直留下最大媒体音量。
            main.postDelayed({ if (current == generation && session == volumeSession) restoreMediaVolume() }, 30_000L)
        }
    }

    private fun restoreMediaVolume() {
        volumeSession++
        val original = savedMediaVolume ?: return
        savedMediaVolume = null
        runCatching {
            val manager = app?.getSystemService(AudioManager::class.java) ?: return
            // 老人播放中手动调低过音量时尊重手动选择，避免结束后又把音量抬高。
            if (manager.getStreamVolume(AudioManager.STREAM_MUSIC) == manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)) {
                manager.setStreamVolume(AudioManager.STREAM_MUSIC, original, 0)
            }
        }
    }

    fun diagnostic(context: Context): String {
        val manager = context.getSystemService(AudioManager::class.java)
        if (manager?.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) {
            return context.getString(R.string.speech_media_muted)
        }
        return context.getString(state)
    }

    private fun showFailure() {
        restoreMediaVolume()
        val context = app ?: return
        val now = SystemClock.uptimeMillis()
        if (now - noticeAt < 5_000L) return
        noticeAt = now
        Toast.makeText(context, R.string.speech_setup_needed, Toast.LENGTH_LONG).show()
    }

    private fun releasePlayer() {
        runCatching { player?.release() }
        player = null
    }

    fun stop() {
        main.post {
            generation++
            pending = null
            releasePlayer()
            tts?.stop()
            restoreMediaVolume()
        }
    }
}
