package com.pektino.reel.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 本地收藏夹：网站原版的收藏存在浏览器 localStorage，
 * App 内改为本地持久化（filesDir/favorites.json）。
 */
object FavoriteStore {

    private var entries = LinkedHashMap<Int, VideoEntry>() // dbId -> entry
    private var file: File? = null

    @Synchronized
    fun init(context: Context) {
        if (file != null) return
        file = File(context.filesDir, "favorites.json")
        runCatching {
            if (file!!.exists()) {
                val arr = JSONArray(file!!.readText())
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val e = VideoEntry(
                        dbId = o.getInt("dbId"),
                        url = o.getString("url"),
                        thumb = o.getString("thumb"),
                        durationSec = o.getInt("durationSec"),
                        tweetUrl = o.optString("tweetUrl"),
                        account = o.optString("account"),
                        favorites = o.optInt("favorites")
                    )
                    entries[e.dbId] = e
                }
            }
        }
    }

    @Synchronized
    fun isFav(dbId: Int): Boolean = entries.containsKey(dbId)

    @Synchronized
    fun all(): List<VideoEntry> = entries.values.toList()

    @Synchronized
    fun toggle(entry: VideoEntry, context: Context): Boolean {
        val added = if (entries.containsKey(entry.dbId)) {
            entries.remove(entry.dbId)
            false
        } else {
            entries[entry.dbId] = entry
            true
        }
        save()
        return added
    }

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
