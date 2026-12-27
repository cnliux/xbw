package com.xbw.tv.data.net

import android.util.Log
import com.xbw.tv.util.runSuspendCatching
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.URLEncoder

/**
 * GitHub 金手指库（libretro-database），按需走 CDN 拉取。
 *
 * ## 为什么需要它
 * 站点 `GET /cheat?id=` **只有 FC 有数据**（2026-12 实测：SFC/GBA/MD 全空），
 * 其他平台打开金手指面板只能手动输入。而 libretro-database 的 `cht/` 目录里
 * 有这些平台现成的码表，格式与各核心 `retro_cheat_set` 完全对齐。
 *
 * ## 接入方式（全部走 CDN / GitHub 只用来列文件名）
 * ```
 * 文件名清单：GET api.github.com/.../git/trees/master → cht → <系统目录>
 *              （每个平台 3 次请求，30 天磁盘缓存，匿名限流 60/h 够用）
 * 码表文件：  GET https://cdn.jsdelivr.net/gh/libretro/libretro-database@master/cht/<系统>/<名>.cht
 * ```
 * jsDelivr 拒绝列出整个仓库（"Package size exceeded 50 MB"），但**单文件直链可用**，
 * 所以目录清单必须走 GitHub tree API；拿到的文件名缓存到磁盘后，二次打开零请求。
 *
 * ## 匹配策略（保守优先）
 * 用 ROM 文件名 / 游戏标题规范化后**精确**比对（去掉 `(USA)`、`[!]`、标点、大小写），
 * 不做模糊相似度 —— 金手指配错游戏比没有更糟，用户会以为改了却没效果。
 * 同一 base 名下有多份时优先"无后缀"的原版表：`(Game Genie)` / `(Action Replay)`
 * 是另一种码制，而原版表通常是我们已经校验过的那套格式。
 *
 * ## 能力边界
 * GBA 的 cht 目录 485 个文件**全部**是 `(Code Breaker)` 8+4 格式，mgba 的 libretro
 * 包装层按 17 字符切行、只认 8+8（GameShark/AR v3），接进来也一条都不会生效，
 * 所以 [systemDir] 对 GBA 返回 null，面板仍只给手动输入。
 */
object CheatLibrary {

    private const val TAG = "CheatLibrary"

    /** 主源：jsDelivr（国内可直连，GitHub raw 常被墙） */
    private const val CDN = "https://cdn.jsdelivr.net/gh/libretro/libretro-database@master/"

    /** 备用源：直连 GitHub raw（jsDelivr 挂了时兜底） */
    private const val RAW = "https://raw.githubusercontent.com/libretro/libretro-database/master/"

    /** 列目录用（GitHub tree API，3 次/平台） */
    private const val TREE_API = "https://api.github.com/repos/libretro/libretro-database/git/trees/"

    /**
     * 备用清单源：ungh.cc 一次返回全量文件（实测 ~4.7MB / 3.5s）。
     * api.github.com 在国内可能被墙或限流，这条路只下 1 次、不依赖 GitHub 授权。
     */
    private const val UNGH = "https://ungh.cc/repos/libretro/libretro-database/files/master"

    /** 清单缓存 30 天：金手指库更新很慢，没必要每次联网 */
    private const val INDEX_TTL_MS = 30L * 24 * 3600 * 1000

    /** 索引拉取失败后的冷却（GitHub 匿名限流 60/h，失败时别连环重试） */
    private const val FAIL_COOLDOWN_MS = 60L * 60 * 1000

    /** 单份 cht 最多收多少条（站点侧也是 200，面板一次性渲染完） */
    private const val MAX_CHEATS = 200

    /** 整个查询的硬上限：GitHub API 在国内可能很慢，超时降级到手动输入 */
    private const val FETCH_TIMEOUT_MS = 20_000L

    /** 磁盘缓存根目录名（放在 filesDir 下） */
    private const val DIR = "cheatlib"

    // ── 平台 → 系统目录 ────────────────────────────────────────────────

