package com.yajarvis.launcher

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Native dialog activity mirroring YaJarvis panel's OutputPicker.svelte:
 * multiroom 3+, stereo pairs (L/R), 1-click merge/unpair, swap L↔R,
 * sync volume, channel check, follower detach, and online virtual speakers.
 */
class OutputPickerActivity : AppCompatActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var activeDialog: AlertDialog? = null

    private var speakerId: String = ""
    private var baseUrl: String = ""
    private var speakerName: String = "YaJarvis"

    private var snapshot: OutputsSnapshot? = null
    private var stereoView: Boolean = false
    private var selectedPartnerId: String = ""
    private var busy: Boolean = false
    private var checkingAudio: Boolean = false

    private lateinit var tvTitle: TextView
    private lateinit var tvSubtitle: TextView
    private lateinit var pbBusy: LinearProgressIndicator
    private lateinit var presetsRow: LinearLayout
    private lateinit var btnPresetAll: MaterialButton
    private lateinit var btnPresetStereo: MaterialButton
    private lateinit var followerBanner: LinearLayout
    private lateinit var tvFollowerText: TextView
    private lateinit var btnLeaveFollower: TextView
    private lateinit var stateContainer: LinearLayout
    private lateinit var tvStateMessage: TextView
    private lateinit var btnOpenPanel: MaterialButton
    private lateinit var scrollContent: ScrollView
    private lateinit var contentContainer: LinearLayout
    private lateinit var btnBackToList: MaterialButton
    private lateinit var btnDone: MaterialButton

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        speakerId = intent?.getStringExtra(EXTRA_SPEAKER_ID).orEmpty()
        baseUrl = intent?.getStringExtra(EXTRA_BASE_URL).orEmpty()
        speakerName = intent?.getStringExtra(EXTRA_SPEAKER_NAME).orEmpty().ifBlank { "YaJarvis" }

        if (baseUrl.isBlank()) {
            finish()
            return
        }

        val root = LayoutInflater.from(this).inflate(R.layout.dialog_output_picker, null, false)
        tvTitle = root.findViewById(R.id.tvOutputTitle)
        tvSubtitle = root.findViewById(R.id.tvOutputSubtitle)
        pbBusy = root.findViewById(R.id.pbOutputBusy)
        presetsRow = root.findViewById(R.id.presetsRow)
        btnPresetAll = root.findViewById(R.id.btnPresetAll)
        btnPresetStereo = root.findViewById(R.id.btnPresetStereo)
        followerBanner = root.findViewById(R.id.followerBanner)
        tvFollowerText = root.findViewById(R.id.tvFollowerText)
        btnLeaveFollower = root.findViewById(R.id.btnLeaveFollower)
        stateContainer = root.findViewById(R.id.stateContainer)
        tvStateMessage = root.findViewById(R.id.tvStateMessage)
        btnOpenPanel = root.findViewById(R.id.btnOpenPanel)
        scrollContent = root.findViewById(R.id.scrollContent)
        contentContainer = root.findViewById(R.id.contentContainer)
        btnBackToList = root.findViewById(R.id.btnBackToList)
        btnDone = root.findViewById(R.id.btnOutputDone)

        tvSubtitle.text = speakerName

        btnPresetAll.setOnClickListener {
            if (busy || checkingAudio) return@setOnClickListener
            stereoView = false
            sendCommand(SpeakerApi.buildOutputAllPayload())
        }
        btnPresetStereo.setOnClickListener {
            if (busy || checkingAudio) return@setOnClickListener
            stereoView = !stereoView
            scrollContent.scrollTo(0, 0)
            render()
        }
        btnLeaveFollower.setOnClickListener {
            if (busy || checkingAudio) return@setOnClickListener
            sendCommand(SpeakerApi.buildOutputLeaveFollowerPayload())
        }
        btnBackToList.setOnClickListener {
            if (busy || checkingAudio) return@setOnClickListener
            stereoView = false
            scrollContent.scrollTo(0, 0)
            render()
        }
        btnDone.setOnClickListener {
            if (!busy && !checkingAudio) finish()
        }
        btnOpenPanel.setOnClickListener {
            startActivity(
                Intent(this, SpeakerWebActivity::class.java).apply {
                    putExtra(SpeakerWebActivity.EXTRA_ID, speakerId)
                    putExtra(SpeakerWebActivity.EXTRA_URL, baseUrl)
                    putExtra(SpeakerWebActivity.EXTRA_TITLE, speakerName)
                }
            )
            finish()
        }

        val dlg = MaterialAlertDialogBuilder(this)
            .setView(root)
            .setOnCancelListener { finish() }
            .create()
        activeDialog = dlg
        dlg.show()

        loadOutputs()
    }

    private fun loadOutputs() {
        pbBusy.visibility = View.VISIBLE
        stateContainer.visibility = View.GONE
        presetsRow.visibility = View.GONE
        followerBanner.visibility = View.GONE
        scrollContent.visibility = View.GONE
        btnBackToList.visibility = View.GONE

        scope.launch {
            val result = withContext(Dispatchers.IO) {
                SpeakerApi.fetchOutputsSnapshot(baseUrl)
            }
            if (isFinishing || isDestroyed) return@launch
            pbBusy.visibility = View.GONE
            when (result) {
                is OutputsFetchResult.Supported -> {
                    snapshot = result.snapshot
                    tvSubtitle.text = result.snapshot.activeLabel.ifBlank { speakerName }
                    render()
                }
                OutputsFetchResult.Unsupported -> {
                    showState(
                        "Это ядро не поддерживает переключение устройств вывода. Обновите прошивку колонки.",
                        showOpenPanel = false,
                    )
                }
                OutputsFetchResult.Unauthorized -> {
                    showState(
                        "Войдите в веб-панель колонки, чтобы управлять устройствами вывода.",
                        showOpenPanel = true,
                    )
                }
                is OutputsFetchResult.Error -> {
                    showState(result.message, showOpenPanel = false)
                }
            }
        }
    }

    private fun showState(message: String, showOpenPanel: Boolean) {
        activeDialog?.setCancelable(true)
        presetsRow.visibility = View.GONE
        followerBanner.visibility = View.GONE
        scrollContent.visibility = View.GONE
        btnBackToList.visibility = View.GONE
        stateContainer.visibility = View.VISIBLE
        tvStateMessage.text = message
        btnOpenPanel.visibility = if (showOpenPanel) View.VISIBLE else View.GONE
    }

    private fun sendCommand(payloadJson: String) {
        if (busy || checkingAudio) return
        busy = true
        pbBusy.visibility = View.VISIBLE
        render()
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                SpeakerApi.sendOutputCommand(baseUrl, payloadJson)
            }
            if (isFinishing || isDestroyed) return@launch
            busy = false
            pbBusy.visibility = View.GONE
            when (res) {
                is OutputsCommandResult.Ok -> {
                    snapshot = res.snapshot
                    outputsDirty.set(true)
                    tvSubtitle.text = res.snapshot.displayRouteLabel.ifBlank { speakerName }
                    MediaPlaybackService.requestImmediateRefresh()
                    YaJarvisWidgetProvider.requestRefreshAll(applicationContext)
                    OutputTileService.requestRefresh(applicationContext)
                    render()
                }
                is OutputsCommandResult.Error -> {
                    Toast.makeText(this@OutputPickerActivity, res.message, Toast.LENGTH_SHORT).show()
                    render()
                }
            }
        }
    }

    private fun runCheckChannels(partnerId: String) {
        if (busy || checkingAudio || partnerId.isBlank()) return
        checkingAudio = true
        pbBusy.visibility = View.VISIBLE
        render()
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                SpeakerApi.checkStereoChannels(baseUrl, partnerId)
            }
            if (isFinishing || isDestroyed) return@launch
            checkingAudio = false
            pbBusy.visibility = View.GONE
            val msg = when (res) {
                is ApiActionResult.Ok -> res.message.ifBlank { "Проверка каналов выполнена" }
                is ApiActionResult.Error -> res.message
            }
            Toast.makeText(this@OutputPickerActivity, msg, Toast.LENGTH_SHORT).show()
            render()
        }
    }

    private fun render() {
        val snap = snapshot ?: return
        if (!snap.canStereo && stereoView) {
            stereoView = false
        }

        val locked = busy || checkingAudio
        activeDialog?.setCancelable(!locked)
        val physicalOutputs = snap.outputs.filter { it.group != "virtual" }
        val virtualOutputs = snap.outputs.filter { it.group == "virtual" && it.online }
        val physicalPeers = physicalOutputs.filter { it.kind == "house" }
        val onlinePeers = physicalPeers.filter { it.online }
        val stereoActive = snap.stereoSide == "left" || snap.stereoSide == "right"
        val activePartnerId = snap.stereoPartnerId
        val partnerId = when {
            onlinePeers.any { it.houseId == selectedPartnerId } -> selectedPartnerId
            activePartnerId.isNotEmpty() && onlinePeers.any { it.houseId == activePartnerId } -> activePartnerId
            else -> onlinePeers.firstOrNull()?.houseId.orEmpty()
        }
        val partnerName = onlinePeers.firstOrNull { it.houseId == partnerId }?.label ?: "Вторая колонка"

        tvTitle.text = if (stereoView) "Стереопара" else "Выберите устройство"
        tvSubtitle.text = snap.displayRouteLabel.ifBlank { snap.localName }

        // Presets row
        presetsRow.visibility = View.VISIBLE
        val canAll = snap.onlineCount >= 2
        stylePresetButton(btnPresetAll, active = snap.allActive && !stereoView, enabled = canAll && !snap.isFollower && !locked)
        btnPresetStereo.visibility = if (snap.canStereo) View.VISIBLE else View.GONE
        btnPresetStereo.text = if (stereoActive) "Стереопара · L/R" else "Стереопара"
        stylePresetButton(btnPresetStereo, active = stereoActive || stereoView, enabled = !locked)

        // Follower banner
        if (snap.isFollower) {
            followerBanner.visibility = View.VISIBLE
            val lead = snap.leadName.ifBlank { "Ведущая колонка" }
            tvFollowerText.text = "Ведомая колонка в паре с «$lead»"
            btnLeaveFollower.isEnabled = !locked
            btnLeaveFollower.alpha = if (locked) 0.45f else 1f
        } else {
            followerBanner.visibility = View.GONE
        }

        stateContainer.visibility = View.GONE
        scrollContent.visibility = View.VISIBLE
        contentContainer.removeAllViews()

        if (!snap.isFollower && (!snap.available || snap.onlineCount < 2) && !stereoView) {
            val note = TextView(this).apply {
                text = "Нет других доступных колонок в сети"
                setTextColor(getColor(R.color.yj_fg2))
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(8), dp(12), dp(12))
            }
            contentContainer.addView(note)
        }

        if (stereoView) {
            renderStereoView(snap, onlinePeers, partnerId, partnerName, locked)
            btnBackToList.visibility = View.VISIBLE
            btnBackToList.isEnabled = !locked
        } else {
            renderMainView(snap, physicalOutputs, virtualOutputs, physicalPeers, stereoActive, locked)
            btnBackToList.visibility = View.GONE
        }

        btnDone.isEnabled = !locked
        updateScrollHeight()
    }

    private fun updateScrollHeight() {
        val lp = scrollContent.layoutParams ?: return
        if (lp.height != ViewGroup.LayoutParams.WRAP_CONTENT) {
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
            scrollContent.layoutParams = lp
        }
        scrollContent.post {
            if (isFinishing || isDestroyed) return@post
            val rootView = scrollContent.parent as? View ?: return@post
            val nonScrollH = (rootView.height - scrollContent.height).coerceAtLeast(dp(180))
            val maxDialogH = (resources.displayMetrics.heightPixels * 0.86f).toInt()
            val maxScrollPx = (maxDialogH - nonScrollH).coerceAtLeast(dp(180))
            val curLp = scrollContent.layoutParams ?: return@post
            if (contentContainer.height > maxScrollPx && curLp.height != maxScrollPx) {
                curLp.height = maxScrollPx
                scrollContent.layoutParams = curLp
            }
        }
    }

    private fun renderMainView(
        snap: OutputsSnapshot,
        physicalOutputs: List<OutputDeviceItem>,
        virtualOutputs: List<OutputDeviceItem>,
        physicalPeers: List<OutputDeviceItem>,
        stereoActive: Boolean,
        locked: Boolean,
    ) {
        val showGroupHeaders = physicalOutputs.isNotEmpty() && virtualOutputs.isNotEmpty()
        val stereoPartnerItem = if (stereoActive && snap.stereoPartnerId.isNotEmpty()) {
            physicalPeers.firstOrNull { it.houseId == snap.stereoPartnerId }
        } else {
            null
        }
        val otherPhysicalOutputs = if (stereoPartnerItem != null) {
            physicalOutputs.filter { it.kind != "station" && it.houseId != stereoPartnerItem.houseId }
        } else {
            physicalOutputs
        }
        val activePhysicalStation = physicalOutputs.any { it.kind == "station" && it.active }
        val activePhysicalPeers = physicalPeers.filter { it.online && it.active }
        val mergeTargetPeer = if (!snap.isFollower && !stereoActive && activePhysicalStation && activePhysicalPeers.size == 1) {
            activePhysicalPeers.first()
        } else {
            null
        }

        if (physicalOutputs.isNotEmpty()) {
            if (showGroupHeaders) {
                contentContainer.addView(makeGroupLabel("КОЛОНКИ В ДОМЕ"))
            }
            if (stereoPartnerItem != null) {
                contentContainer.addView(makeMergedStereoCard(snap, stereoPartnerItem, locked))
            }
            if (otherPhysicalOutputs.isNotEmpty()) {
                contentContainer.addView(
                    makeDeviceCard(
                        items = otherPhysicalOutputs,
                        isFollower = snap.isFollower,
                        locked = locked,
                        onReorder = { reordered ->
                            val stereoHead = if (stereoPartnerItem != null) {
                                listOf("station", "house:${stereoPartnerItem.houseId}")
                            } else {
                                emptyList()
                            }
                            applyLocalReorderAndSend(
                                stereoHead + reordered.map { it.id } + virtualOutputs.map { it.id },
                            )
                        },
                    ),
                )
            }
            if (mergeTargetPeer != null) {
                val mergeBtn = MaterialButton(this).apply {
                    text = "Объединить в стереопару (${snap.localName} + ${mergeTargetPeer.label})"
                    isAllCaps = false
                    textSize = 13f
                    setTextColor(Color.WHITE)
                    icon = ContextCompat.getDrawable(this@OutputPickerActivity, R.drawable.ic_stereo_pair)
                    iconTint = ColorStateList.valueOf(Color.WHITE)
                    iconSize = dp(18)
                    iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
                    backgroundTintList = ColorStateList.valueOf(Color.parseColor("#1AFFFFFF"))
                    strokeColor = ColorStateList.valueOf(Color.parseColor("#33FFFFFF"))
                    strokeWidth = dp(1)
                    cornerRadius = dp(14)
                    insetTop = 0
                    insetBottom = 0
                    isEnabled = !locked
                    alpha = if (locked) 0.45f else 1f
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        topMargin = dp(8)
                    }
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    setOnClickListener {
                        selectedPartnerId = mergeTargetPeer.houseId
                        sendCommand(SpeakerApi.buildOutputStereoPayload(mergeTargetPeer.houseId, "left"))
                    }
                }
                contentContainer.addView(mergeBtn)
            }
        }

        if (virtualOutputs.isNotEmpty()) {
            if (showGroupHeaders) {
                contentContainer.addView(makeGroupLabel("ВИРТУАЛЬНЫЕ КОЛОНКИ", topMarginDp = 12))
            }
            contentContainer.addView(
                makeDeviceCard(
                    items = virtualOutputs,
                    isFollower = snap.isFollower,
                    locked = locked,
                    onReorder = { reordered ->
                        val stereoHead = if (stereoPartnerItem != null) {
                            listOf("station", "house:${stereoPartnerItem.houseId}")
                        } else {
                            emptyList()
                        }
                        applyLocalReorderAndSend(
                            stereoHead + otherPhysicalOutputs.map { it.id } + reordered.map { it.id },
                        )
                    },
                ),
            )
        }
    }

    private fun applyLocalReorderAndSend(order: List<String>) {
        val cur = snapshot ?: return
        val byId = cur.outputs.associateBy { it.id }
        val nextList = mutableListOf<OutputDeviceItem>()
        for (id in order) {
            byId[id]?.let { nextList += it }
        }
        for (item in cur.outputs) {
            if (nextList.none { it.id == item.id }) nextList += item
        }
        snapshot = cur.copy(outputs = nextList)
        sendCommand(SpeakerApi.buildOutputOrderPayload(order))
    }

    private fun modelLabel(model: String): String = when (model.trim().lowercase()) {
        "mini1" -> "Станция Мини"
        "mini2" -> "Станция Мини 2"
        "mini3" -> "Станция Мини 3"
        "mini3pro" -> "Станция Мини 3 Про"
        "lite" -> "Станция Лайт"
        "lite2" -> "Станция Лайт 2"
        "midi" -> "Станция Миди"
        "station1" -> "Станция 1"
        "station2" -> "Станция 2"
        "station3" -> "Станция 3"
        "max" -> "Станция Макс"
        "street" -> "Станция Стрит"
        "fiero" -> "Fiero Hi"
        "hub" -> "Умный хаб"
        "jbl" -> "JBL Link"
        else -> ""
    }

    private fun iconResFor(item: OutputDeviceItem): Int {
        if (item.kind == "station" || item.kind == "house") {
            return R.drawable.ic_speaker_device
        }
        return when (item.icon.trim().lowercase()) {
            "phone", "телефон", "смартфон", "smartphone" -> R.drawable.ic_phone_device
            "headphones", "наушники" -> R.drawable.ic_headphones_device
            "tv", "телевизор", "тв" -> R.drawable.ic_tv_device
            "speaker", "колонка" -> R.drawable.ic_speaker_device
            else -> R.drawable.ic_virtual_device
        }
    }

    private fun renderStereoView(
        snap: OutputsSnapshot,
        onlinePeers: List<OutputDeviceItem>,
        partnerId: String,
        partnerName: String,
        locked: Boolean,
    ) {
        val head = TextView(this).apply {
            text = "Стереопара (2 колонки · L/R)"
            setTextColor(Color.WHITE)
            textSize = 14.5f
            setTypeface(typeface, Typeface.BOLD)
        }
        val hint = TextView(this).apply {
            text = if (snap.hasVirtual) {
                "Одна колонка играет левый канал, другая правый. Виртуальные колонки можно подключать дополнительно; при выборе трёх физических и больше включается мультирум."
            } else {
                "Одна колонка играет левый канал, другая правый. Если выбрать три колонки и больше, все играют одинаково."
            }
            setTextColor(getColor(R.color.yj_fg2))
            textSize = 12f
            setLineSpacing(dp(2).toFloat(), 1f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(2)
                bottomMargin = dp(6)
            }
        }
        contentContainer.addView(head)
        contentContainer.addView(hint)

        if (onlinePeers.size > 1) {
            contentContainer.addView(makeGroupLabel("ВТОРАЯ КОЛОНКА", topMarginDp = 4))
            val hsv = HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    bottomMargin = dp(10)
                }
            }
            val chipRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            for (peer in onlinePeers) {
                val active = peer.houseId == partnerId
                val chip = MaterialButton(this).apply {
                    text = peer.label
                    isAllCaps = false
                    textSize = 12.5f
                    insetTop = 0
                    insetBottom = 0
                    cornerRadius = dp(999)
                    minimumWidth = 0
                    minWidth = 0
                    minHeight = dp(34)
                    setPadding(dp(12), dp(6), dp(12), dp(6))
                    setTextColor(if (active) Color.parseColor("#111116") else getColor(R.color.yj_fg))
                    backgroundTintList = ColorStateList.valueOf(
                        if (active) getColor(R.color.yj_acc) else getColor(R.color.yj_raise)
                    )
                    strokeColor = ColorStateList.valueOf(
                        if (active) getColor(R.color.yj_acc) else getColor(R.color.yj_line2)
                    )
                    strokeWidth = dp(1)
                    isEnabled = !locked
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        marginEnd = dp(6)
                    }
                    setOnClickListener {
                        selectedPartnerId = peer.houseId
                        render()
                    }
                }
                chipRow.addView(chip)
            }
            hsv.addView(chipRow)
            contentContainer.addView(hsv)
        }

        // 3 stereo mode radio options
        val modeCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(this@OutputPickerActivity, R.drawable.bg_output_card)
        }
        val modes = listOf(
            Triple("left", "L" to snap.localName, "R" to partnerName),
            Triple("right", "R" to snap.localName, "L" to partnerName),
            Triple("both", null, null),
        )
        modes.forEachIndexed { idx, (side, first, second) ->
            if (idx > 0) modeCard.addView(makeDivider())
            val isChecked = snap.stereoSide == side && snap.stereoPartnerId == partnerId
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(10), dp(14), dp(10))
                isClickable = true
                isFocusable = true
                isEnabled = partnerId.isNotEmpty() && !locked
                alpha = if (partnerId.isEmpty() || locked) 0.45f else 1f
                setOnClickListener {
                    if (partnerId.isNotEmpty()) {
                        sendCommand(SpeakerApi.buildOutputStereoPayload(partnerId, side))
                    }
                }
            }
            val labelWrap = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            if (first != null && second != null) {
                labelWrap.addView(makeChannelBadge(first.first))
                labelWrap.addView(makeInlineName(first.second))
                labelWrap.addView(TextView(this).apply {
                    text = "+"
                    setTextColor(getColor(R.color.yj_fg3))
                    textSize = 13f
                    setPadding(dp(6), 0, dp(6), 0)
                })
                labelWrap.addView(makeChannelBadge(second.first))
                labelWrap.addView(makeInlineName(second.second))
            } else {
                labelWrap.addView(TextView(this).apply {
                    text = "Обе колонки (обычное стерео)"
                    setTextColor(getColor(R.color.yj_fg))
                    textSize = 14f
                    setTypeface(typeface, Typeface.BOLD)
                })
            }
            val radio = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply {
                    marginStart = dp(10)
                }
                background = ContextCompat.getDrawable(
                    this@OutputPickerActivity,
                    if (isChecked) R.drawable.bg_radio_on else R.drawable.bg_radio_off,
                )
            }
            row.addView(labelWrap)
            row.addView(radio)
            modeCard.addView(row)
        }
        contentContainer.addView(modeCard)

        // Volume sync toggle card
        val syncCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ContextCompat.getDrawable(this@OutputPickerActivity, R.drawable.bg_output_card)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            isClickable = true
            isFocusable = true
            isEnabled = !locked
            alpha = if (locked) 0.45f else 1f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(8)
            }
            setOnClickListener {
                sendCommand(SpeakerApi.buildOutputSyncVolumePayload(!snap.syncVolume))
            }
        }
        val syncTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        syncTextCol.addView(TextView(this).apply {
            text = "Синхронизация громкости"
            setTextColor(getColor(R.color.yj_fg))
            textSize = 14.5f
            setTypeface(typeface, Typeface.BOLD)
        })
        syncTextCol.addView(TextView(this).apply {
            text = "Общая громкость с кнопок, голоса и панели"
            setTextColor(getColor(R.color.yj_fg2))
            textSize = 12f
        })
        val syncCheck = makeCheckboxView(snap.syncVolume)
        syncCard.addView(syncTextCol)
        syncCard.addView(syncCheck)
        contentContainer.addView(syncCard)

        // Actions when stereo/pair active
        if (snap.stereoSide != "off") {
            val actionsRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = dp(8)
                    bottomMargin = dp(2)
                }
            }
            val checkTargetId = snap.stereoPartnerId.ifBlank { partnerId }
            val btnCheck = MaterialButton(this).apply {
                text = if (checkingAudio) "Проверяю…" else "Проверить L/R"
                isAllCaps = false
                textSize = 12.5f
                minWidth = 0
                minimumWidth = 0
                minHeight = dp(42)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(getColor(R.color.yj_fg))
                backgroundTintList = ColorStateList.valueOf(getColor(R.color.yj_raise))
                strokeColor = ColorStateList.valueOf(getColor(R.color.yj_line2))
                strokeWidth = dp(1)
                cornerRadius = dp(12)
                insetTop = 0
                insetBottom = 0
                setPadding(dp(8), dp(6), dp(8), dp(6))
                isEnabled = checkTargetId.isNotEmpty() && !locked
                layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply {
                    marginEnd = dp(4)
                }
                setOnClickListener { runCheckChannels(checkTargetId) }
            }
            val btnOff = TextView(this).apply {
                text = "Отключить пару"
                gravity = Gravity.CENTER
                textSize = 12.5f
                minHeight = dp(42)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(8), dp(6), dp(8), dp(6))
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.parseColor("#FFB4B4"))
                background = ContextCompat.getDrawable(this@OutputPickerActivity, R.drawable.bg_output_danger_btn)
                isClickable = true
                isFocusable = true
                isEnabled = !locked
                alpha = if (locked) 0.45f else 1f
                layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply {
                    marginStart = dp(4)
                }
                setOnClickListener {
                    sendCommand(SpeakerApi.buildOutputStereoPayload("", "off"))
                }
            }
            actionsRow.addView(btnCheck)
            actionsRow.addView(btnOff)
            contentContainer.addView(actionsRow)
        }
    }

    private fun makeMergedStereoCard(
        snap: OutputsSnapshot,
        partner: OutputDeviceItem,
        locked: Boolean,
    ): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(this@OutputPickerActivity, R.drawable.bg_output_card)
            setPadding(dp(14), dp(13), dp(14), dp(13))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(8)
            }
        }
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_stereo_pair)
            layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
        })
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(12)
            }
        }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val localCh = if (snap.stereoSide == "left") "L" else "R"
        val partnerCh = if (snap.stereoSide == "left") "R" else "L"
        titleRow.addView(makeChannelBadge(localCh))
        titleRow.addView(makeInlineName(snap.localName))
        titleRow.addView(TextView(this).apply {
            text = "+"
            setTextColor(getColor(R.color.yj_fg3))
            textSize = 13f
            setPadding(dp(6), 0, dp(6), 0)
        })
        titleRow.addView(makeChannelBadge(partnerCh))
        titleRow.addView(makeInlineName(partner.label))
        textCol.addView(titleRow)
        textCol.addView(TextView(this).apply {
            text = "стереопара · синхронно"
            setTextColor(getColor(R.color.yj_fg2))
            textSize = 12f
            setPadding(0, dp(2), 0, 0)
        })
        topRow.addView(textCol)
        card.addView(topRow)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(11)
            }
        }
        val btnSwap = MaterialButton(this).apply {
            text = "Поменять L ↔ R"
            isAllCaps = false
            textSize = 12.5f
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(40)
            maxLines = 2
            setTextColor(getColor(R.color.yj_fg))
            backgroundTintList = ColorStateList.valueOf(getColor(R.color.yj_raise2))
            strokeColor = ColorStateList.valueOf(getColor(R.color.yj_line2))
            strokeWidth = dp(1)
            cornerRadius = dp(10)
            insetTop = 0
            insetBottom = 0
            setPadding(dp(8), dp(8), dp(8), dp(8))
            isEnabled = !locked
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(4)
            }
            setOnClickListener {
                val nextSide = if (snap.stereoSide == "left") "right" else "left"
                sendCommand(SpeakerApi.buildOutputStereoPayload(partner.houseId, nextSide))
            }
        }
        val btnUnpair = TextView(this).apply {
            text = "Разъединить"
            gravity = Gravity.CENTER
            textSize = 12.5f
            minHeight = dp(40)
            maxLines = 2
            setPadding(dp(8), dp(10), dp(8), dp(10))
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#FFB4B4"))
            background = ContextCompat.getDrawable(this@OutputPickerActivity, R.drawable.bg_output_danger_btn)
            isClickable = true
            isFocusable = true
            isEnabled = !locked
            alpha = if (locked) 0.45f else 1f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(4)
            }
            setOnClickListener {
                sendCommand(SpeakerApi.buildOutputStereoPayload("", "off"))
            }
        }
        btnRow.addView(btnSwap)
        btnRow.addView(btnUnpair)
        card.addView(btnRow)
        return card
    }

    private fun makeDeviceCard(
        items: List<OutputDeviceItem>,
        isFollower: Boolean,
        locked: Boolean,
        onReorder: ((List<OutputDeviceItem>) -> Unit)? = null,
    ): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(this@OutputPickerActivity, R.drawable.bg_output_card)
            clipChildren = false
            clipToPadding = false
        }
        val canDrag = items.size > 1 && onReorder != null && !locked
        val workingItems = items.toMutableList()
        val rowViews = mutableListOf<View>()
        val origBackgrounds = mutableListOf<android.graphics.drawable.Drawable?>()

        items.forEachIndexed { idx, item ->
            if (idx > 0) card.addView(makeDivider())
            val row = LayoutInflater.from(this).inflate(R.layout.item_output_device, card, false)
            val grip = row.findViewById<ImageView>(R.id.ivDragGrip)
            val icon = row.findViewById<ImageView>(R.id.ivDeviceIcon)
            val label = row.findViewById<TextView>(R.id.tvDeviceLabel)
            val badge = row.findViewById<TextView>(R.id.tvChannelBadge)
            val sub = row.findViewById<TextView>(R.id.tvDeviceSub)
            val box = row.findViewById<FrameLayout>(R.id.checkboxBox)
            val check = row.findViewById<ImageView>(R.id.ivCheckMark)

            grip.visibility = if (items.size > 1 && onReorder != null) View.VISIBLE else View.GONE
            grip.alpha = if (canDrag) 0.9f else 0.35f

            icon.setImageResource(iconResFor(item))
            label.text = item.label
            if (item.channel == "L" || item.channel == "R") {
                badge.visibility = View.VISIBLE
                badge.text = item.channel
            } else {
                badge.visibility = View.GONE
            }
            val modelHint = if (item.group != "virtual") modelLabel(item.model) else ""
            val subText = when {
                !item.online -> "не в сети"
                modelHint.isNotEmpty() -> modelHint
                item.sub.isNotBlank() -> item.sub
                else -> ""
            }
            sub.text = subText
            sub.visibility = if (subText.isNotEmpty()) View.VISIBLE else View.GONE

            box.setBackgroundResource(if (item.active) R.drawable.bg_checkbox_on else R.drawable.bg_checkbox_off)
            check.visibility = if (item.active) View.VISIBLE else View.GONE

            val interactive = item.online && !isFollower && !locked
            row.isEnabled = interactive
            row.alpha = if (!item.online) 0.45f else if (isFollower || locked) 0.65f else 1f
            row.setOnClickListener {
                if (!item.online || isFollower || busy || checkingAudio) return@setOnClickListener
                sendCommand(SpeakerApi.buildOutputTogglePayload(item.id))
            }

            if (canDrag) {
                var startRawY = 0f
                var fromIdx = -1
                var targetIdx = -1
                var stepPx = 1f
                grip.setOnTouchListener { _, ev ->
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            fromIdx = rowViews.indexOf(row)
                            if (fromIdx < 0) return@setOnTouchListener false
                            targetIdx = fromIdx
                            startRawY = ev.rawY
                            stepPx = if (rowViews.size >= 2) {
                                (rowViews[1].top - rowViews[0].top).toFloat().coerceAtLeast(row.height.toFloat())
                            } else {
                                row.height.toFloat().coerceAtLeast(1f)
                            }
                            row.parent?.requestDisallowInterceptTouchEvent(true)
                            scrollContent.requestDisallowInterceptTouchEvent(true)
                            row.elevation = dp(8).toFloat()
                            row.translationZ = dp(8).toFloat()
                            row.setBackgroundColor(getColor(R.color.yj_raise2))
                            row.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            if (fromIdx < 0) return@setOnTouchListener false
                            val dy = ev.rawY - startRawY
                            row.translationY = dy
                            val nextTarget = (fromIdx + Math.round(dy / stepPx))
                                .coerceIn(0, rowViews.size - 1)
                            if (nextTarget != targetIdx) {
                                targetIdx = nextTarget
                                rowViews.forEachIndexed { i, v ->
                                    if (i == fromIdx) return@forEachIndexed
                                    val shift = when {
                                        fromIdx < i && i <= targetIdx -> -stepPx
                                        targetIdx <= i && i < fromIdx -> stepPx
                                        else -> 0f
                                    }
                                    v.animate().translationY(shift).setDuration(120).start()
                                }
                                row.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            }
                            true
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            row.parent?.requestDisallowInterceptTouchEvent(false)
                            scrollContent.requestDisallowInterceptTouchEvent(false)
                            val f = fromIdx
                            val t = targetIdx
                            fromIdx = -1
                            targetIdx = -1
                            rowViews.forEachIndexed { i, v ->
                                v.animate().cancel()
                                v.translationY = 0f
                                v.elevation = 0f
                                v.translationZ = 0f
                                v.background = origBackgrounds[i]
                            }
                            if (ev.actionMasked == MotionEvent.ACTION_UP && f >= 0 && t >= 0 && f != t) {
                                val moved = workingItems.removeAt(f)
                                workingItems.add(t, moved)
                                onReorder?.invoke(workingItems.toList())
                            }
                            true
                        }
                        else -> false
                    }
                }
            }

            rowViews += row
            origBackgrounds += row.background
            card.addView(row)
        }
        return card
    }

    private fun stylePresetButton(btn: MaterialButton, active: Boolean, enabled: Boolean) {
        btn.isEnabled = enabled
        btn.alpha = if (enabled) 1f else 0.45f
        if (active) {
            btn.backgroundTintList = ColorStateList.valueOf(getColor(R.color.yj_acc))
            btn.strokeColor = ColorStateList.valueOf(getColor(R.color.yj_acc))
            btn.setTextColor(Color.parseColor("#111116"))
            btn.setTypeface(null, Typeface.BOLD)
        } else {
            btn.backgroundTintList = ColorStateList.valueOf(getColor(R.color.yj_raise))
            btn.strokeColor = ColorStateList.valueOf(getColor(R.color.yj_line2))
            btn.setTextColor(getColor(R.color.yj_fg))
            btn.setTypeface(null, Typeface.NORMAL)
        }
    }

    private fun makeGroupLabel(text: String, topMarginDp: Int = 2): TextView =
        TextView(this).apply {
            this.text = text
            setTextColor(getColor(R.color.yj_fg3))
            textSize = 11.5f
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.04f
            setPadding(dp(4), dp(topMarginDp), dp(4), dp(6))
        }

    private fun makeDivider(): View =
        View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(1),
            )
            setBackgroundColor(getColor(R.color.yj_line))
        }

    private fun makeChannelBadge(ch: String): TextView =
        TextView(this).apply {
            text = ch
            setTextColor(Color.WHITE)
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            background = ContextCompat.getDrawable(this@OutputPickerActivity, R.drawable.bg_ch_badge)
            setPadding(dp(5), dp(2), dp(5), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginEnd = dp(5)
            }
        }

    private fun makeInlineName(name: String): TextView =
        TextView(this).apply {
            text = name
            setTextColor(getColor(R.color.yj_fg))
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = ((resources.displayMetrics.widthPixels - dp(170)) / 2).coerceAtLeast(dp(64))
        }

    private fun makeCheckboxView(checked: Boolean): FrameLayout =
        FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply {
                marginStart = dp(10)
            }
            background = ContextCompat.getDrawable(
                this@OutputPickerActivity,
                if (checked) R.drawable.bg_checkbox_on else R.drawable.bg_checkbox_off,
            )
            if (checked) {
                addView(ImageView(this@OutputPickerActivity).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER)
                    setImageResource(R.drawable.ic_check)
                })
            }
        }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val nextUrl = intent.getStringExtra(EXTRA_BASE_URL).orEmpty()
        if (nextUrl.isBlank()) return
        speakerId = intent.getStringExtra(EXTRA_SPEAKER_ID).orEmpty()
        baseUrl = nextUrl
        speakerName = intent.getStringExtra(EXTRA_SPEAKER_NAME).orEmpty().ifBlank { "YaJarvis" }
        stereoView = false
        loadOutputs()
    }

    override fun onDestroy() {
        activeDialog?.dismiss()
        activeDialog = null
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_SPEAKER_ID = "speaker_id"
        const val EXTRA_BASE_URL = "base_url"
        const val EXTRA_SPEAKER_NAME = "speaker_name"

        private val outputsDirty = AtomicBoolean(false)

        fun consumeOutputsDirty(): Boolean = outputsDirty.getAndSet(false)

        fun createIntent(
            context: Context,
            speakerId: String,
            baseUrl: String,
            speakerName: String,
        ): Intent = Intent(context, OutputPickerActivity::class.java).apply {
            putExtra(EXTRA_SPEAKER_ID, speakerId)
            putExtra(EXTRA_BASE_URL, baseUrl)
            putExtra(EXTRA_SPEAKER_NAME, speakerName)
        }
    }
}
