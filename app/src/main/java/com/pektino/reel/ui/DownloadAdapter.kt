package com.pektino.reel.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.Toast
import androidx.recyclerview.widget.RecyclerView
import com.pektino.reel.data.DownloadRecord
import com.pektino.reel.databinding.ItemDownloadBinding

class DownloadAdapter(
    private var items: List<DownloadRecord>,
    private val onPlay: (DownloadRecord) -> Unit,
    private val onDelete: (DownloadRecord) -> Unit
) : RecyclerView.Adapter<DownloadAdapter.Holder>() {

    fun replace(list: List<DownloadRecord>) {
        items = list
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemDownloadBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val r = items[position]
        val b = holder.binding
        b.titleText.text = r.account
        b.timeText.text = r.timeText
        b.infoText.text = r.infoText
        b.fileNameText.text = "文件：${r.fileName}"
        b.urlText.text = "直链：${r.url}"
        b.btnCopyUrl.setOnClickListener { copy(b.root.context, r.url, "已复制直链") }
        b.btnCopyInfo.setOnClickListener { copy(b.root.context, r.infoText, "已复制信息") }
        b.btnPlay.setOnClickListener { onPlay(r) }
        b.btnDelete.setOnClickListener { onDelete(r) }
    }

    private fun copy(ctx: Context, text: String, msg: String) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("pektino", text))
        Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
    }

    class Holder(val binding: ItemDownloadBinding) : RecyclerView.ViewHolder(binding.root)
}
