package com.pektino.reel.data

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi

/** 站点排行榜条目（来自 Next.js flight 数据中的 initialItems 数组） */
data class VideoEntry(
    val dbId: Int,
    val url: String,
    val thumb: String,
    val durationSec: Int,
    val tweetUrl: String,
    val account: String,
    val favorites: Int
) {
    val twimgId: String
        get() = Regex("""/(?:amplify|tweet|entity)_video/(\d+)/""").find(url)?.groupValues?.get(1) ?: ""

    val durationText: String
        get() {
            val m = durationSec / 60
            val s = durationSec % 60
            return String.format("%d:%02d", m, s)
        }

    /** 本地文件（content://、file://、绝对路径）：下载页本地播放/本地记录条目 */
    val isLocal: Boolean
        get() = url.startsWith("content:") || url.startsWith("file:") || url.startsWith("/")

    /** 网格用小图（webp，加载快） */
    val gridThumb: String
        get() = thumb + "?format=webp&name=small"

    @OptIn(UnstableApi::class)
    fun toMediaItem(overrideUrl: String? = null): MediaItem {
        val raw = overrideUrl ?: url
        // 本地文件（content://、file://、绝对路径）不走中转重写
        val local = raw.startsWith("content:") || raw.startsWith("file:") || raw.startsWith("/")
        val effective = if (local) raw else ProxySettings.rewrite(raw)
        val isHls = effective.substringBefore('?').endsWith(".m3u8")
        val b = MediaItem.Builder().setUri(effective)
        // 网络视频用 dbId 作稳定缓存键：同一视频的 twimg 地址带不同 ?tag=/分辨率变体时，
        // 默认按完整 URL 会各存一份（重复下载）；用 dbId 归一后共用同一份缓存。
        // 本地文件不设键（否则所有本地视频会串到同一缓存槽）。
        if (!local && dbId > 0) b.setCustomCacheKey("v$dbId")
        if (isHls) b.setMimeType(MimeTypes.APPLICATION_M3U8)
        return b.build()
    }
}
