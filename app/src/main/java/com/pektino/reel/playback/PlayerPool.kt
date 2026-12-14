package com.pektino.reel.playback

import android.content.Context
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.preload.DefaultPreloadManager
import androidx.media3.exoplayer.source.preload.TargetPreloadStatusControl
import androidx.media3.ui.PlayerView
import com.pektino.reel.data.HistoryStore
import com.pektino.reel.data.ProxySettings
import com.pektino.reel.data.SiteApi
import com.pektino.reel.data.VideoEntry
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 全局播放池（Application 级单例）：
 *  - 单 ExoPlayer + DefaultPreloadManager，共享同一个 SimpleCache
 *  - 预加载策略：前方 10 条（dist=+1..+10）各预载前 10s，上一条(dist=-1) 3s，更远不预载
 *  - 网络层走 OkHttp，支持中转前缀重写 + HTTP/SOCKS 代理（video.twimg.com 直连受限时使用）
 */
@UnstableApi
object PlayerPool {

    private const val PRELOAD_NEXT_MS = 10_000L
    private const val PRELOAD_PREV_MS = 3_000L
    /** 向前预载的条数（每条预载前 PRELOAD_NEXT_MS） */
    private const val PRELOAD_FORWARD_COUNT = 10
    private const val CACHE_MAX_BYTES = 1024L * 1024 * 1024
    private const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    var cache: SimpleCache? = null
        private set
    var player: ExoPlayer? = null
        private set
    var preloadManager: DefaultPreloadManager? = null
        private set

    private var appContext: Context? = null
    private var currentRank = 0
    private var rankCounter = 0
    private val rankByUrl = ConcurrentHashMap<String, Int>()

    /** 当前持有视频 surface 的 PlayerView（全局唯一，交接前先释放旧的） */
    private var attachedView: PlayerView? = null

    /** 播放错误回调（由界面设置，主线程回调） */
    var onError: ((String) -> Unit)? = null

    val cacheDir: File
        get() = File(appContext!!.cacheDir, "reel_media")

    @Synchronized
    fun init(context: Context) {
        if (player != null) return
        appContext = context.applicationContext
        ProxySettings.load(appContext!!)
        cache = SimpleCache(
            cacheDir,
            LeastRecentlyUsedCacheEvictor(CACHE_MAX_BYTES),
            StandaloneDatabaseProvider(appContext!!)
        )
        rebuildPlayer()
    }

    /** 重建播放器与预加载管理器（代理/线路变更后调用，缓存保留） */
    @Synchronized
    fun rebuild() {
        if (appContext == null) return
        player?.release()
        preloadManager?.release()
        rankByUrl.clear()
        rankCounter = 0
        currentRank = 0
        ProxySettings.load(appContext!!)
        rebuildPlayer()
    }

