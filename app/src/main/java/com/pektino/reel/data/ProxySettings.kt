package com.pektino.reel.data

import android.content.Context
import java.net.InetSocketAddress
import java.net.Proxy

/**
 * 视频线路设置：video.twimg.com 在部分网络不可直连，需要中转或代理。
 *  - relayPrefix：URL 前缀重写，最终地址 = prefix + 原始 twimg 地址
 *    （需要自建反代，把请求转发到 video.twimg.com）
 *  - proxy：http/socks 代理（clash、v2ray 等本地或局域网代理）
 */
object ProxySettings {

    private const val PREFS = "settings"

    var relayPrefix: String = ""
        private set
    var proxyType: String = "http" // "http" | "socks"
        private set
    var proxyHost: String = ""
        private set
    var proxyPort: Int = 0
        private set

    fun load(context: Context) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        relayPrefix = p.getString("relay_prefix", "")?.trim()?.trimEnd('/') ?: ""
        proxyType = p.getString("proxy_type", "http") ?: "http"
        proxyHost = p.getString("proxy_host", "")?.trim() ?: ""
        proxyPort = p.getInt("proxy_port", 0)
    }

    fun save(
        context: Context,
        relay: String,
        type: String,
        host: String,
        port: Int
    ) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("relay_prefix", relay.trim().trimEnd('/'))
            .putString("proxy_type", type)
            .putString("proxy_host", host.trim())
            .putInt("proxy_port", port)
            .apply()
        load(context)
    }

    val hasProxy: Boolean
        get() = proxyHost.isNotEmpty() && proxyPort > 0

    val hasRelay: Boolean
        get() = relayPrefix.isNotEmpty()

    fun buildProxy(): Proxy? = if (hasProxy) {
        Proxy(
            if (proxyType == "socks") Proxy.Type.SOCKS else Proxy.Type.HTTP,
            InetSocketAddress(proxyHost, proxyPort)
        )
    } else null

    /** 视频地址重写：中转前缀模式 */
    fun rewrite(url: String): String =
        if (hasRelay) relayPrefix + url else url

    fun statusText(): String = when {
        hasRelay -> "中转:开"
        hasProxy -> "代理:${proxyHost}:${proxyPort}"
        else -> "线路:直连"
    }
}
