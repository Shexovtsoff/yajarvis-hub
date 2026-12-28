package com.yajarvis.launcher

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class AudioBridgeHealth(
    val host: String,
    val port: Int,
    val version: String,
    val bridgeConnected: Boolean,
    val connectedNodes: Int,
)

data class AudioBridgeSnapshot(
    val running: Boolean = false,
    val connected: Boolean = false,
    val connecting: Boolean = false,
    val host: String = "",
    val port: Int = 8095,
    val nodeId: String = "",
    val nodeName: String = "",
    val replyTarget: String = "self",
    val speakerEnabled: Boolean = true,
    val dialogState: String = "",
    val busy: Boolean = false,
    val busyById: String? = null,
    val busyByName: String? = null,
    val micActive: Boolean = false,
    val aecEnabled: Boolean = true,
    val aecActive: Boolean = false,
    val nsActive: Boolean = false,
    val musicPlaying: Boolean = false,
    val statusText: String = "Отключено",
    val errorText: String = "",
) {
    val isBusyByOther: Boolean
        get() = busy && !busyById.isNullOrBlank() && busyById != nodeId
}

/**
 * Фоновый клиент `audio-bridge v0.4.8` для Android:
 * превращает телефон в виртуальную колонку и удалённый микрофон Джарвиса.
 */
class AudioBridgeService : Service() {
    private lateinit var store: SecretStore
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val voicePlayer = AudioBridgePlayer(
        AudioAttributes.USAGE_VOICE_COMMUNICATION,
        AudioAttributes.CONTENT_TYPE_SPEECH,
    )
    private var audioManager: AudioManager? = null
    private val commLock = Any()
    private var commModeActive = false
    private var prevAudioMode: Int = AudioManager.MODE_NORMAL
    private var prevSpeakerphoneOn: Boolean = false
    private var commDeviceChanged = false
    private val musicPlayer = AudioBridgePlayer(
        AudioAttributes.USAGE_MEDIA,
        AudioAttributes.CONTENT_TYPE_MUSIC,
    )
    private val cuePlayer = AudioBridgePlayer(
        AudioAttributes.USAGE_NOTIFICATION,
        AudioAttributes.CONTENT_TYPE_SONIFICATION,
    )
    private val mic = AudioBridgeMic(
        onChunk = { seq, pcm -> sendMicFrame(seq, pcm) },
        onError = { msg -> emitToast(msg) },
    )

