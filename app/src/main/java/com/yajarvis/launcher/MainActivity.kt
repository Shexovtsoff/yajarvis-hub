package com.yajarvis.launcher

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.animation.Animation
import android.view.animation.RotateAnimation
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.yajarvis.launcher.databinding.ActivityMainBinding
import com.yajarvis.launcher.databinding.DialogSettingsBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    private lateinit var b: ActivityMainBinding
    private lateinit var store: SecretStore
    private lateinit var adapter: SpeakerAdapter
    private lateinit var discovery: SpeakerDiscovery
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var subnets: List<LocalSubnet> = emptyList()
    private var selectedSubnet: LocalSubnet? = null
    private var pollJob: Job? = null

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Permission result handled cleanly on next notification attempt. */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        store = SecretStore(this)

        adapter = SpeakerAdapter(
            onClick = { openSpeaker(it) },
            onLongClick = { showSpeakerMenu(it) },
        )
        b.rvSpeakers.layoutManager = LinearLayoutManager(this)
        b.rvSpeakers.adapter = adapter

        b.swipeRefresh.setColorSchemeResources(R.color.yj_acc)
        b.swipeRefresh.setProgressBackgroundColorSchemeResource(R.color.yj_card)
        b.swipeRefresh.setOnRefreshListener { startDiscovery() }

        b.btnRefresh.setOnClickListener { startDiscovery() }
        b.btnSettings.setOnClickListener { showSettingsDialog() }
        b.btnNetwork.setOnClickListener { showNetworkPicker() }

        discovery = SpeakerDiscovery(this, store, scope) { items, scanning, status ->
            runOnUiThread {
                adapter.submitList(items)
                b.swipeRefresh.isRefreshing = false
                b.scanBar.visibility = if (scanning) View.VISIBLE else View.GONE
                if (status != null) b.tvScanStatus.text = status
                b.emptyView.visibility = if (!scanning && items.isEmpty()) View.VISIBLE else View.GONE
                if (scanning) startSpin() else b.btnRefresh.clearAnimation()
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
    }

    override fun onResume() {
        super.onResume()
        discovery.refreshLocalLabels()
        startStatusPolling()
    }

    override fun onPause() {
        stopStatusPolling()
        super.onPause()
    }

    private fun startStatusPolling() {
        stopStatusPolling()
        val intervalSec = store.pollIntervalSec
        if (intervalSec <= 0) return
        pollJob = scope.launch {
            while (isActive) {
                if (discovery.hasSaved()) {
                    discovery.checkSavedStatus(silent = true)
                }
                delay(intervalSec * 1000L)
            }
        }
    }

    private fun stopStatusPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    override fun onDestroy() {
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
        val formatPoll: (Int) -> String = { sec -> if (sec <= 0) "Выкл." else "$sec с" }
        val initPoll = store.pollIntervalSec
        db.sliderPoll.value = initPoll.toFloat()
        db.tvPollValue.text = formatPoll(initPoll)
        db.sliderPoll.addOnChangeListener { _, value, _ ->
            db.tvPollValue.text = formatPoll(value.toInt())
        }
        val formatBg: (Int) -> String = { min -> if (min % 60 == 0) "${min / 60} ч" else "$min мин" }
        val initBg = ((store.bgUpdateIntervalMin + 7) / 15 * 15).coerceIn(15, 180)
        db.sliderBgUpdate.value = initBg.toFloat()
        db.tvBgUpdateValue.text = formatBg(initBg)
        db.sliderBgUpdate.addOnChangeListener { _, value, _ ->
            db.tvBgUpdateValue.text = formatBg(value.toInt())
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Настройки")
            .setView(db.root)
            .setPositiveButton("Сохранить") { _, _ ->
                val scanChanged = store.subnetScanEnabled != db.swSubnetScan.isChecked
                store.subnetScanEnabled = db.swSubnetScan.isChecked
                store.pollIntervalSec = db.sliderPoll.value.toInt()
                store.notifyCoreUpdates = db.swNotifyCore.isChecked
                store.notifyPluginUpdates = db.swNotifyPlugins.isChecked
                store.bgUpdateIntervalMin = db.sliderBgUpdate.value.toInt()
                requestNotificationPermissionIfNeeded()
                syncUpdateWorker()
                startStatusPolling()
                if (scanChanged) startDiscovery()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun syncUpdateWorker() {
        UpdateCheckWorker.schedule(
            this,
            store.notifyCoreUpdates || store.notifyPluginUpdates,
            store.bgUpdateIntervalMin,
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

    private fun showSpeakerMenu(item: SpeakerItem) {
        val actions = arrayOf(
            getString(R.string.rename_local),
            getString(R.string.open_in_browser),
            getString(R.string.copy_url),
            getString(R.string.delete_from_list),
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(item.displayName)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> showRenameDialog(item)
                    1 -> startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(item.baseUrl)))
                    2 -> {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("YaJarvis", item.baseUrl))
                        Toast.makeText(this, R.string.url_copied, Toast.LENGTH_SHORT).show()
                    }
                    3 -> {
                        discovery.remove(item.id)
                        Toast.makeText(this, "Удалено: ${item.displayName}", Toast.LENGTH_SHORT).show()
                    }
                }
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
}
