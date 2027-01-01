package com.xbw.tv.ui.search

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.method.TextKeyListener
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import com.xbw.tv.R
import com.xbw.tv.XbwApplication
import com.xbw.tv.data.net.HttpFetcher
import com.xbw.tv.data.net.YikmParser
import com.xbw.tv.data.repo.GameRepository
import com.xbw.tv.data.search.SearchHistory
import com.xbw.tv.databinding.ActivitySearchBinding
import com.xbw.tv.ui.common.Nav
import com.xbw.tv.ui.lobby.GameCardAdapter
import com.xbw.tv.util.runSuspendCatching
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 搜索页：GET /search?name=关键词（实测无分页，一次返回全部结果）。
 *
 * TV 输入适配：
 *  - 进页面焦点落在输入框 → 直接弹系统 IME（蓝牙键盘/遥控器都能输入）；
 *  - IME 的"搜索"动作与「搜索」按钮等效；
 *  - 结果复用 GameCardAdapter，A 键直接进游戏。
 */
class SearchActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySearchBinding
    private lateinit var adapter: GameCardAdapter

    /** 当前搜索任务：新关键词会取消旧任务，避免慢结果覆盖新结果 */
    private var searchJob: kotlinx.coroutines.Job? = null
    /** 是否临时切到系统输入法（中文输入入口）；默认走内置键盘 */
    private var systemImeActive = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 窗口级屏蔽输入法：搜狗 TV 对任何获焦 View 都会主动弹自己的界面，
        // 只有 FLAG_ALT_FOCUSABLE_IM 能让 IMMS 对本窗口完全忽略 IME 显隐
        window.setFlags(
            android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM,
            android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
        )
        binding = ActivitySearchBinding.inflate(layoutInflater)
        setContentView(binding.root)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (systemImeActive) {
                    disableSystemIme()
                    binding.etKeyword.requestFocus()
                    return
                }
                // 焦点在内置键盘上：B 先回输入框，再退页面
                if (binding.keyboardPanel.isVisible) {
                    var v: android.view.View? = currentFocus
                    var inPanel = false
                    while (v != null) {
                        if (v === binding.keyboardPanel) { inPanel = true; break }
                        v = v.parent as? android.view.View
                    }
                    if (inPanel) {
                        binding.etKeyword.requestFocus()
                        return
                    }
                }
                finish()
            }
        })

        adapter = GameCardAdapter(onClick = { item -> Nav.openGame(this, item) })
        binding.rvResults.layoutManager = GridLayoutManager(this, spanCount())
        binding.rvResults.setHasFixedSize(true)
        // 同大厅：item 动画与焦点动效冲突会崩，TV 网格直接关掉
        binding.rvResults.itemAnimator = null
        binding.rvResults.adapter = adapter

        binding.etKeyword.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_GO
            ) {
                doSearch(); true
            } else false
        }
        binding.btnDoSearch.setOnClickListener { doSearch() }

        buildKeyboard()
        // 点搜索框/按确认 → 内置键盘获焦；系统输入法作为中文输入的显式入口
        // （内置键盘上的「中文输入」按钮）。键盘监听只挂一处：setOnKeyListener
        // 是替换语义，挂两处前一处会被覆盖。
        binding.etKeyword.setOnClickListener {
            if (systemImeActive) showSystemIme() else focusKeyboard()
        }
        binding.etKeyword.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BUTTON_B && event.action == KeyEvent.ACTION_UP) {
                if (systemImeActive) {
                    disableSystemIme()
                    binding.etKeyword.requestFocus()
                } else {
                    finish()
                }
                return@setOnKeyListener true
            }
            if (!systemImeActive && event.action == KeyEvent.ACTION_UP &&
                (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)
            ) {
                focusKeyboard(); true
            } else false
        }

        // 默认屏蔽系统输入法：showSoftInputOnFocus 挡不住搜狗 TV 主动抢显，
        // keyListener=null 直接不给 IME 建输入连接（内置键盘用 setText 写入不受影响）。
        // 用户点「中文输入」时才临时恢复 IME 连接，见 enableSystemIme()。
        binding.etKeyword.keyListener = null
        binding.etKeyword.isCursorVisible = true
        binding.etKeyword.showSoftInputOnFocus = false
        binding.etKeyword.requestFocus()
        renderHistory()

        // 自动化/调试入口：am start --es extra_keyword xxx 直接出结果，绕开输入法
        applySeedKeyword()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applySeedKeyword()
    }

    /** 自动化/调试入口：am start --es extra_keyword xxx 直接出结果，绕开 TV 输入法 */
    private fun applySeedKeyword() {
        intent?.getStringExtra("extra_keyword")?.let {
            binding.etKeyword.setText(it)
            doSearch()
        }
    }

    // ── 内置虚拟键盘：方向键/手柄选字，不依赖系统输入法 ──────────────────
    private var firstKey: android.widget.Button? = null

    private val kbLetterRows = listOf(
        "qwertyuiop".toCharArray(),
        "asdfghjkl".toCharArray(),
        "zxcvbnm".toCharArray(),
        "1234567890".toCharArray()
    )

    private fun buildKeyboard() {
        val dp = resources.displayMetrics.density
        val panel = binding.keyboardPanel
        val textColor = androidx.core.content.ContextCompat.getColor(this, R.color.xbw_text_primary)

        fun addRow(keys: List<Pair<String, (() -> Unit)?>>) {
            val row = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_HORIZONTAL
            }
            for ((label, action) in keys) {
                val b = android.widget.Button(this).apply {
                    text = label
                    isAllCaps = false
                    setTextColor(textColor)
                    textSize = 15f
                    stateListAnimator = null
                    setBackgroundResource(R.drawable.bg_setting_item)
                    minWidth = 0; minimumWidth = 0
                    minHeight = 0; minimumHeight = 0
                    setPadding((6 * dp).toInt(), 0, (6 * dp).toInt(), 0)
                    val w = 34 + 22 * label.length
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        (w * dp).toInt(), (44 * dp).toInt(), 0f
                    ).apply { setMargins((3 * dp).toInt(), (3 * dp).toInt(), (3 * dp).toInt(), (3 * dp).toInt()) }
                    if (action != null) setOnClickListener { action() }
                }
                if (firstKey == null) firstKey = b
                row.addView(b)
            }
            panel.addView(row)
        }

        for (row in kbLetterRows) {
            val keys = row.map { ch ->
                ch.toString() to ({ appendKey(ch); Unit } as (() -> Unit)?)
            }.toMutableList()
            when (String(row)) {
                "zxcvbnm" -> keys.add("退格" to { backspaceKey() })
                "1234567890" -> keys.add("清空" to { binding.etKeyword.setText("") })
            }
            addRow(keys)
        }
        addRow(listOf(
            "搜索" to { doSearch() },
            getString(R.string.search_system_ime) to { enableSystemIme() }
        ))
    }

    private fun appendKey(ch: Char) {
        binding.etKeyword.append(ch.toString())
    }

    private fun backspaceKey() {
        val et = binding.etKeyword
        val s = et.text.toString()
        if (s.isNotEmpty()) et.setText(s.substring(0, s.length - 1))
        et.setSelection(et.text.length)
    }

    private fun focusKeyboard() {
        binding.keyboardPanel.visibility = View.VISIBLE
        renderHistory()
        firstKey?.requestFocus()
    }

    /** 临时切到系统输入法（中文输入入口）：恢复 IME 连接并弹出系统键盘 */
    private fun enableSystemIme() {
        systemImeActive = true
        window.clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        binding.etKeyword.keyListener = TextKeyListener.getInstance()
        binding.etKeyword.showSoftInputOnFocus = true
        binding.etKeyword.requestFocus()
        binding.etKeyword.setSelection(binding.etKeyword.text.length)
        binding.keyboardPanel.visibility = View.GONE
        binding.historyPanel.visibility = View.GONE
        showSystemIme()
        Toast.makeText(this, R.string.search_system_ime_hint, Toast.LENGTH_SHORT).show()
    }

    private fun showSystemIme() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        binding.etKeyword.post { imm.showSoftInput(binding.etKeyword, 0) }
    }

    /** 退出系统输入法，恢复内置键盘模式（窗口重新屏蔽 IME） */
    private fun disableSystemIme() {
        if (!systemImeActive) return
        systemImeActive = false
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(binding.etKeyword.windowToken, 0)
        window.setFlags(
            WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM,
            WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
        )
        binding.etKeyword.keyListener = null
        binding.etKeyword.showSoftInputOnFocus = false
    }

    /** 最近搜索：点一下直接重搜；没有历史时整块隐藏 */
    private fun renderHistory() {
        val history = SearchHistory.list(this)
        binding.historyRow.removeAllViews()
        if (history.isEmpty()) {
            binding.historyPanel.visibility = View.GONE
            return
        }
        binding.historyPanel.visibility = View.VISIBLE
        val dp = resources.displayMetrics.density
        val textColor = ContextCompat.getColor(this, R.color.xbw_text_primary)
        fun addChip(label: String, onClick: () -> Unit) {
            val b = Button(this).apply {
                text = label
                isAllCaps = false
                setTextColor(textColor)
                textSize = 14f
                stateListAnimator = null
                setBackgroundResource(R.drawable.bg_setting_item)
                minWidth = 0; minimumWidth = 0
                minHeight = 0; minimumHeight = 0
                setPadding((12 * dp).toInt(), 0, (12 * dp).toInt(), 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, (40 * dp).toInt()
                ).apply {
                    setMargins((4 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt())
                }
                setOnClickListener { onClick() }
            }
            binding.historyRow.addView(b)
        }
        for (kw in history) {
            addChip(kw) {
                binding.etKeyword.setText(kw)
                doSearch()
            }
        }
        addChip(getString(R.string.search_history_clear)) {
            SearchHistory.clear(this)
            renderHistory()
        }
    }

    private fun spanCount(): Int {
        val width = resources.displayMetrics.widthPixels
        val cardW = (148 + 16) * resources.displayMetrics.density
        return (width / cardW).toInt().coerceIn(4, 6)
    }

    private fun doSearch() {
        val kw = binding.etKeyword.text.toString().trim()
        if (kw.isEmpty()) return
        if (systemImeActive) disableSystemIme()
        SearchHistory.add(this, kw)
        binding.historyPanel.visibility = View.GONE
        searchJob?.cancel()   // 旧搜索（含它的预热子协程）立即停，防止慢结果覆盖新关键词
        binding.progress.visibility = View.VISIBLE
        binding.emptyText.visibility = View.GONE
        binding.statusLine.text = getString(R.string.search_loading)

        searchJob = lifecycleScope.launch {
            val repo = XbwApplication.repository(application)
            // 先出结果：官方站 + 本地已缓存的插件 gamelist（不联网，秒回）
            runSuspendCatching { repo.searchEx(kw) }
                .onSuccess { render(it, kw) }
                .onFailure { e -> renderError(e) }
            // 后台补拉还没缓存过的第三方源（联网，不阻塞本次结果）；补到了就静默重搜一次，
            // 这样"新加的源 / 从没进过的分类"在第一次搜索后也能被搜到
            launch(Dispatchers.IO) warm@ {
                val warmed = runSuspendCatching { repo.warmPluginSources(application) }.getOrDefault(false)
                if (!warmed) return@warm
                // 用户已经改了关键词 / 任务已取消就别覆盖当前结果
                val stillSame = withContext(Dispatchers.Main) {
                    searchJob?.isActive == true && binding.etKeyword.text.toString().trim() == kw
                }
                if (!stillSame) return@warm
                runSuspendCatching { repo.searchEx(kw) }
                    .onSuccess { r ->
                        if (r.items.isNotEmpty()) withContext(Dispatchers.Main) {
                            // 二次搜索可能耗时，渲染前再确认一次关键词没变
                            if (searchJob?.isActive == true &&
                                binding.etKeyword.text.toString().trim() == kw
                            ) render(r, kw)
                        }
                    }
            }
        }
    }

    override fun onDestroy() {
        searchJob?.cancel()
        super.onDestroy()
    }

    private fun render(r: GameRepository.LoadResult, kw: String) {
        binding.progress.visibility = android.view.View.GONE
        adapter.submitList(r.items)
        if (r.items.isEmpty()) {
            binding.emptyText.visibility = android.view.View.VISIBLE
            binding.statusLine.text = ""
        } else {
            // 出结果就让位给结果网格，点搜索框可再调出键盘
            binding.keyboardPanel.visibility = View.GONE
            binding.historyPanel.visibility = View.GONE
            binding.statusLine.text = getString(R.string.search_result_fmt, r.items.size, kw)
            // 结果出来后焦点进列表第一项
            binding.rvResults.post {
                binding.rvResults.layoutManager?.findViewByPosition(0)?.requestFocus()
            }
        }
    }

    private fun renderError(e: Throwable) {
        binding.progress.visibility = android.view.View.GONE
        val msg = when (e) {
            is HttpFetcher.FetchException -> getString(R.string.error_network) + "：" + e.message
            is YikmParser.ParseException -> getString(R.string.error_site_changed) + "：" + e.message
            else -> e.message ?: getString(R.string.error_network)
        }
        binding.statusLine.text = msg
        binding.emptyText.visibility = android.view.View.VISIBLE
    }
}
