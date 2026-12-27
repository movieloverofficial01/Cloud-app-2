package com.nexus.stream

import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.lagradost.cloudstream3.SearchResponse

class SearchAdapter : RecyclerView.Adapter<SearchAdapter.VH>() {
    private val items = mutableListOf<SearchResponse>()
    var onClick: ((SearchResponse) -> Unit)? = null

    fun setAll(list: List<SearchResponse>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    fun clear() {
        items.clear()
        notifyDataSetChanged()
    }

    override fun getItemCount() = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(TextView(parent.context).apply {
            setPadding(24, 24, 24, 24)
            textSize = 16f
        })

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val title = try { item.name } catch (_: Throwable) { "Unknown" }
        val api = try { item.apiName ?: "" } catch (_: Throwable) { "" }
        holder.t.text = "$title\n$api"
        holder.itemView.setOnClickListener {
            try {
                onClick?.invoke(item)
            } catch (_: Throwable) {}
        }
    }

    class VH(val t: TextView) : RecyclerView.ViewHolder(t)
}
