package com.pektino.reel.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 本地观看历史（filesDir/history.json）。
 * 由 PlayerPool.playAt 唯一入口挂钩写入：播放即记录完整 VideoEntry，
 * 历史页签据此渲染海报墙（元数据来自记录，缓存字节数来自 SimpleCache 枚举）。
 *
 * 每条记录同时保存最近观看时间 viewedAt（毫秒），历史页可据此按时间正序/倒序排序。
 * 语义与 FavoriteStore 一致：内存 LinkedHashMap，变更即写盘，异常静默。
 * 容量上限 HISTORY_MAX 条，超出淘汰最旧。
 */
object HistoryStore {

    private const val HISTORY_MAX = 200
    private var entries = LinkedHashMap<Int, VideoEntry>()
    /** dbId -> 最近一次观看时间（毫秒） */
    private val viewedAt = HashMap<Int, Long>()
    private var file: File? = null
    private var loaded = false

    @Synchronized
    fun init(context: Context) {
        if (file != null) return
        file = File(context.filesDir, "history.json")
        runCatching {
            if (file!!.exists()) {
                val arr = JSONArray(file!!.readText())
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val e = VideoEntry(
                        dbId = o.optInt("dbId"),
                        url = o.optString("url"),
                        thumb = o.optString("thumb"),
                        durationSec = o.optInt("durationSec"),
                        tweetUrl = o.optString("tweetUrl"),
                        account = o.optString("account"),
                        favorites = o.optInt("favorites")
                    )
                    if (e.dbId > 0) {
                        entries[e.dbId] = e
                        val t = o.optLong("viewedAt", 0L)
                        // 旧版 history.json 没有 viewedAt：按数组顺序（越靠后越新）合成时间戳，
                        // 保证升级后排序结果稳定
                        viewedAt[e.dbId] = if (t > 0) t else (i + 1).toLong()
                    }
                }
                loaded = true
            }
        }
        runCatching { save() }
    }

    /** 播放时记录：去重并刷新观看时间，超限淘汰最旧（由 PlayerPool 在播放线程调用） */
    @Synchronized
    fun record(e: VideoEntry) {
        if (e.dbId <= 0) return
        entries.remove(e.dbId)
        entries[e.dbId] = e
        viewedAt[e.dbId] = System.currentTimeMillis()
        if (entries.size > HISTORY_MAX) {
            val oldest = entries.keys.minByOrNull { viewedAt[it] ?: 0L }
            if (oldest != null) {
                entries.remove(oldest)
                viewedAt.remove(oldest)
            }
        }
        save()
    }

    /**
     * 历史列表。
     * @param ascending false=最新在前（默认倒序），true=最早在前（正序）
     */
    @Synchronized
    fun all(ascending: Boolean = false): List<VideoEntry> {
        ensureLoaded()
        val list = entries.values.toList()
        return if (ascending) {
            list.sortedBy { viewedAt[it.dbId] ?: 0L }
        } else {
            list.sortedByDescending { viewedAt[it.dbId] ?: 0L }
        }
    }

    /** 某条目的最近观看时间（毫秒）；无记录返回 0 */
    @Synchronized
    fun viewedAtOf(dbId: Int): Long {
        ensureLoaded()
        return viewedAt[dbId] ?: 0L
    }

    @Synchronized
    fun size(): Int = runCatching { ensureLoaded(); entries.size }.getOrDefault(0)

    @Synchronized
    fun clear() {
        entries.clear()
        viewedAt.clear()
        loaded = true
        save()
    }

    private fun ensureLoaded() {
        if (loaded || file == null) return
        runCatching {
            if (file!!.exists()) {
                val arr = JSONArray(file!!.readText())
                val map = LinkedHashMap<Int, VideoEntry>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val e = VideoEntry(
                        dbId = o.optInt("dbId"),
                        url = o.optString("url"),
                        thumb = o.optString("thumb"),
                        durationSec = o.optInt("durationSec"),
                        tweetUrl = o.optString("tweetUrl"),
                        account = o.optString("account"),
                        favorites = o.optInt("favorites")
                    )
                    if (e.dbId > 0) {
                        map[e.dbId] = e
                        val t = o.optLong("viewedAt", 0L)
                        viewedAt[e.dbId] = if (t > 0) t else (i + 1).toLong()
                    }
                }
                entries = map
                loaded = true
            }
        }
    }

    @Synchronized
    private fun save() {
        val f = file ?: return
        runCatching {
            val arr = JSONArray()
            for (e in entries.values) {
                arr.put(
                    JSONObject()
                        .put("dbId", e.dbId)
                        .put("url", e.url)
                        .put("thumb", e.thumb)
                        .put("durationSec", e.durationSec)
                        .put("tweetUrl", e.tweetUrl)
                        .put("account", e.account)
                        .put("favorites", e.favorites)
                        .put("viewedAt", viewedAt[e.dbId] ?: 0L)
                )
            }
            f.writeText(arr.toString())
        }
    }
}
