package com.pektino.reel.playback

import android.content.Context
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.TransferListener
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
 *  - 预加载策略：仅当前视频(distance=0)与下一个视频(distance=+1)各预载前 10s，更远不预载（v3.9）
 *  - 网络层走 OkHttp，支持中转前缀重写 + HTTP/SOCKS 代理（video.twimg.com 直连受限时使用）
 */
@UnstableApi
object PlayerPool {

    private const val PRELOAD_NEXT_MS = 10_000L
    /** v3.9 起取消激进预载：只预载当前视频和下个视频的前 10s（见 statusControl） */
    private const val PRELOAD_FORWARD_COUNT = 1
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
                recordContentLength(chain.request().url.toString(), resp.headers)
                resp
            }
            .apply { ProxySettings.buildProxy()?.let { proxy(it) } }
            .build()

        // 油猴脚本亲证：不携带 Referer 是解决 twimg 403 的关键
        val httpUpstream: DataSource.Factory = OkHttpDataSource.Factory(okClient)
            .setUserAgent(UA)

        // v3.9：本地文件（content:// / file:// / 绝对路径，下载页）需绕过 OkHttp 与磁盘缓存，
        // 直接由 DefaultDataSource 交给 ContentResolver / FileDataSource；网络视频依旧走缓存
        val localFactory: DataSource.Factory = DefaultDataSource.Factory(ctx, httpUpstream)
        val cachedFactory = CacheDataSource.Factory()
            .setCache(cache!!)
            .setUpstreamDataSourceFactory(localFactory)
        val dataSourceFactory = buildRoutingDataSourceFactory(localFactory, cachedFactory)

        val statusControl =
            object : TargetPreloadStatusControl<Int, DefaultPreloadManager.PreloadStatus> {
                override fun getTargetPreloadStatus(
                    rankingData: Int
                ): DefaultPreloadManager.PreloadStatus {
                    val distance = rankingData - currentRank
                    // v3.9：只加载当前视频和下个视频的前 10s，其余不预载
                    return when (distance) {
                        in 0..PRELOAD_FORWARD_COUNT ->
                            DefaultPreloadManager.PreloadStatus.specifiedRangeLoaded(PRELOAD_NEXT_MS)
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
                // 链接失效类错误：优先用已解析的新鲜直链无缝换源重试（仅网络视频；本地文件不适用）
                if (lastEntry?.isLocal == false && (code == 403 || code == 404)) {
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
                val msg = if (lastEntry?.isLocal == true) {
                    "本地文件无法播放：文件可能已被删除或损坏（${cause?.message ?: error.message ?: "未知错误"}）"
                } else when (cause) {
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

    /**
     * 数据源路由（v3.9）：本地 Uri（content/file/无 scheme）→ localFactory（无缓存，直接读本地）；
     * 网络 Uri → cachedFactory（CacheDataSource + OkHttp，带 1024MB LRU 缓存）。
     */
    private fun buildRoutingDataSourceFactory(
        localFactory: DataSource.Factory,
        cachedFactory: DataSource.Factory
    ): DataSource.Factory = DataSource.Factory {
        val listeners = java.util.concurrent.CopyOnWriteArrayList<TransferListener>()
        object : DataSource {
            private var delegate: DataSource? = null

            override fun addTransferListener(transferListener: TransferListener) {
                listeners.add(transferListener)
            }

            override fun open(dataSpec: DataSpec): Long {
                runCatching { delegate?.close() }
                val scheme = dataSpec.uri.scheme
                val isLocal = scheme == null || scheme == "content" || scheme == "file"
                val ds = (if (isLocal) localFactory else cachedFactory).createDataSource()
                for (l in listeners) ds.addTransferListener(l)
                delegate = ds
                return ds.open(dataSpec)
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                delegate?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT

            override fun getUri(): Uri? = delegate?.uri

            override fun getResponseHeaders(): Map<String, List<String>> =
                delegate?.responseHeaders ?: emptyMap()

            override fun close() {
                try {
                    delegate?.close()
                } finally {
                    delegate = null
                }
            }
        }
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
        // 若不在预载清单中（例如下载页本地条目/未经过 loadTab 预取的条目），同步登记一槽，
        // 不能沿用旧实现 getValue（对未知 URL 会抛 NoSuchElementException 直接闪退）
        rankByUrl[entry.url]?.let { return it }
        val rank = rankCounter
        rankByUrl[entry.url] = rank
        rankCounter++
        val pm = preloadManager
        if (pm != null) {
            try {
                pm.add(entry.toMediaItem(), rank)
            } catch (_: Exception) {
            }
        }
        return rank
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
        if (entry.isLocal) {
            // 本地文件（下载页）：不记录观看历史、不解析新鲜直链、不进预载清单
            mainHandler.post { playAtInternal(entry, null) }
            return
        }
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
        if (entry.isLocal) {
            // 本地文件直接交给 ExoPlayer（ContentResolver / File），不进预载管理器
            p.setMediaItem(entry.toMediaItem(overrideUrl ?: entry.url))
            p.prepare()
            p.play()
            return
        }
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

    /** 恢复播放（信息弹窗关闭后自动继续播放用） */
    fun play() {
        player?.play()
    }

    /** URL（去 query）-> 视频总字节数（来自 Content-Range / Content-Length，供信息弹窗显示大小） */
    private val contentLengths = ConcurrentHashMap<String, Long>()

    private fun recordContentLength(url: String, headers: okhttp3.Headers) {
        runCatching {
            var total = 0L
            val cr = headers["Content-Range"]
            if (cr != null) {
                val slash = cr.lastIndexOf('/')
                if (slash >= 0) total = cr.substring(slash + 1).trim().toLongOrNull() ?: 0L
            }
            if (total <= 0L && cr == null) {
                // 206 分段响应的 Content-Length 只是片段长度，不能当总大小
                val cl = headers["Content-Length"]?.toLongOrNull() ?: 0L
                if (cl > 0) total = cl
            }
            if (total > 0L) contentLengths[url.substringBefore('?')] = total
        }
    }

    /** 已观测到的视频总大小（字节）；未知返回 0 */
    fun contentLengthOf(entry: VideoEntry): Long {
        if (entry.isLocal) return 0L
        val bases = listOf(
            entry.url.substringBefore('?'),
            ProxySettings.rewrite(entry.url).substringBefore('?')
        )
        for (b in bases) {
            contentLengths[b]?.let { if (it > 0L) return it }
        }
        return 0L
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
