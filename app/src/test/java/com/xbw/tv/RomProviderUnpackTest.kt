package com.xbw.tv

import com.xbw.tv.core.RomProvider
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** ROM 解包纯逻辑：zip/7z 取最大文件、非压缩包原样返回、坏包返回 null */
class RomProviderUnpackTest {

    private fun tempDir(): File = Files.createTempDirectory("xbw-unpack").toFile()

    @Test
    fun `zip 解包取最大文件并删除原包`() {
        val dir = tempDir()
        try {
            val zip = File(dir, "rom.zip")
            ZipOutputStream(zip.outputStream()).use { z ->
                z.putNextEntry(ZipEntry("small.txt"))
                z.write(ByteArray(4))
                z.closeEntry()
                z.putNextEntry(ZipEntry("game.nes"))
                z.write(ByteArray(64) { 1 })
                z.closeEntry()
            }
            val out = RomProvider.unwrapZip(dir, zip)
            assertNotNull(out)
            assertEquals("unzipped_game.nes", out!!.name)
            assertEquals(64L, out.length())
            assertFalse(zip.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `非 zip 文件原样返回`() {
        val dir = tempDir()
        try {
            val raw = File(dir, "game.nes")
            raw.writeBytes(ByteArray(32) { 7 })
            val out = RomProvider.unwrapZip(dir, raw)
            assertEquals(raw, out)
            assertEquals(32L, out!!.length())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `过小的非 zip 文件返回 null`() {
        val dir = tempDir()
        try {
            val raw = File(dir, "tiny.nes")
            raw.writeBytes(ByteArray(8))
            assertNull(RomProvider.unwrapZip(dir, raw))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `7z 解包取最大文件并删除原包`() {
        val dir = tempDir()
        try {
            val sevenZ = File(dir, "rom.7z")
            SevenZOutputFile(sevenZ).use { out ->
                val small = SevenZArchiveEntry().apply { name = "readme.txt" }
                out.putArchiveEntry(small)
                out.write(ByteArray(4))
                out.closeArchiveEntry()
                val game = SevenZArchiveEntry().apply { name = "game.sfc" }
                out.putArchiveEntry(game)
                out.write(ByteArray(128) { 2 })
                out.closeArchiveEntry()
            }
            val out = RomProvider.unwrap7z(dir, sevenZ)
            assertNotNull(out)
            assertEquals("unzipped_game.sfc", out!!.name)
            assertEquals(128L, out.length())
            assertFalse(sevenZ.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
