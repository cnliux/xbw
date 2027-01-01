package com.xbw.tv

import com.xbw.tv.data.update.UpdateChecker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 自动升级的两块纯逻辑：版本号比较 + 下载源顺位。
 *
 * 都不碰 Android API（[UpdateChecker.versionOf] / [UpdateChecker.rankSources] 是纯函数），
 * 所以能直接上 JVM 单测。选错的后果很直观：版本比较错了该升的不升，
 * 选源错了表现为"下载巨慢"或"从镜像下到 HTML 错误页"。
 */
class UpdateCheckerTest {

    // ---------------- 版本号 ----------------

    @Test
    fun `语义化版本号派生的比较值与 versionCode 一致`() {
        // 0.0.1 → 1，0.0.14 → 14：CI 每发一版 patch+1，App 才能认得出"更高"
        assertEquals(1, UpdateChecker.versionOf("v0.0.1"))
        assertEquals(14, UpdateChecker.versionOf("v0.0.14"))
        assertEquals(1002003, UpdateChecker.versionOf("v1.2.3"))
        // 带不带 v 前缀都一样
        assertEquals(1, UpdateChecker.versionOf("0.0.1"))
    }

    @Test
    fun `版本号能正确比大小`() {
        assertTrue(UpdateChecker.versionOf("v0.0.2") > UpdateChecker.versionOf("v0.0.1"))
        assertTrue(UpdateChecker.versionOf("v0.1.0") > UpdateChecker.versionOf("v0.0.99"))
        assertTrue(UpdateChecker.versionOf("v1.0.0") > UpdateChecker.versionOf("v0.9.9"))
    }

    @Test
    fun `兼容旧的单数字 tag`() {
        // 老 Release 是 v13 / build-12 这种，不能解析成 0 才导致"永远提示更新"
        assertEquals(13, UpdateChecker.versionOf("v13"))
        assertEquals(12, UpdateChecker.versionOf("build-12"))
        assertEquals(0, UpdateChecker.versionOf("nightly"))
    }

    @Test
    fun `镜像 latest 页地址与 tag 解析`() {
        assertEquals(
            "https://github.com/cnliux/xbw/releases/latest",
            UpdateChecker.latestPageUrl("")
        )
        assertEquals(
            "https://wget.la/https://github.com/cnliux/xbw/releases/latest",
            UpdateChecker.latestPageUrl("https://wget.la/")
        )
        assertEquals(
            "v0.0.23",
            UpdateChecker.tagFromRedirect("https://github.com/cnliux/xbw/releases/tag/v0.0.23")
        )
        assertEquals(
            "v0.0.23",
            UpdateChecker.tagFromRedirect("https://wget.la/https://github.com/cnliux/xbw/releases/tag/v0.0.23")
        )
        assertEquals(null, UpdateChecker.tagFromRedirect("https://github.com/cnliux/xbw/releases"))
    }

    // ---------------- 下载源顺位 ----------------

    private fun src(name: String) = UpdateChecker.Source(name, "https://$name.example")

    @Test
    fun `按实测速度排序而不是固定偏好`() {
        val github = src("github")
        val fast = src("fast")
        val mid = src("mid")
        // github 直连能通但最慢，fast 最快：必须按数据排，直连不能因为"排前面"就赢
        val alive = listOf(github to 4200L, fast to 300L, mid to 1500L)
        val order = UpdateChecker.rankSources(alive, listOf(github, fast, mid))
        assertEquals(listOf("fast", "mid", "github"), order.map { it.name })
    }

    @Test
    fun `探不出来的源排最后当兜底`() {
        val dead = src("dead")
        val aliveOne = src("alive")
        val order = UpdateChecker.rankSources(listOf(aliveOne to 900L), listOf(dead, aliveOne))
        assertEquals(listOf("alive", "dead"), order.map { it.name })
    }

    @Test
    fun `全灭时仍保留全部源顺序`() {
        // 探活全挂也要有顺位可试：HEAD 不被支持的镜像真下载时可能成功
        val all = listOf(src("a"), src("b"))
        assertEquals(all, UpdateChecker.rankSources(emptyList(), all))
    }

    @Test
    fun `相同速度时保持声明顺序`() {
        val a = src("a")
        val b = src("b")
        assertEquals(listOf("a", "b"), UpdateChecker.rankSources(listOf(a to 100L, b to 100L), listOf(a, b)).map { it.name })
    }

