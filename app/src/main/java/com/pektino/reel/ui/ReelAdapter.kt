package com.pektino.reel.ui

import android.annotation.SuppressLint
import android.view.GestureDetector
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.pektino.reel.R
import com.pektino.reel.data.VideoEntry
import com.pektino.reel.databinding.ItemReelBinding
import com.pektino.reel.playback.PlayerPool
import java.util.Locale

/**
 * 沉浸竖滑页适配器（MainActivity 沉浸模式 / PlayerActivity 共用）。
 * 所有页共享一个 ExoPlayer，仅 activePosition 对应页持有 surface：
 * 页面 attach 时若为当前页则挂载；detach 时释放。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class ReelAdapter(
    private var entries: List<VideoEntry>,
    private val showController: Boolean,
    private val onTap: () -> Unit,
    private val onDownload: (VideoEntry) -> Unit = {},
    private val onInfo: (VideoEntry) -> Unit = {}
) : RecyclerView.Adapter<ReelAdapter.Holder>() {

    var activePosition = -1
        private set

    /** 更新数据并刷新（保持同一 adapter 实例，避免 ViewPager2 重建适配器导致的空白） */
    fun replace(items: List<VideoEntry>) {
        entries = items
        notifyDataSetChanged()
    }

    /** 标记当前应持有 surface 的页；该页 attach 时自动挂载 */
    fun setActive(pos: Int) {
        activePosition = pos
    }

    fun attachIfCurrent(holder: Holder, pos: Int) {
        if (pos == activePosition) {
            PlayerPool.attach(holder.binding.playerView)
        } else {
            PlayerPool.detach(holder.binding.playerView)
        }
    }

    override fun getItemCount(): Int = entries.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemReelBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = entries[position]
        val b = holder.binding
        b.playerView.player = null
        if (showController) {
            b.playerView.useController = true
            holder.seekHelper.bind()
            b.playerView.findViewById<View>(R.id.btnDownload)?.setOnClickListener {
                onDownload(item)
            }
            b.playerView.findViewById<View>(R.id.btnInfo)?.setOnClickListener {
                onInfo(item)
            }
        } else {
            b.playerView.useController = false
            b.playerView.setOnTouchListener(null)
            b.playerView.setOnClickListener { onTap() }
        }
    }

    override fun onViewAttachedToWindow(holder: Holder) {
        super.onViewAttachedToWindow(holder)
        val pos = holder.bindingAdapterPosition
        if (pos == activePosition) {
            PlayerPool.attach(holder.binding.playerView)
        }
    }

    override fun onViewDetachedFromWindow(holder: Holder) {
        super.onViewDetachedFromWindow(holder)
        PlayerPool.detach(holder.binding.playerView)
    }

    override fun onViewRecycled(holder: Holder) {
        super.onViewRecycled(holder)
        PlayerPool.detach(holder.binding.playerView)
    }

    /**
     * 左右滑直接触发 seek 模式（无需长按）：首次有效移动时判定方向，
     * 水平位移 ≥ 触摸阈值且 ≥ 竖直位移 → 进入 seek（实时预览目标时间，松手跳转）；
     * 竖直位移更大 → 放行给 ViewPager2 正常翻页。单击呼出控制条由手势检测器负责。
     */
    @SuppressLint("ClickableViewAccessibility")
    inner class SeekHelper(private val b: ItemReelBinding) {

        private var armed = false
        private var decided = false
        private var downX = 0f
        private var downY = 0f
        private var startMs = 0L
        private var startX = 0f
        private var msPerPx = 0f

        /** 系统默认触摸阈值（约 8dp），超过即认定不是误触 */
        private val touchSlop = android.view.ViewConfiguration
            .get(b.root.context).scaledTouchSlop

        private val gesture = GestureDetector(
            b.root.context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    val pv = b.playerView
                    if (pv.isControllerFullyVisible) pv.hideController() else pv.showController()
                    return true
                }
            }
        )

        private fun arm(e: MotionEvent) {
            val p = PlayerPool.player ?: return
            val duration = p.duration
            if (duration <= 0) return
            armed = true
            startMs = p.currentPosition
            startX = e.rawX
            // 整屏宽拖动 ≈ 总时长（封顶 3 分钟），短视频比例更跟手
            msPerPx = duration.coerceAtMost(180_000L).toFloat() / b.root.width.coerceAtLeast(1)
            b.playerView.parent?.requestDisallowInterceptTouchEvent(true)
            showHint(startMs)
        }

        private fun targetOf(e: MotionEvent, duration: Long): Long {
            val offset = ((e.rawX - startX) * msPerPx).toLong()
            return (startMs + offset).coerceIn(0, duration)
        }

        private fun fmt(ms: Long): String {
            val s = (ms / 1000).coerceAtLeast(0)
            return String.format(Locale.US, "%d:%02d", s / 60, s % 60)
        }

        private fun showHint(targetMs: Long) {
            val dur = PlayerPool.player?.duration ?: 0L
            val delta = ((targetMs - startMs) / 1000).toInt()
            b.seekHint.text = "${fmt(targetMs)} / ${fmt(dur)}  ${if (delta >= 0) "+" else ""}${delta}s"
            b.seekHint.visibility = View.VISIBLE
        }

        fun bind() {
            b.playerView.setOnTouchListener { v, e ->
                gesture.onTouchEvent(e)
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        decided = false
                        armed = false
                        downX = e.rawX
                        downY = e.rawY
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (!decided) {
                            val dx = kotlin.math.abs(e.rawX - downX)
                            val dy = kotlin.math.abs(e.rawY - downY)
                            if (dx >= touchSlop || dy >= touchSlop) {
                                decided = true
                                // 先超阈值的方向为准：水平 ≥ 竖直 → seek；否则放行翻页
                                if (dx >= dy) arm(e)
                            }
                        }
                        if (armed) {
                            v.parent?.requestDisallowInterceptTouchEvent(true)
                            PlayerPool.player?.let { p ->
                                if (p.duration > 0) showHint(targetOf(e, p.duration))
                            }
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (armed && e.actionMasked == MotionEvent.ACTION_UP) {
                            PlayerPool.player?.let { p ->
                                if (p.duration > 0) p.seekTo(targetOf(e, p.duration))
                            }
                        }
                        armed = false
                        b.seekHint.visibility = View.GONE
                    }
                }
                true
            }
        }
    }

    inner class Holder(val binding: ItemReelBinding) : RecyclerView.ViewHolder(binding.root) {
        val seekHelper = SeekHelper(binding)
    }
}
