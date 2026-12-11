package com.xbw.tv.data.net

import java.util.Locale

/**
 * 各核心 `retro_cheat_set` 实际接受的码格式**不一样**，前端必须按平台校验，
 * 否则用户粘一个 SFC 的 PAR 码进 FC 面板，核心只会静默丢弃（log 里一句 invalid）。
 *
 * 规则全部来自 vendor 源码（2026-12 核对，改核心版本时请同步）：
 *  - FC（fceumm，libretro.c:3474）：`AAAA:VV`（恰好 7 字符）、多字节用逗号分隔，
 *    或 Game Genie 6/8 位（字符集 APZLGITYEOXUKSVN，GGisvalid）。
 *  - SFC（snes9x，cheats2.cpp:409）：Game Genie `AAAA-AAAA`（9 字符，纯 16 进制）、
 *    PAR `AAAAAA:VV`（9 字符，libretro 层会去掉冒号转成 8 字符 raw）。
 *  - MD（Genesis-Plus-GX，libretro.c:2293）：Game Genie `AAAA-AAAA`（字符集不含 I/O/Q/U）、
 *    PAR `AAAAAA:VVVV`（11 字符，16 位数据）。
 *  - GBA（mgba，libretro.c:2178）：只认 8+8 位十六进制（GameShark / AR v3 原始对），
 *    libretro 层按 17 字符切行，CodeBreaker 的 8+4 位会整行丢失，故直接拒绝。
 *
 * 街机（FBNeo）的 `retro_cheat_set` 是空函数，走 cheat ini → core option，不在这里。
 */
enum class CheatPlatform {
    FC, SFC, MD, GBA
}

object CheatCodec {

    /** FC 原始码：4 位地址 + 冒号 + 2 位数值（FCEUmm 要求恰好 7 字符） */
    private val FC_RAW = Regex("^[0-9A-F]{4}:[0-9A-F]{2}$")

    /** FC Game Genie 字符集，与 FCEUmm 的 checkGG 完全一致 */
    private const val FC_GG_CHARS = "APZLGITYEOXUKSVN"
    private val FC_GG = Regex("^[$FC_GG_CHARS]{6}$|^[$FC_GG_CHARS]{8}$")

    /** SFC Game Genie 与 PAR */
    private val SFC_GG = Regex("^[0-9A-F]{4}-[0-9A-F]{4}$")
    private val SFC_PAR = Regex("^[0-9A-F]{6}:[0-9A-F]{2}$")
    private val SFC_RAW = Regex("^[0-9A-F]{8}$")

    /** MD Game Genie 字符集（GX 的 ggvalidchars，不含 I/O/Q/U） */
    private const val MD_GG_CHARS = "ABCDEFGHJKLMNPRSTVWXYZ0-9"
    private val MD_GG = Regex("^[$MD_GG_CHARS]{4}-[$MD_GG_CHARS]{4}$")
    private val MD_PAR = Regex("^[0-9A-F]{6}:[0-9A-F]{2,4}$")

    /** GBA：8 位 + 8 位十六进制（空格可有可无） */
    private val GBA_AR = Regex("^[0-9A-F]{8} ?[0-9A-F]{8}$")
    private const val GBA_HEX16 = "^[0-9A-F]{16}$"

    /** 核心名 → 可手输金手指的平台；fbneo / 未知核心返回 null */
    fun ofCore(coreName: String?): CheatPlatform? = when (coreName) {
        "fceumm" -> CheatPlatform.FC
        "snes9x" -> CheatPlatform.SFC
        "genesis_plus_gx" -> CheatPlatform.MD
        "mgba" -> CheatPlatform.GBA
        else -> null
    }

    /**
     * 规范化 + 校验。不合法返回 null —— 不做"猜格式"式改写，
     * 免得把一个错码改得更像对的、用户以为生效了。
     */
    fun normalize(platform: CheatPlatform, input: String): String? {
        val text = input.trim().uppercase(Locale.ROOT).replace(Regex("\\s+"), " ")
        if (text.isEmpty()) return null
        return when (platform) {
            CheatPlatform.FC -> normalizeFc(text)
            CheatPlatform.SFC -> text.replace(" ", "").takeIf { isValid(platform, it) }
            CheatPlatform.MD -> text.replace(" ", "").takeIf { isValid(platform, it) }
            CheatPlatform.GBA -> normalizeGba(text)
        }
    }

    fun isValid(platform: CheatPlatform, code: String): Boolean = when (platform) {
        CheatPlatform.FC -> code.split(',').all { FC_RAW.matches(it) } ||
                FC_GG.matches(code)
        CheatPlatform.SFC -> SFC_GG.matches(code) || SFC_PAR.matches(code) ||
                SFC_RAW.matches(code)
        CheatPlatform.MD -> MD_GG.matches(code) || MD_PAR.matches(code)
        CheatPlatform.GBA -> GBA_AR.matches(code)
    }

    /** FC 支持"一条码多个字节"（00B3:9A,00B4:9A），逗号分隔逐段校验 */
    private fun normalizeFc(text: String): String? {
        val compact = text.replace(" ", "")
        if (FC_GG.matches(compact)) return compact
        val parts = compact.split(',').map { it.trim() }
        if (parts.isEmpty() || parts.any { it.isEmpty() || !FC_RAW.matches(it) }) return null
        return parts.joinToString(",")
    }

    /** GBA 统一成 8+8 中间一个空格；16 位连写时补空格 */
    private fun normalizeGba(text: String): String? = when {
        Regex(GBA_HEX16).matches(text) -> text.substring(0, 8) + " " + text.substring(8)
        GBA_AR.matches(text) -> text
        else -> null
    }
}