    /**
     * libretro-database 里 `cht/` 下的系统目录名。
     * 返回 null = 该平台**不接库**（码制与核心不兼容），调用方应只保留手动输入。
     */
    fun systemDir(platform: CheatPlatform): String? = when (platform) {
        CheatPlatform.FC -> "Nintendo - Nintendo Entertainment System"
        CheatPlatform.SFC -> "Nintendo - Super Nintendo Entertainment System"
        CheatPlatform.MD -> "Sega - Mega Drive - Genesis"
        // 485/485 全是 CodeBreaker 8+4，mgba 只认 8+8 —— 接了等于给用户一堆死码
        CheatPlatform.GBA -> null
    }

    // ── 对外入口 ──────────────────────────────────────────────────────

    /**
     * 按平台 + 候选游戏名查库。**永不抛出**：网络失败 / 超时 / 没匹配到都返回空列表，
     * 金手指面板照常显示手动输入（库只是补充，不能因为它断了功能）。
     *
     * 整体 20 秒封顶：冷启动要串行发 3 次 GitHub API（国内可能很慢），
     * 超时就当没有，别让面板一直转圈 —— 用户至少还能手动输码。
     *
     * @param names 候选名，顺序即优先级：ROM 文件名 > 站点标题（中文标题基本匹配不上）
     * @param cacheDir 通常是 `context.filesDir`，内部会建 `cheatlib/` 子目录
     */
    suspend fun fetch(
        platform: CheatPlatform,
        names: List<String>,
        cacheDir: File,
    ): List<CheatParser.Cheat> =
        withTimeoutOrNull(FETCH_TIMEOUT_MS) { fetchInternal(platform, names, cacheDir) }.orEmpty()

    private suspend fun fetchInternal(
        platform: CheatPlatform,
        names: List<String>,
        cacheDir: File,
    ): List<CheatParser.Cheat> = runSuspendCatching {
        val sys = systemDir(platform) ?: return emptyList()
        val variants = expandNames(names)
        if (variants.isEmpty()) return emptyList()
        // 全是中文/日文名时库里不可能有对应文件（cht 全部按 No-Intro 英文名命名），
        // 直接返回，省掉 3 次 GitHub API 的无谓等待
        if (variants.none { LATIN.containsMatchIn(it) }) return emptyList()
        val dir = File(cacheDir, DIR).apply { mkdirs() }

        // 快路径：ROM 本身就是 No-Intro 命名（`Super Mario Bros. 3 (USA).nes`）时
        // 一次 GET 就命中，不用拉 1MB 的目录清单
        probeDirect(platform, sys, variants, dir)?.let { return it }

        // 慢路径：拉文件名清单，规范化后精确匹配（覆盖地区标签不一致、标题带副标题等情况）
        val files = index(platform, sys, dir) ?: return emptyList()
        val hit = pickBest(files, variants) ?: run {
            Log.i(TAG, "no cht match for $variants in $sys")
            return emptyList()
        }
        Log.i(TAG, "matched $sys / $hit")
        loadCht(platform, sys, hit, dir)
    }.getOrElse {
        Log.w(TAG, "cheat library failed", it)
        emptyList()
    }

    // ── 快路径：直接按原名探测 ────────────────────────────────────────

    /**
     * 候选名扩展：站点标题常是"中文-英文副题"（`约束之地-PromisedLand`），
     * 把其中的拉丁片段也当一个候选，能救回一部分中文标题的游戏。
     * 顺带丢掉 `rom.raw` / `game` 这类占位名（它们每次都会撞 404）。
     */
    fun expandNames(names: List<String>): List<String> = buildList {
        for (raw in names) {
            val n = raw.trim()
            if (n.isEmpty()) continue
            if (usable(n)) add(n)
            for (m in LATIN_RUN.findAll(n)) {
                val part = m.value.trim().trim('-', '.', '_', ' ')
                if (usable(part)) add(part)
            }
        }
    }.distinct()

    private fun usable(name: String): Boolean {
        val k = normalize(name)
        return k.length >= 3 && k !in JUNK_NAMES
    }

