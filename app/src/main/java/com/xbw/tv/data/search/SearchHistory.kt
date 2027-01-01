package com.xbw.tv.data.search

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/** 最近搜索关键词（最多 8 条，去重，最新在前）。 */
object SearchHistory {

    private const val PREFS = "xbw_search"
    private const val KEY = "history"
    private const val MAX = 8

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun list(context: Context): List<String> =
        prefs(context).getString(KEY, "")
            ?.split('\n')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.take(MAX)
            ?: emptyList()

    fun add(context: Context, keyword: String) {
        val kw = keyword.trim()
        if (kw.isEmpty()) return
        val next = merge(list(context), kw, MAX)
        prefs(context).edit { putString(KEY, next.joinToString("\n")) }
    }

    fun clear(context: Context) {
        prefs(context).edit { remove(KEY) }
    }

    /** 纯逻辑：把新关键词放到最前，去重（忽略大小写），截断到 [max]。 */
    internal fun merge(existing: List<String>, keyword: String, max: Int = MAX): List<String> {
        val kw = keyword.trim()
        if (kw.isEmpty()) return existing.take(max)
        return (listOf(kw) + existing.filterNot { it.equals(kw, ignoreCase = true) })
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
            .take(max)
    }
}
