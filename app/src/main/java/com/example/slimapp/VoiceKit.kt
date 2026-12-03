package com.example.slimapp

import android.content.Context
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 录制 AAC/m4a 语音，安卓与主流浏览器都能播放。 */
class VoiceRecorder(private val context: Context) {

    data class Clip(val file: File, val durationMs: Long)

    private var recorder: MediaRecorder? = null
    private var target: File? = null
    private var startedAt = 0L

    val isRecording: Boolean get() = recorder != null

    fun start(): Boolean {
        if (recorder != null) return false
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val file = File(voiceDir(context), "voice_$stamp.m4a")
        @Suppress("DEPRECATION")
        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else MediaRecorder()
        val ok = runCatching {
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioSamplingRate(44100)
            r.setAudioEncodingBitRate(64000)
            r.setOutputFile(file.absolutePath)
            r.prepare()
            r.start()
        }.isSuccess
        if (!ok) {
            runCatching { r.release() }
            file.delete()
            return false
        }
        recorder = r
        target = file
        startedAt = SystemClock.elapsedRealtime()
        return true
    }

    /** 结束录音；录音太短或失败时返回 null。 */
    fun finish(): Clip? {
        val r = recorder ?: return null
        val file = target
        val duration = SystemClock.elapsedRealtime() - startedAt
        recorder = null
        target = null
        val stopped = runCatching { r.stop() }.isSuccess
        runCatching { r.release() }
        if (file == null) return null
        if (!stopped || duration < MIN_MS || file.length() <= 0L) {
            file.delete()
            return null
        }
        return Clip(file, duration)
    }

    fun cancel() {
        finish()?.file?.delete()
    }

    companion object {
        const val MIN_MS = 700L
        const val MAX_MS = 60_000L

        fun voiceDir(context: Context): File = File(context.cacheDir, "voice").apply { mkdirs() }
    }
}

/** 语音播放器：点按播放，对讲模式下按到达顺序排队播放。只在主线程调用。 */
class VoicePlayer(private val context: Context) {

    /** true = 开始出声，false = 全部播完 */
    var onActiveChanged: (Boolean) -> Unit = {}

    private val queue = ArrayDeque<FileShortcut>()
    private var player: MediaPlayer? = null
    private var currentId: String? = null

    /** 录音期间暂停自动播放 */
    var held = false
        set(value) {
            field = value
            if (!value && player == null) playNext()
        }

    fun toggle(sc: FileShortcut): Boolean {
        val same = currentId == sc.fileId
        releaseCurrent()
        if (same) {
            playNext()
            return true
        }
        return play(sc)
    }

    fun enqueue(sc: FileShortcut) {
        queue.addLast(sc)
        if (player == null) playNext()
    }

    fun stopAll() {
        queue.clear()
        releaseCurrent()
        onActiveChanged(false)
    }

    private fun playNext() {
        while (!held && player == null) {
            val next = queue.removeFirstOrNull()
            if (next == null) {
                onActiveChanged(false)
                return
            }
            play(next)
        }
    }

    private fun play(sc: FileShortcut): Boolean {
        val mp = MediaPlayer()
        val ok = runCatching {
            mp.setWakeMode(context.applicationContext, PowerManager.PARTIAL_WAKE_LOCK)
            mp.setDataSource(context, Uri.parse(sc.sourceUriOrPath))
            mp.setOnCompletionListener {
                releaseCurrent()
                playNext()
            }
            mp.setOnErrorListener { _, _, _ ->
                releaseCurrent()
                playNext()
                true
            }
            mp.prepare()
            mp.start()
        }.isSuccess
        if (!ok) {
            runCatching { mp.release() }
            return false
        }
        player = mp
        currentId = sc.fileId
        onActiveChanged(true)
        return true
    }

    private fun releaseCurrent() {
        val mp = player ?: return
        player = null
        currentId = null
        runCatching { mp.release() }
    }
}

fun formatVoiceLabel(voiceMs: Long): String =
    if (voiceMs > 0L) "▶ 语音 ${((voiceMs + 500L) / 1000L).coerceAtLeast(1L)}″" else "▶ 语音"
