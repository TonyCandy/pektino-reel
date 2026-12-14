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
 * 语义与 FavoriteStore 一致：内存 LinkedHashMap（新在前），变更即写盘，异常静默。
 * 容量上限 HISTORY_MAX 条，超出淘汰最旧。
 */
object HistoryStore {

    private const val HISTORY_MAX = 200
    private var entries = LinkedHashMap<Int, VideoEntry>() // dbId -> entry，新在前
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
                    if (e.dbId > 0) entries[e.dbId] = e
                }
                loaded = true
            }
        }
        runCatching { save() }
    }

    /** 播放时记录：去重前插，超限淘汰最旧（由 PlayerPool 在播放线程调用） */
    @Synchronized
    fun record(e: VideoEntry) {
        if (e.dbId <= 0) return
        entries.remove(e.dbId)
        entries[e.dbId] = e
        if (entries.size > HISTORY_MAX) {
            val it = entries.entries.iterator()
            it.next(); it.remove()
        }
        save()
    }

    @Synchronized
    fun all(): List<VideoEntry> {
        ensureLoaded()
        return entries.values.toList()
    }

    @Synchronized
    fun size(): Int = runCatching { ensureLoaded(); entries.size }.getOrDefault(0)

    @Synchronized
    fun clear() {
        entries.clear()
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
                    if (e.dbId > 0) map[e.dbId] = e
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
                )
            }
            f.writeText(arr.toString())
        }
    }
}
