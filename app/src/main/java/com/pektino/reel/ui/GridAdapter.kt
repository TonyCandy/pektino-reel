package com.pektino.reel.ui

import android.graphics.Color
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.pektino.reel.data.FavoriteStore
import com.pektino.reel.data.VideoEntry
import com.pektino.reel.databinding.ItemGridBinding

/** 瀑布流海报墙适配器（StaggeredGridLayoutManager 2 列） */
class GridAdapter(
    private val onClick: (VideoEntry, Int) -> Unit,
    private val onFav: (VideoEntry, Int) -> Unit,
    private val badge: ((VideoEntry, Int) -> String?)? = null
) : RecyclerView.Adapter<GridAdapter.Holder>() {

    private val data = ArrayList<VideoEntry>()

    fun replace(items: List<VideoEntry>) {
        data.clear()
        data.addAll(items)
        notifyDataSetChanged()
    }

    fun append(items: List<VideoEntry>) {
        if (items.isEmpty()) return
        val start = data.size
        data.addAll(items)
        notifyItemRangeInserted(start, items.size)
    }

    fun refreshFavMarks() {
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = data.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemGridBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = data[position]
        val b = holder.binding
        b.thumb.load(item.gridThumb) {
            crossfade(true)
        }
        b.durationText.text = item.durationText
        b.accountText.text = item.account
        b.favCountText.text = badge?.invoke(item, position) ?: "${item.favorites} 收藏"
        val faved = FavoriteStore.isFav(item.dbId)
        b.heartText.setTextColor(if (faved) Color.parseColor("#FF4D6D") else Color.WHITE)
        b.heartText.text = if (faved) "♥" else "♡"
        b.thumb.setOnClickListener { onClick(item, position) }
        b.heartText.setOnClickListener { onFav(item, position) }
    }

    class Holder(val binding: ItemGridBinding) : RecyclerView.ViewHolder(binding.root)
}
