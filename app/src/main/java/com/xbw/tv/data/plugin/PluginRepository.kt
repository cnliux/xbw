package com.xbw.tv.data.plugin

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import com.xbw.tv.data.model.GameItem
import com.xbw.tv.data.model.GameCategory
import com.xbw.tv.data.net.CdnPicker
import com.xbw.tv.data.net.HttpFetcher
import com.xbw.tv.data.usb.UsbScanner
import com.xbw.tv.util.runSuspendCatching
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * 第三方源的注册表 + 加载器。
 *
 * 设计取向：**插件只管把外部清单变成 [GameItem]**，剩下的分页、搜索、过滤、
 * 详情、下载全都复用官方站那套。所以接一个新源的成本就是写一个 [PluginSource] 配置。
 *
 * 存储用 SharedPreferences 存 JSON 数组，不进 Room —— 加表要升 DB 版本，
 * 而 `fallbackToDestructiveMigration` 会把用户的「收藏 / 最近玩过」一起清掉，
 * 为了几个源地址不值当。
 *
 * 缓存分两级：
 *  - 磁盘：把 XML 原文存到 cacheDir，按 url 的 md5 命名，24h 内复用（源挂了也能出列表）
 *  - 内存：解析结果按源 id 缓存，切分类来回翻不重复解挑战
 *
 * Cookie：这类网盘源的 ROM / 图片 / 视频直链多半也要带解出的 cookie 才回 200
 * （实测 186317 的 `.nes` 带 cookie 是 200、不带是挑战页）。所以下载资源时
 * 统一走 [downloadAsset]，先确保当前源的 cookie 已解出，再带上 `Cookie` 头下载，
 * 并对"下到 HTML 挑战页"的结果做一次失效重下。
 */
object PluginRepository {

    private const val TAG = "PluginRepo"
    private const val PREFS = "xbw_prefs"
    private const val KEY_SOURCES = "plugin_sources_v1"

    /** 被用户"删除"的内置源 id（内置源定义在代码里删不掉，只能记隐藏）。 */
    private const val KEY_HIDDEN_BUILTINS = "plugin_builtin_hidden_v1"
    private const val CACHE_MS = 24 * 3600_000L

    private val locks = ConcurrentHashMap<String, Mutex>()
    private fun lockFor(id: String): Mutex = locks.computeIfAbsent(id) { Mutex() }
    private val prefetchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** 并发容器：搜索会在**不持源锁**的情况下快照读取（加载协程持锁联网期间也要能读），
     *  普通 HashMap 并发读写会破坏内部结构。 */
    private val memCache = ConcurrentHashMap<String, List<GameItem>>()

    /** cookie 会话 jar：外层并发容器，内层也用并发容器 —— 同一源的探活/封面预取/下载
     *  可能在多个协程里同时往 jar 写 __test，普通 HashMap 会丢值甚至破坏桶结构。 */
    private val cookieJars = ConcurrentHashMap<String, MutableMap<String, String>>()
    private fun jarFor(id: String): MutableMap<String, String> =
        cookieJars.computeIfAbsent(id) { ConcurrentHashMap() }

    /** 目录引导源解析出的真实字节目录（src.id → 绝对目录 URL，带尾部 `/`） */
    private val resolvedDirs = ConcurrentHashMap<String, String>()

    /** PHP 目录浏览源 gamelist.xml 所在的站点目录（src.id → **原始编码**的
     *  `path=` 参数值，如 "nes"、"nes%2F01%B6%AF%D7%F7"，根目录是 ""）。
     *  保留原始字节不解码，拼 ROM 下载按钮 URL 时原样回填。 */
    private val resolvedXmlDir = ConcurrentHashMap<String, String>()

    /** classicgamezone 游戏页 → ROM 直链（懒解析后缓存，避免每次进游戏都抓页面） */
    private val cgzRomCache = ConcurrentHashMap<String, String>()

    /** Romspedia 游戏页 → ROM 直链（懒解析后缓存） */
    private val romspediaRomCache = ConcurrentHashMap<String, String>()

    // ---------- 源的管理 ----------

    fun sources(context: Context): List<PluginSource> {
        val hidden = hiddenBuiltins(context)
        // 内置源可被用户删除：删除只是记进隐藏集合，代码里的定义不动
        val builtin = PluginSource.builtinSources().filterNot { it.id in hidden }
        // 用户源按 id/url 与**可见**内置去重（隐藏的内置不参与，否则编辑后的
        // 用户副本会被原内置顶掉，改出来的名字就白改了）
        val user = PluginSource.parseList(
            prefs(context).getString(KEY_SOURCES, "") ?: ""
        ).filter { u -> builtin.none { it.id == u.id || it.listUrl == u.listUrl } }
        return builtin + user
    }

