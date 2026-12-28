package com.velotrans.app.ui.adapters

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.velotrans.app.databinding.ItemGlossaryBinding
import uniffi.velotrans_core.GlossaryEntry

class GlossaryAdapter(
    private val onEdit: (GlossaryEntry) -> Unit,
    private val onDelete: (GlossaryEntry) -> Unit
) : RecyclerView.Adapter<GlossaryAdapter.VH>() {

    private var items: List<GlossaryEntry> = emptyList()

    fun submit(list: List<GlossaryEntry>) {
        items = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemGlossaryBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(items[position])

    override fun getItemCount(): Int = items.size

    inner class VH(private val binding: ItemGlossaryBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(entry: GlossaryEntry) {
            binding.tvSourceTerm.text = entry.sourceTerm
            binding.tvTargetTerm.text = "→ ${entry.targetTerm}"
            val cs = if (entry.caseSensitive) " • Aa" else ""
            binding.tvLangTag.text = "${entry.lang.uppercase()}$cs"
            binding.root.setOnClickListener { onEdit(entry) }
            binding.btnDelete.setOnClickListener { onDelete(entry) }
        }
    }
}
