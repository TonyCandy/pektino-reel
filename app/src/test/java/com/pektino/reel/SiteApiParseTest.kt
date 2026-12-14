package com.pektino.reel

import com.pektino.reel.data.SiteApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 解析器夹具测试：用真实 SSR 页面快照（app/src/test/resources/site_daily.html）钉住
 * Next.js flight 数据解析行为。站点改版时，先更新快照，本测试会精确指出解析在哪一步失败，
 * 而不是装机盲猜。快照抓取于 2026-12-14（v3.7 开发时点）。
 */
class SiteApiParseTest {

    private fun fixture(): String {
        val stream = javaClass.getResourceAsStream("/site_daily.html")
            ?: error("找不到夹具 site_daily.html（应在 app/src/test/resources/）")
        return stream.readBytes().toString(Charsets.UTF_8)
    }

    @Test
    fun `真实页面快照能解析出非空列表`() {
        val items = SiteApi.parse(fixture())
        assertTrue(
            "解析结果为空：站点结构可能已改版，需对照新快照修复 parse()",
            items.isNotEmpty()
        )
    }

    @Test
    fun `解析条目字段完整且去重`() {
        val items = SiteApi.parse(fixture())
        assertTrue(items.size >= 10)
        val urls = items.map { it.url }
        assertEquals("url 未去重", urls.size, urls.toSet().size)
        for (e in items) {
            assertTrue("dbId 应为正数: ${e.dbId}", e.dbId > 0)
            assertTrue("url 应指向 twimg: ${e.url}", e.url.contains("video.twimg.com"))
            assertTrue("account 不应为空", e.account.isNotEmpty())
        }
    }

    @Test
    fun `结构被破坏时 parse 返回空而非抛异常`() {
        assertTrue(SiteApi.parse("<html>没有 flight 数据</html>").isEmpty())
        assertTrue(SiteApi.parse("").isEmpty())
        // initialItems 存在但 JSON 被截断
        assertTrue(SiteApi.parse("\\\"initialItems\\\":[{\"id\":1").isEmpty())
    }

    @Test
    fun `extractTwimgUrl 优先级 ld+json 到 mp4 正则到兜底`() {
        assertEquals(
            "https://video.twimg.com/a/ld.json",
            SiteApi.extractTwimgUrl("\"contentUrl\":\"https:\\/\\/video.twimg.com\\/a\\/ld.json\"")
        )
        assertEquals(
            "https://video.twimg.com/x.mp4?tag=12",
            SiteApi.extractTwimgUrl("src=\"https://video.twimg.com/x.mp4?tag=12\"")
        )
        assertEquals(
            "https://video.twimg.com/plain/link",
            SiteApi.extractTwimgUrl("href=\"https://video.twimg.com/plain/link\"")
        )
        assertEquals(null, SiteApi.extractTwimgUrl("https://example.com/nothing.mp4"))
    }

    @Test
    fun `parse 与 extractTwimgUrl 对空输入安全`() {
        assertNotNull(SiteApi.parse(""))
        assertEquals(null, SiteApi.extractTwimgUrl(""))
    }
}
