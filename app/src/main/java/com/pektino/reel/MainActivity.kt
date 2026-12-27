package com.pektino.reel

import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.media3.common.util.UnstableApi
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import androidx.viewpager2.widget.ViewPager2
import com.pektino.reel.data.DownloadRecord
import com.pektino.reel.data.DownloadStore
import com.pektino.reel.data.FavoriteStore
import com.pektino.reel.data.HistoryStore
import com.pektino.reel.data.ProxySettings
import com.pektino.reel.data.SiteApi
import com.pektino.reel.data.VideoEntry
import com.pektino.reel.databinding.ActivityMainBinding
import com.pektino.reel.playback.PlayerPool
import com.pektino.reel.ui.DownloadAdapter
import com.pektino.reel.ui.GridAdapter
import com.pektino.reel.ui.ReelAdapter
import kotlin.concurrent.thread

@UnstableApi
class MainActivity : AppCompatActivity() {

    companion object {
        const val PREFS = "settings"
        const val KEY_CLEAR_ON_EXIT = "clear_on_exit"
        const val FAV_TAB = 7
        const val DL_TAB = 8
        const val HIS_TAB = 9

        // 历史页筛选：0=仅离线可播（默认） 1=全部历史 2=仅联网可播
        const val HIS_FILTER_OFFLINE = 0
        const val HIS_FILTER_ALL = 1
        const val HIS_FILTER_ONLINE = 2

        // savedInstanceState 恢复键：Activity 被系统回收重建后回到原页签/原位置
        private const val KEY_STATE_TAB = "restore_tab"
        private const val KEY_STATE_MODE = "restore_mode"
        private const val KEY_STATE_GRID_POS = "restore_grid_pos"
        private const val KEY_STATE_REEL_POS = "restore_reel_pos"
    }

    private enum class Mode { GRID, REEL }

    private class TabState {
        val items = ArrayList<VideoEntry>()
        var page = 0
        var loading = false
        var end = false
        var lastError: String? = null
        /** 沉浸模式当前页位置——按页签隔离，避免切换页签后位置串台 */
        var reelIndex = 0
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var gridAdapter: GridAdapter
    private var reelAdapter: ReelAdapter? = null
    private val reelAdapters = HashMap<Int, ReelAdapter>()
    private val tabStates = Array(10) { TabState() } // 0-6 榜单（含 v3.8 宝藏发掘/飙升/随机），7 收藏，8 下载，9 历史
    private val tabViews = ArrayList<TextView>()
    private lateinit var downloadAdapter: DownloadAdapter
    private var currentTab = 0
    private var mode = Mode.GRID
    private var lastPlayedUrl: String? = null

    // ── "退出播放回到正在观看的视频"待恢复状态 ──
    // pendingRestoreDbId：按 dbId 精确定位退出播放前正在看的视频（会话内交接，优先）
    // pendingRestorePos：Activity 被系统回收重建后按保存的首可见位置近似恢复（兑底）
    // pendingRestoreTab：恢复目标所属页签；手动切页签即作废
    private var pendingRestoreDbId: Int? = null
    private var pendingRestorePos: Int = -1
    private var pendingRestoreTab: Int = -1

    // ── 历史页签（v3.7）──
    private var historyFilter = HIS_FILTER_OFFLINE
    /** 历史页排序：false=最新在前（倒序，默认），true=最早在前（正序）——v3.9 */
    private var historyAscending = false
    /** 历史筛选条上的筛选项按钮（与 historyFilter 值绑定） */
    private val historyFilterChips = ArrayList<Pair<TextView, Int>>()
    /** 历史筛选条上的排序切换按钮 */
    private var historySortChip: TextView? = null
    /** dbId -> 已缓存字节数（进入历史页签时快照） */
    private var historyBytes: Map<Int, Long> = emptyMap()
    /** 估算"基本完整缓存、可离线播放"的条目 */
    private var historyOffline: Set<Int> = emptySet()

    private fun playIfChanged(position: Int, items: List<VideoEntry>) {
        val entry = items.getOrNull(position) ?: return
        if (entry.url != lastPlayedUrl) {
            lastPlayedUrl = entry.url
            PlayerPool.playAt(entry)
        }
    }

