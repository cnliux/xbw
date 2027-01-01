package com.xbw.tv.data.net

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import com.xbw.tv.util.runSuspendCatching
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import java.util.concurrent.atomic.AtomicReference

/**
 * ▶ GitHub raw 镜像测速器：BIOS / 金手指 ini 等小文件下载共用。
 *
 * 启动时对所有镜像**并发 HEAD 探活**，按实测响应时间排好序缓存；
 * 后续下载按这个顺位排队竞速（[ranked]），当前网络最快的镜像最先完成。
 * 盒子网络对各家 CDN 快慢差异极大（同 UpdateChecker 的实测经验），
 * 写死顺序不如每次开机实测一次。
 */
object CdnPicker {

    private const val TAG = "CdnPicker"
    private const val PREFS = "xbw_cdn"
    private const val KEY_RANKED = "ranked"
    private const val KEY_AT = "ranked_at"
    private const val TTL_MS = 24 * 3600_000L

    /** 探活硬超时：慢源直接出局，不拖测速 */
    private const val PROBE_TIMEOUT_MS = 8_000L

    /** 第一个应答后的宽限期：给稍慢但可用的源一个进榜机会 */
    private const val GRACE_MS = 2_000L

    /** 探活样本（自建 BIOS 库里的 pgm.zip）真实字节数下限。停放页/错误页
     *  （实测域名出售页仅 6990B）响应也带 200，只有按大小才能把它们挡在榜外，
     *  否则会靠"体积小下得快"抢跑，把 HTML 当成 BIOS 落盘。 */
    private const val PROBE_MIN_BYTES = 100_000L

    /** 全部候选镜像（空串=GitHub raw 直连；国内多数场景镜像更快）。
     *  2026-10 对探活样本 pgm.zip 与 nes/gamelist.xml 逐个实测（Range 探活 + 裸 GET
     *  两条路都过才算可用），以下 7 个镜像 + 直连可用；坏源已清：
     *  boki/h233/ghps/homeboyc 回 403，ghproxy.cn 回 6990B 停放页，
     *  mirror.ghproxy.com/1888866.xyz 超时，moeyy/ghproxy.cc/gitmirror/xxooo/bugdey
     *  连不上，gh.ddlc.top 429 限流，gh-proxy.net/gh.con.sh 回 HTML/停用页。
     *  死源以后也不用手动剔：启动探活按 [PROBE_MIN_BYTES] 自动挡在榜外。 */
    val MIRRORS = listOf(
        "https://wget.la/",
        "https://gh.idayer.com/",
        "https://cdn.gh-proxy.org/",
        "https://gh-proxy.com/",
        "https://ghfast.top/",
        "https://ghproxy.net/",
        "https://gh.llkk.cc/",
        ""
    )

    /** 探活用的样本文件（自建 BIOS 库里的小文件，各镜像同源） */
    private const val PROBE_SAMPLE =
        "https://raw.githubusercontent.com/cnliux/xbw/master/fbneo/pgm.zip"

    private val ranked = AtomicReference<List<String>?>(null)
    @Volatile
    private var appContext: Context? = null

    private fun prefs(): SharedPreferences? =
        appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 读取上次测速结果（24h 内有效），避免每次冷启动都重探 8 个镜像 */
    fun init(context: Context) {
        appContext = context.applicationContext
        val p = prefs() ?: return
        val at = p.getLong(KEY_AT, 0L)
        if (at <= 0L || System.currentTimeMillis() - at >= TTL_MS) return
        val raw = p.getString(KEY_RANKED, null) ?: return
        val list = runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i -> arr.optString(i).takeIf { it in MIRRORS } }
        }.getOrNull() ?: return
        if (list.isNotEmpty()) ranked.set(list)
    }

    private fun isFresh(): Boolean {
        val p = prefs() ?: return false
        val at = p.getLong(KEY_AT, 0L)
        return at > 0L && System.currentTimeMillis() - at < TTL_MS
    }

    private fun persist(results: List<String>) {
        prefs()?.edit {
            putString(KEY_RANKED, JSONArray(results).toString())
            putLong(KEY_AT, System.currentTimeMillis())
        }
    }

    /** 启动预热：后台测一轮速。失败/超时不写缓存（下载时按默认顺位兜底） */
    suspend fun warmup() {
        if (isFresh()) return
        val results = coroutineScope {
            val alive = Channel<Pair<String, Long>>(MIRRORS.size)
            val probes = MIRRORS.map { prefix ->
                launch(Dispatchers.IO) {
                    val url = prefix + PROBE_SAMPLE
                    val ms = withTimeoutOrNull(PROBE_TIMEOUT_MS) {
                        val t0 = System.currentTimeMillis()
                        val len = runSuspendCatching { HttpFetcher.headContentLength(url) }
                            .getOrDefault(-1L)
                        if (len < PROBE_MIN_BYTES) null else System.currentTimeMillis() - t0
                    }
                    if (ms != null) alive.send(prefix to ms)
                    else Log.i(TAG, "mirror dead/bad (len<${PROBE_MIN_BYTES}): ${prefix.ifEmpty { "direct" }}")
                }
            }
            val collected = mutableListOf<Pair<String, Long>>()
            val first = withTimeoutOrNull(PROBE_TIMEOUT_MS + GRACE_MS) { alive.receive() }
            if (first != null) {
                collected += first
                withTimeoutOrNull(GRACE_MS) {
                    while (true) collected += alive.receive()
                }
            }
            probes.forEach { it.cancel() }
            alive.close()
            collected.sortBy { it.second }
            collected.map { it.first }
        }
        if (results.isNotEmpty()) {
            ranked.set(results)
            persist(results)
            Log.i(TAG, "cdn ranked: ${results.joinToString { it.ifEmpty { "direct" } }}")
        }
    }

    /**
     * 当前网络下的镜像顺位：测过速用实测结果（未上榜的补到队尾），
     * 没测过（启动测速失败/还没跑完）用默认顺序。
     */
    fun ranked(): List<String> {
        val r = ranked.get() ?: return MIRRORS
        return r + MIRRORS.filterNot { it in r }
    }
}
