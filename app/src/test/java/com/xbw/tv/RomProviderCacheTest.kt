package com.xbw.tv

import com.xbw.tv.core.RomProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** ROM 缓存清理：只删 ROM/BIOS 副本，保留即时存档与 SRAM。 */
class RomProviderCacheTest {

    @Test
    fun `清理 ROM 缓存保留存档`() {
        val root = Files.createTempDirectory("xbw-rom-cache").toFile()
        try {
            val game1 = File(root, "game1").apply { mkdirs() }
            val system = File(game1, "system").apply { mkdirs() }
            File(game1, "rom.raw").writeBytes(ByteArray(100) { 1 })
            File(game1, ".romspec").writeText("fceumm|/tmp/rom.raw|")
            File(game1, "quick.state").writeBytes(ByteArray(10) { 2 })
            File(game1, "game.sram").writeBytes(ByteArray(20) { 3 })
            File(system, "bios.zip").writeBytes(ByteArray(30) { 4 })

            val game2 = File(root, "game2").apply { mkdirs() }
            File(game2, "rom.zip").writeBytes(ByteArray(50) { 5 })
            File(game2, "quick.state").writeBytes(ByteArray(5) { 6 })

            assertTrue(RomProvider.cacheBytes(root) > 0)
            val freed = RomProvider.clearRomCacheDir(root)
            assertTrue(freed > 0)

            assertFalse(File(game1, "rom.raw").exists())
            assertFalse(File(game1, ".romspec").exists())
            assertFalse(system.exists())
            assertTrue(File(game1, "quick.state").exists())
            assertTrue(File(game1, "game.sram").exists())

            assertFalse(File(game2, "rom.zip").exists())
            assertTrue(File(game2, "quick.state").exists())
            assertEquals(0L, RomProvider.cacheBytes(root))
            assertEquals(0L, RomProvider.clearRomCacheDir(root))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `缓存淘汰只删 ROM 副本并保留存档`() {
        val root = Files.createTempDirectory("xbw-rom-evict").toFile()
        try {
            val game = File(root, "game1").apply { mkdirs() }
            val system = File(game, "system").apply { mkdirs() }
            File(game, "rom.raw").writeBytes(ByteArray(100) { 1 })
            File(game, ".romspec").writeText("fceumm|/tmp/rom.raw|")
            File(game, "quick.state").writeBytes(ByteArray(10) { 2 })
            File(game, "game.sram").writeBytes(ByteArray(20) { 3 })
            File(game, "save.sav").writeBytes(ByteArray(30) { 4 })
            File(system, "bios.zip").writeBytes(ByteArray(40) { 5 })

            val freed = RomProvider.evictGameDir(game)
            assertEquals(160L, freed)
            assertFalse(File(game, "rom.raw").exists())
            assertFalse(File(game, ".romspec").exists())
            assertFalse(system.exists())
            assertTrue(File(game, "quick.state").exists())
            assertTrue(File(game, "game.sram").exists())
            assertTrue(File(game, "save.sav").exists())
            assertTrue(game.exists())
        } finally {
            root.deleteRecursively()
        }
    }

}