    private fun attachCurrentHolder(pos: Int): Boolean {
        val rv = binding.reelPager.getChildAt(0) as? RecyclerView ?: return false
        val vh = rv.findViewHolderForAdapterPosition(pos) as? ReelAdapter.Holder ?: return false
        reelAdapter?.attachIfCurrent(vh, pos)
        return true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // 状态栏/导航栏让位：顶栏 padding = 状态栏高度，内容 padding = 导航栏高度
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                    androidx.core.view.WindowInsetsCompat.Type.displayCutout()
            )
            binding.topBar.setPadding(
                binding.topBar.paddingLeft, bars.top,
                binding.topBar.paddingRight, binding.topBar.paddingBottom
            )
            binding.content.setPadding(0, 0, 0, bars.bottom)
            insets
        }

        // 恢复被系统回收前的界面状态：页签/形态/滚动位置（进程内重建时精确，
        // 进程被杀后按保存的首可见位置近似恢复）
        if (savedInstanceState != null) {
            currentTab = savedInstanceState.getInt(KEY_STATE_TAB, 0)
                .coerceIn(0, HIS_TAB)
            mode = Mode.entries.getOrElse(savedInstanceState.getInt(KEY_STATE_MODE, 0)) { Mode.GRID }
            pendingRestorePos = savedInstanceState.getInt(KEY_STATE_GRID_POS, -1)
            if (pendingRestorePos >= 0) pendingRestoreTab = currentTab
            tabStates[currentTab].reelIndex = savedInstanceState.getInt(KEY_STATE_REEL_POS, 0)
        }

        FavoriteStore.init(this)
        HistoryStore.init(this)
        DownloadStore.init(this)
        PlayerPool.init(applicationContext)

        setupTopBar()
        setupTabs()
        setupHistoryFilterBar()

