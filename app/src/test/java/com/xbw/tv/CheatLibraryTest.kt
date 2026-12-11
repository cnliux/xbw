package com.xbw.tv

import com.xbw.tv.data.net.CheatCodec
import com.xbw.tv.data.net.CheatLibrary
import com.xbw.tv.data.net.CheatPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GitHub 金手指库（libretro-database）的纯函数测试。
 *
 * 这几条覆盖了"能不能对上游戏"和"码会不会被整条丢"这两类最容易悄悄出错的逻辑：
 * 匹配错误 = 用户开了别人的金手指；校验过松 = 核心静默丢弃却显示"已开启"。
 */
class CheatLibraryTest {

    // ── 规范化 ────────────────────────────────────────────────────────

    @Test
    fun normalize_stripsRegionAndRomExt() {
        assertEquals(
            "super mario bros 3",
            CheatLibrary.normalize("Super Mario Bros. 3 (USA) [!].nes")
        )
        assertEquals(
            "super mario bros 3",
            CheatLibrary.normalize("Super Mario Bros. 3 (USA).cht")
        )
    }

    @Test
    fun normalize_ignoresPunctuationAndCase() {
        assertEquals(
            "sonic the hedgehog",
            CheatLibrary.normalize("Sonic The Hedgehog (USA, Europe)")
        )
        // 点号 / 连字符 / 单引号都抹平，但字母数字保留
        assertEquals("dr mario 64", CheatLibrary.normalize("Dr. Mario 64 (U) [!]"))
    }

    @Test
    fun normalize_keepsCjkTitle() {
        // 中文标题对不上库，但规范化不能把它清空（否则 targets 里多了空串会误命中）
        assertEquals("超级马里奥3", CheatLibrary.normalize("超级马里奥3.nes"))
    }

    // ── 选文件 ────────────────────────────────────────────────────────

    @Test
    fun pickBest_prefersPlainTableOverVariant() {
        val files = listOf(
            "Super Mario Bros. 3 (USA, Japan) (Game Genie).cht",
            "Super Mario Bros. 3 (USA).cht",
            "Super Mario Bros. 3 (Europe).cht",
        )
        // 原版表优先；(USA) 比 (Europe) 更匹配但不打紧——两者同分，取短名
        assertEquals(
            "Super Mario Bros. 3 (USA).cht",
            CheatLibrary.pickBest(files, listOf("Super Mario Bros. 3 (USA).nes"))
        )
    }

    @Test
    fun pickBest_matchesAcrossRegionTags() {
        val files = listOf("Chrono Trigger (Japan).cht", "Chrono Trigger (USA).cht")
        assertEquals(
            "Chrono Trigger (USA).cht",
            CheatLibrary.pickBest(files, listOf("Chrono Trigger.sfc"))
        )
    }

    @Test
    fun pickBest_avoidsRomHackTable() {
        // 实测坑：只按"去标签后的名字"选，(Japan, USA) 会匹到 (Rumbles) 这张改版表，
        // 码只对改版 ROM 有效。非地区/语言标签要排到原版之后。
        val files = listOf(
            "Super Metroid (Rumbles).cht",
            "Super Metroid (Europe, Japan) (Action Replay).cht",
            "Super Metroid (Japan, USA) (En,Ja).cht",
        )
        assertEquals(
            "Super Metroid (Japan, USA) (En,Ja).cht",
            CheatLibrary.pickBest(files, listOf("Super Metroid (Japan, USA) (En,Ja).sfc"))
        )
    }

    @Test
    fun pickBest_prefersPlainOverRevBump() {
        val files = listOf(
            "Super Mario Bros. 3 (USA) (Rev 1).cht",
            "Super Mario Bros. 3 (USA).cht",
            "Super Mario Bros. 3 (World) (Game Genie).cht",
        )
        assertEquals(
            "Super Mario Bros. 3 (USA).cht",
            CheatLibrary.pickBest(files, listOf("Super Mario Bros. 3 (USA).nes"))
        )
    }

    @Test
    fun pickBest_returnsNullWhenNoExactMatch() {
        val files = listOf("Super Mario Bros.cht", "Super Mario Bros. 2.cht")
        // "Super Mario Bros. 3" 不能模糊命中到 ". 2" 或裸名 —— 配错游戏比没有更糟
        assertNull(CheatLibrary.pickBest(files, listOf("Super Mario Bros. 3 (USA).nes")))
    }

    // ── .cht 解析 ────────────────────────────────────────────────────

    @Test
    fun parseCht_splitsCompositeCodes() {
        val text = """
            cheats = 2

            cheat0_desc = "Infinite Lives"
            cheat0_code = "0736:63"
            cheat0_enable = false

            cheat1_desc = "Infinite Time"
            cheat1_code = "05EE:09+05EF:09+05F0:09"
            cheat1_enable = false
        """.trimIndent()
        val list = CheatLibrary.parseCht(text, CheatPlatform.FC)
        assertEquals(2, list.size)
        assertEquals("Infinite Lives", list[0].name)
        assertEquals(listOf("0736:63"), list[0].codes)
        // 多段必须拆开分别下发：核心不认跨段的逗号拼接
        assertEquals(listOf("05EE:09", "05EF:09", "05F0:09"), list[1].codes)
        // 持久化 key 用 | 连接，重进游戏能原样恢复
        assertEquals("lib:05EE:09|05EF:09|05F0:09", list[1].key)
    }

    @Test
    fun parseCht_dropsWholeEntryWhenAnySegmentInvalid() {
        val text = """
            cheat0_desc = "半条坏码"
            cheat0_code = "0736:63+ZZ:99"
        """.trimIndent()
        // 只生效一半的金手指最难排查，宁可整条不给
        assertEquals(0, CheatLibrary.parseCht(text, CheatPlatform.FC).size)
    }

