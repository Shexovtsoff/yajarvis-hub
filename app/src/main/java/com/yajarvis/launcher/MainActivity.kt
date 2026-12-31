package com.yajarvis.launcher

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.animation.Animation
import android.view.animation.RotateAnimation
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.yajarvis.launcher.databinding.ActivityMainBinding
import com.yajarvis.launcher.databinding.DialogAudioBridgeBinding
import com.yajarvis.launcher.databinding.DialogSettingsBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : AppCompatActivity() {
    private lateinit var b: ActivityMainBinding
    private lateinit var store: SecretStore
    private lateinit var adapter: SpeakerAdapter
    private lateinit var discovery: SpeakerDiscovery
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var subnets: List<LocalSubnet> = emptyList()
    private var selectedSubnet: LocalSubnet? = null
    private var pollJob: Job? = null
    private var appUpdateJob: Job? = null
    private var pendingUpdateRelease: AppReleaseInfo? = null
    private var appUpdateDialogShown: Boolean = false
    private var progressDialog: AlertDialog? = null
    private var lastSyncedMediaKey: String = ""
    private var lastWidgetDigest: String = ""
    private var detectedBridge: AudioBridgeHealth? = null
    private var probeJob: Job? = null
    private var lastProbedKey: String = ""
    private var lastProbeAtMs: Long = 0L
    private var lastBridgeAvailable: Boolean? = null

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Permission result handled cleanly on next notification attempt. */ }

    private val micPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            AudioBridgeService.trigger(this)
        } else {
            Toast.makeText(this, "Разрешите доступ к микрофону для вызова Джарвиса", Toast.LENGTH_LONG).show()
        }
    }

    private val projectionPermLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val data = res.data
        if (res.resultCode == RESULT_OK && data != null) {
            AudioBridgeService.startMediaStream(this, res.resultCode, data)
        } else {
            Toast.makeText(this, "Захват звука телефона отменён", Toast.LENGTH_SHORT).show()
        }
    }

    private val installPermLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val pending = pendingUpdateRelease
        pendingUpdateRelease = null
        if (pending != null && packageManager.canRequestPackageInstalls()) {
            downloadAndInstallApk(pending)
        } else if (pending != null) {
            Toast.makeText(this, "Разрешите установку из этого источника, чтобы обновить приложение", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        store = SecretStore(this)

        adapter = SpeakerAdapter(
            onClick = { openSpeaker(it) },
            onLongClick = { showSpeakerMenu(it) },
            onBadgeClick = { openSpeakerUpdateDialog(it) },
            onPlayPause = { item ->
                val action = if (item.musicPlaying && !item.musicPaused) "pause" else "resume"
                runQuickAction(item) { SpeakerApi.sendMusicAction(item.baseUrl, action) }
            },
            onNext = { item ->
                runQuickAction(item) { SpeakerApi.sendMusicAction(item.baseUrl, "next") }
            },
            onStop = { item ->
                runQuickAction(item) { SpeakerApi.sendStop(item.baseUrl) }
            },
            onDismissTimer = { item ->
                runQuickAction(item) { SpeakerApi.dismissTimers(item.baseUrl) }
            },
            onToggleNight = { item ->
                runQuickAction(item) { SpeakerApi.setNightMode(item.baseUrl, !item.nightMode) }
            },
            onToggleLamp = { item ->
                val nextLamp = if (item.lampOn) "off" else "night"
                runQuickAction(item) { SpeakerApi.setLamp(item.baseUrl, nextLamp) }
            },
            onOutputs = { item -> openOutputPicker(item) },
        )
        b.rvSpeakers.layoutManager = LinearLayoutManager(this)
        b.rvSpeakers.adapter = adapter

        b.swipeRefresh.setColorSchemeResources(R.color.yj_acc)
        b.swipeRefresh.setProgressBackgroundColorSchemeResource(R.color.yj_card)
        b.swipeRefresh.setOnRefreshListener { startDiscovery() }

        b.btnRefresh.setOnClickListener { startDiscovery() }
        b.btnSettings.setOnClickListener { showSettingsDialog() }
        b.btnNetwork.setOnClickListener { showNetworkPicker() }
        b.bridgeInfo.setOnClickListener { showAudioBridgeDialog() }
        b.btnBridgeStream.setOnClickListener { onBridgeStreamClick() }
        b.btnBridgeTalk.setOnClickListener { onBridgeTalkClick() }
        observeAudioBridge()
        if (store.bridgeEnabled && !AudioBridgeService.state.value.running &&
            store.bridgeHost.isNotBlank() && store.bridgeToken.isNotBlank()
        ) {
            AudioBridgeService.start(this)
        }

        discovery = SpeakerDiscovery(this, store, scope) { items, scanning, status ->
            runOnUiThread {
                adapter.submitList(items)
                b.swipeRefresh.isRefreshing = false
                b.scanBar.visibility = if (scanning) View.VISIBLE else View.GONE
                if (status != null) b.tvScanStatus.text = status
                b.emptyView.visibility = if (!scanning && items.isEmpty()) View.VISIBLE else View.GONE
                if (scanning) startSpin() else b.btnRefresh.clearAnimation()
                syncMediaService(items)
                syncWidgetsIfChanged(items)
                probeBridgesInBackground(items)
            }
        }

        UpdateNotifier.ensureChannel(this)
        requestNotificationPermissionIfNeeded()
        syncUpdateWorker()

        refreshSubnets()
        val saved = discovery.currentItems()
        if (saved.isNotEmpty()) {
            adapter.submitList(saved)
            b.emptyView.visibility = View.GONE
        }
        if (!store.hasScannedOnce && saved.isEmpty()) {
            store.hasScannedOnce = true
            startDiscovery()
        } else {
            // Do not auto-scan on subsequent launches so deleted speakers stay removed.
            discovery.checkSavedStatus(silent = false, checkUpdates = true)
        }
        checkAppUpdate(manual = false)
    }

    override fun onResume() {
        super.onResume()
        OutputPickerActivity.consumeOutputsDirty()
        discovery.refreshLocalLabels()
        startStatusPolling()
    }

    override fun onPause() {
        stopStatusPolling()
        super.onPause()
    }

    private fun startStatusPolling() {
        stopStatusPolling()
        pollJob = scope.launch {
            while (isActive) {
                if (discovery.hasSaved()) {
                    discovery.checkSavedStatus(silent = true)
                }
                delay(STATUS_POLL_INTERVAL_MS)
            }
        }
    }

    private fun stopStatusPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    override fun onDestroy() {
        appUpdateJob?.cancel()
        appUpdateJob = null
        progressDialog?.dismiss()
        progressDialog = null
        discovery.stop()
        scope.cancel()
        super.onDestroy()
    }

    private fun refreshSubnets() {
        subnets = NetworkInterfaces.listIpv4()
        if (selectedSubnet == null || subnets.none { it.ip == selectedSubnet?.ip }) {
            selectedSubnet = subnets.firstOrNull()
        }
        val cur = selectedSubnet
        if (cur != null) {
            b.tvLocalIp.text = cur.ip
            b.tvNetMask.text = if (store.subnetScanEnabled) "${cur.mask} · scan" else cur.mask
        } else {
            b.tvLocalIp.text = getString(R.string.scan_all_subnets)
            b.tvNetMask.text = "mDNS"
        }
    }

    private fun startDiscovery() {
        store.hasScannedOnce = true
        lastProbedKey = ""
        refreshSubnets()
        discovery.start(selectedSubnet, store.subnetScanEnabled)
    }

    private fun showNetworkPicker() {
        refreshSubnets()
        if (subnets.isEmpty()) {
            Toast.makeText(this, "Активная IPv4-сеть не найдена", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = subnets.map { "${it.ip} / ${it.mask} (${it.ifaceName})" }.toTypedArray()
        val checked = subnets.indexOfFirst { it.ip == selectedSubnet?.ip }.coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle("Сетевой интерфейс")
            .setSingleChoiceItems(labels, checked) { dlg, which ->
                selectedSubnet = subnets[which]
                dlg.dismiss()
                startDiscovery()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun showSettingsDialog() {
        val db = DialogSettingsBinding.inflate(layoutInflater)
        db.swSubnetScan.isChecked = store.subnetScanEnabled
        db.swNotifyCore.isChecked = store.notifyCoreUpdates
        db.swNotifyPlugins.isChecked = store.notifyPluginUpdates
        db.swMediaNotification.isChecked = store.mediaNotificationEnabled
        db.swHardwareVolume.isChecked = store.hardwareVolumeEnabled
        db.swSyncAllVolume.isChecked = store.syncAllVolumeEnabled
        db.tvAppVersion.text = "YaJarvis Hub v${AppUpdater.currentAppVersion(this)}"
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Настройки")
            .setView(db.root)
            .setPositiveButton("Сохранить") { _, _ ->
                val scanChanged = store.subnetScanEnabled != db.swSubnetScan.isChecked
                store.subnetScanEnabled = db.swSubnetScan.isChecked
                store.notifyCoreUpdates = db.swNotifyCore.isChecked
                store.notifyPluginUpdates = db.swNotifyPlugins.isChecked
                val hwVolChanged = store.hardwareVolumeEnabled != db.swHardwareVolume.isChecked
                store.mediaNotificationEnabled = db.swMediaNotification.isChecked
                store.hardwareVolumeEnabled = db.swHardwareVolume.isChecked
                store.syncAllVolumeEnabled = db.swSyncAllVolume.isChecked
                YaJarvisWidgetProvider.requestRefreshAll(this)
                if (!store.mediaNotificationEnabled) {
                    MediaPlaybackService.stopService(this)
                    lastSyncedMediaKey = ""
                } else {
                    if (hwVolChanged) MediaPlaybackService.onHardwareVolumeSettingChanged()
                    syncMediaService(discovery.currentItems())
                }
                requestNotificationPermissionIfNeeded()
                syncUpdateWorker()
                if (scanChanged) startDiscovery()
            }
            .setNegativeButton("Отмена", null)
            .create()
        db.btnOpenAudioBridge.setOnClickListener {
            dialog.dismiss()
            showAudioBridgeDialog()
        }
        db.btnCheckAppUpdate.setOnClickListener {
            dialog.dismiss()
            checkAppUpdate(manual = true)
        }
        dialog.show()
    }

    private fun observeAudioBridge() {
        scope.launch {
            AudioBridgeService.state.collect { snap ->
                renderBridgeBar(snap)
            }
        }
        scope.launch {
            AudioBridgeService.toasts.collect { msg ->
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun probeBridgesInBackground(items: List<SpeakerItem>) {
        if (AudioBridgeService.state.value.connected) return
        val candidates = buildList {
            items.filter { it.online }.forEach { add(it.ip) }
            val cfgHost = store.bridgeHost.trim()
            if (cfgHost.isNotEmpty()) add(cfgHost)
        }.distinct()
        if (candidates.isEmpty()) {
            detectedBridge = null
            lastProbedKey = ""
            lastProbeAtMs = 0L
            renderBridgeBar(AudioBridgeService.state.value)
            return
        }
        val port = store.bridgePort
        val key = "${candidates.sorted().joinToString(",")}:$port"
        val now = android.os.SystemClock.elapsedRealtime()
        if (key == lastProbedKey && lastProbeAtMs > 0L && now - lastProbeAtMs < 15_000L) return
        lastProbedKey = key
        lastProbeAtMs = now
        probeJob?.cancel()
        probeJob = scope.launch(Dispatchers.IO) {
            var found: AudioBridgeHealth? = null
            for (ip in candidates) {
                val h = AudioBridgeService.probeHealth(ip, port)
                if (h != null && h.bridgeConnected) {
                    found = h
                    break
                }
            }
            withContext(Dispatchers.Main) {
                detectedBridge = found
                renderBridgeBar(AudioBridgeService.state.value)
            }
        }
    }

    private fun renderBridgeBar(snap: AudioBridgeSnapshot) {
        val det = detectedBridge
        val available = snap.connected || (det != null && det.bridgeConnected)
        val vis = if (available) View.VISIBLE else View.GONE
        b.bridgeDivider.visibility = vis
        b.bridgeBar.visibility = vis
        if (lastBridgeAvailable != available) {
            lastBridgeAvailable = available
            JarvisVoiceWidgetProvider.refreshAll(this, available)
        }
        if (!available) return
        val title = snap.nodeName.ifBlank { store.bridgeNodeName }.ifBlank { "Телефон как колонка" }
        b.tvBridgeTitle.text = title
        val sub = when {
            snap.running && snap.connected && snap.mediaStreamActive -> {
                val route = AudioBridgeProtocol.replyTargetLabel(snap.replyTarget)
                "Трансляция на колонку · ответ: $route"
            }
            snap.running && snap.connected && snap.isBusyByOther ->
                "Микрофон занят: ${snap.busyByName ?: "другое устройство"}"
            snap.running && snap.connected -> {
                val route = AudioBridgeProtocol.replyTargetLabel(snap.replyTarget)
                val aecTag = if (snap.micActive && snap.aecActive) " · AEC" else ""
                "${snap.statusText}$aecTag · ответ: $route"
            }
            snap.running -> snap.statusText
            store.bridgeHost.isNotBlank() && store.bridgeToken.isNotBlank() ->
                "Отключено · нажмите, чтобы подключить"
            det != null ->
                "Найден AudioBridge v${det.version} (${det.host})"
            else -> "Нажмите, чтобы настроить AudioBridge"
        }
        b.tvBridgeSub.text = sub
        val dotColor = when {
            snap.connected && snap.mediaStreamActive -> R.color.yj_acc
            snap.connected && snap.micActive -> R.color.yj_acc
            snap.connected && snap.isBusyByOther -> R.color.yj_acc_ink
            snap.connected -> R.color.yj_ok
            snap.errorText.isNotBlank() -> R.color.yj_bad
            else -> R.color.yj_fg3
        }
        b.bridgeDot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, dotColor))
        val showStreamBtn = snap.connected && (snap.allowMediaIn || snap.mediaStreamActive) &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        b.btnBridgeStream.visibility = if (showStreamBtn) View.VISIBLE else View.GONE
        if (showStreamBtn) {
            if (snap.mediaStreamActive) {
                b.btnBridgeStream.setIconResource(R.drawable.ic_stop)
                b.btnBridgeStream.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.yj_bad))
                b.btnBridgeStream.iconTint = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.yj_bg0))
                b.btnBridgeStream.contentDescription = "Остановить трансляцию звука"
            } else {
                b.btnBridgeStream.setIconResource(R.drawable.ic_output_cast)
                b.btnBridgeStream.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.yj_raise2))
                b.btnBridgeStream.iconTint = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.yj_fg))
                b.btnBridgeStream.contentDescription = "Транслировать звук телефона на колонку"
            }
        }
        when {
            !snap.connected -> {
                b.btnBridgeTalk.text = "Подкл."
                b.btnBridgeTalk.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.yj_raise2))
                b.btnBridgeTalk.setTextColor(ContextCompat.getColor(this, R.color.yj_fg))
                b.btnBridgeTalk.iconTint = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.yj_fg))
            }
            snap.micActive -> {
                b.btnBridgeTalk.text = "Стоп"
                b.btnBridgeTalk.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.yj_bad))
                b.btnBridgeTalk.setTextColor(ContextCompat.getColor(this, R.color.yj_bg0))
                b.btnBridgeTalk.iconTint = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.yj_bg0))
            }
            snap.isBusyByOther -> {
                b.btnBridgeTalk.text = "Занят"
                b.btnBridgeTalk.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.yj_acc_soft))
                b.btnBridgeTalk.setTextColor(ContextCompat.getColor(this, R.color.yj_acc_ink))
                b.btnBridgeTalk.iconTint = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.yj_acc_ink))
            }
            else -> {
                b.btnBridgeTalk.text = "Джарвис"
                b.btnBridgeTalk.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.yj_acc))
                b.btnBridgeTalk.setTextColor(ContextCompat.getColor(this, R.color.yj_bg0))
                b.btnBridgeTalk.iconTint = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.yj_bg0))
            }
        }
    }

    private fun onBridgeStreamClick() {
        val snap = AudioBridgeService.state.value
        if (snap.mediaStreamActive) {
            AudioBridgeService.stopMediaStream(this)
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Toast.makeText(this, "Трансляция звука телефона требует Android 10 и выше", Toast.LENGTH_LONG).show()
            return
        }
        if (!snap.connected) {
            Toast.makeText(this, "Сначала подключитесь к колонке", Toast.LENGTH_SHORT).show()
            return
        }
        if (!snap.allowMediaIn) {
            Toast.makeText(
                this,
                "Включите «Приём звука с клиентов» в настройках плагина «Аудиомост» на колонке",
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        val mgr = getSystemService(MediaProjectionManager::class.java)
        if (mgr == null) {
            Toast.makeText(this, "MediaProjection недоступен на этом устройстве", Toast.LENGTH_LONG).show()
            return
        }
        projectionPermLauncher.launch(mgr.createScreenCaptureIntent())
    }

    private fun onBridgeTalkClick() {
        val snap = AudioBridgeService.state.value
        if (!snap.connected) {
            if (store.bridgeHost.isNotBlank() && store.bridgeToken.isNotBlank()) {
                store.bridgeEnabled = true
                AudioBridgeService.start(this)
            } else {
                showAudioBridgeDialog()
            }
            return
        }
        if (snap.micActive) {
            AudioBridgeService.trigger(this)
            return
        }
        if (snap.isBusyByOther) {
            Toast.makeText(
                this,
                "Микрофон сейчас занят: ${snap.busyByName ?: "другое устройство"}",
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        AudioBridgeService.trigger(this)
    }

    private fun showAudioBridgeDialog() {
        val vb = DialogAudioBridgeBinding.inflate(layoutInflater)
        val defaultHost = store.bridgeHost.ifBlank {
            detectedBridge?.host ?: discovery.currentItems().firstOrNull { it.online }?.ip.orEmpty()
        }
        vb.etBridgeHost.setText(defaultHost)
        vb.etBridgePort.setText(store.bridgePort.toString())
        vb.etBridgeToken.setText(store.bridgeToken)
        vb.swBridgeSpeaker.isChecked = store.bridgeSpeakerEnabled
        vb.swBridgeMutePhone.isChecked = store.bridgeMutePhoneOnStream
        vb.swBridgeAec.isChecked = store.bridgeAecEnabled
        vb.swBridgeMediaCard.isChecked = store.bridgeMediaControlsEnabled
        when (store.bridgeReplyTarget) {
            "station" -> vb.rbReplyStation.isChecked = true
            "both" -> vb.rbReplyBoth.isChecked = true
            "all" -> vb.rbReplyAll.isChecked = true
            else -> vb.rbReplySelf.isChecked = true
        }
        val cur = AudioBridgeService.state.value
        val aecNote = when {
            cur.micActive && cur.aecActive -> " · AEC активен"
            cur.micActive && cur.aecEnabled -> " · AEC недоступен"
            else -> ""
        }
        vb.tvBridgeDiagStatus.text = "Статус: ${cur.statusText}$aecNote"
        vb.btnBridgeDisconnect.visibility = if (cur.running || store.bridgeEnabled) View.VISIBLE else View.GONE
        val canStream = cur.connected && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        vb.btnBridgeStreamToggle.visibility = if (canStream) View.VISIBLE else View.GONE
        if (cur.mediaStreamActive) {
            vb.btnBridgeStreamToggle.text = "Остановить трансляцию звука"
            vb.btnBridgeStreamToggle.setIconResource(R.drawable.ic_stop)
            vb.btnBridgeStreamToggle.setTextColor(ContextCompat.getColor(this, R.color.yj_bad))
            vb.btnBridgeStreamToggle.iconTint = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.yj_bad))
            vb.btnBridgeStreamToggle.strokeColor = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.yj_bad))
        } else {
            vb.btnBridgeStreamToggle.text = if (cur.allowMediaIn) {
                "Транслировать звук телефона на колонку"
            } else {
                "Приём звука выключен на колонке"
            }
            vb.btnBridgeStreamToggle.setIconResource(R.drawable.ic_output_cast)
            vb.btnBridgeStreamToggle.isEnabled = cur.allowMediaIn
        }

        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle("Телефон как колонка (AudioBridge)")
            .setView(vb.root)
            .setPositiveButton("Сохранить и подключить") { _, _ ->
                val host = vb.etBridgeHost.text?.toString()?.trim().orEmpty()
                val port = vb.etBridgePort.text?.toString()?.trim()?.toIntOrNull() ?: 8095
                val token = vb.etBridgeToken.text?.toString()?.trim().orEmpty()
                val reply = when (vb.rgBridgeReply.checkedRadioButtonId) {
                    R.id.rbReplyStation -> "station"
                    R.id.rbReplyBoth -> "both"
                    R.id.rbReplyAll -> "all"
                    else -> "self"
                }
                if (host.isBlank() || token.length < 8) {
                    Toast.makeText(this, "Укажите IP колонки и ключ (от 8 символов)", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val connChanged = host != store.bridgeHost || port != store.bridgePort || token != store.bridgeToken
                store.bridgeHost = host
                store.bridgePort = port
                store.bridgeToken = token
                store.bridgeReplyTarget = reply
                store.bridgeSpeakerEnabled = vb.swBridgeSpeaker.isChecked
                store.bridgeMutePhoneOnStream = vb.swBridgeMutePhone.isChecked
                store.bridgeAecEnabled = vb.swBridgeAec.isChecked
                store.bridgeMediaControlsEnabled = vb.swBridgeMediaCard.isChecked
                store.bridgeEnabled = true
                if (connChanged || !AudioBridgeService.state.value.running) {
                    AudioBridgeService.start(this)
                } else {
                    AudioBridgeService.notifyConfigChanged(this)
                }
            }
            .setNegativeButton("Отмена", null)
            .create()
        vb.btnBridgeStreamToggle.setOnClickListener {
            dlg.dismiss()
            onBridgeStreamClick()
        }
        vb.btnBridgeProbe.setOnClickListener {
            val host = vb.etBridgeHost.text?.toString()?.trim().orEmpty()
            val port = vb.etBridgePort.text?.toString()?.trim()?.toIntOrNull() ?: 8095
            if (host.isBlank()) {
                vb.tvBridgeDiagStatus.text = "Сначала укажите IP колонки"
                return@setOnClickListener
            }
            vb.tvBridgeDiagStatus.text = "Проверяю $host:$port/health…"
            vb.tvBridgeDiagStatus.setTextColor(ContextCompat.getColor(this, R.color.yj_fg2))
            scope.launch(Dispatchers.IO) {
                val h = AudioBridgeService.probeHealth(host, port)
                withContext(Dispatchers.Main) {
                    if (h != null) {
                        detectedBridge = h
                        val coreSt = if (h.bridgeConnected) "ядро ok" else "нет связи с ядром"
                        val miSt = if (h.allowMediaIn) "приём звука: вкл" else "приём звука: выкл"
                        vb.tvBridgeDiagStatus.text = "Найден AudioBridge v${h.version} ($coreSt, узлов: ${h.connectedNodes}, $miSt)"
                        vb.tvBridgeDiagStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.yj_ok))
                    } else {
                        vb.tvBridgeDiagStatus.text = "Плагин AudioBridge не найден на $host:$port"
                        vb.tvBridgeDiagStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.yj_bad))
                    }
                    renderBridgeBar(AudioBridgeService.state.value)
                }
            }
        }
        vb.btnBridgeDisconnect.setOnClickListener {
            store.bridgeEnabled = false
            AudioBridgeService.stop(this)
            dlg.dismiss()
        }
        dlg.show()
        if (defaultHost.isNotBlank() && !cur.connected) {
            vb.btnBridgeProbe.performClick()
        }
    }

    private fun checkAppUpdate(manual: Boolean) {
        val currentVersion = AppUpdater.currentAppVersion(this)
        if (manual) {
            Toast.makeText(this, "Проверяю обновления…", Toast.LENGTH_SHORT).show()
        }
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                AppUpdater.checkForUpdate(currentVersion)
            }
            if (isFinishing || isDestroyed) return@launch
            when (result) {
                is AppUpdateCheckResult.Available -> {
                    val release = result.release
                    if (manual || (!appUpdateDialogShown && release.version != store.skippedAppVersion)) {
                        appUpdateDialogShown = true
                        showAppUpdateDialog(release, currentVersion)
                    }
                }
                AppUpdateCheckResult.UpToDate -> {
                    if (manual) {
                        Toast.makeText(this@MainActivity, "Установлена последняя версия (v$currentVersion)", Toast.LENGTH_SHORT).show()
                    }
                }
                AppUpdateCheckResult.Error -> {
                    if (manual) {
                        Toast.makeText(this@MainActivity, "Не удалось проверить обновления на GitHub", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun showAppUpdateDialog(release: AppReleaseInfo, currentVersion: String) {
        val msg = buildString {
            append("Версия v${release.version} (установлена v$currentVersion)")
            if (release.apkSizeBytes > 0L) {
                val mb = release.apkSizeBytes / (1024.0 * 1024.0)
                append(String.format(Locale.US, "\nРазмер: %.1f МБ", mb))
            }
            if (release.notes.isNotBlank()) {
                val trimmed = release.notes.take(600)
                append("\n\n")
                append(trimmed)
                if (release.notes.length > 600) append("…")
            }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Доступно обновление приложения")
            .setMessage(msg)
            .setPositiveButton("Установить") { _, _ -> startAppUpdateInstall(release) }
            .setNegativeButton("Позже", null)
            .setNeutralButton("Пропустить") { _, _ ->
                store.skippedAppVersion = release.version
            }
            .show()
    }

    private fun startAppUpdateInstall(release: AppReleaseInfo) {
        if (!packageManager.canRequestPackageInstalls()) {
            pendingUpdateRelease = release
            MaterialAlertDialogBuilder(this)
                .setTitle("Разрешение на установку")
                .setMessage("Чтобы обновить YaJarvis Hub прямо из приложения, разрешите Android установку пакетов из этого источника.")
                .setPositiveButton("Открыть настройки") { _, _ ->
                    val intent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName"),
                    )
                    installPermLauncher.launch(intent)
                }
                .setNegativeButton("Отмена") { _, _ -> pendingUpdateRelease = null }
                .show()
            return
        }
        downloadAndInstallApk(release)
    }

    private fun downloadAndInstallApk(release: AppReleaseInfo) {
        appUpdateJob?.cancel()
        progressDialog?.dismiss()

        val padH = (20 * resources.displayMetrics.density).toInt()
        val padV = (14 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, 0)
        }
        val statusText = TextView(this).apply {
            text = "Скачивание…"
            setTextColor(getColor(R.color.yj_fg2))
            textSize = 13.5f
        }
        val progressBar = LinearProgressIndicator(this).apply {
            isIndeterminate = true
            setIndicatorColor(getColor(R.color.yj_acc))
            trackColor = getColor(R.color.yj_line2)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = (12 * resources.displayMetrics.density).toInt()
            }
        }
        container.addView(statusText)
        container.addView(progressBar)

        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle("Обновление v${release.version}")
            .setView(container)
            .setCancelable(false)
            .setNegativeButton("Отмена") { _, _ ->
                appUpdateJob?.cancel()
            }
            .create()
        progressDialog = dlg
        dlg.show()

        val userAgentVer = AppUpdater.currentAppVersion(this)
        lateinit var job: Job
        job = scope.launch {
            try {
                val apkFile = withContext(Dispatchers.IO) {
                    AppUpdater.downloadApk(
                        context = this@MainActivity,
                        release = release,
                        userAgentVersion = userAgentVer,
                        onProgress = { downloaded, total ->
                            runOnUiThread {
                                if (progressDialog !== dlg || !dlg.isShowing) return@runOnUiThread
                                if (total > 0L) {
                                    progressBar.isIndeterminate = false
                                    progressBar.max = 100
                                    progressBar.progress = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                                    val dMb = downloaded / (1024.0 * 1024.0)
                                    val tMb = total / (1024.0 * 1024.0)
                                    statusText.text = String.format(Locale.US, "Скачивание: %.1f / %.1f МБ", dMb, tMb)
                                } else {
                                    progressBar.isIndeterminate = true
                                    val dMb = downloaded / (1024.0 * 1024.0)
                                    statusText.text = String.format(Locale.US, "Скачивание: %.1f МБ", dMb)
                                }
                            }
                        },
                        isCancelled = { !job.isActive },
                    )
                }
                if (progressDialog === dlg) {
                    dlg.dismiss()
                    progressDialog = null
                }
                if (!isFinishing && !isDestroyed) {
                    startActivity(AppUpdater.buildInstallIntent(this@MainActivity, apkFile))
                }
            } catch (_: CancellationException) {
                if (progressDialog === dlg) {
                    dlg.dismiss()
                    progressDialog = null
                }
            } catch (e: Throwable) {
                if (progressDialog === dlg) {
                    dlg.dismiss()
                    progressDialog = null
                }
                if (!isFinishing && !isDestroyed) {
                    val detail = e.message?.take(200).orEmpty()
                    MaterialAlertDialogBuilder(this@MainActivity)
                        .setTitle("Не удалось скачать обновление")
                        .setMessage(if (detail.isNotBlank()) "Ошибка: $detail" else "Проверьте подключение к интернету.")
                        .setPositiveButton("Открыть на GitHub") { _, _ ->
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.htmlUrl)))
                        }
                        .setNegativeButton("Закрыть", null)
                        .show()
                }
            }
        }
        appUpdateJob = job
    }

    private fun syncUpdateWorker() {
        UpdateCheckWorker.schedule(
            this,
            store.notifyCoreUpdates || store.notifyPluginUpdates,
        )
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            (store.notifyCoreUpdates || store.notifyPluginUpdates) &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun openSpeaker(item: SpeakerItem) {
        if (!item.online) {
            Toast.makeText(this, "Колонка не в сети", Toast.LENGTH_SHORT).show()
            return
        }
        startActivity(
            Intent(this, SpeakerWebActivity::class.java)
                .putExtra(SpeakerWebActivity.EXTRA_ID, item.id)
                .putExtra(SpeakerWebActivity.EXTRA_URL, item.baseUrl)
                .putExtra(SpeakerWebActivity.EXTRA_TITLE, item.displayName)
        )
    }

    private fun openOutputPicker(item: SpeakerItem) {
        if (!item.online) {
            Toast.makeText(this, "Колонка не в сети", Toast.LENGTH_SHORT).show()
            return
        }
        startActivity(
            OutputPickerActivity.createIntent(this, item.id, item.baseUrl, item.displayName)
        )
    }

    private fun syncMediaService(items: List<SpeakerItem>) {
        if (!store.mediaNotificationEnabled) return
        val active = pickPrimaryMediaSpeaker(items)
        if (active == null) {
            lastSyncedMediaKey = ""
            return
        }
        val key = "${active.id}|${active.musicPlaying}|${active.musicPaused}|${active.trackTitle}"
        if (key != lastSyncedMediaKey) {
            lastSyncedMediaKey = key
            MediaPlaybackService.syncIfPlaying(this, active)
        }
    }

    private fun syncWidgetsIfChanged(items: List<SpeakerItem>) {
        val digest = items.joinToString(";") {
            "${it.id}:${it.online}:${it.musicPlaying}:${it.musicPaused}:${it.trackTitle}:${it.timersRinging}:${it.outputsAvailable}:${it.outputsMultiActive}:${it.outputsLabel}"
        }
        if (digest != lastWidgetDigest) {
            lastWidgetDigest = digest
            YaJarvisWidgetProvider.requestRefreshAll(this)
        }
    }

    private fun runQuickAction(item: SpeakerItem, call: () -> ApiActionResult) {
        scope.launch {
            val result = withContext(Dispatchers.IO) { call() }
            if (isFinishing || isDestroyed) return@launch
            if (result is ApiActionResult.Error) {
                Toast.makeText(this@MainActivity, result.message, Toast.LENGTH_SHORT).show()
            } else {
                discovery.checkSavedStatus(silent = true)
                YaJarvisWidgetProvider.requestRefreshAll(this@MainActivity)
            }
        }
    }

    private fun openSpeakerUpdateDialog(item: SpeakerItem) {
        if (!item.online) {
            Toast.makeText(this, "Колонка не в сети", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, "Проверяю доступные обновления…", Toast.LENGTH_SHORT).show()
        scope.launch {
            val info = withContext(Dispatchers.IO) { SpeakerApi.fetchUpdates(item.baseUrl) }
            if (isFinishing || isDestroyed) return@launch
            if (info == null) {
                Toast.makeText(this@MainActivity, "Войдите в веб-панель колонки", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val hasCore = info.coreUpdateVersion.isNotBlank()
            val plugins = info.pluginUpdates
            if (!hasCore && plugins.isEmpty()) {
                discovery.clearUpdateFlags(item.id, clearCore = true, clearPlugins = true)
                Toast.makeText(this@MainActivity, "Обновлений нет — всё актуально", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val msg = buildString {
                if (hasCore) {
                    append("Ядро: v${info.coreUpdateVersion}")
                }
                if (plugins.isNotEmpty()) {
                    if (isNotEmpty()) append("\n\n")
                    append("Плагины (${plugins.size}):")
                    for (p in plugins) {
                        append("\n• ${p.name}: ${p.currentVersion} → ${p.latestVersion}")
                    }
                }
            }
            val builder = MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle("Обновления: ${item.displayName}")
                .setMessage(msg)
                .setNegativeButton("Отмена", null)
            when {
                hasCore && plugins.isNotEmpty() -> {
                    builder.setPositiveButton("Обновить всё") { _, _ ->
                        executeSpeakerUpdates(item, updateCore = true, plugins = plugins)
                    }
                    builder.setNeutralButton("Только плагины") { _, _ ->
                        executeSpeakerUpdates(item, updateCore = false, plugins = plugins)
                    }
                }
                hasCore -> {
                    builder.setPositiveButton("Обновить ядро") { _, _ ->
                        executeSpeakerUpdates(item, updateCore = true, plugins = emptyList())
                    }
                }
                else -> {
                    builder.setPositiveButton("Обновить плагины") { _, _ ->
                        executeSpeakerUpdates(item, updateCore = false, plugins = plugins)
                    }
                }
            }
            builder.show()
        }
    }

    private fun executeSpeakerUpdates(
        item: SpeakerItem,
        updateCore: Boolean,
        plugins: List<PluginUpdate>,
    ) {
        progressDialog?.dismiss()
        val padH = (20 * resources.displayMetrics.density).toInt()
        val padV = (14 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, 0)
        }
        val statusText = TextView(this).apply {
            text = "Обновляю колонку…"
            setTextColor(getColor(R.color.yj_fg2))
            textSize = 13.5f
        }
        val bar = LinearProgressIndicator(this).apply {
            isIndeterminate = true
            setIndicatorColor(getColor(R.color.yj_acc))
            trackColor = getColor(R.color.yj_line2)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = (12 * resources.displayMetrics.density).toInt()
            }
        }
        container.addView(statusText)
        container.addView(bar)
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle("Обновление: ${item.displayName}")
            .setView(container)
            .setCancelable(false)
            .create()
        progressDialog = dlg
        dlg.show()

        scope.launch {
            val messages = mutableListOf<String>()
            var anyError = false
            var coreOk = false
            var pluginsOk = false

            if (plugins.isNotEmpty()) {
                statusText.text = "Обновление плагинов (${plugins.size})…"
                val pr = withContext(Dispatchers.IO) { SpeakerApi.updateAllPlugins(item.baseUrl, plugins) }
                when (pr) {
                    is ApiActionResult.Ok -> {
                        pluginsOk = true
                        if (pr.message.isNotBlank()) messages += pr.message
                    }
                    is ApiActionResult.Error -> {
                        anyError = true
                        messages += pr.message
                    }
                }
            }
            if (updateCore) {
                statusText.text = "Установка обновления ядра…"
                val cr = withContext(Dispatchers.IO) { SpeakerApi.installCoreUpdate(item.baseUrl) }
                when (cr) {
                    is ApiActionResult.Ok -> {
                        coreOk = true
                        if (cr.message.isNotBlank()) messages += cr.message
                    }
                    is ApiActionResult.Error -> {
                        anyError = true
                        messages += cr.message
                    }
                }
            }

            if (progressDialog === dlg) {
                dlg.dismiss()
                progressDialog = null
            }
            if (isFinishing || isDestroyed) return@launch

            discovery.clearUpdateFlags(item.id, clearCore = coreOk, clearPlugins = pluginsOk)
            if (coreOk) {
                YaJarvisWidgetProvider.clearUnsupportedCache(item.id)
            }
            val summary = messages.joinToString("\n").ifBlank { "Готово" }
            MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle(if (anyError) "Обновление завершено с замечаниями" else "Обновление запущено")
                .setMessage(summary)
                .setPositiveButton("OK", null)
                .show()

            if (coreOk) {
                scope.launch {
                    delay(8000L)
                    discovery.checkSavedStatus(silent = true, checkUpdates = true)
                }
            } else {
                discovery.checkSavedStatus(silent = true, checkUpdates = true)
            }
        }
    }

    private fun showSpeakerMenu(item: SpeakerItem) {
        val entries = mutableListOf<Pair<String, () -> Unit>>()
        if (item.online && (item.hasCoreUpdate || item.pluginUpdateCount > 0)) {
            entries += "Обновить ядро / плагины" to { openSpeakerUpdateDialog(item) }
        }
        entries += getString(R.string.rename_local) to { showRenameDialog(item) }
        entries += getString(R.string.open_in_browser) to {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(item.baseUrl)))
        }
        entries += getString(R.string.copy_url) to {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("YaJarvis", item.baseUrl))
            Toast.makeText(this, R.string.url_copied, Toast.LENGTH_SHORT).show()
        }
        entries += getString(R.string.delete_from_list) to {
            discovery.remove(item.id)
            Toast.makeText(this, "Удалено: ${item.displayName}", Toast.LENGTH_SHORT).show()
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(item.displayName)
            .setItems(entries.map { it.first }.toTypedArray()) { _, which ->
                entries[which].second()
            }
            .show()
    }

    private fun showRenameDialog(item: SpeakerItem) {
        val input = EditText(this).apply {
            setText(item.alias.ifBlank { item.houseName })
            hint = "Пусто — использовать имя с колонки"
            setTextColor(getColor(R.color.yj_fg))
            setHintTextColor(getColor(R.color.yj_fg3))
            setPadding(48, 32, 48, 24)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Название в приложении")
            .setView(input)
            .setPositiveButton("Сохранить") { _, _ ->
                store.setAlias(item.id, input.text?.toString().orEmpty())
                discovery.refreshLocalLabels()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun startSpin() {
        if (b.btnRefresh.animation != null) return
        val anim = RotateAnimation(
            0f, 360f,
            Animation.RELATIVE_TO_SELF, 0.5f,
            Animation.RELATIVE_TO_SELF, 0.5f,
        ).apply {
            duration = 900
            repeatCount = Animation.INFINITE
        }
        b.btnRefresh.startAnimation(anim)
    }

    companion object {
        private const val STATUS_POLL_INTERVAL_MS = 5_000L

        internal fun pickPrimaryMediaSpeaker(items: List<SpeakerItem>): SpeakerItem? =
            items.firstOrNull { it.online && it.musicPlaying && !it.musicPaused }
                ?: items.firstOrNull { it.online && it.musicPaused }
    }
}