    private suspend fun probeDirect(
        platform: CheatPlatform,
        sys: String,
        names: List<String>,
        dir: File,
    ): List<CheatParser.Cheat>? {
        // 只试 3 个最可能的写法：原样（去扩展名）、去方括号记号、以及补 cht 后缀
        for (raw in names.take(3)) {
            for (candidate in candidateFiles(raw)) {
                val cached = File(dir, cacheName(candidate))
                if (cached.exists()) {
                    val list = parseChtSafe(cached.readText(), platform)
                    if (list.isNotEmpty()) return list
                }
                val text = try {
                    HttpFetcher.fetchText(urlOf(sys, candidate))
                } catch (e: HttpFetcher.FetchException) {
                    if (e.httpCode == 404) continue          // 就该继续试下一个写法
                    throw e                                  // 网络问题交给外层统一降级
                }
                cached.writeAtomic(text)
                val list = parseChtSafe(text, platform)
                if (list.isNotEmpty()) {
                    Log.i(TAG, "direct hit $sys / $candidate")
                    return list
                }
            }
        }
        return null
    }

    /** ROM 名 → 可能的 cht 文件名（不超过 3 个，避免探测次数过多） */
    private fun candidateFiles(raw: String): List<String> {
        val base = raw.substringAfterLast('/').substringAfterLast('\\').trim()
        if (base.isEmpty()) return emptyList()
        // 用户可能直接填库里的 `.cht` 文件名，先剥掉再补，否则会拼出 `x.cht.cht`
        val noCht = if (base.endsWith(".cht", true)) base.dropLast(4) else base
        val noExt = stripRomExt(noCht)
        val out = LinkedHashSet<String>()
        out += noExt + ".cht"
        // 方括号标签是 dumper 记号（`[!]`、`[T+Chi]`），cht 库里不含
        val noBracket = noExt.replace(Regex("\\s*\\[[^\\]]*]"), "").trim()
        if (noBracket.isNotEmpty() && noBracket != noExt) out += noBracket + ".cht"
        return out.take(3)
    }

    // ── 慢路径：文件名清单 ────────────────────────────────────────────

    /** 清单缓存文件 */
    private fun indexFile(dir: File, platform: CheatPlatform) = File(dir, "${platform.name}.idx")

    /** 失败冷却标记 */
    private fun failFile(dir: File, platform: CheatPlatform) = File(dir, "${platform.name}.fail")

    private suspend fun index(
        platform: CheatPlatform,
        sys: String,
        dir: File,
    ): List<String>? {
        val f = indexFile(dir, platform)
        val fresh = f.exists() && System.currentTimeMillis() - f.lastModified() < INDEX_TTL_MS
        if (fresh) return f.readLines().filter { it.isNotBlank() }

        // 冷却中：故意不重试，用旧缓存（如果有）
        val fail = failFile(dir, platform)
        val cooling = fail.exists() &&
                System.currentTimeMillis() - fail.lastModified() < FAIL_COOLDOWN_MS
        if (cooling) return f.takeIf { it.exists() }?.readLines()?.filter { it.isNotBlank() }

        val files = fromTree(sys) ?: fromUngh(sys)
        if (files.isNullOrEmpty()) {
            fail.writeText("no files for $sys")
            return f.takeIf { it.exists() }?.readLines()?.filter { it.isNotBlank() }
        }
        f.writeAtomic(files.joinToString("\n"))
        fail.delete()
        Log.i(TAG, "index $sys: ${files.size} files")
        return files
    }

    /** 主路径：GitHub tree API 三级（master → cht → 系统目录），失败返回 null 让上层走备用源 */
    private suspend fun fromTree(sys: String): List<String>? = try {
        val chtSha = treeIndex(HttpFetcher.fetchText(TREE_API + "master"))["cht"]
        val sysSha = chtSha?.let { treeIndex(HttpFetcher.fetchText(TREE_API + it))[sys] }
        sysSha?.let { chtFiles(HttpFetcher.fetchText(TREE_API + it)) }?.takeIf { it.isNotEmpty() }
    } catch (e: Exception) {
        Log.w(TAG, "tree api failed for $sys", e)
        null
    }

