package com.xbw.tv

import com.xbw.tv.data.net.CheatCodec
import com.xbw.tv.data.net.CheatPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 各核心 `retro_cheat_set` 的码格式校验测试。
 *
 * 规则来自 vendor 源码（FCEUmm 7 字符/GG、snes9x PAR/GG、GX PAR/GG、mgba 8+8），
 * 这些格式一旦写错，核心只会静默丢弃（不报错），所以必须有纯 JVM 测试兜住。
 */
class CheatCodecTest {

    @Test
    fun ofCore_mapsAllFiveCores() {
        assertEquals(CheatPlatform.FC, CheatCodec.ofCore("fceumm"))
        assertEquals(CheatPlatform.SFC, CheatCodec.ofCore("snes9x"))
        assertEquals(CheatPlatform.MD, CheatCodec.ofCore("genesis_plus_gx"))
        assertEquals(CheatPlatform.GBA, CheatCodec.ofCore("mgba"))
        // 街机走 cheat ini → core option，不参与手输码校验
        assertNull(CheatCodec.ofCore("fbneo"))
        assertNull(CheatCodec.ofCore(null))
    }

    // ── FC ────────────────────────────────────────────────────────────

    @Test
    fun fc_acceptsRawCodesAndNormalizesCase() {
        assertEquals("00B3:9A", CheatCodec.normalize(CheatPlatform.FC, "00b3:9a"))
        // 多字节码：站点格式展开后就是逗号分隔的连续地址
        assertEquals("00B3:9A,00B4:9A", CheatCodec.normalize(CheatPlatform.FC, "00B3:9A, 00B4:9A"))
        assertEquals("00B3:9A", CheatCodec.normalize(CheatPlatform.FC, " 00B3 : 9A "))
    }

    @Test
    fun fc_rejectsWrongLengthOrUnmappedChars() {
        // 7 字符是硬要求：FCEUmm 用 codepart_len == 7 判定 raw 码
        assertNull(CheatCodec.normalize(CheatPlatform.FC, "00B3:9"))
        assertNull(CheatCodec.normalize(CheatPlatform.FC, "0B3:9A"))
        // GG 字符集是 APZLGITYEOXUKSVN，B 不在其中
        assertNull(CheatCodec.normalize(CheatPlatform.FC, "BBBBBB"))
    }

    @Test
    fun fc_acceptsGameGenie6And8() {
        assertEquals("GXSSSP", CheatCodec.normalize(CheatPlatform.FC, "gxsssp"))
        assertEquals("GXSSSPAA", CheatCodec.normalize(CheatPlatform.FC, "GXSSSPAA"))
    }

    // ── SFC ───────────────────────────────────────────────────────────

    @Test
    fun sfc_acceptsParAndGameGenie() {
        // PAR：6 位地址 + 2 位数值（libretro 层会去掉冒号转 8 字符 raw）
        assertEquals("C0FFEE:12", CheatCodec.normalize(CheatPlatform.SFC, "c0ffee:12"))
        // 纯 8 位 raw 也认
        assertEquals("C0FFEE12", CheatCodec.normalize(CheatPlatform.SFC, "C0FFEE12"))
        // Game Genie：4+4 纯十六进制
        assertEquals("C2B3-1D04", CheatCodec.normalize(CheatPlatform.SFC, "C2B3-1D04"))
    }

    @Test
    fun sfc_rejectsFcShapedCodes() {
        // FC 的 4 位地址码在 SFC 上会被 snes9x 当成 8 字符 raw 以外的垃圾
        assertNull(CheatCodec.normalize(CheatPlatform.SFC, "00B3:9A"))
    }

    // ── MD ────────────────────────────────────────────────────────────

    @Test
    fun md_acceptsGameGenieAndPar() {
        assertEquals("AB3A-CA8E", CheatCodec.normalize(CheatPlatform.MD, "ab3a-ca8e"))
        // PAR 是 24 位地址（6 位十六进制），数据 2 位或 4 位
        assertEquals("00B3C4:9A", CheatCodec.normalize(CheatPlatform.MD, "00B3C4:9A"))
        assertEquals("00B3C4:9A9A", CheatCodec.normalize(CheatPlatform.MD, "00B3C4:9A9A"))
        // 4 位地址是 FC 的码型，MD 不认
        assertNull(CheatCodec.normalize(CheatPlatform.MD, "00B3:9A"))
    }

    @Test
    fun md_rejectsCharsOutsideGenesisGenieSet() {
        // GX 的 ggvalidchars 不含 I/O/Q/U
        assertNull(CheatCodec.normalize(CheatPlatform.MD, "IOUO-ABCD"))
        assertNull(CheatCodec.normalize(CheatPlatform.MD, "AB3A-CA8"))
    }

    // ── GBA ───────────────────────────────────────────────────────────

    @Test
    fun gba_requiresEightPlusEight() {
        assertEquals(
            "12345678 90ABCDEF",
            CheatCodec.normalize(CheatPlatform.GBA, "12345678 90abcdef")
        )
        // 16 位连写自动补空格
        assertEquals(
            "12345678 90ABCDEF",
            CheatCodec.normalize(CheatPlatform.GBA, "1234567890ABCDEF")
        )
    }

    @Test
    fun gba_rejectsCodeBreakerShape() {
        // libretro 层按 17 字符切行，8+4 的 CodeBreaker 码会整行丢失 → 直接拒绝
        assertNull(CheatCodec.normalize(CheatPlatform.GBA, "12345678 1234"))
        assertNull(CheatCodec.normalize(CheatPlatform.GBA, "12345678-90ABCDEF"))
    }
}
