package com.pektino.reel.download

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.widget.Toast
import com.pektino.reel.data.DownloadRecord
import com.pektino.reel.data.DownloadStore
import com.pektino.reel.data.ProxySettings
import com.pektino.reel.data.SiteApi
import com.pektino.reel.data.VideoEntry
import okhttp3.OkHttpClient
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** app 级下载单例：后台线程执行，切换视频/退出播放页不影响进行中的下载 */
object VideoDownloader {

    private val active = ConcurrentHashMap<Int, Boolean>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var appContext: Context? = null

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .proxy(ProxySettings.buildProxy())
        .build()

    private fun toast(msg: String) {
        mainHandler.post {
            appContext?.let {
                Toast.makeText(it, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun isDownloading(dbId: Int): Boolean = active.containsKey(dbId)

    fun enqueue(context: Context, entry: VideoEntry, directUrl: String? = null) {
        appContext = context.applicationContext
        if (active.putIfAbsent(entry.dbId, true) != null) {
            toast("该视频已在下载中")
            return
        }
        toast("开始下载…")
        thread(name = "dl-${entry.dbId}") {
            try {
                val direct = directUrl ?: SiteApi.resolveFreshUrl(entry) ?: entry.url
                val name = buildFileName(entry)
                val localUri = if (Build.VERSION.SDK_INT >= 29) {
                    downloadViaMediaStore(direct, name)
                } else {
                    downloadToPublicDir(direct, name)
                }
                DownloadStore.add(
                    DownloadRecord(
                        dbId = entry.dbId,
                        url = direct,
                        account = entry.account,
                        durationSec = entry.durationSec,
                        favorites = entry.favorites,
                        fileName = name,
                        localUri = localUri,
                        downloadedAt = System.currentTimeMillis()
                    )
                )
                toast("已保存到 Download/pektino")
            } catch (e: Exception) {
                toast("下载失败：${e.message ?: e.javaClass.simpleName}")
            } finally {
                active.remove(entry.dbId)
            }
        }
    }

    private fun buildFileName(entry: VideoEntry): String {
        val safeAccount = entry.account.replace(Regex("[^\\w\\u4e00-\\u9fff]+"), "_")
            .take(20).ifEmpty { "video" }
        val id = entry.twimgId.ifEmpty { entry.dbId.toString() }
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return "${safeAccount}_${id}_$ts.mp4"
    }

    private fun fetchTo(url: String, out: java.io.OutputStream) {
        val ua =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
        val req = okhttp3.Request.Builder()
            .url(url)
            .header("User-Agent", ua)
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw RuntimeException("HTTP ${resp.code}")
            val body = resp.body ?: throw RuntimeException("空响应")
            body.byteStream().use { it.copyTo(out, 64 * 1024) }
        }
    }

    /** API 29+：MediaStore.Downloads + RELATIVE_PATH，无需任何存储权限 */
    private fun downloadViaMediaStore(url: String, name: String): String {
        val ctx = appContext ?: throw RuntimeException("context 未初始化")
        val resolver = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/pektino")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw RuntimeException("无法创建下载条目")
        try {
            resolver.openOutputStream(uri)?.use { fetchTo(url, it) }
                ?: throw RuntimeException("无法写入文件")
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return uri.toString()
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    /** API 26–28：直接写公共 Download/pektino 目录（需 WRITE_EXTERNAL_STORAGE） */
    private fun downloadToPublicDir(url: String, name: String): String {
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "pektino"
        )
        if (!dir.exists()) dir.mkdirs()
        val target = File(dir, name)
        target.outputStream().use { fetchTo(url, it) }
        return Uri.fromFile(target).toString()
    }
}
