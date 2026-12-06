package com.pektino.reel.data

import android.content.Context
import org.json.JSONArray
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.LinkedHashMap
import java.util.Locale

data class DownloadRecord(
    val dbId: Int,
    val url: String,
    val account: String,
    val durationSec: Int,
    val favorites: Int,
    val fileName: String,
    val localUri: String,
    val downloadedAt: Long
) {
    val durationText: String
        get() = String.format(Locale.US, "%d:%02d", durationSec / 60, durationSec % 60)

    val infoText: String
        get() = "$account · $durationText · $favorites 收藏"

    val timeText: String
        get() = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(downloadedAt))
}

/** 下载记录持久化（filesDir/downloads.json），支持复制直链/信息/本地播放/删除 */
object DownloadStore {

    private val records = LinkedHashMap<Int, DownloadRecord>()
    private var file: File? = null

    @Synchronized
    fun init(context: Context) {
        if (file != null) return
        file = File(context.filesDir, "downloads.json")
        runCatching {
            if (file!!.exists()) {
                val arr = JSONArray(file!!.readText())
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val r = DownloadRecord(
                        dbId = o.getInt("dbId"),
                        url = o.getString("url"),
                        account = o.getString("account"),
                        durationSec = o.getInt("durationSec"),
                        favorites = o.getInt("favorites"),
                        fileName = o.getString("fileName"),
                        localUri = o.getString("localUri"),
                        downloadedAt = o.getLong("downloadedAt")
                    )
                    records[r.dbId] = r
                }
            }
        }
    }

    @Synchronized
    fun all(): List<DownloadRecord> = records.values.toList()

    @Synchronized
    fun get(dbId: Int): DownloadRecord? = records[dbId]

    @Synchronized
    fun add(record: DownloadRecord) {
        records[record.dbId] = record
        save()
    }

    @Synchronized
    fun remove(dbId: Int): DownloadRecord? = records.remove(dbId)?.also { save() }

    @Synchronized
    private fun save() {
        val f = file ?: return
        runCatching {
            val arr = JSONArray()
            records.values.forEach { r ->
                arr.put(
                    org.json.JSONObject().apply {
                        put("dbId", r.dbId)
                        put("url", r.url)
                        put("account", r.account)
                        put("durationSec", r.durationSec)
                        put("favorites", r.favorites)
                        put("fileName", r.fileName)
                        put("localUri", r.localUri)
                        put("downloadedAt", r.downloadedAt)
                    }
                )
            }
            f.writeText(arr.toString())
        }
    }
}
