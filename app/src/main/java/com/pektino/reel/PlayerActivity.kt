package com.pektino.reel

import android.content.pm.ActivityInfo
import android.os.Bundle
import android.widget.PopupMenu
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.pektino.reel.data.FavoriteStore
import com.pektino.reel.data.VideoEntry
import com.pektino.reel.databinding.ActivityPlayerBinding
import com.pektino.reel.download.VideoDownloader
import com.pektino.reel.playback.PlayerPool
import com.pektino.reel.ui.ReelAdapter

/**
 * 全屏播放页：竖滑切换 + 播放器控制（进度条/暂停/倍速/旋转/静音/收藏）。
 */
@UnstableApi
class PlayerActivity : AppCompatActivity() {

    companion object {
        var items: List<VideoEntry> = emptyList()
        var startIndex: Int = 0

        /**
         * 退出播放时正在观看的条目。翻页/进入时持续更新；MainActivity.onResume
         * 读取一次后清空（生命周期上 onResume 先于本 Activity.onDestroy，退出前必已写好）。
         * 仅用于会话内交接，进程死亡随静态字段丢失（MainActivity 用 savedInstanceState 兑底）。
         */
        @Volatile
        var lastEntry: VideoEntry? = null

        // 进程死亡兑底的 savedInstanceState 键
        private const val KEY_STATE_ITEMS = "restore_items"
        private const val KEY_STATE_INDEX = "restore_index"
    }

    private lateinit var binding: ActivityPlayerBinding
    private lateinit var adapter: ReelAdapter
    private var speed = 1.0f
    private var muted = false
    private var landscape = false
    private var currentIndex = 0
    private var lastPlayedUrl: String? = null

    /** ViewPager2 设 adapter 时会先回调 onPageSelected(0)，用它拦掉初始误播 */
    private var pageSettled = false

    private fun playIfChanged(position: Int) {
        val entry = items.getOrNull(position) ?: return
        if (entry.url != lastPlayedUrl) {
            lastPlayedUrl = entry.url
            PlayerPool.playAt(entry)
        }
    }

    private fun attachCurrentHolder(pos: Int) {
        val rv = binding.pager.getChildAt(0) as? RecyclerView ?: return
        val vh = rv.findViewHolderForAdapterPosition(pos) as? ReelAdapter.Holder ?: return
        adapter.attachIfCurrent(vh, pos)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // 进程死亡兑底：静态字段随进程清空（items 为空）时，从实例状态恢复
        // 播放列表与当前页，避免回收重建后黑屏空播放器
        if (items.isEmpty()) {
            savedInstanceState?.getString(KEY_STATE_ITEMS)?.let { json ->
                runCatching {
                    val arr = org.json.JSONArray(json)
                    val list = ArrayList<VideoEntry>()
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        list.add(
                            VideoEntry(
                                dbId = o.optInt("dbId"),
                                url = o.optString("url"),
                                thumb = o.optString("thumb"),
                                durationSec = o.optInt("durationSec"),
                                tweetUrl = o.optString("tweetUrl"),
                                account = o.optString("account"),
                                favorites = o.optInt("favorites")
                            )
                        )
                    }
                    if (list.isNotEmpty()) {
                        items = list
                        startIndex = savedInstanceState.getInt(KEY_STATE_INDEX, 0)
                            .coerceIn(0, list.size - 1)
                    }
                }
            }
        }