    private fun rebuildPlayer() {
        val ctx = appContext!!

        val okClient = okhttp3.OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .addInterceptor { chain ->
                var resp = chain.proceed(chain.request())
                if (resp.code == 403) {
                    resp.close()
                    val alt = chain.request().newBuilder()
                        .header("User-Agent", DESKTOP_UA)
                        .build()
                    resp = chain.proceed(alt)
                }
                resp
            }
            .apply { ProxySettings.buildProxy()?.let { proxy(it) } }
            .build()

        // 油猴脚本亲证：不携带 Referer 是解决 twimg 403 的关键
        val upstream: DataSource.Factory = OkHttpDataSource.Factory(okClient)
            .setUserAgent(UA)

        val dataSourceFactory = CacheDataSource.Factory()
            .setCache(cache!!)
            .setUpstreamDataSourceFactory(upstream)

        val statusControl =
            object : TargetPreloadStatusControl<Int, DefaultPreloadManager.PreloadStatus> {
                override fun getTargetPreloadStatus(
                    rankingData: Int
                ): DefaultPreloadManager.PreloadStatus {
                    val distance = rankingData - currentRank
                    return when {
                        distance in 1..PRELOAD_FORWARD_COUNT ->
                            DefaultPreloadManager.PreloadStatus.specifiedRangeLoaded(PRELOAD_NEXT_MS)
                        distance == -1 ->
                            DefaultPreloadManager.PreloadStatus.specifiedRangeLoaded(PRELOAD_PREV_MS)
                        else ->
                            DefaultPreloadManager.PreloadStatus.PRELOAD_STATUS_NOT_PRELOADED
                    }
                }
            }

        // ★ v3.3 修复：不再调用 setCache(cache)。若同时 setCache + setDataSourceFactory(自带
        // cache 的 factory)，Media3 会再包一层"只读"CacheDataSource（setCacheWriteDataSinkFactory(null)），
        // 形成双层：播放部分命中时外层锁住 key，内层 CacheDataSource 的 startReadWriteNonBlocking
        // 返回 null → bypass 纯读网络、不写缓存 → 长视频"已缓存 35MB 恒定、网速高但不增长"。
        // 单层后：读/写全走我们自己的 CacheDataSource，预载写入走 PreloadMediaSource 加载路径。
        val builder = DefaultPreloadManager.Builder(ctx, statusControl)
            .setDataSourceFactory(dataSourceFactory)

        preloadManager = builder.build()
        player = builder.buildExoPlayer()
        attachedView = null
        player!!.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(),
            /* handleAudioFocus = */ true
        )
        player!!.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                val cause = error.cause
                val code = (cause as? androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException)?.responseCode
                // 链接失效类错误：优先用已解析的新鲜直链无缝换源重试
                if (code == 403 || code == 404) {
                    val entry = lastEntry
                    if (entry != null && !retriedWithFresh) {
                        if (code == 404) {
                            // 旧链接已过期：清掉新鲜直链缓存 + 按 dbId 键存的坏缓存，
                            // 否则换源重试会命中同一个 cacheKey 的旧数据
                            SiteApi.invalidateFreshUrl(entry.dbId)
                            if (entry.dbId > 0) cache?.removeResource("v${entry.dbId}")
                        }
                        val fresh = SiteApi.cachedFreshUrl(entry.dbId)
                        if (fresh != null) {
                            maybeRetryWithFresh(entry, fresh)
                        } else {
                            // 缓存刚被清：重新解析详情页后重试
                            thread(name = "fresh-url-retry") {
                                val f = try {
                                    SiteApi.resolveFreshUrl(entry)
                                } catch (_: Exception) {
                                    null
                                }
                                if (f != null) mainHandler.post { maybeRetryWithFresh(entry, f) }
                            }
                        }
                    }
                }
                val msg = when (cause) {
                    is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException ->
                        when (cause.responseCode) {
                            403 -> "HTTP 403：CDN 拒绝了请求。请更换代理出口节点（如美国/日本/新加坡）后再试"
                            404 -> "HTTP 404：视频地址已失效，请刷新列表后重试"
                            else -> "HTTP ${cause.responseCode}"
                        }
                    is java.net.SocketTimeoutException, is java.net.ConnectException ->
                        "网络无法连接视频服务器，请检查代理是否生效"
                    else -> cause?.message ?: error.message ?: "播放错误"
                }
                onError?.invoke(msg)
            }
        })
    }

    /** 加入预加载清单：内部已隔离异常并切主线程，预加载失败绝不影响界面展示 */
    fun addToPlaylist(entries: List<VideoEntry>) {
        mainHandler.post {
            val pm = preloadManager ?: return@post
            try {
                for (e in entries) {
                    if (rankByUrl.putIfAbsent(e.url, rankCounter) == null) {
                        pm.add(e.toMediaItem(), rankCounter)
                        rankCounter++
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun rankOf(entry: VideoEntry): Int {
        addToPlaylist(listOf(entry))
        return rankByUrl.getValue(entry.url)
    }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** 当前播放条目与换源重试标记（顺滑播放策略用） */
    private var lastEntry: VideoEntry? = null
    private var retriedWithFresh = false

    /**
     * 播放指定条目——顺滑优先策略：
     * 1. 立即用已预载的 MediaSource 开播（预载已缓冲下一条前 10s，基本秒开）；
     * 2. 后台并行解析新鲜直链（详情页），仅在当前条目播放失败时无缝换源重试。
     * 旧方案"先解析后播放"每次滑到新视频都要等一次详情页网络往返，是卡顿主因。
     */
    fun playAt(entry: VideoEntry) {
        lastEntry = entry
        retriedWithFresh = false
        // 观看历史：播放即记录（去重前插，落盘在 HistoryStore 内部静默完成）
        HistoryStore.record(entry)
        mainHandler.post { playAtInternal(entry, null) }
        thread(name = "fresh-url") {
            val fresh = try {
                SiteApi.resolveFreshUrl(entry)
            } catch (_: Exception) {
                null
            }
            if (fresh != null) {
                mainHandler.post { maybeRetryWithFresh(entry, fresh) }
            }
        }
    }

    /** 仅当该条目播放失败（出错或停在 IDLE）时，用新鲜直链无缝重试一次 */
    private fun maybeRetryWithFresh(entry: VideoEntry, fresh: String) {
        val p = player ?: return
        if (retriedWithFresh) return
        if (lastEntry?.url != entry.url) return // 用户已切走
        val failed = p.playerError != null || p.playbackState == Player.STATE_IDLE
        if (failed && fresh != entry.url) {
            retriedWithFresh = true
            p.setMediaItem(entry.toMediaItem(fresh))
            p.prepare()
            p.play()
        }
    }

    private fun playAtInternal(entry: VideoEntry, overrideUrl: String?) {
        val p = player ?: return
        val pm = preloadManager ?: return
        currentRank = rankOf(entry)
        pm.setCurrentPlayingIndex(currentRank)
        if (overrideUrl != null) {
            p.setMediaItem(entry.toMediaItem(overrideUrl))
        } else {
            val mediaItem = entry.toMediaItem()
            val mediaSource = pm.getMediaSource(mediaItem)
            if (mediaSource != null) {
                // 命中预载源：直接复用已缓冲数据，秒开
                p.setMediaSource(mediaSource, /* resetPosition = */ true)
            } else {
                p.setMediaItem(mediaItem)
            }
        }
        p.prepare()
        p.play()
    }

    fun togglePlayPause() {
        player?.playWhenReady = !player!!.playWhenReady
    }

    fun setSpeed(speed: Float) {
        player?.setPlaybackSpeed(speed)
    }

    fun setMuted(muted: Boolean) {
        player?.volume = if (muted) 0f else 1f
    }

    fun attach(pv: PlayerView) {
        val p = player ?: return
        // 单一持有者：先把旧 view 的 surface 释放掉，杜绝两个 TextureView 同时绑定
        if (attachedView != null && attachedView !== pv) {
            attachedView!!.player = null
        }
        attachedView = pv
        // 强制全新连接（clearVideoTextureView → setVideoTextureView）。
        // 直接 setPlayer(p) 在同一 view 重复 attach 时会被 Media3 早退跳过，
        // 导致 TextureView 复用后变换矩阵残留 → 画面只显示左侧一条。
        pv.player = null
        pv.player = p
        pv.requestLayout()
        val vs = p.videoSize
        android.util.Log.d(
            "ReelSurface",
            "attach view=${pv.width}x${pv.height} video=${vs.width}x${vs.height}"
        )
    }

    fun detach(pv: PlayerView) {
        if (attachedView === pv) attachedView = null
        if (pv.player != null && pv.player === player) pv.player = null
    }

    fun pause() {
        player?.pause()
    }

    /** "退出清缓存"：清空缓存目录 */
    @Synchronized
    fun clearCacheNow() {
        cache?.release()
        cacheDir.deleteRecursively()
        cache = SimpleCache(
            cacheDir,
            LeastRecentlyUsedCacheEvictor(CACHE_MAX_BYTES),
            StandaloneDatabaseProvider(appContext!!)
        )
        rebuildPlayer()
    }

    // ── 历史页缓存自省（v3.7）─────────────────────────────────

    /** 缓存中实际存在的资源键集合（"v(dbId)"；缓存不可用时返回空集） */
    fun cachedKeys(): Set<String> = runCatching {
        cache?.keys ?: emptySet()
    }.getOrDefault(emptySet())

    /** 某条目已缓存的字节数（缓存键 "v(dbId)"；未缓存或缓存不可用返回 0） */
    fun cachedBytes(dbId: Int): Long = runCatching {
        if (dbId <= 0) return@runCatching 0L
        val c = cache ?: return@runCatching 0L
        // Media3 Cache#getCachedBytes(key, pos, len) 直接返回该范围内已缓存字节数
        c.getCachedBytes("v$dbId", 0L, Long.MAX_VALUE)
    }.getOrDefault(0L)
}
