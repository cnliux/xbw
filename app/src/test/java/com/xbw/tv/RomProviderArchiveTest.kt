package com.xbw.tv

import com.xbw.tv.core.RomProvider
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** 7z 壳解包：JVM 上走 API<24 的 SevenZFile(File) 分支，验证按需读与取最大文件。 */
class RomProviderArchiveTest {

    @Test
    fun `7z 解包取最大文件并删除原包`() {
        val root = Files.createTempDirectory("xbw-7z").toFile()
        try {
            val raw = File(root, "game.7z")
            SevenZOutputFile(raw).use { out ->
                val small = ByteArray(32) { 1 }
                val big = ByteArray(4096) { 2 }
                out.putArchiveEntry(SevenZArchiveEntry().apply {
                    name = "readme.txt"
                    size = small.size.toLong()
                })
                out.write(small)
                out.closeArchiveEntry()
                out.putArchiveEntry(SevenZArchiveEntry().apply {
                    name = "roms/game.nes"
                    size = big.size.toLong()
                })
                out.write(big)
                out.closeArchiveEntry()
            }

            val dir = File(root, "out").apply { mkdirs() }
            val result = RomProvider.unwrap7z(dir, raw)
            assertNotNull(result)
            assertEquals("unzipped_game.nes", result!!.name)
            assertEquals(4096L, result.length())
            assertFalse(raw.exists())
            assertFalse(File(dir, "unzipped_readme.txt").exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