    private val running = AtomicBoolean(false)
    private val wantConnected = AtomicBoolean(false)
    private val clockSeq = AtomicLong(0)
    @Volatile
    private var activeWs: WebSocket? = null
    @Volatile
    private var activeConnKey: String = ""
    private var connectJob: Job? = null
    private var clockJob: Job? = null
    @Volatile
    private var myNodeId: String = ""
    @Volatile
    private var myNodeName: String = ""
    @Volatile
    private var inOwnDialog: Boolean = false
    @Volatile
    private var pendingTrigger: Boolean = false
    @Volatile
    private var pendingTriggerTimeoutJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        store = SecretStore(this)
        audioManager = getSystemService(AudioManager::class.java)
        voicePlayer.setUsage(voiceUsageFor(store.bridgeAecEnabled))
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopBridge()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TRIGGER -> {
                if (!running.get()) {
                    startBridge()
                }
                toggleTrigger()
                return START_STICKY
            }
            ACTION_CANCEL -> {
                cancelDialog()
                return START_STICKY
            }
            ACTION_CONFIG_CHANGED -> {
                val aec = store.bridgeAecEnabled
                voicePlayer.setUsage(voiceUsageFor(aec))
                if (!aec) exitCommMode()
                sendConfigUpdate()
                updateSnapshot {
                    it.copy(
                        replyTarget = store.bridgeReplyTarget,
                        speakerEnabled = store.bridgeSpeakerEnabled,
                        aecEnabled = aec,
                        aecActive = if (aec) it.aecActive else false,
                        nsActive = if (aec) it.nsActive else false,
                    )
                }
                if (!store.bridgeSpeakerEnabled) {
                    musicPlayer.clear()
                    voicePlayer.clear()
                    cuePlayer.clear()
                }
                if (store.bridgeMediaControlsEnabled && _state.value.connected && _state.value.musicPlaying) {
                    syncBridgeMediaIfEnabled()
                } else if (!store.bridgeMediaControlsEnabled) {
                    stopBridgeMediaIfMatching()
                }
                refreshNotification()
                return START_STICKY
            }
            else -> {
                startBridge()
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        stopBridge()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startBridge() {
        val host = store.bridgeHost
        val token = store.bridgeToken
        val port = store.bridgePort
        if (host.isBlank() || token.isBlank()) {
            updateSnapshot {
                it.copy(
                    running = false,
                    connected = false,
                    connecting = false,
                    statusText = "Укажите IP и ключ",
                    errorText = "Не задан IP колонки или ключ доступа",
                )
            }
            stopSelf()
            return
        }
        val connKey = "$host:$port:$token"
        wantConnected.set(true)
        if (!running.compareAndSet(false, true)) {
            if (activeConnKey == connKey) {
                // Already running with identical connection settings — do not drop active audio.
                return
            }
            activeConnKey = connKey
            activeWs?.close(1000, "restart")
            return
        }
        activeConnKey = connKey
        startFg(withMic = false)
        val aec = store.bridgeAecEnabled
        voicePlayer.setUsage(voiceUsageFor(aec))
        updateSnapshot {
            it.copy(
                running = true,
                connecting = true,
                host = host,
                port = port,
                replyTarget = store.bridgeReplyTarget,
                speakerEnabled = store.bridgeSpeakerEnabled,
                aecEnabled = aec,
                aecActive = false,
                nsActive = false,
                statusText = "Подключение…",
                errorText = "",
            )
        }
        connectJob?.cancel()
        connectJob = scope.launch { connectLoop() }
    }

    private fun stopBridge() {
        wantConnected.set(false)
        running.set(false)
        pendingTrigger = false
        pendingTriggerTimeoutJob?.cancel()
        inOwnDialog = false
        connectJob?.cancel()
        connectJob = null
        clockJob?.cancel()
        clockJob = null
        mic.stop()
        exitCommMode()
        voicePlayer.stop()
        musicPlayer.stop()
        cuePlayer.stop()
        activeWs?.close(1000, "stop")
        activeWs = null
        activeConnKey = ""
        updateSnapshot {
            AudioBridgeSnapshot(
                host = store.bridgeHost,
                port = store.bridgePort,
                replyTarget = store.bridgeReplyTarget,
                speakerEnabled = store.bridgeSpeakerEnabled,
                aecEnabled = store.bridgeAecEnabled,
                statusText = "Отключено",
            )
        }
    }

    private suspend fun connectLoop() {
        var backoffMs = 1000L
        while (wantConnected.get() && scope.isActive) {
            val host = store.bridgeHost
            val port = store.bridgePort
            val token = store.bridgeToken
            if (host.isBlank() || token.isBlank()) break
            val url = "ws://$host:$port/ws"
            val closedSignal = java.util.concurrent.CountDownLatch(1)
            val rejected401 = AtomicBoolean(false)

            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .build()

            val ws = client.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    activeWs = webSocket
                    backoffMs = 1000L
                    sendJson(
                        webSocket,
                        JSONObject()
                            .put("type", "config")
                            .put("reply_target", store.bridgeReplyTarget)
                            .put("mic_mode", "jarvis")
                    )
                    updateSnapshot {
                        it.copy(
                            running = true,
                            connected = true,
                            connecting = false,
                            host = host,
                            port = port,
                            replyTarget = store.bridgeReplyTarget,
                            speakerEnabled = store.bridgeSpeakerEnabled,
                            statusText = "Подключено",
                            errorText = "",
                        )
                    }
                    refreshNotification()
                    startClockSyncLoop(webSocket)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    handleJsonEvent(text)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    if (!store.bridgeSpeakerEnabled) return
                    val frame = AudioBridgeProtocol.unpackFrame(bytes.toByteArray()) ?: return
                    when (frame.kind) {
                        AudioBridgeProtocol.KIND_VOICE -> voicePlayer.write(frame.rate, frame.channels, frame.pcm)
                        AudioBridgeProtocol.KIND_CUE -> cuePlayer.write(frame.rate, frame.channels, frame.pcm)
                        AudioBridgeProtocol.KIND_MUSIC -> musicPlayer.write(frame.rate, frame.channels, frame.pcm)
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (response?.code == 401) {
                        rejected401.set(true)
                    }
                    if (activeWs === webSocket) activeWs = null
                    clockJob?.cancel()
                    stopMicInternal()
                    inOwnDialog = false
                    pendingTrigger = false
                    val msg = if (response?.code == 401) {
                        "Колонка отклонила ключ (401)"
                    } else {
                        "Нет связи: ${t.message ?: "разрыв"}"
                    }
                    updateSnapshot {
                        it.copy(
                            connected = false,
                            connecting = wantConnected.get() && !rejected401.get(),
                            micActive = false,
                            dialogState = "",
                            statusText = msg,
                            errorText = msg,
                        )
                    }
                    if (rejected401.get()) emitToast(msg)
                    refreshNotification()
                    closedSignal.countDown()
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (activeWs === webSocket) activeWs = null
                    clockJob?.cancel()
                    stopMicInternal()
                    inOwnDialog = false
                    pendingTrigger = false
                    updateSnapshot {
                        it.copy(
                            connected = false,
                            connecting = wantConnected.get(),
                            micActive = false,
                            dialogState = "",
                            statusText = if (wantConnected.get()) "Переподключение…" else "Отключено",
                        )
                    }
                    refreshNotification()
                    closedSignal.countDown()
                }
            })

            while (closedSignal.count > 0 && wantConnected.get()) {
                delay(200)
            }
            if (!wantConnected.get()) {
                ws.close(1000, "stop")
                break
            }
            if (rejected401.get()) {
                wantConnected.set(false)
                running.set(false)
                stopSelf()
                break
            }
            delay(backoffMs)
            backoffMs = (backoffMs * 3 / 2).coerceAtMost(10_000L)
        }
    }

    private fun startClockSyncLoop(ws: WebSocket) {
        clockJob?.cancel()
        clockJob = scope.launch {
            while (isActive && activeWs === ws) {
                val seq = clockSeq.incrementAndGet()
                val c0 = System.nanoTime() / 1000L
                sendJson(ws, JSONObject().put("type", "clock_sync").put("seq", seq).put("c0", c0))
                delay(5000)
            }
        }
    }

    private fun handleJsonEvent(raw: String) {
        val evt = runCatching { JSONObject(raw) }.getOrNull() ?: return
        when (evt.optString("type")) {
            "hello" -> {
                myNodeId = evt.optString("node_id", "")
                myNodeName = evt.optString("name", "")
                if (myNodeName.isNotBlank()) {
                    store.bridgeNodeName = myNodeName
                }
                val busy = evt.optBoolean("busy", evt.optBoolean("in_dialog", false))
                val activeId = evt.optString("active_dialog_node", "").ifBlank { null }
                val playing = evt.optBoolean("music_playing", false)
                updateSnapshot {
                    it.copy(
                        nodeId = myNodeId,
                        nodeName = myNodeName,
                        busy = busy,
                        busyById = activeId,
                        musicPlaying = playing,
                    )
                }
                refreshNotification()
                if (playing) {
                    syncBridgeMediaIfEnabled()
                }
            }
            "mic_status" -> {
                val available = evt.optBoolean("available", true)
                val busy = evt.optBoolean("busy", false)
                val activeId = evt.optString("active_node_id", "").ifBlank { null }
                val byName = evt.optString("by_name", "").ifBlank { null }
                updateSnapshot {
                    it.copy(busy = busy, busyById = activeId, busyByName = byName)
                }
                if (pendingTrigger) {
                    pendingTrigger = false
                    pendingTriggerTimeoutJob?.cancel()
                    if (available) {
                        sendActualTrigger()
                    } else {
                        val label = byName ?: "другое устройство"
                        emitToast("Микрофон занят: $label")
                        updateSnapshot { it.copy(statusText = "Занят: $label") }
                    }
                }
                refreshNotification()
                if (playing) {
                    syncBridgeMediaIfEnabled()
                }
            }
            "busy" -> {
                val byId = evt.optString("by_node_id", "").ifBlank { null }
                val byName = evt.optString("by_name", "").ifBlank { null }
                val msg = evt.optString("message", "Микрофон сейчас занят.")
                pendingTrigger = false
                pendingTriggerTimeoutJob?.cancel()
                if (inOwnDialog && byId != myNodeId) {
                    inOwnDialog = false
                    stopMicInternal()
                }
                updateSnapshot {
                    it.copy(
                        busy = true,
                        busyById = byId,
                        busyByName = byName,
                        micActive = inOwnDialog,
                        statusText = if (byName != null) "Занят: $byName" else "Занят",
                        errorText = msg,
                    )
                }
                emitToast(msg)
                refreshNotification()
                if (playing) {
                    syncBridgeMediaIfEnabled()
                }
            }
            "state" -> {
                val dlg = evt.optString("dialog", "")
                val busy = evt.optBoolean("busy", dlg != "ended" && dlg.isNotBlank())
                val activeId = evt.optString("active_node_id", "").ifBlank { null }
                val byName = evt.optString("by_name", "").ifBlank { null }
                if (dlg == "ended") {
                    inOwnDialog = false
                    pendingTrigger = false
                    pendingTriggerTimeoutJob?.cancel()
                    stopMicInternal()
                    musicPlayer.setGain(1.0f)
                    updateSnapshot {
                        it.copy(
                            dialogState = "",
                            busy = false,
                            busyById = null,
                            busyByName = null,
                            micActive = false,
                            statusText = if (it.connected) "Подключено" else it.statusText,
                            errorText = "",
                        )
                    }
                } else {
                    val mine = activeId == null && inOwnDialog || (myNodeId.isNotBlank() && activeId == myNodeId)
                    if (mine) {
                        musicPlayer.setGain(0.22f)
                    }
                    updateSnapshot {
                        it.copy(
                            dialogState = dlg,
                            busy = busy,
                            busyById = activeId,
                            busyByName = byName,
                            statusText = when {
                                mine && dlg == "listening" -> "Слушаю…"
                                mine && dlg == "thinking" -> "Думаю…"
                                mine && dlg == "speaking" -> "Отвечаю…"
                                byName != null -> "Занят: $byName"
                                else -> "Подключено"
                            },
                        )
                    }
                }
                refreshNotification()
                if (playing) {
                    syncBridgeMediaIfEnabled()
                }
            }
            "music" -> {
                val playing = evt.optBoolean("playing", false)
                updateSnapshot { it.copy(musicPlaying = playing) }
                if (playing) {
                    syncBridgeMediaIfEnabled()
                } else {
                    MediaPlaybackService.requestImmediateRefresh()
                }
            }
            "stream_start" -> {
                when (evt.optString("stream")) {
                    "voice" -> musicPlayer.setGain(0.22f)
                    "music" -> syncBridgeMediaIfEnabled()
                }
            }
            "stream_stop" -> {
                when (evt.optString("stream")) {
                    "voice" -> {
                        voicePlayer.clear()
                        if (!inOwnDialog) musicPlayer.setGain(1.0f)
                    }
                    "music" -> musicPlayer.clear()
                    "cue" -> cuePlayer.clear()
                }
            }
            "error" -> {
                val msg = evt.optString("message", "Ошибка моста")
                updateSnapshot { it.copy(errorText = msg) }
                emitToast(msg)
            }
        }
    }

    private fun resolveBridgeSpeakerTarget(): Triple<String, String, String>? {
        val host = store.bridgeHost.trim()
        if (host.isBlank()) return null
        val saved = store.loadSavedSpeakers().firstOrNull {
            it.ip.equals(host, ignoreCase = true) ||
                it.baseUrl.contains("://$host:", ignoreCase = true) ||
                it.baseUrl.endsWith("://$host", ignoreCase = true)
        }
        return if (saved != null) {
            Triple(saved.id, saved.baseUrl, saved.displayName)
        } else {
            Triple("bridge:$host", "http://$host:8080", myNodeName.ifBlank { host })
        }
    }

    private fun syncBridgeMediaIfEnabled() {
        if (!store.bridgeMediaControlsEnabled || !store.mediaNotificationEnabled) return
        val (id, baseUrl, name) = resolveBridgeSpeakerTarget() ?: return
        MediaPlaybackService.syncIfPlaying(this, id, baseUrl, name)
    }

    private fun stopBridgeMediaIfMatching() {
        val host = store.bridgeHost.trim()
        if (host.isBlank()) return
        val cur = MediaPlaybackService.currentSpeaker() ?: return
        val matchesHost = cur.id == "bridge:$host" ||
            cur.baseUrl.contains("://$host:", ignoreCase = true) ||
            cur.baseUrl.endsWith("://$host", ignoreCase = true)
        if (matchesHost) {
            MediaPlaybackService.stopService(this)
        }
    }

    private fun toggleTrigger() {
        val ws = activeWs
        if (ws == null) {
            emitToast("Нет подключения к аудиомосту")
            return
        }
        if (inOwnDialog || mic.isRecording()) {
            cancelDialog()
            return
        }
        if (!hasMicPermission()) {
            emitToast("Выдайте разрешение на микрофон")
            return
        }
        // Pre-flight check via audio-bridge v0.4.8 get_mic_status (server also locks atomically on trigger).
        pendingTrigger = true
        pendingTriggerTimeoutJob?.cancel()
        pendingTriggerTimeoutJob = scope.launch {
            delay(1500)
            if (pendingTrigger) {
                pendingTrigger = false
                sendActualTrigger()
            }
        }
        sendJson(ws, JSONObject().put("type", "get_mic_status"))
    }

    private fun sendActualTrigger() {
        val ws = activeWs ?: return
        val aec = store.bridgeAecEnabled
        voicePlayer.setUsage(voiceUsageFor(aec))
        startFg(withMic = true)
        if (aec) enterCommMode()
        val started = mic.start(aecEnabled = aec) { fxAec, fxNs ->
            updateSnapshot { it.copy(aecActive = fxAec, nsActive = fxNs) }
        }
        if (!started) {
            exitCommMode()
            return
        }
        inOwnDialog = true
        val route = store.bridgeReplyTarget
        sendJson(ws, JSONObject().put("type", "trigger").put("reply_target", route))
        updateSnapshot {
            it.copy(
                micActive = true,
                dialogState = "listening",
                busy = true,
                busyById = myNodeId,
                busyByName = myNodeName,
                aecEnabled = aec,
                statusText = "Слушаю…",
                errorText = "",
            )
        }
        refreshNotification()
    }

    private fun cancelDialog() {
        val ws = activeWs
        if (ws != null && inOwnDialog) {
            sendJson(ws, JSONObject().put("type", "cancel"))
        }
        inOwnDialog = false
        pendingTrigger = false
        pendingTriggerTimeoutJob?.cancel()
        stopMicInternal()
        musicPlayer.setGain(1.0f)
        updateSnapshot {
            it.copy(
                micActive = false,
                dialogState = "",
                statusText = if (it.connected) "Подключено" else it.statusText,
            )
        }
        refreshNotification()
    }

    private fun sendConfigUpdate() {
        val ws = activeWs ?: return
        sendJson(
            ws,
            JSONObject()
                .put("type", "config")
                .put("reply_target", store.bridgeReplyTarget)
                .put("mic_mode", "jarvis")
        )
    }

    private fun sendMicFrame(seq: Int, pcm: ByteArray) {
        val ws = activeWs ?: return
        if (!inOwnDialog) return
        val flag = AudioBridgeProtocol.routeFlagFor(store.bridgeReplyTarget)
        val frame = AudioBridgeProtocol.packFrame(
            kind = AudioBridgeProtocol.KIND_MIC,
            flags = flag,
            channels = AudioBridgeMic.MIC_CHANNELS,
            rate = AudioBridgeMic.MIC_RATE,
            seq = seq,
            pcm = pcm,
        )
        ws.send(frame.toByteString())
    }

    private fun stopMicInternal() {
        mic.stop()
        exitCommMode()
        updateSnapshot { it.copy(aecActive = false, nsActive = false) }
        if (running.get()) {
            startFg(withMic = false)
        }
    }

    private fun voiceUsageFor(aec: Boolean): Int =
        if (aec) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_ASSISTANT

    private fun enterCommMode() {
        synchronized(commLock) {
            if (commModeActive || !store.bridgeAecEnabled) return
            val am = audioManager ?: return
            runCatching {
                prevAudioMode = am.mode
                @Suppress("DEPRECATION")
                prevSpeakerphoneOn = am.isSpeakerphoneOn
                am.mode = AudioManager.MODE_IN_COMMUNICATION
                commModeActive = true
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val devices = am.availableCommunicationDevices
                    val hasExternal = devices.any { dev ->
                        dev.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                            dev.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                            dev.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                            dev.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                            dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                            dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                            dev.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
                    }
                    if (!hasExternal) {
                        val speaker = devices.firstOrNull {
                            it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                        }
                        if (speaker != null) {
                            commDeviceChanged = am.setCommunicationDevice(speaker)
                        }
                    }
                } else {
                    @Suppress("DEPRECATION")
                    val hasHeadset = am.isWiredHeadsetOn || am.isBluetoothScoOn || am.isBluetoothA2dpOn
                    if (!hasHeadset) {
                        @Suppress("DEPRECATION")
                        am.isSpeakerphoneOn = true
                        commDeviceChanged = true
                    }
                }
            }
        }
    }

    private fun exitCommMode() {
        synchronized(commLock) {
            if (!commModeActive) return
            val am = audioManager ?: return
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    if (commDeviceChanged) {
                        am.clearCommunicationDevice()
                    }
                } else if (commDeviceChanged) {
                    @Suppress("DEPRECATION")
                    am.isSpeakerphoneOn = prevSpeakerphoneOn
                }
                am.mode = prevAudioMode
            }
            commDeviceChanged = false
            commModeActive = false
        }
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun sendJson(ws: WebSocket, json: JSONObject) {
        runCatching { ws.send(json.toString()) }
    }

    private fun startFg(withMic: Boolean) {
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val type = if (withMic && hasMicPermission()) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            }
            startForeground(NOTIF_ID, notif, type)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun refreshNotification() {
        if (!running.get()) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIF_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val snap = _state.value
        val openPi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val talkPi = PendingIntent.getService(
            this,
            1,
            Intent(this, AudioBridgeService::class.java).setAction(ACTION_TRIGGER),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopPi = PendingIntent.getService(
            this,
            2,
            Intent(this, AudioBridgeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val title = snap.nodeName.ifBlank { "Телефон (AudioBridge)" }
        val talkLabel = if (snap.micActive) "Стоп" else "Джарвис"
        val contentText = if (snap.micActive && snap.aecActive) "${snap.statusText} · AEC" else snap.statusText
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_output_cast)
            .setContentTitle(title)
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .addAction(0, talkLabel, talkPi)
            .addAction(0, "Отключить", stopPi)
            .build()
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Виртуальная колонка (AudioBridge)",
            NotificationManager.IMPORTANCE_LOW,
        )
        nm.createNotificationChannel(ch)
    }

    private fun updateSnapshot(block: (AudioBridgeSnapshot) -> AudioBridgeSnapshot) {
        _state.value = block(_state.value)
    }

    private fun emitToast(msg: String) {
        scope.launch { _toasts.emit(msg) }
    }

    companion object {
        private const val CHANNEL_ID = "yajarvis_audio_bridge"
        private const val NOTIF_ID = 4102

        const val ACTION_START = "com.yajarvis.launcher.action.BRIDGE_START"
        const val ACTION_STOP = "com.yajarvis.launcher.action.BRIDGE_STOP"
        const val ACTION_TRIGGER = "com.yajarvis.launcher.action.BRIDGE_TRIGGER"
        const val ACTION_CANCEL = "com.yajarvis.launcher.action.BRIDGE_CANCEL"
        const val ACTION_CONFIG_CHANGED = "com.yajarvis.launcher.action.BRIDGE_CONFIG_CHANGED"

        private val _state = MutableStateFlow(AudioBridgeSnapshot())
        val state: StateFlow<AudioBridgeSnapshot> = _state.asStateFlow()

        private val _toasts = MutableSharedFlow<String>(extraBufferCapacity = 8)
        val toasts: SharedFlow<String> = _toasts.asSharedFlow()

        fun start(context: Context) {
            val intent = Intent(context, AudioBridgeService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, AudioBridgeService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }

        fun trigger(context: Context) {
            val intent = Intent(context, AudioBridgeService::class.java).setAction(ACTION_TRIGGER)
            ContextCompat.startForegroundService(context, intent)
        }

        fun notifyConfigChanged(context: Context) {
            if (!_state.value.running) return
            val intent = Intent(context, AudioBridgeService::class.java).setAction(ACTION_CONFIG_CHANGED)
            context.startService(intent)
        }

        fun probeHealth(host: String, port: Int = 8095): AudioBridgeHealth? {
            val cleanHost = host.trim()
            if (cleanHost.isEmpty()) return null
            val probeClient = OkHttpClient.Builder()
                .connectTimeout(1500, TimeUnit.MILLISECONDS)
                .readTimeout(1500, TimeUnit.MILLISECONDS)
                .build()
            val req = Request.Builder()
                .url("http://$cleanHost:$port/health")
                .get()
                .build()
            return runCatching {
                probeClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val body = resp.body?.string() ?: return@use null
                    val j = JSONObject(body)
                    if (!j.optBoolean("ok", false) || j.optString("plugin") != "audio-bridge") {
                        return@use null
                    }
                    AudioBridgeHealth(
                        host = cleanHost,
                        port = j.optInt("port", port),
                        version = j.optString("version", ""),
                        bridgeConnected = j.optBoolean("bridge_connected", false),
                        connectedNodes = j.optInt("connected_nodes", 0),
                    )
                }
            }.getOrNull()
        }
    }
}
