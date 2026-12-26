package com.yajarvis.launcher

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.slider.Slider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Translucent dialog activity providing real draggable Material sliders for every saved
 * YaJarvis speaker plus a live "Общая громкость всех колонок" toggle.
 * Launched in 1 tap from the main music widget's speaker button because Android
 * RemoteViews forbids draggable SeekBar/Slider widgets on the home screen.
 */
class VolumeMixerActivity : AppCompatActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var store: SecretStore
    private var activeDialog: AlertDialog? = null

    private lateinit var swSyncAll: MaterialSwitch
    private lateinit var pbLoading: LinearProgressIndicator
    private lateinit var tvEmpty: TextView
    private lateinit var listContainer: LinearLayout

    private val rowStates = mutableListOf<SpeakerRowState>()
    private val rowWidgets = mutableListOf<RowWidgets>()
    private var suppressSliderCallback = false
    private var dirty = false
    private var inFlightCount = 0

    private data class SpeakerRowState(
        val speaker: SpeakerItem,
        var online: Boolean = false,
        var percent: Int? = null,
        var fineSteps: Boolean = false,
        var dragging: Boolean = false,
        var commitJob: Job? = null,
    )

    private data class RowWidgets(
        val card: LinearLayout,
        val dot: View,
        val name: TextView,
        val pct: TextView,
        val slider: Slider,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = SecretStore(this)

        val d = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).roundToInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }

        swSyncAll = MaterialSwitch(this).apply {
            text = "Общая громкость всех колонок"
            setTextColor(ContextCompat.getColor(this@VolumeMixerActivity, R.color.yj_fg))
            textSize = 14f
            isChecked = store.syncAllVolumeEnabled
            setOnCheckedChangeListener { _, checked ->
                store.syncAllVolumeEnabled = checked
                dirty = true
                YaJarvisWidgetProvider.requestRefreshAll(this@VolumeMixerActivity)
            }
        }
        root.addView(
            swSyncAll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        val syncHint = TextView(this).apply {
            text = "Регулирует громкость сразу на всех сохранённых колонках независимо от стереопары."
            setTextColor(ContextCompat.getColor(this@VolumeMixerActivity, R.color.yj_fg3))
            textSize = 12f
        }
        root.addView(
            syncHint,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(2)
            },
        )

        pbLoading = LinearProgressIndicator(this).apply {
            isIndeterminate = true
            setIndicatorColor(ContextCompat.getColor(this@VolumeMixerActivity, R.color.yj_acc))
            trackColor = ContextCompat.getColor(this@VolumeMixerActivity, R.color.yj_line2)
            visibility = View.VISIBLE
        }
        root.addView(
            pbLoading,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(10)
                bottomMargin = dp(6)
            },
        )

        tvEmpty = TextView(this).apply {
            text = "Нет сохранённых колонок. Откройте YaJarvis Hub для поиска."
            setTextColor(ContextCompat.getColor(this@VolumeMixerActivity, R.color.yj_fg2))
            textSize = 13.5f
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(20), dp(8), dp(20))
            visibility = View.GONE
        }
        root.addView(tvEmpty)

        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val scroll = ScrollView(this).apply {
            addView(listContainer)
        }
        val maxScrollPx = (resources.displayMetrics.heightPixels * 0.55f).roundToInt()
        root.addView(
            scroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(4)
                height = ViewGroup.LayoutParams.WRAP_CONTENT
            },
        )
        scroll.post {
            if (scroll.height > maxScrollPx) {
                scroll.layoutParams = scroll.layoutParams.apply { height = maxScrollPx }
            }
        }

        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle("Громкость колонок")
            .setView(root)
            .setPositiveButton("Готово", null)
            .setOnDismissListener {
                if (!isFinishing && !isDestroyed) finish()
            }
            .create()
        activeDialog = dlg
        dlg.show()

        loadSpeakers()
    }

    private fun loadSpeakers() {
        val saved = store.loadSavedSpeakers()
        if (saved.isEmpty()) {
            pbLoading.visibility = View.INVISIBLE
            tvEmpty.visibility = View.VISIBLE
            return
        }
        rowStates.clear()
        rowWidgets.clear()
        listContainer.removeAllViews()
        for (sp in saved) {
            val st = SpeakerRowState(speaker = sp)
            rowStates += st
            val widgets = createSpeakerCard(st)
            rowWidgets += widgets
            listContainer.addView(widgets.card)
        }

        scope.launch {
            val fetched = withContext(Dispatchers.IO) {
                saved.map { sp ->
                    val online = SpeakerApi.probePanel(sp.ip, sp.port)
                    val vol = if (online) SpeakerApi.fetchSpeakerVolume(sp.baseUrl) else null
                    Triple(online, vol?.percent, vol?.fineSteps)
                }
            }
            if (isFinishing || isDestroyed) return@launch
            pbLoading.visibility = View.INVISIBLE
            fetched.forEachIndexed { idx, (online, pct, fine) ->
                val st = rowStates.getOrNull(idx) ?: return@forEachIndexed
                st.online = online
                st.percent = pct
                st.fineSteps = fine ?: false
                bindRow(idx)
            }
        }
    }

    private fun createSpeakerCard(state: SpeakerRowState): RowWidgets {
        val d = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).roundToInt()

        val fg = ContextCompat.getColor(this, R.color.yj_fg)
        val fg2 = ContextCompat.getColor(this, R.color.yj_fg2)
        val acc = ContextCompat.getColor(this, R.color.yj_acc)
        val accSoft = ContextCompat.getColor(this, R.color.yj_acc_soft)
        val line2 = ContextCompat.getColor(this, R.color.yj_line2)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(this@VolumeMixerActivity, R.drawable.bg_output_card)
            setPadding(dp(14), dp(10), dp(14), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(8)
            }
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val dot = View(this).apply {
            background = ContextCompat.getDrawable(this@VolumeMixerActivity, R.drawable.dot_offline)
        }
        header.addView(
            dot,
            LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                marginEnd = dp(8)
            },
        )

        val name = TextView(this).apply {
            text = state.speaker.displayName
            setTextColor(fg)
            textSize = 14.5f
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        header.addView(
            name,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )

        val pct = TextView(this).apply {
            text = "…"
            setTextColor(fg2)
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
        }
        header.addView(
            pct,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = dp(8)
            },
        )

        card.addView(header)

        val slider = Slider(this).apply {
            valueFrom = 0f
            valueTo = 100f
            stepSize = 10f
            value = 0f
            isEnabled = false
            isTickVisible = false
            thumbTintList = ColorStateList.valueOf(acc)
            trackActiveTintList = ColorStateList.valueOf(acc)
            trackInactiveTintList = ColorStateList.valueOf(line2)
            haloTintList = ColorStateList.valueOf(accSoft)
            setLabelFormatter { v -> "${v.roundToInt()} %" }
        }
        card.addView(
            slider,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(2)
            },
        )

        slider.addOnChangeListener { _, value, fromUser ->
            if (!fromUser || suppressSliderCallback) return@addOnChangeListener
            val targetPct = value.roundToInt().coerceIn(0, 100)
            state.percent = targetPct
            val idx = rowStates.indexOf(state)
            if (idx >= 0) {
                rowWidgets[idx].pct.text = "$targetPct %"
            }
            if (swSyncAll.isChecked) {
                mirrorVisualVolume(source = state, targetPct = targetPct)
            }
        }

        slider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(s: Slider) {
                state.dragging = true
            }

            override fun onStopTrackingTouch(s: Slider) {
                state.dragging = false
                val targetPct = s.value.roundToInt().coerceIn(0, 100)
                commitVolume(state, targetPct)
            }
        })

        return RowWidgets(card, dot, name, pct, slider)
    }

    private fun mirrorVisualVolume(source: SpeakerRowState, targetPct: Int) {
        suppressSliderCallback = true
        try {
            rowStates.forEachIndexed { idx, other ->
                if (other === source || !other.online) return@forEachIndexed
                other.percent = targetPct
                val w = rowWidgets[idx]
                w.slider.value = snapToStep(targetPct, other.fineSteps)
                w.pct.text = "$targetPct %"
            }
        } finally {
            suppressSliderCallback = false
        }
    }

    private fun bindRow(idx: Int) {
        val st = rowStates[idx]
        val w = rowWidgets[idx]
        val accInk = ContextCompat.getColor(this, R.color.yj_acc_ink)
        val fg = ContextCompat.getColor(this, R.color.yj_fg)
        val fg2 = ContextCompat.getColor(this, R.color.yj_fg2)
        val fg3 = ContextCompat.getColor(this, R.color.yj_fg3)

        w.dot.background = ContextCompat.getDrawable(
            this,
            if (st.online) R.drawable.dot_online else R.drawable.dot_offline,
        )
        w.name.text = st.speaker.displayName
        w.name.setTextColor(if (st.online) fg else fg2)
        w.card.alpha = if (st.online) 1f else 0.6f

        val pct = st.percent
        w.pct.text = when {
            !st.online -> "оффлайн"
            pct != null -> "$pct %"
            else -> "—"
        }
        w.pct.setTextColor(if (st.online && pct != null) accInk else fg3)

        suppressSliderCallback = true
        try {
            val step = if (st.fineSteps) 5f else 10f
            w.slider.stepSize = 0f
            w.slider.value = if (pct != null) snapToStep(pct, st.fineSteps) else 0f
            w.slider.stepSize = step
            w.slider.isEnabled = st.online && pct != null
        } finally {
            suppressSliderCallback = false
        }
    }

    private fun commitVolume(state: SpeakerRowState, targetPct: Int) {
        if (!state.online) return
        val syncAll = swSyncAll.isChecked
        val allSpeakers = if (syncAll) rowStates.map { it.speaker } else emptyList()
        state.commitJob?.cancel()
        inFlightCount++
        pbLoading.visibility = View.VISIBLE
        state.commitJob = scope.launch {
            val result = withContext(Dispatchers.IO) {
                SpeakerApi.setVolumeWithOptionalSync(
                    primaryBaseUrl = state.speaker.baseUrl,
                    percent = targetPct,
                    syncAll = syncAll,
                    allSpeakers = allSpeakers,
                    button = true,
                )
            }
            if (isFinishing || isDestroyed) return@launch
            inFlightCount = (inFlightCount - 1).coerceAtLeast(0)
            if (inFlightCount == 0) pbLoading.visibility = View.INVISIBLE

            when (result) {
                is VolumeSetResult.Ok -> {
                    dirty = true
                    val finalPct = result.volume.percent
                    state.percent = finalPct
                    val idx = rowStates.indexOf(state)
                    if (idx >= 0 && !state.dragging) bindRow(idx)
                    if (syncAll) {
                        rowStates.forEachIndexed { i, other ->
                            if (other !== state && other.online && !other.dragging) {
                                other.percent = finalPct
                                bindRow(i)
                            }
                        }
                    }
                }
                VolumeSetResult.Unauthorized -> {
                    Toast.makeText(
                        this@VolumeMixerActivity,
                        R.string.volume_login_required,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                VolumeSetResult.Error -> {
                    Toast.makeText(
                        this@VolumeMixerActivity,
                        "Не удалось изменить громкость",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
    }

    private fun snapToStep(percent: Int, fineSteps: Boolean): Float {
        val step = if (fineSteps) 5f else 10f
        return ((percent.coerceIn(0, 100) / step).roundToInt() * step).coerceIn(0f, 100f)
    }

    override fun onDestroy() {
        if (dirty) {
            YaJarvisWidgetProvider.requestRefreshAll(applicationContext)
        }
        activeDialog?.setOnDismissListener(null)
        activeDialog?.dismiss()
        activeDialog = null
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        fun createIntent(context: Context): Intent =
            Intent(context, VolumeMixerActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )
            }
    }
}