        // 竖屏：顶栏让位状态栏；横屏：系统栏已隐藏，无需让位
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.topBar.setPadding(
                binding.topBar.paddingLeft,
                if (landscape) 0 else bars.top,
                binding.topBar.paddingRight,
                binding.topBar.paddingBottom
            )
            insets
        }

        // 必须等 view attach 到窗口后再 hide/show，否则部分设备不生效
        binding.root.post { applyBars() }

        adapter = ReelAdapter(items, showController = true, onTap = {}, onDownload = { entry ->
            startDownload(entry)
        })
        adapter.setActive(startIndex)
        binding.pager.adapter = adapter
        binding.pager.offscreenPageLimit = 1
        // 抖音式上下滑动
        binding.pager.orientation = ViewPager2.ORIENTATION_VERTICAL
        binding.pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                if (!pageSettled) return
                if (position < 0 || position >= items.size) return
                currentIndex = position
                lastEntry = items.getOrNull(position)
                adapter.setActive(position)
                attachCurrentHolder(position)
                playIfChanged(position)
                updateTitle()
            }
        })
        binding.pager.post {
            binding.pager.setCurrentItem(startIndex, false)
            lastEntry = items.getOrNull(startIndex)
            pageSettled = true
            adapter.setActive(startIndex)
            attachCurrentHolder(startIndex)
            playIfChanged(startIndex)
            updateTitle()
        }
        PlayerPool.onError = { msg ->
            runOnUiThread {
                Toast.makeText(this, "播放失败：$msg", Toast.LENGTH_LONG).show()
            }
        }

        binding.btnBack.setOnClickListener { finish() }
        binding.btnSpeed.setOnClickListener { showSpeedMenu() }
        binding.btnRotate.setOnClickListener {
            landscape = !landscape
            requestedOrientation =
                if (landscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            binding.btnRotate.text = if (landscape) "竖屏" else "横屏"
            applyBars()
        }
        binding.btnMute.setOnClickListener {
            muted = !muted
            PlayerPool.setMuted(muted)
            binding.btnMute.text = if (muted) "有声" else "静音"
        }
        binding.btnHeart.setOnClickListener {
            items.getOrNull(currentIndex)?.let { toggleFav(it) }
        }
    }

    private fun updateTitle() {
        val item = items.getOrNull(currentIndex) ?: return
        binding.titleText.text =
            "${currentIndex + 1}/${items.size} · ${item.account} · ${item.durationText} · ${item.favorites} 收藏"
        val faved = FavoriteStore.isFav(item.dbId)
        binding.btnHeart.text = if (faved) "♥" else "♡"
        binding.btnHeart.setTextColor(
            if (faved) 0xFFFF4D6D.toInt() else 0xFFFFFFFF.toInt()
        )
    }

    private fun showSpeedMenu() {
        val menu = PopupMenu(this, binding.btnSpeed)
        val options = floatArrayOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 3.0f)
        options.forEachIndexed { i, s -> menu.menu.add(0, i, i, "${s}x") }
        menu.setOnMenuItemClickListener { mi ->
            speed = options[mi.itemId]
            PlayerPool.setSpeed(speed)
            binding.btnSpeed.text = "${speed}x"
            true
        }
        menu.show()
    }

    private fun toggleFav(entry: VideoEntry) {
        val added = FavoriteStore.toggle(entry, this)
        Toast.makeText(this, if (added) "已收藏" else "已取消收藏", Toast.LENGTH_SHORT).show()
        adapter.notifyDataSetChanged()
        updateTitle()
    }

    private var pendingDownload: VideoEntry? = null

    private fun startDownload(entry: VideoEntry) {
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            VideoDownloader.enqueue(applicationContext, entry)
        } else if (checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
            == android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            VideoDownloader.enqueue(applicationContext, entry)
        } else {
            pendingDownload = entry
            requestPermissions(
                arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 1001
            )
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001) {
            val entry = pendingDownload
            pendingDownload = null
            if (grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                entry?.let { VideoDownloader.enqueue(applicationContext, it) }
            } else {
                Toast.makeText(this, "未授予存储权限，无法下载", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun bindSurfaceTo(position: Int) {
        val rv = binding.pager.getChildAt(0) as? RecyclerView ?: return
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i)
            val pv = child.findViewById<PlayerView>(R.id.playerView)
            if (pv != null) {
                val pos = rv.getChildAdapterPosition(child)
                pv.player = if (pos == position) PlayerPool.player else null
            }
        }
    }

    /** 竖屏显示系统栏（状态栏可见），横屏隐藏（沉浸全屏） */
    private fun applyBars() {
        // 刘海屏：横屏时允许内容画进刘海区，避免刘海遮挡导致"没真正全屏"的观感
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            val lp = window.attributes
            lp.layoutInDisplayCutoutMode =
                android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = lp
        }
        val controller = WindowInsetsControllerCompat(window, binding.root)
        if (landscape) {
            // 行为必须先设，再 hide：滑动临时呼出系统栏
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
        // 立即重派发 insets：旋转后顶栏 padding 按当前朝向马上刷新，不等系统事件
        androidx.core.view.ViewCompat.requestApplyInsets(binding.root)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // 进程死亡兑底：把列表与当前位置写入实例状态（生命周期回调必在后台前触发）
        val arr = org.json.JSONArray()
        for (e in items) {
            arr.put(
                org.json.JSONObject()
                    .put("dbId", e.dbId)
                    .put("url", e.url)
                    .put("thumb", e.thumb)
                    .put("durationSec", e.durationSec)
                    .put("tweetUrl", e.tweetUrl)
                    .put("account", e.account)
                    .put("favorites", e.favorites)
            )
        }
        outState.putString(KEY_STATE_ITEMS, arr.toString())
        outState.putInt(KEY_STATE_INDEX, currentIndex)
    }

    override fun onDestroy() {
        PlayerPool.onError = null
        PlayerPool.pause()
        super.onDestroy()
    }
}
