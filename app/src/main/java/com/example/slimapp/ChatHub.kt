package com.example.slimapp

import android.content.Context
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.Calendar
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/** 进程内唯一的核心对象：界面关掉后，服务端和对讲仍由前台服务维持运行。 */
class ChatHub private constructor(private val context: Context) : ChatServerListener {

    interface Ui {
        fun onStateChanged()
        fun onNotice(text: String)
    }

    val prefs = IntercomPrefs(context)
    val store = ChatStore(context)
    val server: LocalChatServer = LocalChatServer(
        context = context,
        store = store,
        listener = this,
        webHtmlProvider = { webHtml() }
    )
    val player = VoicePlayer(context)
    private val focusListener = AudioManager.OnAudioFocusChangeListener { }
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    val peers = PeerLink(
        selfId = { prefs.selfDeviceId },
        selfLabel = { prefs.deviceLabel },
        isBlocked = { prefs.blockedPeers().containsKey(it) },
        onPeersChanged = { onStateChangedFromAnyThread() },
        onAudio = { onPeerAudio(it) }
    )

    /** 被隐藏（静音）的设备，由界面维护 */
    val hiddenDeviceKeys: MutableSet<String> = LinkedHashSet()

    var ui: Ui? = null

    init {
        // 播放语音时压低其他应用的音乐
        player.onActiveChanged = { active ->
            runCatching {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                @Suppress("DEPRECATION")
                if (active) {
                    am.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                } else {
                    am.abandonAudioFocus(focusListener)
                }
            }
        }
    }

    private fun webHtml(): String = WebChatPage.buildHtml(
        context.getString(R.string.app_name),
        if (server.httpsEnabled) server.httpsPort else 0
    )

    fun start() {
        if (!server.isRunning()) server.start()
        peers.start()
    }

    private fun shutdown() {
        player.stopAll()
        peers.stop()
        server.stop()
        io.shutdown()
    }

    private fun onStateChangedFromAnyThread() {
        main.post { ui?.onStateChanged() }
    }

    private fun notice(text: String) {
        main.post { ui?.onNotice(text) }
    }

    override fun onStateChanged() {
        ui?.onStateChanged()
    }

    /** 网页端发来语音：本机播放，并转发给其他 App 设备 */
    override fun onVoiceReceived(msg: ChatMessage) {
        val sc = msg.fileShortcut ?: return
        autoPlay(msg)
        io.execute {
            runCatching {
                val file = File(Uri.parse(sc.sourceUriOrPath).path.orEmpty())
                // 旧版 App 与转发只处理 1.5MB 以内的语音
                if (file.length() in 1L..1_500_000L) {
                    peers.sendAudio("", msg.peerDeviceName, file.readBytes())
                }
            }
        }
    }

    private fun onPeerAudio(packet: WalkieTalkieProtocol.Packet.Audio) {
        runCatching {
            val file = File(VoiceRecorder.voiceDir(context), "peer_${UUID.randomUUID()}.m4a")
            file.writeBytes(packet.audioBytes)
            val msg = server.addPeerVoice(
                file = file,
                peerId = packet.senderId,
                peerName = packet.senderLabel.ifBlank { "对讲设备" },
                durationMs = readDuration(file),
                localOnly = packet.targetId.isNotEmpty()
            )
            main.post { autoPlay(msg) }
        }
    }

    private fun readDuration(file: File): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: -1L
        } catch (_: Exception) {
            -1L
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun autoPlay(msg: ChatMessage) {
        val sc = msg.fileShortcut ?: return
        if (!prefs.intercomOn || hiddenDeviceKeys.contains(msg.peerDeviceId)) return
        val cal = Calendar.getInstance()
        if (prefs.isInQuietHours(cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE))) {
            notice("安静时段：「${msg.peerDeviceName}」的语音未自动播放")
            return
        }
        ensureMinimumVolume()
        player.enqueue(sc)
    }

    private fun ensureMinimumVolume() {
        runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val wanted = (prefs.minVolumePercent / 100f * max).roundToInt().coerceIn(1, max)
            if (am.getStreamVolume(AudioManager.STREAM_MUSIC) < wanted) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, wanted, 0)
            }
        }
    }

    /** 发送本机录音。目标为空时发给全部网页端和 App 设备。 */
    fun sendVoice(clip: VoiceRecorder.Clip) {
        val target = prefs.targetId
        val label = prefs.deviceLabel
        io.execute {
            runCatching {
                val bytes = clip.file.readBytes()
                server.sendServerVoice(clip.file, clip.durationMs, localOnly = target.isNotEmpty())
                val (ok, total) = peers.sendAudio(target, label, bytes)
                if (target.isNotEmpty() && total == 0) {
                    notice("目标设备不在线，语音未送达")
                } else if (ok < total) {
                    notice("有 ${total - ok} 台 App 设备发送失败")
                }
            }.onFailure { notice("语音发送失败") }
        }
    }

    companion object {
        @Volatile
        private var instance: ChatHub? = null

        @Synchronized
        fun get(context: Context): ChatHub =
            instance ?: ChatHub(context.applicationContext).also { instance = it }

        @Synchronized
        fun release() {
            instance?.shutdown()
            instance = null
        }
    }
}
