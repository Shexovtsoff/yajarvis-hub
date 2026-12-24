package com.yajarvis.launcher

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.yajarvis.launcher.databinding.ItemSpeakerBinding

class SpeakerAdapter(
    private val onClick: (SpeakerItem) -> Unit,
    private val onLongClick: (SpeakerItem) -> Unit,
) : ListAdapter<SpeakerItem, SpeakerAdapter.VH>(DIFF) {

    class VH(val b: ItemSpeakerBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemSpeakerBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(b)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = getItem(position)
        holder.b.tvName.text = item.displayName
        holder.b.tvMeta.text = item.subtitle
        val badge = item.updateBadge
        if (badge != null && item.online) {
            holder.b.tvUpdateBadge.text = badge
            holder.b.tvUpdateBadge.visibility = View.VISIBLE
        } else {
            holder.b.tvUpdateBadge.visibility = View.GONE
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
