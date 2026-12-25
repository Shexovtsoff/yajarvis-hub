package com.yajarvis.launcher

import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Receives text/URL shares (YouTube, YouTube Music, Yandex Music, etc.) from other Android apps
 * and plays or queues them on the selected YaJarvis speaker.
 */
class SharePlayActivity : AppCompatActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var activeDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val sharedText = intent?.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        val subject = intent?.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty()
        val target = SpeakerApi.parseShareText(sharedText, subject)
        if (target == null) {
            showSimpleError("Не найдена ссылка", "Поделитесь ссылкой на трек, видео или плейлист из YouTube, YouTube Music или Яндекс Музыки.")
            return
        }

        val store = SecretStore(this)
        val saved = store.loadSavedSpeakers()
        if (saved.isEmpty()) {
            showSimpleError("Нет сохранённых колонок", "Сначала откройте YaJarvis Hub и найдите колонку в сети.")
            return
        }

        showSpeakerPickerDialog(store, saved, target)
    }

    private fun showSpeakerPickerDialog(
        store: SecretStore,
        speakers: List<SpeakerItem>,
        target: ShareTarget,
    ) {
        val lastId = store.lastShareSpeakerId
        var selectedIdx = speakers.indexOfFirst { it.id == lastId }.coerceAtLeast(0)

        val root = LayoutInflater.from(this).inflate(R.layout.dialog_share_play, null, false)
        val tvSource = root.findViewById<TextView>(R.id.tvShareSource)
        val tvTitle = root.findViewById<TextView>(R.id.tvShareTitle)
        val tvUrl = root.findViewById<TextView>(R.id.tvShareUrl)
        val container = root.findViewById<LinearLayout>(R.id.speakersContainer)
        val btnPlay = root.findViewById<MaterialButton>(R.id.btnSharePlay)
        val btnQueue = root.findViewById<MaterialButton>(R.id.btnShareQueue)
        val btnCancel = root.findViewById<MaterialButton>(R.id.btnShareCancel)

        tvSource.text = target.sourceLabel
        if (target.titleHint.isNotBlank()) {
            tvTitle.visibility = View.VISIBLE
            tvTitle.text = target.titleHint
        } else {
            tvTitle.visibility = View.GONE
        }
        tvUrl.text = target.canonicalUrl

        val accTint = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.yj_acc))
        val mutedTint = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.yj_fg2))

        val rowViews = speakers.indices.map { i ->
            val sp = speakers[i]
            val row = LayoutInflater.from(this).inflate(R.layout.item_share_speaker, container, false)
            row.findViewById<TextView>(R.id.tvShareSpeakerName).text = sp.displayName
            row.findViewById<TextView>(R.id.tvShareSpeakerMeta).text = "${sp.ip}:${sp.port}"
            row.setOnClickListener {
                selectedIdx = i
                updateRowSelection(container, accTint, mutedTint, selectedIdx)
            }
            container.addView(row)
            row
        }
        updateRowSelection(container, accTint, mutedTint, selectedIdx)

        val dlg = MaterialAlertDialogBuilder(this)
            .setView(root)
            .setOnCancelListener { finish() }
            .create()
        activeDialog = dlg

        btnCancel.setOnClickListener {
            dlg.dismiss()
            finish()
        }
        btnQueue.setOnClickListener {
            dlg.dismiss()
            sendToSpeaker(store, speakers[selectedIdx], target, enqueue = true)
        }
        btnPlay.setOnClickListener {
            dlg.dismiss()
            sendToSpeaker(store, speakers[selectedIdx], target, enqueue = false)
        }

        dlg.show()

        // Probe saved speakers quickly in background so online/offline status is visible in the list.
        scope.launch {
            val onlineFlags = withContext(Dispatchers.IO) {
                speakers.map { SpeakerApi.probePanel(it.ip, it.port) }
            }
            if (isFinishing || isDestroyed) return@launch
            val firstOnline = onlineFlags.indexOfFirst { it }
            val lastOnline = speakers[selectedIdx].id == lastId && onlineFlags.getOrNull(selectedIdx) == true
            if (!lastOnline && firstOnline >= 0 && speakers.size > 1) {
                selectedIdx = firstOnline
                updateRowSelection(container, accTint, mutedTint, selectedIdx)
            }
            for (i in speakers.indices) {
                val online = onlineFlags[i]
                val sp = speakers[i]
                val row = rowViews[i]
                row.findViewById<View>(R.id.dotShareSpeaker).setBackgroundResource(
                    if (online) R.drawable.dot_online else R.drawable.dot_offline,
                )
                row.findViewById<TextView>(R.id.tvShareSpeakerMeta).text =
                    if (online) "в сети · ${sp.ip}" else "не в сети · ${sp.ip}"
            }
        }
    }

    private fun updateRowSelection(
        container: LinearLayout,
        accTint: ColorStateList,
        mutedTint: ColorStateList,
        selectedIdx: Int,
    ) {
        for (i in 0 until container.childCount) {
            val row = container.getChildAt(i)
            val chosen = i == selectedIdx
            row.setBackgroundResource(if (chosen) R.drawable.bg_quick_btn_active else R.drawable.bg_quick_btn)
            val rb = row.findViewById<RadioButton>(R.id.rbShareSpeaker)
            rb.isChecked = chosen
            rb.buttonTintList = if (chosen) accTint else mutedTint
        }
    }

    private fun sendToSpeaker(
        store: SecretStore,
        speaker: SpeakerItem,
        target: ShareTarget,
        enqueue: Boolean,
    ) {
        val progress = MaterialAlertDialogBuilder(this)
            .setTitle(if (enqueue) "Добавляю в очередь…" else "Включаю на ${speaker.displayName}…")
            .setMessage(target.sourceLabel)
            .setCancelable(false)
            .show()
        activeDialog = progress

        scope.launch {
            val result = withContext(Dispatchers.IO) {
                SpeakerApi.playSharedTarget(speaker.baseUrl, target, enqueue)
            }
            if (isFinishing || isDestroyed) return@launch
            progress.dismiss()
            when (result) {
                is ApiActionResult.Ok -> {
                    store.lastShareSpeakerId = speaker.id
                    YaJarvisWidgetProvider.requestRefreshAll(applicationContext)
                    if (store.mediaNotificationEnabled) {
                        MediaPlaybackService.syncIfPlaying(applicationContext, speaker.copy(online = true))
                    }
                    val verb = if (enqueue) "Добавлено в очередь" else "Включено"
                    Toast.makeText(applicationContext, "$verb: ${speaker.displayName}", Toast.LENGTH_SHORT).show()
                    finish()
                }
                is ApiActionResult.Error -> {
                    val errDlg = MaterialAlertDialogBuilder(this@SharePlayActivity)
                        .setTitle("Не удалось отправить")
                        .setMessage(result.message)
                        .setPositiveButton("Открыть панель") { _, _ ->
                            startActivity(
                                Intent(this@SharePlayActivity, SpeakerWebActivity::class.java).apply {
                                    putExtra(SpeakerWebActivity.EXTRA_ID, speaker.id)
                                    putExtra(SpeakerWebActivity.EXTRA_URL, speaker.baseUrl)
                                    putExtra(SpeakerWebActivity.EXTRA_TITLE, speaker.displayName)
                                }
                            )
                            finish()
                        }
                        .setNegativeButton("Закрыть") { _, _ -> finish() }
                        .setOnCancelListener { finish() }
                        .show()
                    activeDialog = errDlg
                }
            }
        }
    }

    private fun showSimpleError(title: String, message: String) {
        activeDialog = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("Закрыть") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    override fun onDestroy() {
        activeDialog?.dismiss()
        activeDialog = null
        scope.cancel()
        super.onDestroy()
    }
}
