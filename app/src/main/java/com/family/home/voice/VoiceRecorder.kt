package com.family.home.voice

import android.media.MediaRecorder
import android.os.Build
import java.io.File

/** 录 3 秒提示音。只有一个按钮，一个时长，不做任何参数。 */
class VoiceRecorder {

    private var recorder: MediaRecorder? = null
    private var target: File? = null

    fun start(context: android.content.Context, outFile: File): Boolean = runCatching {
        stop()
        outFile.parentFile?.mkdirs()
        if (outFile.exists()) outFile.delete()
        val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            MediaRecorder(context) else @Suppress("DEPRECATION") MediaRecorder()
        r.setAudioSource(MediaRecorder.AudioSource.MIC)
        r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        r.setAudioSamplingRate(44100)
        r.setAudioEncodingBitRate(64000)
        r.setOutputFile(outFile.absolutePath)
        r.prepare()
        r.start()
        recorder = r
        target = outFile
        true
    }.getOrElse {
        stop()
        false
    }

    fun stop() {
        runCatching { recorder?.stop() }
        runCatching { recorder?.release() }
        recorder = null
        target = null
    }

    fun abort() {
        runCatching { recorder?.stop() }
        runCatching { recorder?.release() }
        recorder = null
        target?.delete()
        target = null
    }
}
