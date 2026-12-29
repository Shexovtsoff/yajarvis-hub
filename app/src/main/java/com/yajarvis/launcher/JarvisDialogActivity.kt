package com.yajarvis.launcher

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.yajarvis.launcher.databinding.DialogJarvisPopupBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Компактное всплывающее окно для вызова Джарвиса с виджета рабочего стола.
 */
class JarvisDialogActivity : AppCompatActivity() {
    private lateinit var b: DialogJarvisPopupBinding
    private lateinit var store: SecretStore
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var autoTriggerPending = false
    private var bridgeAvailable = false

    private val micPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            if (AudioBridgeService.state.value.connected) {
                autoTriggerPending = false
                AudioBridgeService.trigger(this)
            } else {
                autoTriggerPending = true
            }
        } else {
            autoTriggerPending = false
            Toast.makeText(this, "Разрешите доступ к микрофону", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = DialogJarvisPopupBinding.inflate(layoutInflater)
        setContentView(b.root)
        window?.apply {
            setLayout(
                (resources.displayMetrics.widthPixels * 0.92).toInt(),
                WindowManager.LayoutParams.WRAP_CONTENT,
            )
            setGravity(Gravity.CENTER)
        }
        store = SecretStore(this)
        autoTriggerPending = intent?.getBooleanExtra(EXTRA_AUTO_TRIGGER, true) ?: true

        b.btnDlgClose.setOnClickListener { finish() }
        b.btnDlgOpenApp.setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java))
            finish()
        }
        b.btnDlgTalk.setOnClickListener { onTalkClick() }
        b.btnRouteSelf.setOnClickListener { selectRoute("self") }
        b.btnRouteStation.setOnClickListener { selectRoute("station") }
        b.btnRouteBoth.setOnClickListener { selectRoute("both") }
        b.btnRouteAll.setOnClickListener { selectRoute("all") }

        updateRouteButtons(store.bridgeReplyTarget)

        val configured = store.bridgeHost.isNotBlank() && store.bridgeToken.isNotBlank()
        if (!configured) {
            autoTriggerPending = false
            bridgeAvailable = false
            b.tvDlgStatus.text = "Сначала настройте AudioBridge в приложении"
            b.btnDlgOpenApp.visibility = View.VISIBLE
            b.btnDlgTalk.isEnabled = false
            b.btnDlgTalk.alpha = 0.5f
            JarvisVoiceWidgetProvider.refreshAll(this, false)
        } else if (AudioBridgeService.state.value.connected) {
            bridgeAvailable = true
            JarvisVoiceWidgetProvider.refreshAll(this, true)
            if (autoTriggerPending && !hasMicPermission()) {
                micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        } else {
            bridgeAvailable = false
            b.tvDlgStatus.text = "Проверяю AudioBridge..."
            b.btnDlgTalk.isEnabled = false
            b.btnDlgTalk.alpha = 0.5f
            val host = store.bridgeHost
            val port = store.bridgePort
            scope.launch(Dispatchers.IO) {
                val h = AudioBridgeService.probeHealth(host, port)
                val ok = h != null && h.bridgeConnected
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    bridgeAvailable = ok
                    JarvisVoiceWidgetProvider.refreshAll(this@JarvisDialogActivity, ok)
                    if (!ok) {
                        autoTriggerPending = false
                        b.tvDlgStatus.text = "Плагин AudioBridge не найден на $host"
                        b.btnDlgOpenApp.visibility = View.VISIBLE
                        b.btnDlgTalk.isEnabled = false
                        b.btnDlgTalk.alpha = 0.5f
                    } else {
                        b.btnDlgOpenApp.visibility = View.GONE
                        b.btnDlgTalk.isEnabled = true
                        b.btnDlgTalk.alpha = 1f
                        if (!AudioBridgeService.state.value.running) {
                            store.bridgeEnabled = true
                            AudioBridgeService.start(this@JarvisDialogActivity)
                        }
                        if (autoTriggerPending && !hasMicPermission()) {
                            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                        render(AudioBridgeService.state.value, true)
                    }
                }
            }
        }

        scope.launch {
            AudioBridgeService.state.collect { snap ->
                if (snap.connected && configured && !bridgeAvailable) {
                    bridgeAvailable = true
                    b.btnDlgOpenApp.visibility = View.GONE
                    b.btnDlgTalk.isEnabled = true
                    b.btnDlgTalk.alpha = 1f
                    JarvisVoiceWidgetProvider.refreshAll(this@JarvisDialogActivity, true)
                }
                render(snap, configured)
                if (autoTriggerPending && configured && bridgeAvailable && snap.connected && !snap.micActive) {
                    if (snap.isBusyByOther) {
                        autoTriggerPending = false
                    } else if (hasMicPermission()) {
                        autoTriggerPending = false
                        AudioBridgeService.trigger(this@JarvisDialogActivity)
                    }
                }
            }
        }
        scope.launch {
            AudioBridgeService.toasts.collect { msg ->
                Toast.makeText(this@JarvisDialogActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun onTalkClick() {
        val snap = AudioBridgeService.state.value
        if (!snap.connected) {
            if (bridgeAvailable && store.bridgeHost.isNotBlank() && store.bridgeToken.isNotBlank()) {
                autoTriggerPending = true
                store.bridgeEnabled = true
                AudioBridgeService.start(this)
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
                "Микрофон занят: ${snap.busyByName ?: "другое устройство"}",
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        if (!hasMicPermission()) {
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        AudioBridgeService.trigger(this)
    }

    private fun selectRoute(route: String) {
        store.bridgeReplyTarget = route
        updateRouteButtons(route)
        AudioBridgeService.notifyConfigChanged(this)
    }

    private fun updateRouteButtons(active: String) {
        val buttons: List<Pair<String, MaterialButton>> = listOf(
            "self" to b.btnRouteSelf,
            "station" to b.btnRouteStation,
            "both" to b.btnRouteBoth,
            "all" to b.btnRouteAll,
        )
        val acc = ContextCompat.getColor(this, R.color.yj_acc)
        val accSoft = ContextCompat.getColor(this, R.color.yj_acc_soft)
        val accInk = ContextCompat.getColor(this, R.color.yj_acc_ink)
        val line = ContextCompat.getColor(this, R.color.yj_line2)
        val fg2 = ContextCompat.getColor(this, R.color.yj_fg2)
        for ((key, btn) in buttons) {
            val selected = key == active
            btn.backgroundTintList = ColorStateList.valueOf(
                if (selected) accSoft else android.graphics.Color.TRANSPARENT
            )
            btn.strokeColor = ColorStateList.valueOf(if (selected) acc else line)
            btn.setTextColor(if (selected) accInk else fg2)
        }
    }

    private fun render(snap: AudioBridgeSnapshot, configured: Boolean) {
        b.tvDlgTitle.text = snap.nodeName.ifBlank { store.bridgeNodeName }.ifBlank { "Джарвис" }
        if (!configured || !bridgeAvailable) return
        b.tvDlgStatus.text = when {
            snap.isBusyByOther -> "Микрофон занят: ${snap.busyByName ?: "другое устройство"}"
            snap.connected && snap.micActive ->
                if (snap.aecActive) "${snap.statusText} · AEC" else snap.statusText
            snap.connected -> "Готов · ответ: ${AudioBridgeProtocol.replyTargetLabel(snap.replyTarget)}"
            else -> snap.statusText
        }
        val dotColor = when {
            snap.connected && snap.micActive -> R.color.yj_acc
            snap.connected && snap.isBusyByOther -> R.color.yj_acc_ink
            snap.connected -> R.color.yj_ok
            snap.errorText.isNotBlank() -> R.color.yj_bad
            else -> R.color.yj_fg3
        }
        b.dlgBridgeDot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, dotColor))
        when {
            !snap.connected -> {
                b.btnDlgTalk.text = "Подключить"
                b.btnDlgTalk.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.yj_raise2))
                b.btnDlgTalk.setTextColor(ContextCompat.getColor(this, R.color.yj_fg))
                b.btnDlgTalk.iconTint = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.yj_fg))
            }
            snap.micActive -> {
                b.btnDlgTalk.text = "Стоп"
                b.btnDlgTalk.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.yj_bad))
                b.btnDlgTalk.setTextColor(ContextCompat.getColor(this, R.color.yj_bg0))
                b.btnDlgTalk.iconTint = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.yj_bg0))
            }
            snap.isBusyByOther -> {
                b.btnDlgTalk.text = "Микрофон занят"
                b.btnDlgTalk.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.yj_acc_soft))
                b.btnDlgTalk.setTextColor(ContextCompat.getColor(this, R.color.yj_acc_ink))
                b.btnDlgTalk.iconTint = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.yj_acc_ink))
            }
            else -> {
                b.btnDlgTalk.text = "Джарвис"
                b.btnDlgTalk.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.yj_acc))
                b.btnDlgTalk.setTextColor(ContextCompat.getColor(this, R.color.yj_bg0))
                b.btnDlgTalk.iconTint = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.yj_bg0))
            }
        }
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    companion object {
        const val EXTRA_AUTO_TRIGGER = "auto_trigger"
    }
}
