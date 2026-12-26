package com.yajarvis.launcher

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.yajarvis.launcher.databinding.ItemSpeakerBinding

class SpeakerAdapter(
    private val onClick: (SpeakerItem) -> Unit,
    private val onLongClick: (SpeakerItem) -> Unit,
    private val onBadgeClick: (SpeakerItem) -> Unit,
    private val onPlayPause: (SpeakerItem) -> Unit,
    private val onNext: (SpeakerItem) -> Unit,
    private val onStop: (SpeakerItem) -> Unit,
    private val onDismissTimer: (SpeakerItem) -> Unit,
    private val onToggleNight: (SpeakerItem) -> Unit,
    private val onToggleLamp: (SpeakerItem) -> Unit,
    private val onOutputs: (SpeakerItem) -> Unit,
) : ListAdapter<SpeakerItem, SpeakerAdapter.VH>(DIFF) {

    class VH(val b: ItemSpeakerBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemSpeakerBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(b)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = getItem(position)
        val ctx = holder.b.root.context
        val colorFg = ContextCompat.getColor(ctx, R.color.yj_fg)
        val colorFg2 = ContextCompat.getColor(ctx, R.color.yj_fg2)
        val colorAcc = ContextCompat.getColor(ctx, R.color.yj_acc)
        val colorAccInk = ContextCompat.getColor(ctx, R.color.yj_acc_ink)

        holder.b.tvName.text = item.displayName
        holder.b.tvMeta.text = item.subtitle

        val badge = item.updateBadge
        if (badge != null && item.online) {
            holder.b.tvUpdateBadge.text = badge
            holder.b.tvUpdateBadge.visibility = View.VISIBLE
            holder.b.tvUpdateBadge.setOnClickListener { onBadgeClick(item) }
        } else {
            holder.b.tvUpdateBadge.visibility = View.GONE
            holder.b.tvUpdateBadge.setOnClickListener(null)
        }

        val liveLine = if (item.online) item.liveStatusLine else null
        if (liveLine != null) {
            holder.b.tvLiveStatus.text = liveLine
            holder.b.tvLiveStatus.setTextColor(
                if (item.timersRinging || item.musicPlaying) colorAccInk else colorFg2
            )
            holder.b.tvLiveStatus.visibility = View.VISIBLE
        } else {
            holder.b.tvLiveStatus.visibility = View.GONE
        }

        val showQuick = item.online && item.hasSession
        holder.b.quickActionsContainer.visibility = if (showQuick) View.VISIBLE else View.GONE
        if (showQuick) {
            holder.b.btnPlayPause.setImageResource(
                if (item.musicPlaying && !item.musicPaused) R.drawable.ic_pause else R.drawable.ic_play
            )
            holder.b.btnPlayPause.imageTintList = ColorStateList.valueOf(
                if (item.musicPlaying && !item.musicPaused) colorAccInk else colorFg
            )
            holder.b.btnPlayPause.setBackgroundResource(
                if (item.musicPlaying && !item.musicPaused) R.drawable.bg_quick_btn_active else R.drawable.bg_quick_btn
            )
            holder.b.btnPlayPause.setOnClickListener { onPlayPause(item) }

            holder.b.btnNext.visibility = if (item.musicPlaying || item.musicPaused) View.VISIBLE else View.GONE
            holder.b.btnNext.setOnClickListener { onNext(item) }

            holder.b.btnStop.setOnClickListener { onStop(item) }

            holder.b.btnDismissTimer.visibility = if (item.timersRinging) View.VISIBLE else View.GONE
            holder.b.btnDismissTimer.setOnClickListener { onDismissTimer(item) }

            holder.b.btnOutputs.visibility = if (item.outputsAvailable) View.VISIBLE else View.GONE
            holder.b.btnOutputs.setBackgroundResource(
                if (item.outputsMultiActive) R.drawable.bg_quick_btn_active else R.drawable.bg_quick_btn
            )
            holder.b.btnOutputs.imageTintList = ColorStateList.valueOf(
                if (item.outputsMultiActive) colorAcc else colorFg
            )
            holder.b.btnOutputs.setOnClickListener { onOutputs(item) }

            holder.b.btnNight.setBackgroundResource(
                if (item.nightMode) R.drawable.bg_quick_btn_active else R.drawable.bg_quick_btn
            )
            holder.b.btnNight.imageTintList = ColorStateList.valueOf(if (item.nightMode) colorAcc else colorFg)
            holder.b.btnNight.setOnClickListener { onToggleNight(item) }

            holder.b.btnLamp.visibility = if (item.lampAvailable) View.VISIBLE else View.GONE
            holder.b.btnLamp.setBackgroundResource(
                if (item.lampOn) R.drawable.bg_quick_btn_active else R.drawable.bg_quick_btn
            )
            holder.b.btnLamp.imageTintList = ColorStateList.valueOf(if (item.lampOn) colorAcc else colorFg)
            holder.b.btnLamp.setOnClickListener { onToggleLamp(item) }
        }

        holder.b.dotStatus.setBackgroundResource(
            if (item.online) R.drawable.dot_online else R.drawable.dot_offline
        )
        holder.b.root.alpha = if (item.online) 1f else 0.6f
        holder.b.root.setOnClickListener { onClick(item) }
        holder.b.root.setOnLongClickListener {
            onLongClick(item)
            true
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<SpeakerItem>() {
            override fun areItemsTheSame(oldItem: SpeakerItem, newItem: SpeakerItem) = oldItem.id == newItem.id
            override fun areContentsTheSame(oldItem: SpeakerItem, newItem: SpeakerItem) = oldItem == newItem
        }
    }
}
