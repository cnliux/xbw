package com.xbw.tv.data.net

/**
 * 金手指数据解析（纯 JVM，便于单测）。
 *
 * 站点接口：GET /cheat?id=<游戏id>，响应体是纯文本、逗号分隔（实测）：
 *
 * ```
 * 0590-01-B0$1P血槽,0591-01-00$2P血槽
 * 00B3-04-9A9A9A9A$生命无限          ← 4 字节：00B3 起连续写 9A 9A 9A 9A
 * 7A00-01-FF$1P$HP                  ← 名称里还带 $，只按【第一个】$ 切分
 * ```
 *
 * 每段格式 `ADDR-TYPE-VAL$名称`：
 *  - ADDR = 十六进制起始地址；
 *  - TYPE = 站点自己的分类字段（01/04/11/14…），**与字节数无关**（实测 `007F-14-1E1E1E1E`
 *    的 TYPE 是 14 但 VAL 只有 4 字节），所以直接忽略；
 *  - VAL  = 十六进制数据，长度 / 2 即字节数，逐字节写到 ADDR、ADDR+1 …
 *
 * libretro 核心只认 `AAAA:VV` 形式（见 vendor/libretro-fceumm `retro_cheat_set`：
 * strtok 以 `+,;._ ` 分隔，每段必须恰好 7 字符），多字节必须自己展开成多段，
 * 用逗号连接后整串交给一次 `retro_cheat_set`。
 */
object CheatParser {

    /** 一条可直接喂给核心的金手指 */
    data class Cheat(
        /** 展示名（站点原文，可能自带 $） */
        val name: String,
        /** 已展开的 libretro 码，如 "00B3:9A,00B4:9A" */
        val code: String,
        /** 站点原始段，如 "00B3-04-9A9A9A9A"（面板副标题/排错用） */
        val raw: String,
        /** 持久化身份：站点条目 = 原始段；手动码 = "m:" + 码；库条目 = "lib:" + 码（见 CheatStore） */
        val key: String = raw,
        /**
         * 真正下发的码序列。站点/手动码是单条（= [code]）；GitHub 金手指库的
         * `.cht` 一个条目常由多段组成（`A+B+C`，如"生命无限"同时写 3 个地址、
         * MD 的 GG 码要连续 6 条），必须逐段 `retro_cheat_set`，核心不接受
         * 跨格式的逗号拼接（GG 码尤其会整条失效）。
         */
        val codes: List<String> = listOf(code),
    )

    /** 防御异常响应：单条最多 64 字节、总计最多 200 条 */
    private const val MAX_BYTES = 64
    private const val MAX_CHEATS = 200

    private val HEX = Regex("^[0-9A-Fa-f]+$")

    /** 解析整段响应；空响应（该游戏没有金手指）返回空列表 */
    fun parse(payload: String): List<Cheat> {
        if (payload.isBlank()) return emptyList()
        val out = ArrayList<Cheat>()
        for (entry in payload.trim().split(',')) {
            if (out.size >= MAX_CHEATS) break
            parseOne(entry)?.let { out += it }
        }
        return out
    }

    /**
     * 单段 `ADDR-TYPE-VAL$名称` → 展开后的 Cheat；不合法返回 null（跳过而不是整体失败）。
     * 公开出来是为了"离线恢复"：本地持久化的是原始段，进游戏时不需要再联网，
     * 直接 parseOne 就能还原成可下发的码。
     */
    fun parseOne(entry: String): Cheat? {
        val text = entry.trim()
        if (text.isEmpty()) return null
        val sep = text.indexOf('$')
        val codePart = (if (sep >= 0) text.substring(0, sep) else text).trim()
        // 名称只按第一个 $ 切：7A00-01-FF$1P$HP 的名称就是 "1P$HP"
        val name = if (sep >= 0) text.substring(sep + 1).trim() else ""

        val parts = codePart.split('-')
        if (parts.size < 2) return null
        val addr = parts.first().trim().toIntOrNull(16) ?: return null
        val valHex = parts.last().trim()
        if (valHex.isEmpty() || valHex.length % 2 != 0 || !HEX.matches(valHex)) return null

        val bytes = valHex.chunked(2)
        if (bytes.size > MAX_BYTES) return null
        // 只保留核心真能命中的地址段：FCEUmm 的 CheatRPtrs 仅对
        // 0x0000-0x1FFF（2K 内置 RAM 及其镜像）与 0x6000-0x7FFF（卡带 WRAM）
        // 装了读写处理器；0x4020-0x5FFF、0x8000-0xFFFF 写进去永远不会生效，
        // 与其让玩家点了没反应，不如在解析阶段就丢掉。
        if (!isMappedAddress(addr, bytes.size)) return null

        val libretro = bytes
            .mapIndexed { i, b -> java.lang.String.format(java.util.Locale.ROOT, "%04X:%s", addr + i, b.uppercase()) }
            .joinToString(",")
        return Cheat(name.ifBlank { codePart }, libretro, text)
    }

    /** 核心有内存读/写处理器覆盖的地址窗口（FCEUmm） */
    private fun isMappedAddress(addr: Int, len: Int): Boolean {
        if (len <= 0) return false
        val last = addr + len - 1
        return (addr >= 0x0000 && last <= 0x1FFF) || (addr >= 0x6000 && last <= 0x7FFF)
    }
}
