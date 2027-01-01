package com.xbw.tv

import com.xbw.tv.data.model.GameCategory
import com.xbw.tv.data.usb.UsbScanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** U盘扩展名 → 平台映射，以及 EmuELEC gamelist.xml 的读取。 */
class UsbScannerTest {

    @Test
    fun `常见扩展名映射到对应平台`() {
        assertEquals(GameCategory.FC.key, UsbScanner.platformOf("mario.nes"))
        assertEquals(GameCategory.FC.key, UsbScanner.platformOf("disk.fds"))
        assertEquals(GameCategory.GBA.key, UsbScanner.platformOf("pokemon.gba"))
        assertEquals(GameCategory.GBA.key, UsbScanner.platformOf("tetris.gb"))
        assertEquals(GameCategory.GBA.key, UsbScanner.platformOf("zelda.gbc"))
        assertEquals(GameCategory.SFC.key, UsbScanner.platformOf("chrono.sfc"))
        assertEquals(GameCategory.SFC.key, UsbScanner.platformOf("chrono.smc"))
        assertEquals(GameCategory.MD.key, UsbScanner.platformOf("sonic.md"))
        assertEquals(GameCategory.MD.key, UsbScanner.platformOf("sonic.smd"))
        assertEquals(GameCategory.MD.key, UsbScanner.platformOf("sonic.gen"))
        assertEquals(GameCategory.ARCADE.key, UsbScanner.platformOf("1943.bin"))
        assertEquals(GameCategory.ARCADE.key, UsbScanner.platformOf("kof98.zip"))
        assertEquals(GameCategory.ARCADE.key, UsbScanner.platformOf("kof98.7z"))
        assertEquals(GameCategory.ARCADE.key, UsbScanner.platformOf("kof98.fba"))
    }

    @Test
    fun `扩展名大小写不敏感`() {
        assertEquals(GameCategory.FC.key, UsbScanner.platformOf("MARIO.NES"))
        assertEquals(GameCategory.ARCADE.key, UsbScanner.platformOf("1943.BIN"))
        assertEquals(GameCategory.ARCADE.key, UsbScanner.platformOf("KOF.ZIP"))
    }

    @Test
    fun `无扩展名或未知扩展名返回空`() {
        assertNull(UsbScanner.platformOf("readme"))
        assertNull(UsbScanner.platformOf("cover.jpg"))
        assertNull(UsbScanner.platformOf("game.nds"))
        assertNull(UsbScanner.platformOf("game.iso"))
    }

    @Test
    fun `gamelist 提供名称封面类型，未命中的 ROM 回退文件名`() {
        val root = Files.createTempDirectory("xbw-usb-test").toFile()
        try {
            val nes = File(root, "nes").apply { mkdirs() }
            val images = File(nes, "images").apply { mkdirs() }
            File(nes, "mario.nes").writeBytes(ByteArray(32) { 1 })
            File(nes, "unknown.nes").writeBytes(ByteArray(32) { 2 })
            File(images, "mario.png").writeBytes(ByteArray(16) { 3 })
            File(nes, "gamelist.xml").writeText(
                """
                <?xml version="1.0"?>
                <gameList>
                  <game>
                    <path>./mario.nes</path>
                    <name>超级马里奥</name>
                    <image>./images/mario.png</image>
                    <genre>Platform</genre>
                  </game>
                </gameList>
                """.trimIndent()
            )

            val items = UsbScanner.scanRoot(root)
            assertEquals(2, items.size)

            val mario = items.first { it.name == "超级马里奥" }
            assertEquals("fc", mario.platformKey)
            assertTrue(mario.coverUrl!!.startsWith("file:"))
            assertTrue(mario.coverUrl!!.endsWith("images/mario.png"))
            assertEquals(listOf("Platform", GameCategory.FC.title), mario.tags)
            assertTrue(mario.localPath.endsWith("mario.nes"))

            val unknown = items.first { it.name == "unknown" }
            assertNull(unknown.coverUrl)
            assertEquals(listOf(GameCategory.FC.title), unknown.tags)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `没有 gamelist 时自动匹配 images 与 media images 封面`() {
        val root = Files.createTempDirectory("xbw-usb-test").toFile()
        try {
            val nes = File(root, "nes").apply { mkdirs() }
            val images = File(nes, "images").apply { mkdirs() }
            val mediaImages = File(nes, "media/images").apply { mkdirs() }
            File(nes, "contra.nes").writeBytes(ByteArray(32) { 1 })
            File(nes, "mario.nes").writeBytes(ByteArray(32) { 2 })
            File(nes, "no_cover.nes").writeBytes(ByteArray(32) { 3 })
            File(images, "contra.png").writeBytes(ByteArray(16) { 4 })
            File(mediaImages, "mario.jpg").writeBytes(ByteArray(16) { 5 })

            val items = UsbScanner.scanRoot(root)
            assertEquals(3, items.size)
            assertTrue(items.first { it.name == "contra" }.coverUrl!!.endsWith("images/contra.png"))
            assertTrue(items.first { it.name == "mario" }.coverUrl!!.endsWith("media/images/mario.jpg"))
            assertNull(items.first { it.name == "no_cover" }.coverUrl)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `根目录 gamelist 可以引用子目录 ROM，坏清单不崩溃`() {
        val root = Files.createTempDirectory("xbw-usb-test").toFile()
        try {
            val sfc = File(root, "snes").apply { mkdirs() }
            File(sfc, "chrono.sfc").writeBytes(ByteArray(32) { 1 })
            File(root, "gamelist.xml").writeText(
                """
                <gameList>
                  <game>
                    <path>./snes/chrono.sfc</path>
                    <name>时空之轮</name>
                    <genre>RPG</genre>
                  </game>
                </gameList>
                """.trimIndent()
            )
            val items = UsbScanner.scanRoot(root)
            assertEquals(1, items.size)
            assertEquals("时空之轮", items[0].name)
            assertEquals("sfc", items[0].platformKey)
            assertEquals(listOf("RPG", GameCategory.SFC.title), items[0].tags)

            // 坏 XML：忽略清单，仍按文件名扫描
            File(root, "gamelist.xml").writeText("<gameList><game><path>./snes/chrono.sfc")
            val fallback = UsbScanner.scanRoot(root)
            assertEquals(1, fallback.size)
            assertEquals("chrono", fallback[0].name)
        } finally {
            root.deleteRecursively()
        }
    }
}
