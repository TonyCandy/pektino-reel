package com.pektino.reel.data

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 站点数据源：直接 HTTP 拉取 SSR 页面，从 Next.js flight 数据中解析 initialItems JSON 数组。
 * 页面路由：每日=/zh-CN，每周=/zh-CN/weekly，每月=/zh-CN/monthly，所有时间=/zh-CN/all，
 *         宝藏发掘=/zh-CN/treasure，飙升=/zh-CN/trending，随机=/zh-CN/random；
 *         分页 ?page=N（N>=2）。
 * 请求层：3 次重试 + 退避（解析为空也视为失败重试）。
 */
object SiteApi {

    data class Tab(val title: String, val route: String)

    val TABS = listOf(
        Tab("每日", ""),
        Tab("每周", "weekly"),
        Tab("每月", "monthly"),
        Tab("所有时间", "all"),
        // v3.8 新增三个站点页签（顺序与源站导航一致）
        Tab("宝藏发掘", "treasure"),
        Tab("飙升", "trending"),
        Tab("随机", "random")
    )

    private const val BASE = "https://pektino.com/zh-CN"
    private const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"

    private fun newClient(readTimeoutSec: Long): OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .apply { ProxySettings.buildProxy()?.let { proxy(it) } }
            .build()

    // 列表层同样走线路设置（ProxySettings.load 在 PlayerPool.init 时已完成）
    private var client = newClient(20)
    private var movieClient = newClient(15)

    /** 线路设置变更后重建网络层（MainActivity 保存代理后调用） */
    @Synchronized
    fun refreshNetwork() {
        client = newClient(20)
        movieClient = newClient(15)
    }

    fun pageUrl(route: String, page: Int): String {
        val path = if (route.isEmpty()) BASE else "$BASE/$route"
        return if (page > 1) "$path?page=$page" else path
    }

    /** 后台线程调用；重试 3 次后仍失败则抛异常 */
    fun fetch(route: String, page: Int): List<VideoEntry> {
        val url = pageUrl(route, page)
        var lastError: Exception = IOException("未知错误")
        for (attempt in 1..3) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", UA)
                    .header("Accept-Language", "zh-CN,zh;q=0.9")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                    val html = resp.body?.string() ?: throw IOException("空响应")
                    val items = parse(html)
                    if (items.isEmpty()) {
                        // HTTP 正常但解析 0 条：重试同样 URL 无意义，直接给出改版自诊断
                        throw IOException(
                            "页面数据解析为空：站点结构可能已改版，请到 " +
                                "github.com/TonyCandy/pektino-reel 检查 App 更新"
                        )
                    }
                    return items
                }
            } catch (e: Exception) {
                lastError = e
                if (attempt < 3) {
                    try {
                        Thread.sleep(600L * attempt)
                    } catch (_: InterruptedException) {
                    }
                }
            }
        }
        throw lastError
    }

    private val KEY = "\\\"initialItems\\\":"
    private val ESCAPE = Regex("\\\\(.)")

    fun parse(html: String): List<VideoEntry> {
        val keyIdx = html.indexOf(KEY)
        if (keyIdx < 0) return emptyList()
        val after = html.substring(keyIdx + KEY.length)
        val lb = after.indexOf('[')
        if (lb < 0) return emptyList()

        // flight 数据整体反转义（\" -> "，\\ -> \ 等），再做标准括号配对
        val un = ESCAPE.replace(after.substring(lb), "$1")

        val sb = StringBuilder("[")
        var depth = 1
        var i = 1
        var inString = false
        while (i < un.length && depth > 0) {
            val c = un[i]
            if (inString) {
                sb.append(c)
                if (c == '\\') {
                    if (i + 1 < un.length) {
                        sb.append(un[i + 1])
                        i++
                    }
                } else if (c == '"') {
                    inString = false
                }
            } else {
                when (c) {
                    '"' -> { inString = true; sb.append(c) }
                    '[' -> { depth++; sb.append(c) }
                    '{' -> { depth++; sb.append(c) }
                    ']' -> { depth--; sb.append(c) }
                    '}' -> { depth--; sb.append(c) }
                    else -> sb.append(c)
                }
            }
            i++
        }
        if (depth != 0 || inString) return emptyList()

        return try {
            val arr = JSONArray(sb.toString())
            val out = ArrayList<VideoEntry>()
            val seen = HashSet<String>()
            for (k in 0 until arr.length()) {
                val o = arr.optJSONObject(k) ?: continue
                val url = o.optString("url")
                if (url.isEmpty() || !seen.add(url)) continue
                out.add(
                    VideoEntry(
                        dbId = o.optInt("id"),
                        url = url,
                        thumb = o.optString("thumbnail"),
                        durationSec = o.optInt("time"),
                        tweetUrl = o.optString("tweet_url"),
                        account = o.optString("tweet_account"),
                        favorites = o.optString("favorite").toIntOrNull() ?: 0
                    )
                )
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** 新鲜直链缓存：dbId -> (解析时间, 链接)。超过 FRESH_TTL_MS 视为过期重新解析 */
    private const val FRESH_TTL_MS = 30L * 60 * 1000
    private val freshCache = HashMap<Int, Pair<Long, String>>()

    /** 查询已解析的新鲜直链缓存（播放失败换源重试用）；过期条目视为未缓存 */
    @Synchronized
    fun cachedFreshUrl(dbId: Int): String? {
        val hit = freshCache[dbId] ?: return null
        return if (System.currentTimeMillis() - hit.first < FRESH_TTL_MS) hit.second
        else {
            freshCache.remove(dbId)
            null
        }
    }

    /** 清除指定条目的新鲜直链缓存（链接失效 404 时调用，下次重新解析） */
    @Synchronized
    fun invalidateFreshUrl(dbId: Int) {
        freshCache.remove(dbId)
    }

    /** 两阶段解析（同油猴脚本）：请求详情页，提取最新 twimg 直链；失败返回 null 走原链接 */
    @Synchronized
    fun resolveFreshUrl(entry: VideoEntry): String? {
        freshCache[entry.dbId]?.let { (ts, url) ->
            if (System.currentTimeMillis() - ts < FRESH_TTL_MS) return url
            freshCache.remove(entry.dbId) // 过期：穿透重新解析
        }
        val candidates = buildList {
            if (entry.dbId > 0) add("https://pektino.com/movie/${entry.dbId}")
            if (entry.twimgId.isNotEmpty()) add("https://pektino.com/movie/${entry.twimgId}")
        }
        for (page in candidates) {
            try {
                val req = Request.Builder().url(page).header("User-Agent", UA).build()
                movieClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val html = resp.body?.string() ?: return@use
                    val found = extractTwimgUrl(html)
                    if (found != null) {
                        freshCache[entry.dbId] = System.currentTimeMillis() to found
                        return found
                    }
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    /** 提取顺序与油猴脚本一致：ld+json contentUrl → twimg mp4 正则 → 任意 twimg 链接 */
    fun extractTwimgUrl(html: String): String? {
        val flat = html.replace("\\/", "/")
        val ld = Regex("\"contentUrl\"\\s*:\\s*\"([^\"]+)\"").find(flat)?.groupValues?.get(1)
        if (ld != null && ld.contains("video.twimg.com")) return ld
        val mp4 = Regex("https?://video\\.twimg\\.com/[^\"'\\s<>]+\\.mp4[^\"'\\s<>]*").find(flat)?.value
        if (mp4 != null) return mp4
        return Regex("https?://video\\.twimg\\.com/[^\"'\\s<>]+").find(flat)?.value
    }
}
