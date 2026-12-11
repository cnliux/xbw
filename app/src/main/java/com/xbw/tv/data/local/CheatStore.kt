package com.xbw.tv.data.local

import android.content.Context

/**
 * 金手指的本地记忆（SharedPreferences）。
 *
 * 为什么不用 Room：这里只有"按游戏记几条开关"这种键值对，读写都在进入/退出
 * 游戏页时发生，不需要事务和查询；放 DB 反而要加表 + 迁移。
 *
 * 三份数据：
 *  - 已开启的站点码：存**原始段**（`00B3-04-9A9A9A9A$生命无限`），因为站点
 *    列表顺序会变，存下标会错位；原始段还能离线 `CheatParser.parseOne` 还原成
 *    可下发的码，进游戏不必先联网就能恢复上次开着的金手指。（站点只有 FC 有数据）
 *  - 手动码：存**规范化后的原文**（FC 的 Game Genie/`AAAA:VV`、SFC/MD 的 PAR/GG、
 *    GBA 的 8+8 十六进制），按顺序用 \n 连接；四套核心共用这一份。
 *  - 街机选项：`arcade:<gameId>|<optionKey>` → 上次选中的下标。
 */
object CheatStore {

    private const val PREF = "cheat_state"
    private const val KEY_ENABLED = "enabled:"
    private const val KEY_MANUAL = "manual:"
    private const val KEY_ARCADE = "arcade:"

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    // ── FC：站点码开关 ────────────────────────────────────────────────
    fun enabled(context: Context, gameId: String): Set<String> {
        if (gameId.isBlank()) return emptySet()
        return prefs(context).getStringSet(KEY_ENABLED + gameId, null)?.toSet() ?: emptySet()
    }

    fun saveEnabled(context: Context, gameId: String, raws: Set<String>) {
        if (gameId.isBlank()) return
        val e = prefs(context).edit()
        if (raws.isEmpty()) e.remove(KEY_ENABLED + gameId) else e.putStringSet(KEY_ENABLED + gameId, raws)
        e.apply()
    }

    // ── FC：手动码 ───────────────────────────────────────────────────
    fun manualCodes(context: Context, gameId: String): List<String> {
        if (gameId.isBlank()) return emptyList()
        val raw = prefs(context).getString(KEY_MANUAL + gameId, null) ?: return emptyList()
        return raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun addManualCode(context: Context, gameId: String, code: String) {
        if (gameId.isBlank() || code.isBlank()) return
        val list = manualCodes(context, gameId).toMutableList()
        if (list.any { it.equals(code, ignoreCase = true) }) return
        list.add(code)
        prefs(context).edit().putString(KEY_MANUAL + gameId, list.joinToString("\n")).apply()
    }

    fun removeManualCode(context: Context, gameId: String, code: String) {
        if (gameId.isBlank()) return
        val list = manualCodes(context, gameId).filterNot { it.equals(code, ignoreCase = true) }
        val e = prefs(context).edit()
        if (list.isEmpty()) e.remove(KEY_MANUAL + gameId)
        else e.putString(KEY_MANUAL + gameId, list.joinToString("\n"))
        e.apply()
    }

    // ── 街机：选项下标 ───────────────────────────────────────────────
    fun arcadeIndex(context: Context, gameId: String, optionKey: String): Int {
        if (gameId.isBlank()) return 0
        return prefs(context).getInt(KEY_ARCADE + gameId + "|" + optionKey, 0)
    }

    fun saveArcadeIndex(context: Context, gameId: String, optionKey: String, index: Int) {
        if (gameId.isBlank()) return
        prefs(context).edit().putInt(KEY_ARCADE + gameId + "|" + optionKey, index).apply()
    }
}
