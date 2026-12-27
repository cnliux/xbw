package com.xbw.tv

import com.xbw.tv.data.model.GameCategory
import com.xbw.tv.data.plugin.PluginRepository
import com.xbw.tv.data.plugin.PluginSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 第三方源 gamelist.xml → GameItem 的纯解析逻辑（不联网、不碰 Android 上下文） */
class PluginRepositoryParseTest {

    private fun src(platform: String, filter: Boolean = false) = PluginSource(
        id = "test",
        title = "测试源",
        platform = platform,
        listUrl = "https://example.com/game/gamelist.xml",
        filterByPlatform = filter,
    )

    private val xml = """
        <?xml version="1.0"?>
        <gameList>
          <game>
            <path>./roms/foo.nes</path>
            <name>Q-七宝奇谋2[qbqm]</name>
            <sortname>Q-七宝奇谋2</sortname>
            <image>./covers/foo.png</image>
            <video>./videos/foo.mp4</video>
          </game>
          <game>
            <path>https://cdn.example.com/roms/bar.zip</path>
            <name>Bar</name>
            <image>https://cdn.example.com/covers/bar.png</image>
          </game>
        </gameList>
    """.trimIndent()

    @Test
    fun `相对路径按清单目录拼绝对地址并保留原始路径`() {
        val items = PluginRepository.parse(src(GameCategory.FC.key), xml)
        assertEquals(2, items.size)
        val a = items[0]
        assertEquals("七宝奇谋2", a.name)
        assertEquals("https://example.com/game/roms/foo.nes", a.playUrl)
        assertEquals("https://example.com/game/covers/foo.png", a.coverUrl)
        assertEquals("https://example.com/game/videos/foo.mp4", a.videoUrl)
        assertEquals("./roms/foo.nes", a.rawPath)
        assertEquals("./covers/foo.png", a.rawCover)
        assertEquals(GameCategory.FC.key, a.platformKey)
        assertTrue(a.tags.contains("拼音:qbqm"))
        assertTrue(a.id.startsWith("plug-test-"))
    }

    @Test
    fun `绝对 http 直链原样透传不拼 base`() {
        val items = PluginRepository.parse(src(GameCategory.ARCADE.key), xml)
        val b = items[1]
        assertEquals("https://cdn.example.com/roms/bar.zip", b.playUrl)
        assertEquals("https://cdn.example.com/covers/bar.png", b.coverUrl)
        assertEquals("https://cdn.example.com/roms/bar.zip", b.rawPath)
    }

    @Test
    fun `合并清单按扩展名过滤掉其它平台条目`() {
        val arcade = PluginRepository.parse(src(GameCategory.ARCADE.key, filter = true), xml)
        assertEquals(1, arcade.size)
        assertEquals("Bar", arcade[0].name)
        assertFalse(arcade.any { it.rawPath.endsWith(".nes") })

        val fc = PluginRepository.parse(src(GameCategory.FC.key, filter = true), xml)
        assertEquals(1, fc.size)
        assertEquals("七宝奇谋2", fc[0].name)
    }

    @Test
    fun `独立清单不过滤 zip 打包的 FC ROM`() {
        val zipXml = """
            <gameList><game>
              <path>./roms/packed.zip</path><name>Packed</name>
            </game></gameList>
        """.trimIndent()
        val items = PluginRepository.parse(src(GameCategory.FC.key, filter = false), zipXml)
        assertEquals(1, items.size)
        assertEquals("https://example.com/game/roms/packed.zip", items[0].playUrl)
    }
}
