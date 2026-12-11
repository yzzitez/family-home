package com.family.home.voice

import android.content.Context
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.util.Locale

/**
 * 播报。优先播家人录的 3 秒声音，没有就用系统 TTS 念称呼。
 * TTS 在 MIUI 上偶尔初始化慢，所以用一个队列撑着，初始化完再吐。
 */
object Speaker {

    private var tts: TextToSpeech? = null
    private var ready = false
    private val pending = ArrayDeque<Pair<String, File?>>()
    private var player: MediaPlayer? = null
    private val main = Handler(Looper.getMainLooper())

    fun init(context: Context) {
        if (tts != null) return
        tts = TextToSpeech(context.applicationContext) { status ->
            ready = status == TextToSpeech.SUCCESS
            tts?.language = Locale.SIMPLIFIED_CHINESE
            tts?.setSpeechRate(0.85f)
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {}
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {}
            })
            if (ready) drain()
        }
    }

    /** text 用中文播报；voice 不为空时优先播放这段录音。 */
    fun say(text: String, voice: File? = null) {
        if (voice != null && voice.exists()) {
            playVoice(voice) { speakText(text) }
        } else {
            speakText(text)
        }
    }

    private fun playVoice(file: File, onDone: () -> Unit) {
        runCatching {
            player?.release()
            player = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                setOnCompletionListener { onDone() }
                setOnErrorListener { _, _, _ -> onDone(); true }
                prepare()
                start()
            }
        }.onFailure { onDone() }
    }

    private fun speakText(text: String) {
        if (!ready) {
            pending.addLast(text to null)
            if (pending.size > 4) pending.removeFirst()
            return
        }
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "fh")
    }

    private fun drain() {
        while (pending.isNotEmpty()) {
            val (t, _) = pending.removeFirst()
            tts?.speak(t, TextToSpeech.QUEUE_ADD, null, "fh")
        }
    }

    fun stop() {
        runCatching { player?.stop(); player?.release() }
        player = null
        tts?.stop()
    }
}
