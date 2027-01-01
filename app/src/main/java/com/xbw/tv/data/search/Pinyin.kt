package com.xbw.tv.data.search

import android.content.Context
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * 汉字音节表（来自 pinyin4j 自带的 pinyindb 数据，Unihan 公开数据）。
 *
 * 为什么不用 pinyin4j 的 jar：它运行时用 getResourceAsStream 从 classpath 读
 * pinyindb 下的 txt 资源，纯 Java jar 的资源文件在 Android dex 环境根本不会打包，
 * 真机必炸。所以只取数据文件放 assets，自己解析（格式 30 行注释讲得完）。
 *
 * 数据两份：
 *   pinyindb/unicode_to_hanyu_pinyin.txt  单字表 "4E00 (yi1)"，多读音逗号分隔
 *   pinyindb/multi_pinyin.txt             词组表 "一丘之貉 (yi1,qiu1,zhi1,he2)"，
 *                                         每字一音节，用于多音字校正（最长匹配）
 * 懒加载一次（约 40ms），常驻内存 2MB 上下，对 TV 盒子无压力。
 */
object Pinyin {

    /** 一个字的检索信息：首字母串（单字可能多读音）+ 全拼（首选读音） */
    private data class Entry(val initials: String, val full: String)

    /** 单字：char → 各候选读音的首字母 + 首选全拼 */
    private var singles: Map<Char, Entry> = emptyMap()

    /** 词组：word → 每字首字母拼成的串 + 每字全拼拼成的串 */
    private var phrases: Map<String, Entry> = emptyMap()

    @Volatile
    private var loaded = false
    private val loadLock = Any()

    private fun ensureLoaded(context: Context) {
        if (loaded) return
        synchronized(loadLock) {
            if (loaded) return
            val ctx = context.applicationContext
            val s = HashMap<Char, Entry>(40960)
            val p = HashMap<String, Entry>(10000)
            ctx.assets.open("pinyindb/unicode_to_hanyu_pinyin.txt").use { input ->
                BufferedReader(InputStreamReader(input, Charsets.UTF_8)).forEachLine { line ->
                    parseLine(line)?.let { (ch, entry) -> s[ch] = entry }
                }
            }
            ctx.assets.open("pinyindb/multi_pinyin.txt").use { input ->
                BufferedReader(InputStreamReader(input, Charsets.UTF_8)).forEachLine { line ->
                    parsePhrase(line)?.let { (word, entry) -> p[word] = entry }
                }
            }
            singles = s
            phrases = p
            loaded = true
        }
    }

    /** "4E00 (yi1,ding1)" → ('一', Entry("yd", "yi"))；(noneN) 假字丢弃 */
    private fun parseLine(line: String): Pair<Char, Entry>? {
        val sp = line.indexOf(' ')
        val lp = line.indexOf('(')
        val rp = line.indexOf(')')
        if (sp < 0 || lp < 0 || rp < lp) return null
        val code = line.substring(0, sp).toIntOrNull(16) ?: return null
        val body = line.substring(lp + 1, rp)
        val parts = body.split(',')
            .filter { it.isNotBlank() && !it.startsWith("none") }
        if (parts.isEmpty()) return null
        val initials = parts.map { it[0].lowercaseChar() }.distinct().joinToString("")
        val full = stripTone(parts.first())
        return code.toChar() to Entry(initials, full)
    }

    /** "一丘之貉 (yi1,qiu1,zhi1,he2)" → ("一丘之貉", Entry("yqzh", "yiqiuzhihe")) */
    private fun parsePhrase(line: String): Pair<String, Entry>? {
        val lp = line.indexOf('(')
        val rp = line.indexOf(')')
        if (lp < 1 || rp < lp) return null
        val word = line.substring(0, lp).trim()
        val syllables = line.substring(lp + 1, rp).split(',').filter { it.isNotBlank() }
        if (word.isEmpty() || syllables.isEmpty()) return null
        val initials = syllables.joinToString("") { it[0].lowercaseChar().toString() }
        val full = syllables.joinToString("") { stripTone(it) }
        return word to Entry(initials, full)
    }

    private fun stripTone(syllable: String): String =
        syllable.dropLastWhile { it.isDigit() }.lowercase()

    /**
     * 取标题的拼音首字母串（检索用）。规则：
     *  - 词组表最长匹配优先（多音字按词组读音，最多回看 8 字）；
     *  - 单字取词典首选音；无法识别的汉字跳过；
     *  - ASCII 字母数字原样保留（小写），其余符号（括号/空格/日文等）跳过。
     * 例：圣斗士星矢(日版) → sdsxs；超级机器人大战Z → cjjqrdzz
     */
    fun initials(context: Context, name: String): String = build(context, name, full = false)

    /**
     * 取标题的全拼串（检索用，如“魂斗罗”→ “hundouluo”）。
     * 与 [initials] 共用同一份词组表，多音字按词组读音校正。
     */
    fun full(context: Context, name: String): String = build(context, name, full = true)

    private fun build(context: Context, name: String, full: Boolean): String {
        ensureLoaded(context)
        val sb = StringBuilder(name.length * 2)
        var i = 0
        while (i < name.length) {
            val matched = phraseAt(name, i)
            if (matched != null) {
                val (entry, len) = matched
                sb.append(if (full) entry.full else entry.initials)
                i += len
            } else {
                val c = name[i]
                when {
                    c in singles -> {
                        val entry = singles[c]!!
                        sb.append(if (full) entry.full else entry.initials.first())
                    }
                    c.isAsciiLetterOrDigit() -> sb.append(c.lowercaseChar())
                }
                i++
            }
        }
        return sb.toString()
    }

    private fun phraseAt(name: String, start: Int): Pair<Entry, Int>? {
        val maxLen = minOf(8, name.length - start)
        for (len in maxLen downTo 2) {
            if (start + len <= name.length) {
                val word = name.substring(start, start + len)
                phrases[word]?.let { return it to len }
            }
        }
        return null
    }

    private fun Char.isAsciiLetterOrDigit(): Boolean =
        (this in 'a'..'z') || (this in 'A'..'Z') || (this in '0'..'9')

    /** 词典是否已就绪（UI 展示"索引功能是否可用"用） */
    val ready: Boolean get() = loaded
}