    /**
     * 备用路径：ungh.cc 一次拿全量清单再按前缀过滤。
     * 只有 api.github.com 不通/被限流时才会走到（每次几 MB，别当主路径）。
     */
    private suspend fun fromUngh(sys: String): List<String>? = try {
        unghFiles(HttpFetcher.fetchText(UNGH), sys).takeIf { it.isNotEmpty() }
    } catch (e: Exception) {
        Log.w(TAG, "ungh index failed for $sys", e)
        null
    }

    /**
     * ungh.cc 的紧凑 JSON（`{"path":"cht/<系统>/<名>.cht"}`）→ 文件名列表。
     * 注意这里的 path 与 GitHub tree API 的格式不同（**无空格**），正则不能混用。
     */
    fun unghFiles(json: String, sys: String): List<String> {
        val re = Regex("\"path\":\"cht/" + Regex.escape(sys) + "/([^\"]+?)\\.cht\"")
        return re.findAll(json)
            .map { it.groupValues[1] + ".cht" }
            .distinct()
            .sorted()
            .toList()
    }

    /**
     * GitHub tree JSON → `path to sha`。只用于两级目录（根 → cht → 系统目录），
     * 条目结构固定为 path/mode/type/sha，窗口正则足够且不必引 org.json
     * （JVM 单测里 org.json 是 stub，会抛 "not mocked"）。
     */
    fun treeIndex(json: String): Map<String, String> =
        TREE_ENTRY.findAll(json).associate { it.groupValues[1] to it.groupValues[2] }

    /** tree JSON 里的所有 `.cht` 文件名 */
    fun chtFiles(json: String): List<String> =
        TREE_PATH.findAll(json)
            .map { it.groupValues[1] }
            .filter { it.endsWith(".cht", ignoreCase = true) }
            .distinct()
            .sorted()
            .toList()

    // ── 匹配 ──────────────────────────────────────────────────────────

    /**
     * 在文件名清单里挑最合适的一个。规范化后**精确相等**才算命中；
     * 多份同名（不同地区/码制）时按 [variantPenalty] 取最小的。
     */
    fun pickBest(files: List<String>, names: List<String>): String? {
        val targets = names.map { normalize(it) }.filter { it.isNotEmpty() }.toHashSet()
        if (targets.isEmpty()) return null
        return files
            .filter { normalize(it) in targets }
            .minByOrNull { variantPenalty(it) }
    }

    /**
     * 规范化：去扩展名 → 去 `(...)`/`[...]` 标签 → 只留字母数字 → 小写压缩空格。
     *
     * 例：`Super Mario Bros. 3 (USA) [!].nes` 与 `Super Mario Bros. 3 (USA).cht`
     * 都归一成 `super mario bros 3`，地区/标点差异被抹平。
     */
    fun normalize(raw: String): String {
        var s = raw.substringAfterLast('/').substringAfterLast('\\').trim()
        if (s.isEmpty()) return ""
        if (s.endsWith(".cht", true)) s = s.dropLast(4)
        s = stripRomExt(s)
        s = s.replace(Regex("\\([^)]*\\)|\\[[^\\]]*]"), " ")
        s = s.replace(Regex("[^\\p{L}\\p{N} ]"), " ")
        return s.lowercase().replace(Regex("\\s+"), " ").trim()
    }