        gridAdapter = GridAdapter(::onGridClick, ::onGridFav, badge = { e, _ -> historyBadge(e) })
        binding.gridRecycler.layoutManager =
            StaggeredGridLayoutManager(2, StaggeredGridLayoutManager.VERTICAL)
        binding.gridRecycler.adapter = gridAdapter
        binding.gridRecycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0) return
                // 本地页签（收藏/下载/历史）数据有限、无分页：滚动到底也不触发 loadTab，
                // 否则历史页每次滑动都会重扫缓存+重建列表+滚回顶部（v3.7.3 修复）
                if (currentTab >= FAV_TAB) return
                val lm = rv.layoutManager as? StaggeredGridLayoutManager ?: return
                val positions = lm.findLastVisibleItemPositions(null)
                if (positions.any { it >= gridAdapter.itemCount - 4 }) {
                    loadTab(currentTab)
                }
            }
        })

        downloadAdapter = DownloadAdapter(emptyList(), ::onPlayDownload, ::onDeleteDownload)
        binding.downloadRecycler.layoutManager = LinearLayoutManager(this)
        binding.downloadRecycler.adapter = downloadAdapter

        // v3.9：页签页面左右滑动切换页签（网格/列表形态；沉浸形态左右滑用于 seek，不启用）
        attachHorizontalTabSwipe(binding.gridRecycler)
        attachHorizontalTabSwipe(binding.downloadRecycler)

        // 抖音式上下滑动切换视频
        binding.reelPager.orientation = ViewPager2.ORIENTATION_VERTICAL
        binding.reelPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                val items = tabStates[currentTab].items
                if (position < 0 || position >= items.size) return
                tabStates[currentTab].reelIndex = position
                reelAdapter?.setActive(position)
                attachCurrentHolder(position)
                playIfChanged(position, items)
                // 本地页签（收藏/下载/历史）无分页：不可触发 loadTab，否则历史页会重置回第一条
                if (currentTab < FAV_TAB && position >= items.size - 2) loadTab(currentTab)
            }
        })

        loadTab(currentTab)
        // 多线程并发预取其余页签首页：切页签秒出内容
        prefetchAllTabs()
    }

    /** 其余页签并行预取第一页（各自独立线程，失败静默，用户进入时再正式加载） */
    private fun prefetchAllTabs() {
        for (idx in SiteApi.TABS.indices) {
            if (idx == currentTab) continue
            val st = tabStates[idx]
            if (st.loading || st.items.isNotEmpty()) continue
            st.loading = true
            thread {
                val fetched = try {
                    SiteApi.fetch(SiteApi.TABS[idx].route, 1)
                } catch (_: Exception) {
                    null
                }
                runOnUiThread {
                    st.loading = false
                    if (fetched != null && fetched.isNotEmpty() && st.items.isEmpty()) {
                        st.page = 1
                        st.items.addAll(fetched)
                        // 非当前页签只刷新缓存 adapter；当前页签则直接上屏
                        renderTab(idx, keepPosition = true)
                        PlayerPool.addToPlaylist(fetched)
                    }
                }
            }
        }
    }

    private fun setupTopBar() {
        binding.btnMode.setOnClickListener {
            mode = if (mode == Mode.GRID) Mode.REEL else Mode.GRID
            renderTab(currentTab, keepPosition = true)
        }
        binding.btnSite.setOnClickListener {
            startActivity(android.content.Intent(this, WebViewActivity::class.java))
        }
        binding.btnProxy.text = ProxySettings.statusText()
        binding.btnProxy.setOnClickListener { showProxyDialog() }
        updateClearLabel()
        binding.btnClear.setOnClickListener {
            val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
            val enabled = !prefs.getBoolean(KEY_CLEAR_ON_EXIT, false)
            prefs.edit().putBoolean(KEY_CLEAR_ON_EXIT, enabled).apply()
            updateClearLabel()
            Toast.makeText(
                this,
                if (enabled) "退出时将清除视频缓存" else "退出时保留视频缓存",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun updateClearLabel() {
        binding.btnClear.text =
            if (getSharedPreferences(PREFS, MODE_PRIVATE)
                    .getBoolean(KEY_CLEAR_ON_EXIT, false)
            ) "清缓存:开" else "清缓存:关"
    }

    private fun setupTabs() {
        val titles = SiteApi.TABS.map { it.title } + "收藏" + "下载" + "历史"
        titles.forEachIndexed { idx, title ->
            val tv = TextView(this)
            tv.text = title
            tv.setPadding(16, 8, 16, 8)
            tv.textSize = 14f
            tv.layoutParams = android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = (6 * resources.displayMetrics.density).toInt() }
            tv.setOnClickListener {
                if (currentTab != idx) {
                    // 手动切页签视为放弃未完成的位置恢复
                    switchToTab(idx)
                }
            }
            binding.tabBar.addView(tv)
            tabViews.add(tv)
        }
        highlightTab()
    }

    /** 切换到指定页签（点击页签栏 / 左右滑动共用） */
    private fun switchToTab(idx: Int) {
        if (idx < 0 || idx >= tabStates.size || idx == currentTab) return
        clearPendingRestore()
        currentTab = idx
        if (idx == FAV_TAB) refreshFavTab()
        if (idx == DL_TAB) refreshDownloadTab()
        if (idx == HIS_TAB) refreshHistoryTab()
        renderTab(idx)
        scrollSelectedTabIntoView()
    }

    /** 切换页签后把选中页签滚到页签栏中间可见位置 */
    private fun scrollSelectedTabIntoView() {
        val child = tabViews.getOrNull(currentTab) ?: return
        val hs = binding.tabBar.parent as? android.widget.HorizontalScrollView ?: return
        val target = (child.left - hs.width / 2 + child.width / 2).coerceAtLeast(0)
        hs.smoothScrollTo(target, 0)
    }

    /**
     * 页签内容区左右滑动切换页签（v3.9）：只在水平位移明显且超过阈值时生效；
     * 竖直滑动超过阈值即放弃本次手势，不影响原来的上下滚动。返回 false 不拦截事件。
     */
    private fun attachHorizontalTabSwipe(rv: RecyclerView) {
        val density = resources.displayMetrics.density
        val touchSlop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        val commitThreshold = 72f * density
        rv.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            private var downX = 0f
            private var downY = 0f
            private var tracking = false

            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = e.x
                        downY = e.y
                        tracking = true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (tracking) {
                            val dx = kotlin.math.abs(e.x - downX)
                            val dy = kotlin.math.abs(e.y - downY)
                            // 先竖向移动超过阈值：判定为滚动列表，本次手势不再切页签
                            if (dy > touchSlop && dy > dx) tracking = false
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        if (tracking) {
                            val dx = e.x - downX
                            val dy = e.y - downY
                            if (kotlin.math.abs(dx) >= commitThreshold &&
                                kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.5f
                            ) {
                                // 左滑看下一页签，右滑看上一页签
                                switchToTab(currentTab + if (dx < 0) 1 else -1)
                            }
                        }
                        tracking = false
                    }
                    MotionEvent.ACTION_CANCEL -> tracking = false
                }
                return false
            }
        })
    }

    /** 历史筛选条：仅历史页签显示，三筛选选项 + 排序切换（v3.9） */
    private fun setupHistoryFilterBar() {
        val options = listOf(
            HIS_FILTER_OFFLINE to "离线可播",
            HIS_FILTER_ALL to "全部历史",
            HIS_FILTER_ONLINE to "仅联网"
        )
        for ((f, label) in options) {
            val tv = TextView(this)
            tv.text = label
            tv.background = androidx.core.content.ContextCompat.getDrawable(this, R.drawable.bg_chip)
            tv.setPadding(20, 8, 20, 8)
            tv.textSize = 13f
            tv.layoutParams = android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = (8 * resources.displayMetrics.density).toInt() }
            tv.setOnClickListener { setHistoryFilter(f) }
            binding.filterBar.addView(tv)
            historyFilterChips.add(tv to f)
        }

        // 排序切换：最新在前（默认） ↔ 最早在前
        val sort = TextView(this)
        sort.background = androidx.core.content.ContextCompat.getDrawable(this, R.drawable.bg_chip)
        sort.setPadding(20, 8, 20, 8)
        sort.textSize = 13f
        sort.layoutParams = android.widget.LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = (8 * resources.displayMetrics.density).toInt() }
        sort.setOnClickListener { toggleHistorySort() }
        binding.filterBar.addView(sort)
        historySortChip = sort
        updateFilterSelection()
    }

    private fun toggleHistorySort() {
        historyAscending = !historyAscending
        updateFilterSelection()
        refreshHistoryTab()
        if (currentTab == HIS_TAB) renderTab(HIS_TAB)
    }

    private fun setHistoryFilter(f: Int) {
        if (historyFilter == f) return
        historyFilter = f
        updateFilterSelection()
        refreshHistoryTab()
        if (currentTab == HIS_TAB) renderTab(HIS_TAB)
    }

    private fun updateFilterSelection() {
        for ((tv, f) in historyFilterChips) {
            val active = f == historyFilter
            tv.setTextColor(if (active) 0xFFFF4D6D.toInt() else 0xCCFFFFFF.toInt())
            tv.paint.isFakeBoldText = active
        }
        historySortChip?.let {
            it.text = if (historyAscending) "排序：最早在前" else "排序：最新在前"
            it.setTextColor(0xCCFFFFFF.toInt())
        }
    }

    private fun highlightTab() {
        tabViews.forEachIndexed { idx, tv ->
            val active = idx == currentTab
            tv.setTextColor(
                if (active) 0xFFFF4D6D.toInt() else 0x99FFFFFF.toInt()
            )
            tv.paint.isFakeBoldText = active
            tv.background = if (active) {
                androidx.core.content.ContextCompat.getDrawable(this, R.drawable.bg_tab_active)
            } else {
                null
            }
        }
    }

    private fun loadTab(idx: Int) {
        val st = tabStates[idx]
        // 下载/历史页签：纯本地数据，不发起网络请求。
        // keepPosition=true：刷新数据不重置滚动/沉浸位置（页签切换的归零由 switchToTab→renderTab(idx) 负责）
        if (idx == DL_TAB) {
            st.end = true
            renderTab(idx, keepPosition = true)
            return
        }
        if (idx == HIS_TAB) {
            refreshHistoryTab()
            renderTab(idx, keepPosition = true)
            return
        }
        if (st.loading || st.end) return
        st.loading = true
        // loadingView 全局单例：只代表"当前页签在等首屏数据"
        if (idx == currentTab && st.items.isEmpty()) {
            binding.loadingView.visibility = View.VISIBLE
        }
        thread {
            var fetched: List<VideoEntry>? = null
            var error: Exception? = null
            try {
                fetched = if (idx == FAV_TAB) {
                    FavoriteStore.all()
                } else {
                    SiteApi.fetch(SiteApi.TABS[idx].route, st.page + 1)
                }
            } catch (e: Exception) {
                error = e
            }
            runOnUiThread {
                try {
                    st.loading = false
                    if (error != null) {
                        st.lastError = error.message ?: error.javaClass.simpleName
                    } else if (fetched!!.isEmpty()) {
                        st.end = true
                    } else {
                        st.lastError = null
                        st.page++
                        st.items.addAll(fetched!!)
                    }
                    // 先刷新界面（renderTab 内部管理 loadingView 显隐，且非当前页签不碰 UI）；
                    // 预加载放在 UI 更新之后且已隔离异常
                    renderTab(idx, keepPosition = true)
                    if (fetched != null && fetched.isNotEmpty()) {
                        PlayerPool.addToPlaylist(fetched)
                    }
                } catch (e: Exception) {
                    st.loading = false
                    st.lastError = e.message ?: e.javaClass.simpleName
                    try {
                        renderTab(idx, keepPosition = true)
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    private fun renderTab(idx: Int, keepPosition: Boolean = false) {
        try {
            renderTabInternal(idx, keepPosition)
        } catch (e: Exception) {
            // 渲染异常自愈：绝不允许留下半渲染残局（gridRecycler 还在 GONE 的纯黑态）。
            // 强制恢复到当前页签的一致网格状态；有内容则直接重铺 adapter。
            if (idx == currentTab) {
                runCatching {
                    binding.filterScroll.visibility =
                        if (idx == HIS_TAB) View.VISIBLE else View.GONE
                    binding.downloadRecycler.visibility = View.GONE
                    binding.gridRecycler.visibility = View.VISIBLE
                    binding.reelPager.visibility = View.GONE
                    binding.loadingView.visibility = View.GONE
                    val items = tabStates[idx].items
                    gridAdapter.replace(items)
                    if (items.isEmpty()) {
                        binding.emptyView.visibility = View.VISIBLE
                        binding.emptyView.text = "加载失败：${e.message ?: e.javaClass.simpleName}\n\n点击重试"
                        binding.emptyView.setOnClickListener { loadTab(idx) }
                    } else {
                        binding.emptyView.visibility = View.GONE
                    }
                }
            }
        }
    }

    private fun renderTabInternal(idx: Int, keepPosition: Boolean) {
        // 非当前页签：只静默刷新缓存 adapter，绝不改动当前界面
        if (idx != currentTab) {
            reelAdapters[idx]?.replace(tabStates[idx].items)
            return
        }
        highlightTab()
        // 历史筛选条：仅历史页签显示
        binding.filterScroll.visibility = if (idx == HIS_TAB) View.VISIBLE else View.GONE
        val st = tabStates[idx]

        // 下载页签：只显示本地记录列表
        if (idx == DL_TAB) {
            binding.gridRecycler.visibility = View.GONE
            binding.reelPager.visibility = View.GONE
            binding.loadingView.visibility = View.GONE
            binding.downloadRecycler.visibility = View.VISIBLE
            val records = DownloadStore.all()
            downloadAdapter.replace(records)
            binding.emptyView.visibility = if (records.isEmpty()) View.VISIBLE else View.GONE
            binding.emptyView.text = "还没有下载"
            binding.emptyView.setOnClickListener(null)
            return
        }
        binding.downloadRecycler.visibility = View.GONE

        val inReel = mode == Mode.REEL
        binding.gridRecycler.visibility = if (inReel) View.GONE else View.VISIBLE
        binding.reelPager.visibility = if (inReel) View.VISIBLE else View.GONE
        binding.btnMode.text = if (inReel) "网格" else "沉浸"
        // loadingView 是全局单例：按当前页签状态决定显隐，避免切页签时残留
        binding.loadingView.visibility =
            if (st.loading && st.items.isEmpty()) View.VISIBLE else View.GONE

        if (inReel) {
            // 每个页签复用同一个 adapter，避免反复重建导致 ViewPager2 空白
            val ad = reelAdapters.getOrPut(idx) {
                ReelAdapter(st.items, showController = false, onTap = {
                    PlayerPool.togglePlayPause()
                })
            }
            ad.replace(st.items)
            if (binding.reelPager.adapter !== ad) binding.reelPager.adapter = ad
            reelAdapter = ad
            val start = if (keepPosition) {
                st.reelIndex.coerceIn(0, (st.items.size - 1).coerceAtLeast(0))
            } else {
                st.reelIndex = 0
                0
            }
            ad.setActive(start)
            if (!keepPosition) lastPlayedUrl = null
            binding.reelPager.post {
                // 页签守卫：快速切换页签时，旧页签的 post 不得在新页签上执行
                if (currentTab != idx || mode != Mode.REEL) return@post
                if (binding.reelPager.currentItem != start) {
                    binding.reelPager.setCurrentItem(start, false)
                }
                // ViewHolder 可能尚未完成布局（快速切页签返回）：补挂一拍，
                // 避免暂停态视频面黑帧挂整屏
                if (!attachCurrentHolder(start)) {
                    binding.reelPager.post {
                        if (currentTab != idx || mode != Mode.REEL) return@post
                        attachCurrentHolder(start)
                    }
                }
                playIfChanged(start, st.items)
            }
            if (st.items.isEmpty()) loadTab(idx)
        } else {
            PlayerPool.pause()
            lastPlayedUrl = null
            gridAdapter.replace(st.items)
            // 先记录是否存在待恢复位置：恢复请求（从播放页返回/进程重建）时不能再归零回顶
            val restoring = pendingRestoreDbId != null || pendingRestorePos >= 0
            // 首屏数据就位后尝试恢复"正在观看的视频"位置（onResume 时数据可能尚未到达）
            tryResolvePendingRestore()
            if (!keepPosition && !restoring) {
                // GONE→VISIBLE 同帧 scrollToPosition 在快速切页签下可能落在失效偏移上
                // （顶部空白区），延迟到布局完成后执行并加页签守卫
                binding.gridRecycler.post {
                    if (currentTab == idx && mode == Mode.GRID) {
                        binding.gridRecycler.scrollToPosition(0)
                    }
                }
            }
            if (st.items.isEmpty() && !st.loading && !st.end) loadTab(idx)
        }

        val showEmpty = st.items.isEmpty() && !st.loading
        binding.emptyView.visibility = if (showEmpty) View.VISIBLE else View.GONE
        binding.emptyView.text = when {
            st.lastError != null -> "加载失败：${st.lastError}\n\n点击重试"
            idx == FAV_TAB -> "还没有收藏，点视频右上的心形即可收藏"
            idx == HIS_TAB && historyFilter == HIS_FILTER_OFFLINE ->
                "没有可离线播放的历史\n\n完整看过的视频（已缓存足够）才支持离线\n点击切换到「全部历史」"
            idx == HIS_TAB && historyFilter == HIS_FILTER_ONLINE -> "没有「仅联网可播」的历史"
            idx == HIS_TAB -> "还没有观看历史，去播放视频吧"
            else -> "暂无内容"
        }
        binding.emptyView.setOnClickListener {
            when {
                showEmpty && idx == HIS_TAB && historyFilter == HIS_FILTER_OFFLINE -> setHistoryFilter(HIS_FILTER_ALL)
                showEmpty && st.lastError != null -> {
                    st.lastError = null
                    if (idx != FAV_TAB && idx != HIS_TAB) st.end = false
                    loadTab(idx)
                }
            }
        }
    }

    private fun onGridClick(entry: VideoEntry, position: Int) {
        PlayerActivity.items = tabStates[currentTab].items
        PlayerActivity.startIndex = position
        startActivity(android.content.Intent(this, PlayerActivity::class.java))
    }

    private fun onGridFav(entry: VideoEntry, position: Int) {
        toggleFav(entry) { gridAdapter.notifyItemChanged(position) }
    }

    /** 收藏页签数据直接从本地同步（无网络、无分页），每次进入/变化时强制刷新 */
    private fun refreshFavTab() {
        val st = tabStates[FAV_TAB]
        st.items.clear()
        st.items.addAll(FavoriteStore.all())
        st.page = 0
        st.end = true // 本地数据一次到位，阻止 loadTab 再发起网络请求
        st.loading = false
        st.lastError = null
        reelAdapters[FAV_TAB]?.replace(st.items)
    }

    private fun refreshDownloadTab() {
        val records = DownloadStore.all()
        downloadAdapter.replace(records)
        if (currentTab == DL_TAB) {
            binding.emptyView.visibility = if (records.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    /**
     * 历史页签数据同步：HistoryStore 记录 ∩ 当前 SimpleCache 实际内容。
     * 筛选语义：
     *  - 离线（默认）：缓存字节数 ≥ 时长×100KB/s 下限估算的"基本完整缓存"，断网可播；
     *  - 全部：所有播放过的历史；
     *  - 联网：缓存不足以离线播放的条目（含完全未缓存与部分缓存），播放时需要网络。
     */
    private fun refreshHistoryTab() {
        val st = tabStates[HIS_TAB]
        val bytes = LinkedHashMap<Int, Long>()
        val offline = HashSet<Int>()
        val keys = runCatching { PlayerPool.cachedKeys() }.getOrDefault(emptySet())
        val hist = HistoryStore.all(historyAscending)
        for (e in hist) {
            val key = "v${e.dbId}"
            if (key !in keys) continue
            val b = runCatching { PlayerPool.cachedBytes(e.dbId) }.getOrDefault(0L)
            if (b <= 0) continue
            bytes[e.dbId] = b
            // 经验下限：成片码率很少低于 100Kbps，达到 时长×100KB/s 即视为基本完整、可离线
            if (e.durationSec > 0 && b >= e.durationSec * 100_000L) offline.add(e.dbId)
        }
        historyBytes = bytes
        historyOffline = offline
        val shown = when (historyFilter) {
            HIS_FILTER_OFFLINE -> hist.filter { it.dbId in offline }
            HIS_FILTER_ONLINE -> hist.filter { it.dbId !in offline }
            else -> hist
        }
        st.items.clear()
        st.items.addAll(shown)
        st.page = 0
        st.end = true
        st.loading = false
        st.lastError = null
        // 内容无变化时跳过 adapter 重建（notifyDataSetChanged 会打断滚动并回顶）。
        // VideoEntry 是 data class，结构相等即可判定"无新内容"
        if (shown == lastShownHistory) {
            updateFilterSelection()
            return
        }
        lastShownHistory = shown.toList()
        reelAdapters[HIS_TAB]?.replace(st.items)
        updateFilterSelection()
    }

    /** 上次历史列表快照：内容不变时避免无谓的 adapter 重建 */
    private var lastShownHistory: List<VideoEntry> = emptyList()

    private fun historyBadge(e: VideoEntry): String? {
        if (currentTab != HIS_TAB) return null
        val b = historyBytes[e.dbId]
        return if (b == null) "未缓存 · 需联网" else "${formatBytes(b)} 已缓存"
    }

    private fun formatBytes(b: Long): String = when {
        b >= 1L shl 20 -> String.format(java.util.Locale.US, "%.1fMB", b / 1048576f)
        b >= 1024 -> "${b / 1024}KB"
        else -> "${b}B"
    }

    private fun onPlayDownload(r: DownloadRecord) {
        val entry = VideoEntry(
            dbId = r.dbId,
            url = r.localUri,
            thumb = "",
            durationSec = r.durationSec,
            tweetUrl = "",
            account = r.account,
            favorites = r.favorites
        )
        PlayerActivity.items = listOf(entry)
        PlayerActivity.startIndex = 0
        startActivity(android.content.Intent(this, PlayerActivity::class.java))
    }

    private fun onDeleteDownload(r: DownloadRecord) {
        runCatching {
            if (r.localUri.startsWith("content:")) {
                contentResolver.delete(android.net.Uri.parse(r.localUri), null, null)
            } else if (r.localUri.startsWith("file:")) {
                java.io.File(android.net.Uri.parse(r.localUri).path!!).delete()
            } else if (r.localUri.startsWith("/")) {
                java.io.File(r.localUri).delete()
            }
        }
        DownloadStore.remove(r.dbId)
        refreshDownloadTab()
        Toast.makeText(this, "已删除下载记录", Toast.LENGTH_SHORT).show()
    }

    private fun toggleFav(entry: VideoEntry, after: () -> Unit) {
        val added = FavoriteStore.toggle(entry, this)
        after()
        // 无条件同步收藏页签数据（不管在哪个页签/形态收藏的），保证进收藏页一定看到最新
        refreshFavTab()
        if (currentTab == FAV_TAB) {
            renderTab(FAV_TAB, keepPosition = true)
        }
        Toast.makeText(this, if (added) "已收藏" else "已取消收藏", Toast.LENGTH_SHORT).show()
    }

    private fun showProxyDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_proxy, null)
        val relay = view.findViewById<android.widget.EditText>(R.id.relayEdit)
        val host = view.findViewById<android.widget.EditText>(R.id.proxyHostEdit)
        val port = view.findViewById<android.widget.EditText>(R.id.proxyPortEdit)
        val typeBtn = view.findViewById<TextView>(R.id.btnProxyType)
        relay.setText(ProxySettings.relayPrefix)
        host.setText(ProxySettings.proxyHost)
        if (ProxySettings.proxyPort > 0) port.setText(ProxySettings.proxyPort.toString())
        var type = ProxySettings.proxyType
        typeBtn.text = "类型:${type.uppercase()}"
        typeBtn.setOnClickListener {
            type = if (type == "http") "socks" else "http"
            typeBtn.text = "类型:${type.uppercase()}"
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("视频线路")
            .setView(view)
            .setPositiveButton("保存") { _, _ ->
                ProxySettings.save(
                    this,
                    relay.text.toString(),
                    type,
                    host.text.toString(),
                    port.text.toString().toIntOrNull() ?: 0
                )
                PlayerPool.rebuild()
                SiteApi.refreshNetwork()
                binding.btnProxy.text = ProxySettings.statusText()
                Toast.makeText(this, "线路已更新", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    override fun onResume() {
        super.onResume()
        // 从播放页返回：恢复"退出前正在观看的视频"的位置。
        // 生命周期上 MainActivity.onResume 先于 PlayerActivity.onDestroy 执行，
        // 因此播放页在翻页时持续记录 lastEntry，这里读取一次后清空。
        PlayerActivity.lastEntry?.let { watched ->
            PlayerActivity.lastEntry = null
            // 重建恢复中（savedInstanceState 已给出待恢复位置）：保留位置恢复，不覆盖
            // 下载页签是独立列表（不使用 tabStates），不需要回滚到网格条目
            if (pendingRestoreDbId == null && pendingRestorePos < 0 && currentTab != DL_TAB) {
                pendingRestoreDbId = watched.dbId.takeIf { it > 0 }
                pendingRestorePos = -1
                pendingRestoreTab = currentTab
            }
        }
        tryResolvePendingRestore()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_STATE_TAB, currentTab)
        outState.putInt(KEY_STATE_MODE, mode.ordinal)
        if (mode == Mode.GRID) {
            val lm = binding.gridRecycler.layoutManager as? StaggeredGridLayoutManager
            outState.putInt(
                KEY_STATE_GRID_POS,
                lm?.findFirstVisibleItemPositions(null)?.minOrNull() ?: -1
            )
        }
        outState.putInt(KEY_STATE_REEL_POS, tabStates[currentTab].reelIndex)
    }

    private fun clearPendingRestore() {
        pendingRestoreDbId = null
        pendingRestorePos = -1
        pendingRestoreTab = -1
    }

    private fun scrollToGrid(pos: Int, forTab: Int) {
        binding.gridRecycler.post {
            // post 期间用户可能已切页签/切形态，守卫避免恢复位置打到别的页签
            if (currentTab != forTab || mode != Mode.GRID) return@post
            val lm = binding.gridRecycler.layoutManager as? StaggeredGridLayoutManager
                ?: return@post
            val clamped = pos.coerceIn(0, (gridAdapter.itemCount - 1).coerceAtLeast(0))
            // v3.9：目标条目已在屏幕上可见时不滚动（避免返回页签时列表被硬拉到该条目顶部）
            val firstVisible = lm.findFirstVisibleItemPositions(null).minOrNull() ?: -1
            val lastVisible = lm.findLastVisibleItemPositions(null).maxOrNull() ?: -1
            if (firstVisible >= 0 && clamped in firstVisible..lastVisible) return@post
            lm.scrollToPositionWithOffset(clamped, 0)
        }
    }

    private fun tryResolvePendingRestore() {
        if (pendingRestoreTab != currentTab || mode != Mode.GRID) return
        val st = tabStates[currentTab]
        if (st.items.isEmpty()) return // 首屏数据未就位，renderTab 后会再试
        val dbId = pendingRestoreDbId
        if (dbId != null) {
            val idx = st.items.indexOfFirst { it.dbId == dbId }
            if (idx >= 0) {
                pendingRestoreDbId = null
                pendingRestoreTab = -1
                st.reelIndex = idx // 沉浸模式也同步定位到同一视频
                scrollToGrid(idx, currentTab)
            } else if (st.end || st.lastError != null) {
                // 数据已到尽头仍找不到（收藏被取消/数据刷新）→ 放弃恢复
                pendingRestoreDbId = null
                pendingRestoreTab = -1
            }
        } else if (pendingRestorePos >= 0) {
            // 位置恢复：等条目数够或数据到尽头，避免首屏不足时提前钳位
            if (st.items.size > pendingRestorePos || st.end || st.lastError != null) {
                val pos = pendingRestorePos
                pendingRestorePos = -1
                pendingRestoreTab = -1
                scrollToGrid(pos, currentTab)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        val clear =
            getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_CLEAR_ON_EXIT, false)
        if (clear) {
            PlayerPool.clearCacheNow()
        } else {
            PlayerPool.pause()
        }
    }
}