    @Test
    fun parseCht_supportsSfcRawAndMdGameGenie() {
        val sfc = CheatLibrary.parseCht(
            """cheat0_desc = "Infinite Time"
               cheat0_code = "7E1E6B14+7E1E6C14"""".trimIndent(),
            CheatPlatform.SFC
        )
        assertEquals(listOf("7E1E6B14", "7E1E6C14"), sfc.single().codes)

        val md = CheatLibrary.parseCht(
            """cheat0_desc = "Infinite Energy"
               cheat0_code = "AJ0T-CA9Y+ALFA-CA9E"""".trimIndent(),
            CheatPlatform.MD
        )
        assertEquals(listOf("AJ0T-CA9Y", "ALFA-CA9E"), md.single().codes)
    }

    @Test
    fun parseCht_usesCodeAsNameWhenDescBlank() {
        val list = CheatLibrary.parseCht("""cheat0_code = "0736:63"""".trimIndent(), CheatPlatform.FC)
        assertEquals("0736:63", list.single().name)
    }

    // ── GitHub tree JSON ─────────────────────────────────────────────

    @Test
    fun treeIndex_extractsPathToSha() {
        val json = """
            {
              "tree": [
                {
                  "path": "cht",
                  "mode": "040000",
                  "type": "tree",
                  "sha": "c98dd26dd7159035c0c2fbe27006686298217d23",
                  "url": "https://api.github.com/x"
                },
                {
                  "path": "dat",
                  "mode": "040000",
                  "type": "tree",
                  "sha": "7cf93e91955343d346e581d59b82aab608cddaf8",
                  "url": "https://api.github.com/y"
                }
              ]
            }
        """.trimIndent()
        val idx = CheatLibrary.treeIndex(json)
        assertEquals("c98dd26dd7159035c0c2fbe27006686298217d23", idx["cht"])
        assertEquals("7cf93e91955343d346e581d59b82aab608cddaf8", idx["dat"])
    }

    @Test
    fun chtFiles_filtersAndSorts() {
        val json = """
            {"tree": [
              {"path": "Sonic (USA).cht", "type": "blob"},
              {"path": "readme.md", "type": "blob"},
              {"path": "Zelda (Japan).cht", "type": "blob"}
            ]}
        """.trimIndent()
        val files = CheatLibrary.chtFiles(json)
        assertEquals(listOf("Sonic (USA).cht", "Zelda (Japan).cht"), files)
    }

    @Test
    fun unghFiles_filtersBySystemPrefix() {
        // 备用清单源是紧凑 JSON（`"path":"..."` 无空格），不能复用 tree API 的正则
        val json = """{"meta":{"sha":"x"},"files":[
            {"path":"cht/Sega - Mega Drive - Genesis/Sonic (USA).cht","mode":"100644"},
            {"path":"cht/Nintendo - Super Nintendo Entertainment System/Chrono Trigger (USA).cht"},
            {"path":"dat/Sega - Mega Drive - Genesis.dat"}
        ]}"""
        assertEquals(
            listOf("Sonic (USA).cht"),
            CheatLibrary.unghFiles(json, "Sega - Mega Drive - Genesis")
        )
        assertEquals(
            listOf("Chrono Trigger (USA).cht"),
            CheatLibrary.unghFiles(json, "Nintendo - Super Nintendo Entertainment System")
        )
    }

    // ── 候选名扩展 ────────────────────────────────────────────────────

    @Test
    fun expandNames_extractsLatinAliasFromChineseTitle() {
        // 站点标题常是"中文-英文副题"，英文片段才是库里的文件名
        val names = CheatLibrary.expandNames(listOf("约束之地-PromisedLand (USA)"))
        assertTrue(names.any { it.contains("PromisedLand") })
        assertTrue(names.any { it.contains("约束之地") })
    }

    @Test
    fun expandNames_dropsPlaceholderNames() {
        // 站点下载的 ROM 常叫 rom.raw，拿去探测只会白撞 404
        val names = CheatLibrary.expandNames(listOf("rom.raw", "game", "unknown"))
        assertTrue(names.isEmpty())
    }

    @Test
    fun expandNames_keepsNoIntroName() {
        val names = CheatLibrary.expandNames(listOf("Super Mario Bros. 3 (USA).nes"))
        assertTrue(names.any { it == "Super Mario Bros. 3 (USA).nes" })
    }

    // ── 平台能力 ─────────────────────────────────────────────────────

    @Test
    fun gbaHasNoLibraryBecauseOnlyCodeBreaker() {
        // 485/485 都是 CodeBreaker 8+4，mgba 只认 8+8 → 接进来全是不生效的死码
        assertNull(CheatLibrary.systemDir(CheatPlatform.GBA))
        assertTrue(CheatLibrary.systemDir(CheatPlatform.FC)!!.contains("Nintendo"))
        assertTrue(CheatLibrary.systemDir(CheatPlatform.MD)!!.contains("Genesis"))
    }

    @Test
    fun libraryCodesPassPlatformValidation() {
        // 库里的码过了解析就要能过 CheatCodec（否则面板显示"开启"但核心丢弃）
        val list = CheatLibrary.parseCht(
            """cheat0_desc = "x"
               cheat0_code = "0736:63+05EE:09"""".trimIndent(),
            CheatPlatform.FC
        )
        assertTrue(list.single().codes.all { CheatCodec.isValid(CheatPlatform.FC, it) })
    }
}
