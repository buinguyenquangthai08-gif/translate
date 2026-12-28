package com.velotrans.app.ui.adapters

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.velotrans.app.R
import com.velotrans.app.databinding.ItemHistoryBinding
import uniffi.velotrans_core.HistoryEntry

class HistoryAdapter(
    private val onCopy: (HistoryEntry) -> Unit,
    private val onSpeak: (HistoryEntry) -> Unit,
    private val onToggleFavorite: (HistoryEntry) -> Unit,
    private val onDelete: (HistoryEntry) -> Unit
) : RecyclerView.Adapter<HistoryAdapter.VH>() {

    private var items: List<HistoryEntry> = emptyList()

    fun submit(list: List<HistoryEntry>) {
        items = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemHistoryBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(items[position])

    override fun getItemCount(): Int = items.size

    inner class VH(private val binding: ItemHistoryBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(entry: HistoryEntry) {
            binding.tvPairBadge.text = "${entry.sourceLang.uppercase()} → ${entry.targetLang.uppercase()}"
            binding.tvOriginal.text = entry.sourceText
            binding.tvTranslated.text = entry.translatedText
            binding.btnFavorite.setImageResource(
                if (entry.isFavorite) R.drawable.ic_star_filled else R.drawable.ic_star_outline
            )
            binding.btnCopy.setOnClickListener { onCopy(entry) }
            binding.btnTts.setOnClickListener { onSpeak(entry) }
            binding.btnFavorite.setOnClickListener { onToggleFavorite(entry) }
            binding.btnDelete.setOnClickListener { onDelete(entry) }
        }
    }
}