    /**
     * 同 base 名多份时的偏好分（越小越优先）：
     * 原版表 < 地区为 USA/World/Europe < 其他地区 < 改版/码制变体。
     *
     * 括号里除了地区和语言（`(USA, Europe)`、`(En,Ja)`）之外的词都算杂项：
     * `(Rumbles)`、`(Rev 1)`、`(Translation)`、`(Hack)` —— 实测没有这条时
     * `Super Metroid (Japan, USA)` 会匹到 `Super Metroid (Rumbles)` 这张改版表。
     */
    private fun variantPenalty(file: String): Int {
        val f = file.lowercase()
        var score = 0
        // 码制变体：我们校验/核心接受的是原版那套，优先它
        if ("game genie" in f || "action replay" in f || "code breaker" in f) score += 100
        // 改版/修订版：码可能只对改版 ROM 有效，排在同地区原版之后
        if (hasOddTag(file)) score += 30
        // 地区偏好：英文/世界版优先，日版码对美版 ROM 常不适用
        score += when {
            "(usa" in f || "(world" in f || "(europe" in f -> 0
            "(japan" in f -> 20
            else -> 5
        }
        // 同分时短名优先（少一层副标题，多半就是主线版本）
        return score * 1000 + file.length
    }

    /** 括号标签里出现非"地区/语言"词 → 认为该文件是改版、修订或另一种码制 */
    private fun hasOddTag(file: String): Boolean =
        TAG_CONTENT.findAll(file).any { m ->
            m.groupValues[1].split(',', ' ')          // `(USA, Europe)` / `(En,Ja)` 都拆开看
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .any { it.lowercase() !in KNOWN_TAGS }
        }

    // ── 下载 + 解析 ───────────────────────────────────────────────────

    private suspend fun loadCht(
        platform: CheatPlatform,
        sys: String,
        file: String,
        dir: File,
    ): List<CheatParser.Cheat> {
        val cached = File(dir, cacheName(file))
        val text = if (cached.exists()) {
            cached.readText()
        } else {
            val fetched = try {
                HttpFetcher.fetchText(urlOf(sys, file))
            } catch (e: Exception) {
                // jsDelivr 挂了再试一次 raw（国内多半不通，但总比直接放弃好）
                HttpFetcher.fetchText(RAW + "cht/" + enc(sys) + "/" + enc(file))
            }
            cached.writeAtomic(fetched)
            fetched
        }
        val list = parseChtSafe(text, platform)
        Log.i(TAG, "loaded ${list.size} cheats from $file")
        return list
    }

