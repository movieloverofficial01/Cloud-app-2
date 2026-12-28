package com.nexus.stream

import android.graphics.Color
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

data class SearchItem(
    val title: String,
    val subtitle: String,
    val badge: String,
    val onClick: () -> Unit
)

class SearchAdapter : RecyclerView.Adapter<SearchAdapter.VH>() {
    private val items = mutableListOf<SearchItem>()

    fun setAll(list: List<SearchItem>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    fun clear() {
        items.clear()
        notifyDataSetChanged()
    }

    override fun getItemCount() = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val ctx = parent.context
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 22, 28, 22)
        }
        val title = TextView(ctx).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
        }
        val subtitle = TextView(ctx).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#AAAAAA"))
            setPadding(0, 4, 0, 0)
        }
        container.addView(title)
        container.addView(subtitle)
        return VH(container, title, subtitle)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.title.text = "${item.badge}  ${item.title}"
        holder.subtitle.text = item.subtitle
        holder.itemView.setOnClickListener { item.onClick() }
    }

    class VH(val root: LinearLayout, val title: TextView, val subtitle: TextView) :
        RecyclerView.ViewHolder(root)
}
