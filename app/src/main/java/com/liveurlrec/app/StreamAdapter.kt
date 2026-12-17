package com.liveurlrec.app

import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.liveurlrec.app.databinding.ItemStreamBinding

class StreamAdapter(
    private val onSelect: (StreamInfo) -> Unit
) : RecyclerView.Adapter<StreamAdapter.ViewHolder>() {

    private val items = mutableListOf<StreamInfo>()
    private var selectedUrl: String? = null

    fun submitList(newItems: List<StreamInfo>, currentSelectedUrl: String?) {
        items.clear()
        items.addAll(newItems)
        selectedUrl = currentSelectedUrl
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemStreamBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        holder.bind(item, item.url == selectedUrl)
    }

    override fun getItemCount(): Int = items.size

    inner class ViewHolder(
        private val binding: ItemStreamBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: StreamInfo, isSelected: Boolean) {
            binding.tvTypeBadge.text = item.type.label
            binding.tvSourceTag.text = "via ${item.source}"
            binding.tvStreamUrl.text = item.url
            binding.tvDrmBadge.visibility = if (item.isDrm) View.VISIBLE else View.GONE

            val strokeColor = if (isSelected) {
                ContextCompat.getColor(binding.root.context, R.color.primary)
            } else {
                Color.LTGRAY
            }
            binding.cardStream.strokeColor = strokeColor
            binding.cardStream.setOnClickListener {
                selectedUrl = item.url
                notifyDataSetChanged()
                onSelect(item)
            }
        }
    }
}
