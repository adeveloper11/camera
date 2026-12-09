package com.abhinav.mediacompressor

import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.abhinav.mediacompressor.databinding.ItemMediaBinding

class ItemAdapter : ListAdapter<Item, ItemAdapter.VH>(Diff) {

    fun submit(items: List<Item>) = submitList(items)

    class VH(val b: ItemMediaBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(ItemMediaBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(h: VH, pos: Int) {
        val item = getItem(pos)
        val ctx = h.itemView.context
        fun size(v: Long) = if (v > 0) Formatter.formatShortFileSize(ctx, v) else "?"

        h.b.type.text = if (item.isVideo) "VID" else "IMG"
        h.b.name.text = item.name

        h.b.sizes.text = when (item.status) {
            Status.DONE, Status.SKIPPED -> if (item.outputSize > 0) {
                val pct = if (item.originalSize > 0) ((1 - item.outputSize.toDouble() / item.originalSize) * 100).toInt() else 0
                "${size(item.originalSize)} → ${size(item.outputSize)}  (${if (pct >= 0) "-$pct" else "+${-pct}"}%)"
            } else size(item.originalSize)
            else -> size(item.originalSize)
        }

        val (label, color) = when (item.status) {
            Status.QUEUED -> "Queued" to R.color.muted
            Status.WORKING -> (if (item.isVideo) "Encoding ${item.progress}%" else "Converting…") to R.color.accent
            Status.DONE -> "Done" to R.color.ok
            Status.SKIPPED -> "Skipped" to R.color.warn
            Status.FAILED -> "Failed" to R.color.error
        }
        h.b.status.text = label
        h.b.status.setTextColor(ContextCompat.getColor(ctx, color))

        h.b.message.text = item.message
        h.b.message.visibility = if (item.message.isEmpty()) View.GONE else View.VISIBLE

        h.b.progress.visibility = if (item.status == Status.WORKING) View.VISIBLE else View.GONE
        h.b.progress.isIndeterminate = !item.isVideo || item.progress == 0
        h.b.progress.setProgressCompat(item.progress, true)
    }

    object Diff : DiffUtil.ItemCallback<Item>() {
        override fun areItemsTheSame(a: Item, b: Item) = a.id == b.id
        override fun areContentsTheSame(a: Item, b: Item) = a == b
    }
}