    /** 用户删掉的内置源 id 集合 */
    private fun hiddenBuiltins(context: Context): Set<String> {
        val raw = prefs(context).getString(KEY_HIDDEN_BUILTINS, "") ?: ""
        if (raw.isBlank()) return emptySet()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length())
                .mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
                .toSet()
        }.getOrDefault(emptySet())
    }

    /** 把内置源记入隐藏集合（等价于用户删除） */
    private fun hideBuiltin(context: Context, id: String) {
        val hidden = hiddenBuiltins(context) + id
        prefs(context).edit {
            putString(KEY_HIDDEN_BUILTINS, JSONArray(hidden.toList()).toString())
        }
        memCache.remove(id)
    }

    /** 条目 id 里的源 id（plug-<源id>-<短哈希>） */
    private fun sourceIdOf(itemId: String): String =
        itemId.removePrefix("plug-").substringBeforeLast('-')

    /** 按条目 id（plug-<源id>-…）反查所属源；找不到（源已删）返回 null */
    fun sourceById(context: Context, itemId: String): PluginSource? {
        val srcId = sourceIdOf(itemId)
        return sources(context).firstOrNull { it.id == srcId }
    }

    fun save(context: Context, list: List<PluginSource>) {
        prefs(context).edit {
            putString(KEY_SOURCES, PluginSource.toJsonList(list.filter { !it.builtin }))
        }
        memCache.keys.removeAll { id -> list.none { it.id == id } }
    }

    /** 新增或覆盖（按 id / url 去重），返回生效后的源列表 */
    fun upsert(context: Context, src: PluginSource): List<PluginSource> {
        // 改的正好是一个内置源：把原内置隐藏，改动另存为用户副本（内置定义改不了，
        // 不隐藏的话它会在 sources() 里把同 id/url 的用户副本去重掉）
        if (PluginSource.builtinSources().any { it.id == src.id }) hideBuiltin(context, src.id)
        val merged = sources(context).filterNot {
            it.id == src.id || it.listUrl == src.listUrl
        } + src
        save(context, merged)
        return merged
    }

    fun remove(context: Context, id: String) {
        val src = sources(context).firstOrNull { it.id == id } ?: return
        if (src.builtin) {
            // 内置源删不掉：记进隐藏集合即可
            hideBuiltin(context, id)
        } else {
            save(context, sources(context).filterNot { it.id == id })
        }
    }

    // ---------- 加载 ----------

    /**
     * 某个源的全部条目；失败时回落到磁盘缓存，都拿不到就抛。
     * XML 方式和目录引导方式在这里分叉，外部无感知。
     *
     * @param force true = **每次都要最新**：跳过内存缓存与磁盘的 24h 缓存，直接联网重下；
     *              只有联网失败时才回落到磁盘缓存兜底（离线仍能出列表）。
     */
    suspend fun load(context: Context, src: PluginSource, force: Boolean = false): List<GameItem> =
        lockFor(src.id).withLock {
            if (!force) memCache[src.id]?.let { return@withLock it } else memCache.remove(src.id)
            val app = context.applicationContext
            val items = if (src.kind == PluginSource.KIND_ROMSPEDIA) {
                loadRomspedia(app, src, force)
            } else if (src.kind == PluginSource.KIND_CGZ) {
                loadCgz(app, src, force)
            } else if (src.dirBootstrap) {
                try {
                    loadDir(app, src)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Log.w(TAG, "dir bootstrap ${src.id} failed: ${e.message}")
                    loadDirFromCache(app, src)
                }
            } else {
                val xml = try {
                    readXml(app, src, force)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Log.w(TAG, "fetch ${src.id} failed: ${e.message}")
                    readCache(app, src.listUrl)
                }
                withContext(Dispatchers.Default) { parse(src, xml) }
            }
            if (items.isNotEmpty()) {
                memCache[src.id] = items
            } else {
                throw IllegalStateException("第三方源没有返回任何条目")
            }
            items
        }

    /**
     * 目录引导：抓 `game/` 索引 → 按 [PluginSource.dirMatch] 找到目标子目录
     * （href 自带服务器真实字节）→ 抓它自己的索引 → 有 gamelist.xml 就用 XML
     * 出名字+封面、下载 base 用真实字节目录；没有就按文件行直接出条目。
     */
    private suspend fun loadDir(context: Context, src: PluginSource): List<GameItem> {
        val jar = jarFor(src.id)
        val root = src.effectiveListUrl.trimEnd('/') + "/"
        val rootHtml = AesChallenge.fetch(root, jar)
        val rootEntries = withContext(Dispatchers.Default) { DirectoryIndexParser.parse(rootHtml, root) }
        Log.i(TAG, "dir ${src.id}: root html=${rootHtml.length}B parsed=${rootEntries.size} dirs=" +
            rootEntries.filter { it.isDir }.joinToString(",") { it.name })
        val resolved = if (src.dirMatch.isNotBlank()) {
            rootEntries.firstOrNull { it.isDir && it.name.contains(src.dirMatch, ignoreCase = true) }?.url
                ?: rootEntries.firstOrNull { it.isDir && it.url.contains(src.dirMatch, ignoreCase = true) }?.url
                ?: run {
                    Log.w(TAG, "dir ${src.id}: dirMatch '${src.dirMatch}' matched nothing (${rootEntries.size} entries), fall back to baseDir")
                    src.baseDir
                }
        } else src.baseDir
        val dirBase = resolved.trimEnd('/') + "/"
        val dirHtml = AesChallenge.fetch(dirBase, jar)
        val dirEntries = withContext(Dispatchers.Default) { DirectoryIndexParser.parse(dirHtml, dirBase) }
        val xmlEntry = dirEntries.firstOrNull {
            it.name.equals("gamelist.xml", ignoreCase = true) ||
                it.url.endsWith("gamelist.xml", ignoreCase = true)
        }
        Log.i(TAG, "dir ${src.id}: base=$dirBase listing=${dirEntries.size} xml=${xmlEntry?.url}")
        val items: List<GameItem>
        if (xmlEntry != null) {
            val xml = try {
                AesChallenge.fetch(xmlEntry.url, jar)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "gamelist fetch failed ${src.id}: ${e.message}")
                readCache(context, src.listUrl)
            }
            if (xml.isBlank()) {
                items = fileEntriesToItems(src, dirEntries, dirBase)
            } else {
                writeCache(context, src.listUrl, xml)
                items = withContext(Dispatchers.Default) { parse(src, xml, dirBase) }
            }
        } else {
            items = fileEntriesToItems(src, dirEntries, dirBase)
        }
        resolvedDirs[src.id] = dirBase
        return items
    }

    /** 目录引导源的离线兜底：磁盘缓存里只有最终内容（XML），按它解析 */
    private suspend fun loadDirFromCache(context: Context, src: PluginSource): List<GameItem> {
        val xml = readCache(context, src.listUrl)
        return if (xml.isBlank()) emptyList() else withContext(Dispatchers.Default) { parse(src, xml, src.baseDir) }
    }

    // ---------- classicgamezone（PS 系列） ----------

    data class CgzPage(
        val items: List<GameItem>,
        val page: Int,
        val totalPages: Int,
        val total: Int
    )

    /**
     * classicgamezone 列表页：JSON-LD 的 CollectionPage.hasPart.ItemList 里带
     * 每页 18 个 VideoGame（name/image/url/year/genre）。站点分页慢且偶发超时，
     * 所以按页懒加载 + 每页独立磁盘缓存，大厅翻到哪页抓哪页。
     */
    suspend fun loadCgzPage(
        context: Context,
        src: PluginSource,
        page: Int,
        force: Boolean = false
    ): CgzPage {
        val pageUrl = if (page <= 1) src.listUrl else cgzPageUrl(src.listUrl, page)
        if (!force) readCgzPageCache(context, pageUrl)?.let { return it }
        Log.i(TAG, "cgz ${src.id}: fetching page=$page $pageUrl")
        val html = fetchCgzPage(pageUrl)
            ?: throw IllegalStateException("classicgamezone 第 $page 页抓取失败")
        val parsed = parseCgzPage(src, html)
        if (parsed.items.isEmpty()) throw IllegalStateException("classicgamezone 第 $page 页解析为空")
        val result = CgzPage(
            items = parsed.items,
            page = page,
            totalPages = parsed.totalPages.coerceAtLeast(page),
            total = parsed.total
        )
        writeCgzPageCache(context, pageUrl, result)
        Log.i(TAG, "cgz ${src.id}: page=$page html=${html.length}B items=${result.items.size} total=${result.total} pages=${result.totalPages}")
        return result
    }

    /** 探活/兼容旧调用：只取第一页，避免一次抓 17 页把探活拖死 */
    private suspend fun loadCgz(context: Context, src: PluginSource, force: Boolean): List<GameItem> =
        loadCgzPage(context, src, 1, force).items

    private suspend fun readCgzPageCache(context: Context, pageUrl: String): CgzPage? {
        val f = cacheFile(context, pageUrl)
        if (!f.isFile || System.currentTimeMillis() - f.lastModified() >= CACHE_MS) return null
        val raw = withContext(Dispatchers.IO) { runCatching { f.readText() }.getOrNull() } ?: return null
        if (raw.isBlank()) return null
        return runCatching {
            val obj = JSONObject(raw)
            val arr = obj.optJSONArray("items") ?: return@runCatching null
            val items = parseCgzItems(arr)
            if (items.isEmpty()) return@runCatching null
            CgzPage(
                items = items,
                page = obj.optInt("page", 1),
                totalPages = obj.optInt("totalPages", 1).coerceAtLeast(1),
                total = obj.optInt("total", 0)
            )
        }.getOrNull()
    }

    private suspend fun writeCgzPageCache(context: Context, pageUrl: String, page: CgzPage) {
        val arr = JSONArray()
        page.items.forEach { item ->
            arr.put(JSONObject().apply {
                put("id", item.id)
                put("name", item.name)
                put("coverUrl", item.coverUrl ?: "")
                put("playUrl", item.playUrl)
                put("tags", JSONArray(item.tags))
                put("platformKey", item.platformKey)
            })
        }
        val obj = JSONObject().apply {
            put("page", page.page)
            put("totalPages", page.totalPages)
            put("total", page.total)
            put("items", arr)
        }
        writeCache(context, pageUrl, obj.toString())
    }

    private fun parseCgzItems(arr: JSONArray): List<GameItem> =
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val url = o.optString("playUrl").trim()
            if (url.isEmpty()) return@mapNotNull null
            val tagsArr = o.optJSONArray("tags")
            val tags = if (tagsArr != null) (0 until tagsArr.length()).map { tagsArr.optString(it) } else emptyList()
            GameItem(
                id = o.optString("id"),
                name = o.optString("name"),
                coverUrl = o.optString("coverUrl").takeIf { it.isNotBlank() },
                playUrl = url,
                tags = tags,
                source = GameItem.SOURCE_PLUGIN,
                platformKey = o.optString("platformKey"),
            )
        }

    private suspend fun fetchCgzPage(url: String): String? {
        repeat(3) { attempt ->
            val res = runSuspendCatching {
                HttpFetcher.fetchText(
                    url,
                    headers = mapOf(
                        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                        "Accept-Language" to "zh-CN,zh;q=0.9,en;q=0.8",
                        "Referer" to "https://classicgamezone.com/zh-cn/ps-games"
                    ),
                    readTimeoutSec = 45
                )
            }
            val html = res.getOrNull()
            if (!html.isNullOrBlank()) return html
            Log.w(TAG, "cgz fetch failed ($url) attempt=$attempt: ${res.exceptionOrNull()?.message ?: "empty"}")
            if (attempt < 2) kotlinx.coroutines.delay(1000L * (attempt + 1))
        }
        return null
    }

    private fun cgzPageUrl(base: String, page: Int): String =
        base + (if (base.contains('?')) "&" else "?") + "page=$page"

    private data class CgzParsed(
        val items: List<GameItem>,
        val total: Int,
        val totalPages: Int
    )

    private fun parseCgzPage(src: PluginSource, html: String): CgzParsed {
        val scripts = Regex(
            """<script[^>]*type="application/ld\+json"[^>]*>(.*?)</script>""",
            RegexOption.DOT_MATCHES_ALL
        ).findAll(html)
        for (m in scripts) {
            val root = runCatching { JSONObject(m.groupValues[1].trim()) }.getOrNull() ?: continue
            val list = root.optJSONObject("hasPart")?.optJSONArray("itemListElement") ?: continue
            val total = root.optJSONObject("mainEntity")?.optInt("numberOfGames", 0) ?: 0
            val items = ArrayList<GameItem>()
            for (i in 0 until list.length()) {
                val item = list.optJSONObject(i)?.optJSONObject("item") ?: continue
                val url = item.optString("url").trim()
                if (url.isEmpty()) continue
                val name = item.optString("name").trim().ifEmpty { url.substringAfterLast('/') }
                val image = item.optString("image").trim().takeIf { it.isNotEmpty() }
                val year = item.optString("datePublished").trim()
                val genre = item.optString("genre").trim()
                val tags = buildList {
                    add(src.category.title.substringBefore(" /").trim())
                    if (genre.isNotEmpty()) add(genre)
                    if (year.isNotEmpty()) add(year)
                }
                items += GameItem(
                    id = src.idPrefix + uuid12(url),
                    name = name,
                    coverUrl = image,
                    playUrl = url,
                    tags = tags,
                    source = GameItem.SOURCE_PLUGIN,
                    rawPath = "",
                    rawCover = "",
                    platformKey = src.platform,
                )
            }
            if (items.isNotEmpty()) {
                val totalPages = Regex("""totalPages\\?"\s*:\s*(\d+)""")
                    .find(html)?.groupValues?.get(1)?.toIntOrNull()
                    ?: Regex("""gamesPerPage\\?"\s*:\s*(\d+)""")
                        .find(html)?.groupValues?.get(1)?.toIntOrNull()
                        ?.let { if (total > 0) (total + it - 1) / it else 1 }
                    ?: if (total > 0) (total + items.size - 1) / items.size else 1
                return CgzParsed(items, total, totalPages.coerceAtLeast(1))
            }
        }
        return CgzParsed(emptyList(), 0, 1)
    }

    // ---------- Romspedia（PS 系列） ----------

    /**
     * Romspedia PS1 列表：每页 50 条，共 7 页（336 款）。页面是静态 HTML，
     * 卡片里直接有标题/封面/详情页链接；并发抓 8 页后按 URL 去重（第 8 页会重复第 7 页）。
     */
    private suspend fun loadRomspedia(context: Context, src: PluginSource, force: Boolean): List<GameItem> {
        if (!force) readRomspediaCache(context, src)?.let { return it }
        Log.i(TAG, "romspedia ${src.id}: fetching ${src.listUrl}")
        val pages = (1..8).chunked(4).flatMap { chunk ->
            coroutineScope {
                chunk.map { page ->
                    async(Dispatchers.IO) {
                        val url = if (page == 1) src.listUrl else "${src.listUrl.trimEnd('/')}/page/$page"
                        val html = fetchRomspediaPage(url) ?: return@async emptyList()
                        parseRomspediaPage(src, html)
                    }
                }.awaitAll()
            }
        }
        val all = LinkedHashMap<String, GameItem>()
        pages.flatten().forEach { all.putIfAbsent(it.playUrl, it) }
        val result = all.values.toList()
        if (result.isEmpty()) throw IllegalStateException("romspedia 列表解析为空")
        writeRomspediaCache(context, src, result)
        Log.i(TAG, "romspedia ${src.id}: items=${result.size}")
        return result
    }

    private suspend fun readRomspediaCache(context: Context, src: PluginSource): List<GameItem>? {
        val f = cacheFile(context, src.listUrl)
        if (!f.isFile || System.currentTimeMillis() - f.lastModified() >= CACHE_MS) return null
        val raw = withContext(Dispatchers.IO) { runCatching { f.readText() }.getOrNull() } ?: return null
        if (raw.isBlank()) return null
        return runCatching { parseCgzItems(JSONArray(raw)) }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    private suspend fun writeRomspediaCache(context: Context, src: PluginSource, items: List<GameItem>) {
        val arr = JSONArray()
        items.forEach { arr.put(itemToJson(it)) }
        writeCache(context, src.listUrl, arr.toString())
    }

    private fun itemToJson(item: GameItem): JSONObject = JSONObject().apply {
        put("id", item.id)
        put("name", item.name)
        put("coverUrl", item.coverUrl ?: "")
        put("playUrl", item.playUrl)
        put("tags", JSONArray(item.tags))
        put("platformKey", item.platformKey)
    }

    private suspend fun fetchRomspediaPage(url: String): String? {
        repeat(2) { attempt ->
            val res = runSuspendCatching {
                HttpFetcher.fetchText(
                    url,
                    headers = mapOf(
                        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                        "Accept-Language" to "zh-CN,zh;q=0.9,en;q=0.8",
                        "Referer" to "https://www.romspedia.com/"
                    ),
                    readTimeoutSec = 30
                )
            }
            val html = res.getOrNull()
            if (!html.isNullOrBlank()) return html
            Log.w(TAG, "romspedia fetch failed ($url) attempt=$attempt: ${res.exceptionOrNull()?.message ?: "empty"}")
            if (attempt == 0) kotlinx.coroutines.delay(800)
        }
        return null
    }

    private fun parseRomspediaPage(src: PluginSource, html: String): List<GameItem> {
        val clean = html.replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
        val blocks = clean.split(Regex("""<div class="single-rom">""")).drop(1)
        val out = ArrayList<GameItem>()
        for (b in blocks) {
            val href = Regex("""href="(/roms/playstation-1/[^"]+)"""").find(b)?.groupValues?.get(1) ?: continue
            val name = Regex("""<h2 class="roms-title">(.*?)</h2>""", RegexOption.DOT_MATCHES_ALL)
                .find(b)?.groupValues?.get(1)?.let { unescapeHtml(it).trim() } ?: continue
            val img = Regex("""<img[^>]+src="([^"]+)"""").find(b)?.groupValues?.get(1)?.trim()
            val url = "https://www.romspedia.com$href"
            val tags = buildList {
                add(src.category.title.substringBefore(" /").trim())
                Regex("""<a href="/games/[^"]+"[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL).findAll(b).forEach { m ->
                    val t = unescapeHtml(m.groupValues[1]).trim()
                    if (t.isNotEmpty()) add(t)
                }
            }
            out += GameItem(
                id = src.idPrefix + uuid12(url),
                name = name,
                coverUrl = img,
                playUrl = url,
                tags = tags,
                source = GameItem.SOURCE_PLUGIN,
                rawPath = "",
                rawCover = "",
                platformKey = src.platform,
            )
        }
        return out
    }

    private fun unescapeHtml(s: String): String = s
        .replace("&amp;", "&")
        .replace("&#039;", "'")
        .replace("&#39;", "'")
        .replace("&quot;", "\"")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&nbsp;", " ")

    /**
     * 解析条目真正的 ROM 直链。classicgamezone 列表页不带 romUrl，游戏页的
     * Next.js flight 数据里才有；Romspedia 的直链在下载页里。都懒解析并缓存。
     */
    suspend fun resolveRomCandidates(src: PluginSource, item: GameItem): List<String> {
        if (src.kind == PluginSource.KIND_ROMSPEDIA) {
            val rom = romspediaRomUrl(item.playUrl) ?: return emptyList()
            return listOf(rom)
        }
        if (src.kind != PluginSource.KIND_CGZ) return romCandidates(src, item)
        val rom = cgzRomUrl(item.playUrl) ?: return emptyList()
        return listOf(rom)
    }

    private suspend fun romspediaRomUrl(gamePageUrl: String): String? {
        romspediaRomCache[gamePageUrl]?.let { return it }
        val dlPage = gamePageUrl.trimEnd('/') + "/download?speed=fast"
        val html = fetchRomspediaPage(dlPage) ?: return null
        val m = Regex("""https://downloads\.romspedia\.com/[^"'\s<]+""").find(html) ?: return null
        val url = unescapeHtml(m.value).trim()
        if (url.isEmpty()) return null
        romspediaRomCache[gamePageUrl] = url
        return url
    }

    private suspend fun cgzRomUrl(pageUrl: String): String? {
        cgzRomCache[pageUrl]?.let { return it }
        val html = fetchCgzPage(pageUrl) ?: return null
        val i = html.indexOf("romUrl")
        if (i < 0) return null
        val colon = html.indexOf(':', i)
        if (colon < 0) return null
        var j = colon + 1
        while (j < html.length && (html[j] == '\\' || html[j] == ' ' || html[j] == '"')) j++
        val start = j
        while (j < html.length && html[j] != '"' && html[j] != '\\') j++
        val raw = html.substring(start, j).trim().replace("\\/", "/")
        if (raw.isEmpty()) return null
        val abs = if (raw.startsWith("http://") || raw.startsWith("https://")) raw
        else if (raw.startsWith("/")) "https://classicgamezone.com$raw"
        else "https://classicgamezone.com/$raw"
        // 站点把 /games/roms/ps/ 映射到独立 CDN；其余路径留在主站
        val mapped = if (abs.startsWith("https://classicgamezone.com/games/roms/ps/")) {
            "https://roms.classicgamezone.com/ps/" +
                abs.removePrefix("https://classicgamezone.com/games/roms/ps/")
        } else abs
        cgzRomCache[pageUrl] = mapped
        return mapped
    }

    /** 把目录索引里的**文件行**直接变成条目（纯目录站、或没有 gamelist.xml 时） */
    private fun fileEntriesToItems(
        src: PluginSource,
        entries: List<DirectoryIndexParser.Entry>,
        base: String
    ): List<GameItem> {
        val out = ArrayList<GameItem>()
        val cat = src.category
        val platformKey = src.platform
        for (e in entries) {
            if (e.isDir) continue
            val rel = e.url.removePrefix(base.trimEnd('/') + "/")
            if (rel.isBlank()) continue
            val stem = e.name.substringBeforeLast('.').trim()
            out += GameItem(
                id = src.idPrefix + uuid12(rel),
                name = stem.ifEmpty { e.name.trim() },
                coverUrl = null,
                playUrl = e.url,
                tags = listOf(if (cat.playable) cat.title else src.title),
                source = GameItem.SOURCE_PLUGIN,
                rawPath = rel,
                rawCover = "",
                platformKey = platformKey,
            )
        }
        return out
    }

    /** 全部第三方源的所有条目合并去重（搜索用） */
    suspend fun loadAll(context: Context): List<GameItem> =
        loadMany(context, sources(context))

    /** 指定一批源的所有条目合并去重（大厅分类 / 搜索用）；限并发 3，避免慢源串行拖住 */
    suspend fun loadMany(context: Context, list: List<PluginSource>): List<GameItem> {
        if (list.isEmpty()) return emptyList()
        val app = context.applicationContext
        val all = mutableListOf<GameItem>()
        val seen = HashSet<String>()
        val results = list.chunked(3).flatMap { chunk ->
            coroutineScope {
                chunk.map { src ->
                    async(Dispatchers.IO) {
                        runSuspendCatching { load(app, src) }.getOrElse {
                            Log.w(TAG, "source ${src.id} skipped: ${it.message}")
                            emptyList()
                        }
                    }
                }.awaitAll()
            }
        }
        results.forEach { items -> items.forEach { if (seen.add(it.id)) all += it } }
        return all
    }

    /**
     * 搜索语料：内存缓存 + 磁盘缓存里的**全部**源条目，**不联网**。
     *
     * 插件源就是一份 gamelist.xml（几千条），直接在内存里线性扫，成本可忽略，
     * 所以搜索不需要官方站那种拼音索引库 —— 任何当前或未来的插件，只要大厅加载过
     * （写进内存/磁盘缓存）就自动可搜。站点把拼音首字母塞在 `<name>` 里
     * （`[mfzdyh]`），[parse] 已把它变成 `拼音:xxx` 标签，因此中文和首字母都能命中。
     */
    suspend fun searchCorpus(context: Context): List<GameItem> = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val out = ArrayList<GameItem>()
        val seen = HashSet<String>()
        for (src in sources(app)) {
            val items = memCache[src.id] ?: readCachedItems(app, src)
            items.forEach { if (seen.add(it.id)) out += it }
        }
        out
    }

    /** 磁盘缓存里的源条目（与 [readCache] 同一份文件）；解析后回填 memCache，避免每次搜索重读 */
    private fun readCachedItems(context: Context, src: PluginSource): List<GameItem> {
        val f = cacheFile(context, src.listUrl)
        if (!f.isFile || f.length() == 0L) return emptyList()
        val items = runCatching { parse(src, f.readText(), src.baseDir) }.getOrDefault(emptyList())
        if (items.isNotEmpty()) memCache[src.id] = items
        return items
    }

    /**
     * 后台补拉：把既不在内存、也没有磁盘缓存的源联网加载一遍。
     * @return 是否真的加载了新源（调用方据此决定要不要重跑一次搜索）
     */
    suspend fun warmSources(context: Context): Boolean {
        val app = context.applicationContext
        val pending = sources(app).filter { src ->
            !memCache.containsKey(src.id) &&
                cacheFile(app, src.listUrl).let { !it.isFile || it.length() == 0L }
        }
        val results = pending.chunked(3).flatMap { chunk ->
            coroutineScope {
                chunk.map { src ->
                    async(Dispatchers.IO) {
                        runSuspendCatching { load(app, src) }.also { r ->
                            if (r.isFailure) {
                                Log.w(TAG, "warm ${src.id} failed: ${r.exceptionOrNull()?.message}")
                            }
                        }
                    }
                }.awaitAll()
            }
        }
        val loaded = results.count { it.isSuccess }
        val failed = results.count { it.isFailure }
        Log.i(TAG, "warmSources: loaded=$loaded failed=$failed")
        return loaded > 0
    }

    internal fun parse(src: PluginSource, xml: String, effectiveBase: String? = null): List<GameItem> {
        val entries = GamelistParser.parse(xml)
        // 目录引导源下载/封面的基准目录必须是服务器给的真实字节目录；
        // XML 源用 [PluginSource.baseDir]（清单所在目录）。
        val base = effectiveBase ?: src.baseDir
        val cat = src.category
        val platformKey = src.platform
        return entries.mapNotNull { e ->
            // 「合并清单」过滤（filterByPlatform，如 186317 的 game/gamelist.xml）：
            // 扩展名能判出另一平台的条目直接丢（街机视口里的 .nes FC ROM 不混进来）。
            // 独立清单不过滤 —— FC 里 zip/7z 打包的 ROM 不能被扩展名误导成街机。
            // 注意：这只影响"留哪些条目"，条目的运行核心始终是用户在编辑页选的那个。
            if (src.filterByPlatform && src.playable) {
                val file = e.path.substringAfterLast('/').substringBefore('?')
                val ext = UsbScanner.platformOf(file)
                if (ext != null && ext != platformKey) return@mapNotNull null
            }
            val (title, _) = GamelistParser.splitName(
                e.sortname.ifEmpty { e.name }
            )
            // 拼音首字母站点塞在 <name> 的 [xxx] 里，而 <sortname> 常常**不带**这个标记
            // （例："S-三国志 II（…）[sgzsjb]" vs sortname "S-三国志 II（…）"）。
            // 标题优先用 sortname，首字母必须从 <name> 取，否则搜 sgz 永远不中。
            val initials = GamelistParser.initialsOf(e.name)
                .ifEmpty { GamelistParser.initialsOf(e.sortname) }
            val genre = GamelistParser.genreOf(e.path)
            val tags = listOfNotNull(
                genre.ifEmpty { null },
                if (cat.playable) cat.title else src.title
            ) + listOfNotNull(initials.takeIf { it.isNotEmpty() }?.let { "拼音:$it" })
            GameItem(
                // UUID 自带连字符，必须先剥掉再取短哈希，否则 sourceById 按
                // "plug-<源id>-<hash>" 反解析时会把哈希里的 '-' 误当作分隔符
                id = src.idPrefix + uuid12(e.path),
                name = title.ifEmpty { e.path.substringAfterLast('/') },
                coverUrl = joinBase(src.coverBase.ifBlank { base }, e.image),
                playUrl = joinBase(src.romBase.ifBlank { base }, e.path).orEmpty(),
                tags = tags,
                source = GameItem.SOURCE_PLUGIN,
                // 视频：优先 romBase（同盘），再 coverBase，最后基准目录
                videoUrl = e.video.ifBlank { null }
                    ?.let { joinBase((src.romBase.ifBlank { src.coverBase }).ifBlank { base }, it) },
                // 原始相对路径：下载时按百分比编码（GBK 站再补一条 GBK 编码候选）
                rawPath = e.path,
                rawCover = e.image,
                platformKey = platformKey,
            )
        }
    }

    private fun uuid12(bytesOf: String): String =
        java.util.UUID.nameUUIDFromBytes(bytesOf.toByteArray())
            .toString().replace("-", "").take(12)

    /** 相对路径拼 base；base 为空就返回 null（没有可解析的直链）。
     *  [rel] 本身是绝对 http(s) 地址（xml 直接给 ROM/图片/视频直链）时原样返回，
     *  不去拼 base、也不编码。 */
    private fun joinBase(base: String, rel: String): String? {
        if (rel.isBlank()) return null
        if (rel.startsWith("http://") || rel.startsWith("https://")) return rel.trim()
        if (base.isBlank()) return null
        val encoded = rel.removePrefix("./").split('/').joinToString("/") {
            URLEncoder.encode(it, "UTF-8").replace("+", "%20")
        }
        return base.trimEnd('/') + "/" + encoded
    }

    // ---------- 下载候选地址 ----------

    /**
     * 按顺序给出一条条候选 ROM 直链，下载时逐个试到"拿到真文件"为止：
     *  - PHP 目录浏览站（[PluginSource.phpDir]，186317 的 22web/xo.je）：
     *      1. index.php "下载按钮"地址（?path=<GBK目录>&download=<GBK文件名>），
     *         站点只保证这条路能下载；
     *      2. GBK 编码直链（站点磁盘名是 GBK 字节，实测多数文件也放行）；
     *      3. 通用直链（[GameItem.playUrl]，UTF-8 编码，兜底）。
     *  - 目录引导（[PluginSource.dirBootstrap]，如街机源）：
     *      基准 = 服务器 href 解析出的真实字节目录；直链 = 基准 + 相对路径。
     *  - XML 方式：
     *      [PluginSource.gbkUris] 的站（186317：磁盘名是 GBK 保留字节）：
     *        1. 按 GBK 百分号编码的直链（实测可用）；
     *        2. 通用直链（[GameItem.playUrl]，UTF-8 编码，GBK 盘上是 404 兜底）。
     *      其它源就一个通用直链。
     * 已去掉 down.php 网关 —— 站点把 `/game/down.php` 改成了目录 `/game/`，
     * 下载统一走目录直链。去重去空。
     */
    fun romCandidates(src: PluginSource, item: GameItem): List<String> {
        if (item.rawPath.isBlank()) {
            return listOfNotNull(item.playUrl.takeIf { it.isNotBlank() })
        }
        val out = LinkedHashSet<String>()
        if (src.phpDir) {
            phpButtonUrl(src, item.rawPath)?.let { out += it }
        } else {
            val base = if (src.dirBootstrap) resolvedDirs[src.id] ?: src.baseDir else src.baseDir
            val direct = if (src.gbkUris) encodeGbkPath(base, item.rawPath)
                else joinBase(base, item.rawPath)
            direct?.let { out += it }
        }
        item.playUrl.takeIf { it.isNotBlank() }?.let { out += it }
        return out.toList()
    }

    /** 相对路径 → 按 GBK 逐段百分号编码的绝对 URL（本机 GBK 磁盘名的站专用）。
     *  [rel] 是绝对 http(s) 地址时原样返回（xml 直链不需要编码）。 */
    private fun encodeGbkPath(base: String, rel: String): String? = runCatching {
        val t = rel.trim()
        if (t.startsWith("http://") || t.startsWith("https://")) return t
        val gbk = java.nio.charset.Charset.forName("GBK")
        val encoded = rel.trim().removePrefix("./").trimStart('/').split('/').joinToString("/") { seg ->
            val hex = StringBuilder()
            for (b in seg.toByteArray(gbk)) {
                hex.append('%').append(HEX[(b.toInt() ushr 4) and 0xF])
                    .append(HEX[b.toInt() and 0xF])
            }
            hex.toString()
        }
        base.trimEnd('/') + "/" + encoded
    }.getOrNull()

    private val HEX = "0123456789ABCDEF"

    // ---------- cookie 与资源下载 ----------

    /**
     * 确保源 cookie 已解出并返回它（`__test=<hex>` 头值）；没有就现场解一次。
     * 解完存在会话级 jar 里，同一个源的所有资源请求复用。
     */
    suspend fun cookieFor(src: PluginSource): String? {
        if (src.kind == PluginSource.KIND_CGZ) return null
        val jar = jarFor(src.id)
        jar[AesChallenge.COOKIE]?.let { return it }
        runSuspendCatching {
            AesChallenge.fetch(src.effectiveListUrl, jar)
        }.onFailure { Log.w(TAG, "cookie solve failed for ${src.id}: ${it.message}") }
        // 清单（尤其 http 直链 xml）经常免挑战，ROM/zip 仍要 __test。
        // 对源目录发一次探活，逼出挑战页并写入 jar；探活 404 也没关系。
        if (jar[AesChallenge.COOKIE] == null) {
            val probe = src.baseDir.trimEnd('/') + "/.xbw_cookie"
            runSuspendCatching {
                AesChallenge.fetch(probe, jar)
            }.onFailure { Log.w(TAG, "cookie probe failed for ${src.id}: ${it.message}") }
        }
        return jar[AesChallenge.COOKIE]
    }

    private fun cookieHeader(jar: MutableMap<String, String>?): Map<String, String> =
        jar?.get(AesChallenge.COOKIE)?.let { mapOf("Cookie" to "${AesChallenge.COOKIE}=$it") } ?: emptyMap()

    /**
     * 带 cookie 下载资源（ROM / 视频 / 封面），失败原因一目了然：
     *  - 服务端下回 HTML 挑战页 → 判定"没带对 cookie"，解一次再下
     *  - 404 / 网络错 → 直接抛，调用方转成用户可见的提示
     */
    suspend fun downloadAsset(src: PluginSource, url: String, dest: File) {
        var jar = cookieJars[src.id]
        if (jar?.get(AesChallenge.COOKIE) == null) {
            cookieFor(src)
            jar = cookieJars[src.id]
        }
        val destForAttempt = dest
        try {
            HttpFetcher.downloadToFile(url, destForAttempt, headers = cookieHeader(jar))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // 可能 cookie 过期/被换：重新解一次再试，再不行就把原错误抛出去
            jar?.clear()
            cookieJars.remove(src.id)
            val fresh = cookieFor(src)
            val headers = fresh?.let { mapOf("Cookie" to "${AesChallenge.COOKIE}=$it") } ?: emptyMap()
            HttpFetcher.downloadToFile(url, destForAttempt, headers = headers)
        }
        if (looksLikeHtml(destForAttempt)) {
            val html = runCatching { destForAttempt.readText(Charsets.UTF_8) }.getOrNull().orEmpty()
            val solved = if (AesChallenge.isChallenge(html)) AesChallenge.solve(html) else null
            destForAttempt.delete()
            if (solved != null) {
                jarFor(src.id)[AesChallenge.COOKIE] = solved
                HttpFetcher.downloadToFile(
                    url, dest,
                    headers = mapOf("Cookie" to "${AesChallenge.COOKIE}=$solved")
                )
                if (!looksLikeHtml(dest)) return
                dest.delete()
            }
            throw IllegalArgumentException("$url 返回的不是文件（可能是挑战页/登录页）")
        }
    }

    private fun looksLikeHtml(f: File): Boolean {
        if (!f.isFile || f.length() == 0L) return true
        if (f.length() >= 64_000) return false
        val head = f.inputStream().use { ins ->
            val buf = ByteArray(128)
            val n = ins.read(buf)
            String(buf, 0, n.coerceAtLeast(0), Charsets.UTF_8)
        }
        return head.trimStart().startsWith("<") &&
                (head.contains("<html", true) || head.contains("toNumbers") || head.contains("<!doctype", true))
    }

    // ---------- 封面预取 ----------

    /** 封面下载归属目录（按源分开，避免两个源同一文件名互相顶掉） */
    private fun coverDir(context: Context, srcId: String): File =
        File(context.applicationContext.cacheDir, "plugins-covers/$srcId").apply { mkdirs() }

    /** 只挂已经落盘的封面（不联网），用于列表先出、封面后台补 */
    fun cachedCovers(context: Context, items: List<GameItem>): List<GameItem> {
        if (items.isEmpty()) return items
        val app = context.applicationContext
        val byId = sources(app).associateBy { it.id }
        return items.map { item ->
            val src = byId[sourceIdOf(item.id)] ?: return@map item
            val url = coverCandidateUrl(src, item) ?: return@map item
            val dest = File(coverDir(app, src.id), PluginSource.deriveId(url) + ".img")
            if (dest.isFile && dest.length() > 100) item.copy(coverUrl = dest.absolutePath) else item
        }
    }

    /** 后台预取封面，完成后回调最新列表；不阻塞列表首屏 */
    fun prefetchCoversAsync(
        context: Context,
        items: List<GameItem>,
        onDone: (List<GameItem>) -> Unit
    ): Job = prefetchScope.launch {
        val updated = runCatching { prefetchCovers(context, items) }.getOrElse { items }
        onDone(updated)
    }

    /**
     * 把一页条目的封面预取到本地，返回 coverUrl=本地路径 的副本。
     *
     * 这些封面也挂在同一个 GBK 网盘上：裸 UTF-8 URL 会 404、不带 cookie 会回挑战页，
     * Glide 无法带自定义头，所以列表页切片后由这里主动下载落盘，Glide 只读本地文件。
     *
     * 失败策略：**单次尝试、失败就跳过**（保持原有远程 URL → Glide 落到占位图），
     * 不走 [downloadAsset] 的 6 次重试——一页 18 张里有一两张坏图不该拖慢整页。
     *
     * @param items 通常是一整页（18 条）；内部按源分组，cookie 每源只解一次
     */
    suspend fun prefetchCovers(context: Context, items: List<GameItem>): List<GameItem> {
        if (items.isEmpty()) return items
        val app = context.applicationContext
        val result = items.toMutableList()
        // 每个源先确认 cookie（一次），再并发下这源的封面；源列表只解析一次
        val byId = sources(app).associateBy { it.id }
        val grouped = items.mapIndexedNotNull { idx, item ->
            byId[sourceIdOf(item.id)]?.let { src -> Triple(idx, item, src) }
        }.groupBy { it.third }
        for ((src, group) in grouped) {
            val srcId = src.id
            val jar = jarFor(srcId)
            if (src.kind != PluginSource.KIND_CGZ && jar[AesChallenge.COOKIE] == null) runSuspendCatching {
                AesChallenge.fetch(src.effectiveListUrl, jar)
            }.onFailure { Log.w(TAG, "cover cookie solve failed $srcId: ${it.message}") }
            val cookie = jar[AesChallenge.COOKIE]
            val headers = cookie?.let { mapOf("Cookie" to "${AesChallenge.COOKIE}=$it") } ?: emptyMap()

            // 并发下载，但各协程只产出 (索引, 本地路径)，全部 join 后再单线程写回 result。
            // 原先在 IO 协程里直接 result[i]=…，是对同一个 ArrayList 的并发写，存在竞态。
            val updates = coroutineScope {
                group.map { (idx, item, _) ->
                    async(Dispatchers.IO) {
                        val url = coverCandidateUrl(src, item) ?: return@async null
                        prefetchOne(app, srcId, url, headers)?.let { local -> idx to local.absolutePath }
                    }
                }.mapNotNull { it.await() }
            }
            updates.forEach { (i, path) -> result[i] = result[i].copy(coverUrl = path) }
        }
        Log.i(TAG, "prefetched covers for ${items.size} items")
        return result
    }

    /** 封面下载地址：PHP 目录站优先"下载按钮"地址；GBK 站优先按 GBK 编码原始
     *  相对路径；其它源用解析出的 URL */
    private fun coverCandidateUrl(src: PluginSource, item: GameItem): String? {
        if (src.phpDir && item.rawCover.isNotBlank()) {
            phpButtonUrl(src, item.rawCover)?.let { return it }
        }
        val base = if (src.dirBootstrap) resolvedDirs[src.id] ?: src.baseDir else src.baseDir
        if (item.rawCover.isNotBlank()) {
            if (src.gbkUris) encodeGbkPath(base, item.rawCover)?.let { return it }
            joinBase(base, item.rawCover)?.let { return it }
        }
        return item.coverUrl?.takeIf { it.isNotBlank() }
    }

    /** 下封面到本地缓存（命中即复用，失败返回 null 保持远程 URL/占位图） */
    private suspend fun prefetchOne(
        app: Context,
        srcId: String,
        url: String,
        headers: Map<String, String>
    ): File? {
        val dest = File(coverDir(app, srcId), PluginSource.deriveId(url) + ".img")
        if (dest.isFile && dest.length() > 100) { Log.i(TAG, "cover cache-hit $url"); return dest }
        if (dest.exists()) dest.delete()
        val ok = HttpFetcher.tryGetFile(url, dest, headers = headers)
        if (!ok || dest.length() <= 100 || looksLikeHtml(dest)) {
            Log.w(TAG, "cover failed ${if (ok) "html/empty" else "http"} $url (${dest.length()}B)")
            dest.delete()
            return null
        }
        Log.i(TAG, "cover ok ${dest.length()}B $url")
        return dest
    }

    // ---------- 磁盘缓存 ----------

    private suspend fun readXml(context: Context, src: PluginSource, force: Boolean = false): String {
        val cached = cacheFile(context, src.listUrl)
        if (!force && cached.isFile && System.currentTimeMillis() - cached.lastModified() < CACHE_MS) {
            Log.i(TAG, "hit disk cache ${src.id}")
            return cached.readText()
        }
        // GitHub raw 清单（内置 FC 等）：用启动实测的镜像顺位**并发竞速**，
        // 谁先回真 XML 用谁（直链源如 cnliux.dpdns.org 不含 raw，不在此列）。
        src.githubRawUrl?.let { raw ->
            fetchGithubRaw(raw)?.let { raced ->
                Log.i(TAG, "github raw raced ${src.id}: ${raced.length}B")
                writeCache(context, src.listUrl, raced)
                return raced
            }
            Log.w(TAG, "github raw race all failed ${src.id}, fall back")
        }
        val jar = jarFor(src.id)
        var body = AesChallenge.fetch(src.effectiveListUrl, jar)
        // 免费主机有时对裸请求先回一页"JS 广告跳转"（无 toNumbers、无正文）。
        // 浏览器走的是 ?i=1 这条路，我们也补上 i=1 再抓一次（挑战由 fetch 内部解）。
        if (isJunkRedirect(body)) {
            val retryUrl = src.effectiveListUrl +
                (if (src.effectiveListUrl.contains('?')) "&" else "?") + "i=1"
            Log.i(TAG, "php site ad page on $src.id, retry with i=1")
            body = AesChallenge.fetch(retryUrl, jar)
        }
        if (looksLikeXml(body)) {
            // 用户把"下载按钮"地址直接贴成 listUrl（…?path=nes&download=gamelist.xml）：
            // 它本身就是 XML，但 ROM 候选仍要按 PHP 站拼按钮 URL
            if (src.listUrl.contains("download=gamelist.xml")) {
                resolvedXmlDir[src.id] = phpPathParam(src.listUrl)
                markPhpDir(context, src)
            }
            writeCache(context, src.listUrl, body)
            return body
        }
        // PHP 目录浏览页（186317 的 22web / xo.je）：清单不在直链上，只能从目录页的
        // "下载"按钮 href 拿 —— `?path=<站点目录>&download=gamelist.xml`。
        val href = phpGamelistHref(body) ?: return body   // 不是这类站 → 交给上层报错
        val xmlUrl = runCatching {
            java.net.URI(src.effectiveListUrl).resolve(href).toString()
        }.getOrElse {
            Log.w(TAG, "resolve gamelist href failed: ${href}")
            return body
        }
        val xml = AesChallenge.fetch(xmlUrl, jar)
        if (!looksLikeXml(xml)) return body
        // path 参数保留原始编码字节（站点是 GBK 落盘），拼 ROM 按钮时直接回填
        resolvedXmlDir[src.id] = phpPathParam(href)
        markPhpDir(context, src)
        writeCache(context, src.listUrl, xml)
        return xml
    }

    /**
     * GitHub raw 清单竞速：把 [raw] 拼在 [CdnPicker] 实测顺位的每个镜像前缀后
     * （含空串直连兜底），**并发**取文本，第一个通过 [looksLikeXml] 的胜出，
     * 其余取消。镜像挂了/回 HTML 错误页都算失败，交给下一个。
     */
    private suspend fun fetchGithubRaw(raw: String): String? = coroutineScope {
        val urls = CdnPicker.ranked().map { it + raw }.distinct()
        val done = Channel<String?>(urls.size)
        val jobs = urls.map { url ->
            launch(Dispatchers.IO) {
                val body = runSuspendCatching { HttpFetcher.fetchText(url) }
                    .getOrNull()?.takeIf { looksLikeXml(it) }
                done.send(body)
            }
        }
        var winner: String? = null
        var settled = 0
        while (winner == null && settled < urls.size) {
            val r = done.receive()
            settled++
            if (r != null) winner = r
        }
        jobs.forEach { it.cancel() }
        winner
    }

    /** 广告/纯跳转页特征：只有一段导航脚本，没有任何正文标记 */
    private fun isJunkRedirect(html: String): Boolean =
        html.contains("<script", ignoreCase = true) &&
            !html.contains("toNumbers(") &&
            !looksLikeXml(html) &&
            !html.contains("download=gamelist.xml", ignoreCase = true) &&
            !html.contains("<a ", ignoreCase = true)

    private fun looksLikeXml(s: String): Boolean {
        val t = s.trimStart()
        return t.startsWith("<?xml") || t.contains("<gameList", ignoreCase = true)
    }

    /** 目录页里 gamelist.xml "下载"按钮的 href（`?path=…&download=gamelist.xml`） */
    private fun phpGamelistHref(html: String): String? =
        Regex("href\\s*=\\s*[\"']([^\"']*[?&]download=gamelist\\.xml[^\"']*)[\"']",
            RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)

    /** 从 `?path=a%2Fb&download=x` 里取出**原始编码**的 path 参数值（可能为空串） */
    private fun phpPathParam(hrefOrUrl: String): String =
        Regex("[?&]path=([^&\"']*)").find(hrefOrUrl)?.groupValues?.get(1).orEmpty()

    /** PHP 站"下载按钮"URL：`<baseDir>/?path=<GBK目录，/→%2F>&download=<GBK文件名>`。
     *  站点磁盘名是 GBK 字节，站点自己的 href 就是这么写的，照抄格式。 */
    private fun phpButtonUrl(src: PluginSource, rel: String): String? = runCatching {
        val clean = rel.trim().removePrefix("./").trimStart('/')
        if (clean.isBlank()) return null
        val file = clean.substringAfterLast('/')
        val dir = clean.substringBeforeLast('/', "")
        val dirRaw = resolvedXmlDir[src.id] ?: phpPathParam(src.listUrl)
        val segs = listOf(dirRaw, encodeGbkSegment(dir)).filter { it.isNotBlank() }
        val base = phpBase(src)
        "$base/?path=${segs.joinToString("%2F")}&download=${encodeGbkSegment(file)}"
    }.getOrNull()

    /** PHP 目录站的 index.php 所在目录（scheme://host + listUrl 的 path 部分，
     *  带尾部 `/`）。不能用 [PluginSource.baseDir]：它按"最后一个斜杠"截断，
     *  对 `…/game/` 会丢掉 `/game`，对 `…/game/?path=nes` 会把 query 里的
     *  `%2F` 当路径分隔符算错。 */
    private fun phpBase(src: PluginSource): String = runCatching {
        val u = java.net.URI(src.listUrl.trim())
        val path = u.rawPath ?: ""
        val dir = if (path.endsWith("/")) path else path.substringBeforeLast('/', "") + "/"
        "${u.scheme}://${u.authority}$dir".trimEnd('/')
    }.getOrElse { src.baseDir.trimEnd('/') }

    /** 非空路径段按 GBK 百分号编码；已有的 %XX 不二次编码 */
    private fun encodeGbkSegment(seg: String): String {
        if (seg.all { it.code < 0x80 }) return seg
        val gbk = java.nio.charset.Charset.forName("GBK")
        val sb = StringBuilder()
        var i = 0
        while (i < seg.length) {
            val c = seg[i]
            if (c.code < 0x80) {
                if (c == '%' && i + 2 < seg.length &&
                    seg[i + 1].isHexDig() && seg[i + 2].isHexDig()
                ) {
                    sb.append(seg, i, i + 3); i += 3
                    continue
                }
                sb.append(c); i++
            } else {
                for (b in seg.substring(i, i + 1).toByteArray(gbk)) {
                    sb.append('%').append(HEX[(b.toInt() ushr 4) and 0xF])
                        .append(HEX[b.toInt() and 0xF])
                }
                i++
            }
        }
        return sb.toString()
    }

    private fun Char.isHexDig(): Boolean =
        this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    /** 识别为 PHP 目录站后写回源配置（romCandidates/封面预取要按按钮方式拼 URL） */
    private fun markPhpDir(context: Context, src: PluginSource) {
        if (src.builtin || src.phpDir) return
        runCatching { upsert(context, src.copy(phpDir = true)) }
            .onFailure { Log.w(TAG, "persist phpDir failed: ${it.message}") }
        Log.i(TAG, "source ${src.id} marked as phpDir site")
    }

    private suspend fun readCache(context: Context, url: String): String = withContext(Dispatchers.IO) {
        val f = cacheFile(context, url)
        if (f.isFile) f.readText() else ""
    }

    /** 清掉第三方源的列表/封面缓存与内存态（设置页“清除游戏列表缓存”调用） */
    fun clearCache(context: Context) {
        val app = context.applicationContext
        prefetchScope.coroutineContext.cancelChildren()
        memCache.clear()
        resolvedDirs.clear()
        resolvedXmlDir.clear()
        cgzRomCache.clear()
        romspediaRomCache.clear()
        cookieJars.clear()
        File(app.cacheDir, "plugins").deleteRecursively()
        File(app.cacheDir, "plugins-covers").deleteRecursively()
    }

    private suspend fun writeCache(context: Context, url: String, xml: String) {
        runCatching {
            withContext(Dispatchers.IO) { cacheFile(context, url).writeText(xml) }
        }.onFailure { Log.w(TAG, "cache write failed: ${it.message}") }
    }

    private fun cacheFile(context: Context, url: String): File {
        val dir = File(context.cacheDir, "plugins").apply { mkdirs() }
        return File(dir, PluginSource.deriveId(url) + ".xml")
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