    // ---------------- 落盘校验 ----------------

    @Test
    fun `镜像塞 HTML 错误页时不算下完`() {
        val html = File.createTempFile("bad", ".apk")
        try {
            html.writeText("<!DOCTYPE html><html><body>404 Not Found</body></html>")
            assertTrue(!UpdateChecker.looksLikeApk(html))
        } finally {
            html.delete()
        }
    }

    @Test
    fun `太小的文件不算 APK`() {
        val tiny = File.createTempFile("tiny", ".apk")
        try {
            tiny.writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04))
            assertTrue(!UpdateChecker.looksLikeApk(tiny))
        } finally {
            tiny.delete()
        }
    }

    @Test
    fun `PK 魔数且够大的文件算 APK`() {
        val apk = newFakeApk()
        try {
            assertTrue(UpdateChecker.looksLikeApk(apk))
        } finally {
            apk.delete()
        }
    }

    @Test
    fun `大小对不上 API 报的资产大小时不算下完`() {
        val apk = newFakeApk()
        try {
            assertTrue(UpdateChecker.isCompleteApk(apk, expectedSize = apk.length()))
            // 截断：魔数对、体积对不上（实测有些镜像就干这个）
            assertTrue(!UpdateChecker.isCompleteApk(apk, expectedSize = apk.length() + 1024L))
            // 大小未知（fallback 查 tag 时 sizeBytes=0）时只校验魔数
            assertTrue(UpdateChecker.isCompleteApk(apk, expectedSize = 0L))
        } finally {
            apk.delete()
        }
    }

    @Test
    fun `HTML 错误页即使体积够大也不算数`() {
        val html = File.createTempFile("big", ".apk")
        try {
            html.writeBytes(ByteArray(2 * 1024 * 1024))     // 大小达标，但没有 PK 头
            assertTrue(!UpdateChecker.isCompleteApk(html, expectedSize = html.length()))
        } finally {
            html.delete()
        }
    }

    @Test
    fun `解析 GitHub Release JSON 能处理转义引号并取到资产大小与 sha256`() {
        val digest = "a".repeat(64)
        val json = """
            {
              "tag_name": "v0.0.22",
              "body": "修复 \"引号\" 与\n换行",
              "assets": [
                {"name": "app-debug.apk", "size": 123, "digest": "sha256:${"b".repeat(64)}"},
                {"name": "app-release.apk", "size": 456, "digest": "sha256:$digest"}
              ]
            }
        """.trimIndent()
        val latest = UpdateChecker.parseLatest(json)
        assertEquals("v0.0.22", latest?.tag)
        assertEquals(22, latest?.versionCode)
        assertEquals("修复 \"引号\" 与\n换行", latest?.notes)
        assertEquals(456L, latest?.sizeBytes)
        assertEquals(digest, latest?.sha256)
    }

    @Test
    fun `解析 GitHub Release JSON 缺少资产或 digest 时安全降级`() {
        val latest = UpdateChecker.parseLatest("""{"tag_name":"v0.0.3","body":"","assets":[]}""")
        assertEquals("v0.0.3", latest?.tag)
        assertEquals(0L, latest?.sizeBytes)
        assertEquals(null, latest?.sha256)
        assertEquals(null, UpdateChecker.parseLatest("not json"))
    }

    @Test
    fun `sha256 不匹配时不算下完`() {
        val apk = newFakeApk()
        try {
            val actual = UpdateChecker.sha256Hex(apk)
            assertTrue(actual != null && actual.length == 64)
            assertTrue(UpdateChecker.isCompleteApk(apk, expectedSize = apk.length(), expectedSha256 = actual))
            assertTrue(!UpdateChecker.isCompleteApk(apk, expectedSize = apk.length(), expectedSha256 = "0".repeat(64)))
            // 摘要未知（fallback 路径）时只校验魔数与大小
            assertTrue(UpdateChecker.isCompleteApk(apk, expectedSize = apk.length(), expectedSha256 = null))
        } finally {
            apk.delete()
        }
    }

    /** 造一个"够大且以 PK 开头"的假 APK，避免测试依赖真实构建产物 */
    private fun newFakeApk(): File {
        val apk = File.createTempFile("good", ".apk")
        val body = ByteArray(1024 * 1024 + 8)
        body[0] = 0x50; body[1] = 0x4B
        apk.writeBytes(body)
        return apk
    }
}