    /**
     * 解析 libretro `.cht`：
     * ```
     * cheats = 2
     * cheat0_desc = "Infinite Lives"
     * cheat0_code = "AAAA:VV+BBBB:VV"
     * cheat0_enable = false
     * ```
     * 同一个 `cheatN` 的多段用 `+` 分隔。**任何一段校验不过就整条丢弃**：
     * 只生效一半的"生命无限"比不生效更难排查，宁可少给一条。
     */
    fun parseCht(text: String, platform: CheatPlatform): List<CheatParser.Cheat> {
        val descs = HashMap<Int, String>()
        val codes = HashMap<Int, String>()
        for (m in CHT_LINE.findAll(text)) {
            val idx = m.groupValues[1].toIntOrNull() ?: continue
            when (m.groupValues[2]) {
                "desc" -> descs[idx] = m.groupValues[3]
                "code" -> codes[idx] = m.groupValues[3]
            }
        }
        val out = ArrayList<CheatParser.Cheat>()
        for (idx in codes.keys.sorted()) {
            if (out.size >= MAX_CHEATS) break
            val raw = codes[idx]?.trim().orEmpty()
            if (raw.isEmpty()) continue
            val parts = raw.split('+').map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.isEmpty()) continue
            val normalized = parts.map { CheatCodec.normalize(platform, it) }
            if (normalized.any { it == null }) continue   // 有段不合法 → 整条丢
            val list = normalized.filterNotNull()
            val name = descs[idx]?.trim().orEmpty().ifBlank { list.first() }
            out += CheatParser.Cheat(
                name = name,
                code = list.joinToString(","),
                raw = raw,
                key = LIB_PREFIX + list.joinToString(CODE_SEP),
                codes = list,
            )
        }
        return out
    }

    /** 解析失败不该让面板崩：任何异常都当作"这份表用不了" */
    private fun parseChtSafe(text: String, platform: CheatPlatform): List<CheatParser.Cheat> =
        runCatching { parseCht(text, platform) }
            .onFailure { Log.w(TAG, "bad cht for $platform", it) }
            .getOrDefault(emptyList())

    // ── 小工具 ────────────────────────────────────────────────────────

    private fun urlOf(sys: String, file: String) = CDN + "cht/" + enc(sys) + "/" + enc(file)

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    /** 本地缓存文件名：库文件名可能含中文/逗号/单引号，用哈希避免文件系统问题 */
    private fun cacheName(file: String) = Integer.toHexString(file.hashCode()) + ".cht"

    /**
     * 原子写：`writeText` 直接覆盖，写到一半被杀（后台清理/退出）会留下半截文件，
     * 下次读到就是"解析出 0 条"且永远不再重下。先写 `.tmp` 再 rename。
     */
    private fun File.writeAtomic(text: String) {
        val tmp = File(parentFile, name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(this)) {
            writeText(text)
            tmp.delete()
        }
    }

    private fun stripRomExt(name: String): String {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.length - 1) return name
        val ext = name.substring(dot + 1).lowercase()
        return if (ext in ROM_EXTS) name.substring(0, dot) else name
    }

    /** 会出现的 ROM / 压缩包后缀；`.cht` 在调这里之前已单独剥掉 */
    private val ROM_EXTS = setOf(
        "nes", "fds", "unf", "unif", "sfc", "smc", "fig", "swc", "bs",
        "md", "bin", "gen", "smd", "32x", "gba", "zip", "7z", "rar", "gz"
    )

    /** 库条目的持久化前缀，与手动码（m:）区分；恢复时按 [CODE_SEP] 拆回多条 */
    const val LIB_PREFIX = "lib:"
    const val CODE_SEP = "|"

    private val TREE_ENTRY = Regex(
        "\"path\":\\s*\"([^\"]+)\"\\s*,[\\s\\S]{0,300}?\"sha\":\\s*\"([0-9a-fA-F]{40})\""
    )
    private val TREE_PATH = Regex("\"path\":\\s*\"([^\"]+\\.cht)\"")

    /** `cheat<idx>_<desc|code> = "..."` */
    private val CHT_LINE = Regex("(?m)^\\s*cheat(\\d+)_(desc|code)\\s*=\\s*\"(.*)\"\\s*$")

    /** 文件名里的 `(...)` 标签内容（`[...]` 是 dumper 记号，在上游 normalize 已剥掉） */
    private val TAG_CONTENT = Regex("\\(([^)]*)\\)")

    /** 标题里的拉丁片段（≥3 字），用于从"中文-英文副题"里抠出可匹配的英文名 */
    private val LATIN_RUN = Regex("[A-Za-z0-9][A-Za-z0-9 ._'&!-]{2,}")
    private val LATIN = Regex("[A-Za-z]")

    /** 站点下载落盘的占位名，匹配不到库，别浪费探测请求 */
    private val JUNK_NAMES = setOf("rom raw", "rom", "game", "unknown", "unnamed", "null")

    /** 合法"地区/语言"标签词。不在表里的（Rumbles/Rev/Hack/Beta/Unl…）视为改版 */
    private val KNOWN_TAGS = setOf(
        // 地区
        "usa", "us", "u", "europe", "e", "japan", "j", "world", "w", "asia",
        "korea", "k", "china", "c", "taiwan", "brazil", "b", "australia", "a",
        "canada", "france", "germany", "spain", "italy", "portugal", "netherlands",
        "sweden", "denmark", "finland", "norway", "poland", "russia", "greece",
        "hungary", "czech", "turkey", "india", "hong kong", "unknown",
        // 语言
        "en", "ja", "jp", "fr", "de", "es", "it", "pt", "ko", "kr", "zh", "nl",
        "sv", "da", "fi", "no", "pl", "ru", "ca", "el", "hu", "cs", "tr", "ar",
        // 多语言组合里常见的写法
        "en,ja", "en,fr,de,es,it,nl", "multi", "multi-language",
    )
}
