package com.xbw.tv.ui.game

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.input.InputManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.xbw.tv.R
import com.xbw.tv.XbwApplication
import com.xbw.tv.core.RetroCore
import com.xbw.tv.core.RomProvider
import com.xbw.tv.data.local.CheatStore
import com.xbw.tv.data.model.GameItem
import com.xbw.tv.data.net.CheatCodec
import com.xbw.tv.data.net.CheatLibrary
import com.xbw.tv.data.net.CheatParser
import com.xbw.tv.data.net.CheatPlatform
import com.xbw.tv.data.settings.DisplaySettings
import com.xbw.tv.data.update.UpdatePrompt
import com.xbw.tv.databinding.ActivityNativeGameBinding
import com.xbw.tv.input.GameButton
import com.xbw.tv.input.GamepadManager
import com.xbw.tv.input.KeySettings
import com.xbw.tv.ui.common.Nav
import com.xbw.tv.ui.common.TvFocusAnimator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File

/**
 * ▶ 原生核心游戏页：ROM 直接喂 libretro 核心（FC=FCEUmm，街机=FBNeo）。
 *
 * 存在的理由（用户实测反馈驱动）：
 *  - 老盒子（Mali-450/Android7）上 WebView+JS 模拟器帧率崩坏（98% jank），
 *    原生核心绕开浏览器合成栈，CPU 直出 RGB 帧到 SurfaceView；
 *  - 手柄按键不再经过"合成 KeyboardEvent → 站点混淆 JS"链路，USB 手柄
 *    任何未映射按键都被本类吞掉，不会掉进系统焦点黑洞。
 *
 * 输入模型：物理手柄 deviceId 映射 player(0/1)，keyCode →（KeySettings.logicalOf）
 * → GameButton → retro 位图。摇杆 AXIS 运动事件也折算成方向位。
 * 遥控器/键盘固定 1P 且不占手柄槽位（否则遥控器按一下就把 1P 抢了）。
 *
 * 帧率铁律：仿真线程绝不能碰 ANativeWindow_lock（会等 SurfaceFlinger 放行，
 * 把循环压到 ~50Hz，音频喂不饱 → 游戏慢 17%、音调偏低）。视频走 3 槽交接池
 * 交给独立渲染线程，主时钟是 AudioTrack 的 WRITE_BLOCKING。详见 xbw_core.c。
 *
 * 按键路由：loading / 金手指面板 / 工具条 / 游戏 四种模式各一个函数，
 * dispatchKeyEvent 只做分流——之前 5 个模式挤在一个 130 行的 when 里，
 * 加载失败与加载中两段退出逻辑还逐字重复。
 */
class NativeGameActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_ID = "extra_id"
        const val EXTRA_NAME = "extra_name"
        const val EXTRA_COVER = "extra_cover"
        const val EXTRA_PLAY_URL = "extra_play_url"
        const val EXTRA_TAGS = "extra_tags"
        /** 第三方插件源的直链 ROM（非空时跳过 play 页直接下载） */
        const val EXTRA_ROM_URL = "extra_rom_url"
        /** 第三方插件源的候选 ROM 直链（按优先级排，下载逐个试，兜底用） */
        const val EXTRA_ROM_URLS = "extra_rom_urls"
        /** 第三方插件源条目在清单里的原始文件名（FBNeo 要按 zip 原名落盘） */
        const val EXTRA_ROM_NAME = "extra_rom_name"
        /** 第三方插件源声明的平台（GameCategory.key） */
        const val EXTRA_PLATFORM = "extra_platform"
        /** 第三方插件源解出的会话 cookie 值（源是 cookie 网盘时 ROM 也要带） */
        const val EXTRA_COOKIE = "extra_cookie"
        /** U盘本地 ROM 的绝对路径（有值时跳过下载与 play 页，直接进核心） */
        const val EXTRA_LOCAL_PATH = "extra_local_path"

        /** 手动金手指的持久化前缀（站点码直接存原始段，用来区分两者） */
        private const val MANUAL_PREFIX = "m:"

        /** 长按 START 的 repeat 计数阈值（START 是游戏键，不能单击就当菜单） */
        private const val START_LONG_PRESS_REPEAT = 8

        /** 首次进入的操作提示条自动隐藏时间 */
        private const val HINT_BAR_MS = 6000L

        /** GameButton → libretro JOYPAD 位（键名以 retro.h 1.10 为准） */
        private val RETRO_BIT: Map<GameButton, Int> = mapOf(
            GameButton.B to RetroCore.ID_B,          // NES B 键
            GameButton.Y to RetroCore.ID_Y,
            GameButton.SELECT to RetroCore.ID_SELECT,
            GameButton.START to RetroCore.ID_START,
            GameButton.UP to RetroCore.ID_UP,
            GameButton.DOWN to RetroCore.ID_DOWN,
            GameButton.LEFT to RetroCore.ID_LEFT,
            GameButton.RIGHT to RetroCore.ID_RIGHT,
            GameButton.A to RetroCore.ID_A,
            GameButton.X to RetroCore.ID_X,
            GameButton.L to RetroCore.ID_L,
            GameButton.R to RetroCore.ID_R,
            GameButton.L3 to RetroCore.ID_L3,
            GameButton.R3 to RetroCore.ID_R3,
        )

        /** 最多 4 名玩家（libretro 前端上限；核心自身能力更少时由核心忽略多余端口） */
        private const val MAX_PLAYER = 4
    }

    private lateinit var binding: ActivityNativeGameBinding
    private val core = RetroCore()
    private val handler = Handler(Looper.getMainLooper())
    private val repo by lazy { XbwApplication.repository(application) }
    private val gamepads by lazy { GamepadManager.get(this) }
    private val inputManager: InputManager? by lazy {
        getSystemService(Context.INPUT_SERVICE) as? InputManager
    }

    private var gameId = ""
    private var gameName = ""
    private var coverUrl: String? = null
    private var playUrl = ""
    private var tags: List<String> = emptyList()
    private var directRomUrl: String? = null
    private var directRomUrls: List<String> = emptyList()
    private var directRomName: String? = null
    private var directPlatform: String? = null
    private var directCookie: String? = null
    private var localRomPath: String? = null
    /** 核心上报的画面几何：base 宽高 + aspect_ratio（用于画面比例/整数缩放） */
    private var baseW = 0
    private var baseH = 0
    private var coreAspect = 0f

    private var toolbarVisible = false
    private var paused = false
    private var stopped = false
    /** 加载流水线：onDestroy 必须等它结束后再 stop，避免 nativeStop 与 loadCore/start 并发 */
    private var loadJob: Job? = null
    /** ROM/核心加载失败：loading 层保持可见，此时 BACK/手柄任意退出键直接 finish */
    private var loadFailed = false

    // ── 金手指状态 ────────────────────────────────────────────────────
    // 除街机外的四套核心（fceumm/snes9x/mgba/genesis_plus_gx）都实现了 retro_cheat_set；
    // fbneo 的是空函数，改走 cheat ini → core option。
    // 数据来源三层：站点 /cheat（只有 FC 有）→ GitHub 金手指库（CDN，按 ROM 名匹配）
    // → 手动输入（Game Genie / PAR / GameShark），码型由 CheatCodec 按核心校验。
    private var coreName = ""
    /** 实际加载的 ROM 文件名，用作金手指库匹配的主键（No-Intro 命名时命中率最高） */
    private var romFileName = ""
    private var cheatPanelVisible = false
    private var cheatsLoaded = false
    private var cheatsLoading = false
    private var cheats: List<CheatParser.Cheat> = emptyList()
    /** 这批码是否来自 GitHub 金手指库（面板副标题据此标明来源） */
    private var cheatsFromLibrary = false
    private val enabledCheats = HashSet<Int>()
    private var arcadeOptions: List<RetroCore.CoreOption> = emptyList()
    private var arcadeOptionsLoaded = false
    private val cheatAdapter = CheatAdapter(
        onToggle = { pos -> toggleCheat(pos) },
        onLongPress = { pos -> onCheatLongPress(pos) },
    )

    private val isArcade get() = coreName == "fbneo"

    /** 当前核心可手输金手指的平台；null = 街机/未知核心 */
    private val cheatPlatform: CheatPlatform? get() = CheatCodec.ofCore(coreName)

    /** 站点金手指数据只有 FC 有（实测结论见类注释），其他平台跳过无用请求 */
    private val hasSiteCheats get() = coreName == "fceumm"

    // ── 输入状态 ──────────────────────────────────────────────────────
    /**
     * 设备ID → 玩家编号。只登记真手柄（遥控器/键盘固定 1P 且不占槽位：
     * 旧实现"谁先发事件谁是 1P"，遥控器按一下方向就把 1P 占了，真手柄只能当 2P）。
     */
    private val deviceToPlayer = mutableMapOf<Int, Int>()
    /** 判定为遥控器/键盘的设备（固定 1P，缓存结果避免每个按键都做 hasKeys 探测） */
    private val softDevices = HashSet<Int>()
    /** 4 个玩家都已有手柄时，新设备从该玩家开始轮转共享 */
    private var nextSharedPlayer = 0

    /** 每个设备独立按键/轴状态：聚合到玩家位图时按位 OR，互不覆盖 */
    private val deviceButtons = mutableMapOf<Int, HashSet<GameButton>>()
    private val deviceAxisBits = mutableMapOf<Int, Int>()

    /** 每个玩家最终下发给 native 的位图（仅用于去重） */
    private val padBits = IntArray(MAX_PLAYER)

    private val deviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) {}
        override fun onInputDeviceChanged(deviceId: Int) {}
        override fun onInputDeviceRemoved(deviceId: Int) = releaseDevice(deviceId)
    }

    private val stateFile: File by lazy { File(filesDir, "roms/$gameId/quick.state") }

    /** 操作提示条自动隐藏；onDestroy 要移除，避免页面销毁后回调还去碰 View */
    private val hideHintBar = Runnable { binding.hintBar.visibility = View.GONE }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityNativeGameBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        gameId = intent.getStringExtra(EXTRA_ID).orEmpty()
        gameName = intent.getStringExtra(EXTRA_NAME).orEmpty()
        coverUrl = intent.getStringExtra(EXTRA_COVER)
        playUrl = intent.getStringExtra(EXTRA_PLAY_URL)
            .takeUnless { it.isNullOrBlank() }
            ?: "https://www.yikm.net/play?id=$gameId"
        tags = intent.getStringArrayExtra(EXTRA_TAGS)?.toList() ?: emptyList()
        directRomUrl = intent.getStringExtra(EXTRA_ROM_URL)?.takeIf { it.isNotBlank() }
        directRomUrls = intent.getStringArrayListExtra(EXTRA_ROM_URLS)?.filter { it.isNotBlank() }
            ?: emptyList()
        directRomName = intent.getStringExtra(EXTRA_ROM_NAME)?.takeIf { it.isNotBlank() }
        directPlatform = intent.getStringExtra(EXTRA_PLATFORM)
        directCookie = intent.getStringExtra(EXTRA_COOKIE)
        localRomPath = intent.getStringExtra(EXTRA_LOCAL_PATH)?.takeIf { it.isNotBlank() }

        if (gameId.isNotEmpty()) {
            lifecycleScope.launch {
                repo.markPlayed(GameItem(id = gameId, name = gameName, coverUrl = coverUrl, playUrl = playUrl))
            }
        }

        binding.gameSurface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) { core.setSurface(holder.surface) }
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) { core.setSurface(null) }
        })

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = handleSystemBack()
        })

        wireToolbar()
        wireCheatPanel()
        applyPanelSizes()
        binding.root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyAspectRatio() }
        binding.hintBar.postDelayed(hideHintBar, HINT_BAR_MS)

        registerDeviceListener()

        // 进游戏时静默检测是否需要升级（设置里可关；只有真有新版本才弹窗）
        UpdatePrompt.autoCheckOnGameStart(this)

        loadAndRun()
    }

    // ── 启动流水线：ROM 下载(缓存) → 核心加载 → 音频 → 仿真线程 ──────────
    private fun loadAndRun() {
        loadJob = lifecycleScope.launch {
            binding.loadingText.text = getString(R.string.game_loading_rom)
            val result = withContext(Dispatchers.IO) {
                // ROM 下载进度 → 主线程刷进度条（IO 线程回调，节流 ~100ms/次）
                val onProgress: (Long, Long) -> Unit = { done, total ->
                    runOnUiThread { showRomProgress(done, total) }
                }
                // U盘本地 ROM：直接进核心，不下载也不抓 play 页；
                // 第三方插件源带直链 ROM：走 prepareDirect，别去抓 yikm play 页；
                // 候选列表优先（逐个试到真文件），老的单个直链兜底
                try {
                    when {
                        localRomPath != null -> RomProvider.prepareLocal(
                            this@NativeGameActivity, gameId, File(localRomPath!!), directPlatform
                        )
                        directRomUrls.isNotEmpty() -> RomProvider.prepareDirect(
                            this@NativeGameActivity, gameId, directRomUrls, directPlatform, directCookie, directRomName, onProgress
                        )
                        directRomUrl != null -> RomProvider.prepareDirect(
                            this@NativeGameActivity, gameId, listOf(directRomUrl!!), directPlatform, directCookie, directRomName, onProgress
                        )
                        else -> RomProvider.prepare(this@NativeGameActivity, gameId, onProgress)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // 磁盘满/权限/解析异常等不再直接崩掉游戏页：转成可提示的失败态
                    Log.w("NativeGame", "prepare rom failed id=$gameId", e)
                    RomProvider.RomResult.Failed("准备 ROM 失败：${e.message ?: e.javaClass.simpleName}")
                }
            }
            // 分三类提示：没核心 / 下载或站点失败（可重试）/ 真加载失败
            val spec = when (result) {
                is RomProvider.RomResult.Ready -> result.spec
                is RomProvider.RomResult.Unsupported -> {
                    failLoad(getString(R.string.game_core_missing_fmt, result.platform))
                    return@launch
                }
                is RomProvider.RomResult.Failed -> {
                    failLoad(result.reason)
                    return@launch
                }
            }
            coreName = spec.coreName
            romFileName = spec.romFile.name
            binding.loadingBar.visibility = View.GONE
            binding.loadingText.text = if (spec.fromCache) {
                getString(R.string.game_loading_core_cache_fmt, spec.coreName)
            } else {
                getString(R.string.game_loading_core_fmt, spec.coreName)
            }
            val ok = withContext(Dispatchers.IO) {
                if (stopped) return@withContext false
                var ok = core.loadCore(this@NativeGameActivity, spec.coreName, spec.systemDir, spec.romFile)
                // 修改版 zip 的驱动名可能不在本版 FBNeo 数据表里 → 逐段兜底基础版
                if (!ok && spec.fallbacks.isNotEmpty()) {
                    for (fb in spec.fallbacks) {
                        Log.i("NativeGame", "primary rom failed, fallback: ${fb.name}")
                        ok = core.loadAlternativeRom(fb)
                        if (ok) break
                    }
                }
                if (!ok || stopped) return@withContext false
                // 上次开着的金手指：核心一加载就恢复，不必等面板打开
                restoreSavedCheats()
                val av = core.avInfo()   // [w, h, fps*100, rate, aspect*1000]
                baseW = av.getOrElse(0) { 0 }
                baseH = av.getOrElse(1) { 0 }
                coreAspect = av.getOrElse(4) { 0 } / 1000f
                core.startAudio(if (av[3] > 0) av[3] else 44100)
                core.setSurface(binding.gameSurface.holder.surface)
                if (stopped) return@withContext false
                core.start()
            }
            if (stopped) return@launch
            if (!ok) {
                failLoad(getString(R.string.game_core_load_failed))
                return@launch
            }
            binding.loadingOverlay.visibility = View.GONE
            binding.metaBadge.text = getString(R.string.game_meta_fmt, gameName, spec.coreName)
            binding.metaBadge.visibility = View.VISIBLE
            applyAspectRatio()
            autoLoadQuickState()
        }
    }

    /** 按设置把 SurfaceView 缩放到目标比例并居中（根布局黑色背景自动留黑边） */
    private fun applyAspectRatio() {
        if (baseW <= 0 || baseH <= 0) return
        val screenW = binding.root.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val screenH = binding.root.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val size = DisplaySettings.fitSize(
            screenW, screenH, baseW, baseH, coreAspect, DisplaySettings.aspectMode(this)
        )
        val lp = binding.gameSurface.layoutParams
        if (lp.width != size.width || lp.height != size.height) {
            lp.width = size.width
            lp.height = size.height
            binding.gameSurface.layoutParams = lp
        }
    }

    /** 进入游戏时按设置自动读取上次退出时保存的即时存档 */
    private fun autoLoadQuickState() {
        if (!DisplaySettings.autoLoadOnStart(this) || !stateFile.exists()) return
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { core.loadState(stateFile.readBytes()) }.getOrDefault(false)
            }
            if (ok) {
                Log.i("NativeGame", "auto loaded quick state id=$gameId")
                toast(getString(R.string.game_state_auto_loaded))
            } else {
                Log.w("NativeGame", "auto load quick state failed id=$gameId")
            }
        }
    }

    /** 进游戏时恢复上次的金手指（离线：站点码从原始段直接还原，不联网） */
    private fun restoreSavedCheats() {
        if (gameId.isBlank()) return
        if (isArcade) {
            restoreArcadeSelections()
            return
        }
        val codes = CheatStore.enabled(this, gameId).flatMap { key ->
            when {
                key.startsWith(MANUAL_PREFIX) -> listOf(key.removePrefix(MANUAL_PREFIX))
                // 库条目按 "lib:" + 码（多段用 | 连接）持久化
                key.startsWith(CheatLibrary.LIB_PREFIX) ->
                    key.removePrefix(CheatLibrary.LIB_PREFIX)
                        .split(CheatLibrary.CODE_SEP)
                        .filter { it.isNotBlank() }
                else -> CheatParser.parseOne(key)?.codes.orEmpty()
            }
        }
        if (codes.isNotEmpty()) {
            core.setCheats(codes)
            Log.i("NativeGame", "restored ${codes.size} cheats id=$gameId")
        }
    }

    /** 街机：把上次选中的 core option 打回核心（选项在 loadCore 时已由核心下发） */
    private fun restoreArcadeSelections() {
        if (!arcadeOptionsLoaded) {
            arcadeOptions = core.coreOptions()
            arcadeOptionsLoaded = true
        }
        var applied = 0
        for (o in arcadeOptions) {
            val idx = CheatStore.arcadeIndex(this, gameId, o.key)
            if (idx in o.values.indices && idx != o.currentIndex) {
                core.setCoreOption(o, idx)
                applied++
            }
        }
        if (applied > 0) Log.i("NativeGame", "restored $applied arcade cheats id=$gameId")
    }

    private fun failLoad(msg: String) {
        // 加载失败：loading 层保持，BACK/手柄退出键直接 finish（见 dispatchKeyEvent 的 loadFailed 分支）
        loadFailed = true
        binding.loadingBar.visibility = View.GONE
        binding.loadingText.text = getString(R.string.game_load_failed_exit, msg)
        toast(msg)
    }

    /** ROM 下载进度（主线程调用）：total>0 显示百分比进度条，否则只显示已下大小 */
    private var lastProgressAt = 0L
    private fun showRomProgress(done: Long, total: Long) {
        if (loadFailed || stopped || isFinishing) return
        val now = System.currentTimeMillis()
        val finished = total > 0 && done >= total
        if (!finished && now - lastProgressAt < 100) return
        lastProgressAt = now
        val mb = done / 1048576.0
        if (total > 0) {
            val pct = ((done * 100) / total).toInt().coerceIn(0, 100)
            binding.loadingBar.visibility = View.VISIBLE
            binding.loadingBar.progress = pct
            binding.loadingText.text =
                getString(R.string.game_loading_download_fmt, pct, mb, total / 1048576.0)
        } else {
            binding.loadingText.text = getString(R.string.game_loading_download_size_fmt, mb)
        }
    }

    // ── 工具条 ─────────────────────────────────────────────────────────
    private fun wireToolbar() {
        binding.btnPause.setOnClickListener { togglePause() }
        binding.btnReset.setOnClickListener {
            core.reset()
            toast(getString(R.string.game_reset_done))
        }
        binding.btnSaveState.setOnClickListener { saveQuickState() }
        binding.btnLoadState.setOnClickListener { loadQuickState() }
        binding.btnCheat.setOnClickListener { openCheatPanel() }
        binding.btnFavorite.setOnClickListener { toggleFavorite() }
        binding.btnExit.setOnClickListener { confirmExit() }

        for (btn in listOf(
            binding.btnPause, binding.btnReset, binding.btnSaveState, binding.btnLoadState,
            binding.btnCheat, binding.btnFavorite, binding.btnExit
        )) {
            TvFocusAnimator.attach(btn, scaleFocused = 1.06f, liftToFront = false)
        }
    }

    /**
     * 即时存档。native 的 serialize 必须由仿真线程执行（和 retro_run 串行），
     * 调用会等它让出一帧（上限约 2 秒），所以放到 IO 线程，别卡住 UI。
     */
    private fun saveQuickState() {
        if (!core.running) {
            toast(getString(R.string.game_core_not_running))
            return
        }
        lifecycleScope.launch {
            val ok = saveQuickStateNow()
            toast(
                if (ok) getString(R.string.game_state_saved_fmt, stateFile.length() / 1024)
                else getString(R.string.game_state_save_failed)
            )
        }
    }

    /** 存档到 quick.state；调用方负责提示。核心未运行/写盘失败返回 false。 */
    private suspend fun saveQuickStateNow(): Boolean {
        if (!core.running) return false
        val bytes = withContext(Dispatchers.IO) { core.saveState() } ?: return false
        // U盘进游戏时 roms/<id>/ 可能还不存在，直接 writeBytes 会抛 IOException 把页面崩掉
        return withContext(Dispatchers.IO) {
            runCatching {
                stateFile.parentFile?.mkdirs()
                stateFile.writeBytes(bytes)
            }.isSuccess
        }
    }

    private fun loadQuickState() {
        if (!stateFile.exists()) {
            toast(getString(R.string.game_state_missing))
            return
        }
        if (!core.running) {
            toast(getString(R.string.game_core_not_running))
            return
        }
        // 同存档：unserialize 也走仿真线程，读盘 + 等待都在 IO 线程完成
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { core.loadState(stateFile.readBytes()) }.getOrDefault(false)
            }
            toast(getString(if (ok) R.string.game_state_saved else R.string.game_state_load_failed))
        }
    }

    private fun toggleFavorite() {
        lifecycleScope.launch {
            val added = repo.toggleFavorite(favoriteItem())
            binding.btnFavorite.text =
                getString(if (added) R.string.game_favorited else R.string.game_favorite)
            toast(getString(if (added) R.string.game_fav_added else R.string.game_fav_removed))
        }
    }

    private fun togglePause() {
        if (!core.running) return
        paused = !paused
        core.setPaused(paused)
        binding.btnPause.text = getString(if (paused) R.string.game_resume else R.string.game_pause)
    }

    private fun showToolbar() {
        if (cheatPanelVisible) hideCheatPanelInternal()
        toolbarVisible = true
        clearAllPad()
        binding.toolbar.visibility = View.VISIBLE
        refreshFavoriteLabel()
        binding.toolbar.post { binding.btnPause.requestFocus() }
    }

    private fun favoriteItem() = GameItem(
        id = gameId,
        name = gameName,
        coverUrl = coverUrl,
        playUrl = playUrl,
        tags = tags,
        source = GameItem.SOURCE_FAVORITE
    )

    private fun refreshFavoriteLabel() {
        if (gameId.isEmpty()) return
        lifecycleScope.launch {
            val fav = withContext(Dispatchers.IO) { repo.isFavorite(gameId) }
            binding.btnFavorite.text =
                getString(if (fav) R.string.game_favorited else R.string.game_favorite)
        }
    }

    private fun hideToolbar() {
        toolbarVisible = false
        binding.toolbar.visibility = View.GONE
        binding.gameSurface.requestFocus()
    }

    // ── 金手指面板 ─────────────────────────────────────────────────────
    private fun wireCheatPanel() {
        binding.cheatList.layoutManager = LinearLayoutManager(this)
        binding.cheatList.setHasFixedSize(true)
        // 同大厅：item 动画与焦点缩放冲突会把行弄丢，直接关掉
        binding.cheatList.itemAnimator = null
        binding.cheatList.adapter = cheatAdapter
        binding.btnCheatOffAll.setOnClickListener { clearCheats() }
        binding.btnCheatAdd.setOnClickListener { showManualCheatDialog() }
        TvFocusAnimator.attach(binding.btnCheatAdd, scaleFocused = 1.04f, liftToFront = false)
        TvFocusAnimator.attach(binding.btnCheatOffAll, scaleFocused = 1.04f, liftToFront = false)
    }

    /** 面板高度跟着屏幕走：低密度盒子上固定 360dp 会顶出屏幕外 */
    private fun applyPanelSizes() {
        val dm = resources.displayMetrics
        val listHeight = (dm.heightPixels * 0.52f).toInt().coerceAtLeast((160 * dm.density).toInt())
        binding.cheatList.layoutParams = binding.cheatList.layoutParams.apply { height = listHeight }
    }

    /** 该核心是否支持金手指：街机走 cheat ini 选项，其余四套核心都实现了 retro_cheat_set */
    private fun supportsCheats() = isArcade || cheatPlatform != null

    private fun openCheatPanel() {
        if (!core.loaded || !core.running) {
            toast(getString(R.string.game_core_not_running))
            return
        }
        if (!supportsCheats()) {
            toast(getString(R.string.cheat_unsupported))
            return
        }
        clearAllPad()
        toolbarVisible = false
        binding.toolbar.visibility = View.GONE

        cheatPanelVisible = true
        binding.cheatScrim.visibility = View.VISIBLE
        binding.cheatPanel.visibility = View.VISIBLE
        binding.cheatTitle.text = getString(R.string.cheat_title_fmt, gameName)
        updateCheatSubtitle()

        if (isArcade) loadArcadeOptions() else loadCheats()
    }

    private fun hideCheatPanelInternal() {
        cheatPanelVisible = false
        binding.cheatPanel.visibility = View.GONE
        binding.cheatScrim.visibility = View.GONE
    }

    /** 关面板直接回工具条：省得玩家再按一次呼出键（原来只把焦点丢回画面） */
    private fun hideCheatPanel() {
        hideCheatPanelInternal()
        showToolbar()
    }

    /** 街机：选项在 loadCore 时已由核心下发，读出来渲染即可 */
    private fun loadArcadeOptions() {
        if (!arcadeOptionsLoaded) {
            arcadeOptions = core.coreOptions()
            arcadeOptionsLoaded = true
            if (arcadeOptions.isEmpty()) Log.i("NativeGame", "no arcade cheat options id=$gameId")
        }
        showCheatLoading(false)
        renderArcadeRows()
        updateCheatSubtitle()
        focusCheatDefault()
    }

    private fun loadCheats() {
        if (cheatsLoaded) {
            renderCheats()
            updateCheatSubtitle()
            focusCheatDefault()
            return
        }
        if (cheatsLoading) return
        cheatsLoading = true
        showCheatLoading(true)
        lifecycleScope.launch {
            // 1) 站点金手指：只有 FC 有数据（2026-12 实测），失败不阻断，继续走库
            var siteFailed = false
            val site = if (hasSiteCheats) {
                try {
                    withContext(Dispatchers.IO) { repo.fetchCheats(gameId) }
                } catch (e: Exception) {
                    Log.w("NativeGame", "fetch site cheats failed id=$gameId", e)
                    siteFailed = true
                    emptyList()
                }
            } else emptyList()

            // 2) 站点没有 → GitHub 金手指库（libretro-database，走 jsDelivr CDN）。
            //    库条目按 ROM 名精确匹配，失败/没收录都返回空，不影响手动输入。
            val lib = if (site.isEmpty()) {
                val platform = cheatPlatform
                if (platform != null && CheatLibrary.systemDir(platform) != null) {
                    if (cheatPanelVisible) {
                        showCheatLoading(true, R.string.cheat_lib_loading)
                    }
                    withContext(Dispatchers.IO) {
                        CheatLibrary.fetch(platform, cheatNames(), filesDir)
                    }
                } else emptyList()
            } else emptyList()

            cheatsLoading = false
            // 站点请求失败且库也没兜到东西：保留"下次打开重试"的机会，并提示一次
            cheatsLoaded = !(siteFailed && lib.isEmpty())
            cheatsFromLibrary = site.isEmpty() && lib.isNotEmpty()
            cheats = site + lib + manualCheats()
            syncEnabledFromStore()
            applyCheats()
            if (siteFailed && lib.isEmpty() && cheatPanelVisible) {
                toast(getString(R.string.cheat_fetch_failed))
            }
            if (!cheatPanelVisible) return@launch   // 等待期间面板已关（列表已缓存，下次直接用）
            showCheatLoading(false)
            renderCheats()
            updateCheatSubtitle()
            focusCheatDefault()
        }
    }

    /**
     * 金手指库匹配用的候选名，顺序即优先级。
     *
     * libretro-database 的 cht 文件按 No-Intro 英文名命名，所以 **ROM 文件名**是
     * 最可靠的主键；站点标题多为中文（"超级马里奥3"）基本匹配不上，只作兜底。
     */
    private fun cheatNames(): List<String> = buildList {
        if (romFileName.isNotBlank()) add(romFileName)
        localRomPath?.substringAfterLast('/')?.substringAfterLast('\\')
            ?.takeIf { it.isNotBlank() }?.let { add(it) }
        if (gameName.isNotBlank()) add(gameName)
    }.distinct()

    private fun manualCheats(): List<CheatParser.Cheat> =
        CheatStore.manualCodes(this, gameId).map { manualCheat(it) }

    private fun manualCheat(code: String) = CheatParser.Cheat(
        name = getString(R.string.cheat_manual_name_fmt, code),
        code = code,
        raw = code,
        key = MANUAL_PREFIX + code,
    )

    /** 从本地记忆恢复"哪些条目是开着的"（按持久化 key 匹配，站点顺序变了也不怕） */
    private fun syncEnabledFromStore() {
        val saved = CheatStore.enabled(this, gameId)
        enabledCheats.clear()
        cheats.forEachIndexed { i, c -> if (c.key in saved) enabledCheats.add(i) }
    }

    private fun saveEnabledCheats() {
        CheatStore.saveEnabled(
            this, gameId,
            enabledCheats.mapNotNull { cheats.getOrNull(it)?.key }.toSet()
        )
    }

    private fun fcRow(i: Int) = CheatAdapter.Row(cheats[i].name, cheats[i].raw, i in enabledCheats)

    private fun arcadeRow(o: RetroCore.CoreOption) = CheatAdapter.Row(
        title = o.desc.substringAfter("] ").ifBlank { o.desc },
        subtitle = o.currentValue.orEmpty(),
        on = o.currentIndex != 0,   // "0 - Disabled" 视为关闭
    )

    private fun renderCheats() {
        cheatAdapter.nextFocusDownId = R.id.btn_cheat_add
        showEmptyOrList(cheats.isEmpty())
        cheatAdapter.submit(cheats.indices.map { fcRow(it) })
    }

    private fun renderArcadeRows() {
        cheatAdapter.nextFocusDownId = R.id.btn_cheat_off_all
        showEmptyOrList(arcadeOptions.isEmpty())
        cheatAdapter.submit(arcadeOptions.map { arcadeRow(it) })
    }

    private fun showCheatLoading(loading: Boolean, msgRes: Int = R.string.cheat_loading) {
        binding.cheatLoading.text = getString(msgRes)
        binding.cheatLoading.visibility = if (loading) View.VISIBLE else View.GONE
        binding.cheatSubtitle.visibility = if (loading) View.GONE else View.VISIBLE
        if (loading) {
            binding.cheatEmpty.visibility = View.GONE
            binding.cheatList.visibility = View.GONE
            binding.btnCheatAdd.visibility = View.GONE
            binding.btnCheatOffAll.visibility = View.GONE
        }
    }

    private fun showEmptyOrList(empty: Boolean) {
        binding.cheatEmpty.text = when {
            isArcade -> getString(R.string.cheat_empty_arcade)
            // GBA 库全是 CodeBreaker 8+4，核心只认 8+8，只能手输 GameShark/AR v3
            cheatPlatform == CheatPlatform.GBA -> getString(R.string.cheat_empty_gba)
            else -> getString(R.string.cheat_empty_fmt, formatName())
        }
        binding.cheatEmpty.visibility = if (empty) View.VISIBLE else View.GONE
        binding.cheatList.visibility = if (empty) View.GONE else View.VISIBLE
        // 手动输入对 FC/SFC/MD/GBA 都可用（站点只有 FC 有数据，其余平台完全靠手输）；
        // "全部关闭"始终保留——空表时也要有个可聚焦落点，
        // 否则面板里没有可聚焦控件，遥控器方向键会跑到画面上，看着像卡死
        binding.btnCheatAdd.visibility = if (isArcade) View.GONE else View.VISIBLE
        binding.btnCheatOffAll.visibility = View.VISIBLE
    }

    /** 当前平台认的码型说明（手动输入框提示、格式错误提示都用它） */
    private fun formatName(): String = when (cheatPlatform) {
        CheatPlatform.FC -> getString(R.string.cheat_format_fc)
        CheatPlatform.SFC -> getString(R.string.cheat_format_sfc)
        CheatPlatform.MD -> getString(R.string.cheat_format_md)
        CheatPlatform.GBA -> getString(R.string.cheat_format_gba)
        null -> ""
    }

    private fun updateCheatSubtitle() {
        if (isArcade) {
            binding.cheatSubtitle.text =
                getString(R.string.cheat_subtitle_fmt, arcadeOptions.size, arcadeOptions.count { it.currentIndex != 0 })
            return
        }
        // 标明来源：库里的条目标题是英文（"Infinite Lives"），和站点中文码混在一起
        // 会让用户以为是站点给的，切回站点数据失效时也分不清
        binding.cheatSubtitle.text = if (cheatsFromLibrary) {
            getString(R.string.cheat_subtitle_lib_fmt, cheats.size, enabledCheats.size)
        } else {
            getString(R.string.cheat_subtitle_fmt, cheats.size, enabledCheats.size)
        }
    }

    private fun focusCheatDefault() {
        when {
            isArcade && arcadeOptions.isEmpty() -> binding.btnCheatOffAll.requestFocus()
            !isArcade && cheats.isEmpty() -> binding.btnCheatAdd.requestFocus()
            else -> focusRow(0)
        }
    }

    /**
     * 聚焦第 [target] 行。notifyDataSetChanged 之后子 View 要等下一帧布局才存在，
     * requestFocus 也可能因面板尚未完成布局返回 false —— 两者都要重试。
     * 原来"首行 / 末行"各写了一份 40ms×6 递归，逻辑相同，合并成一个。
     */
    private fun focusRow(target: Int, attempt: Int = 0) {
        if (!cheatPanelVisible || cheatAdapter.itemCount == 0) return
        val pos = target.coerceIn(0, cheatAdapter.itemCount - 1)
        if (attempt == 0) binding.cheatList.scrollToPosition(pos)
        binding.cheatList.postDelayed({
            if (!cheatPanelVisible) return@postDelayed
            val vh = binding.cheatList.findViewHolderForAdapterPosition(pos)
            if (vh != null && vh.itemView.requestFocus()) return@postDelayed
            if (attempt < 6) {
                focusRow(pos, attempt + 1)
            } else if (pos == cheatAdapter.itemCount - 1) {
                // scrollToPosition 还没落到底：退而聚焦最后一个可见行
                (0 until binding.cheatList.childCount)
                    .mapNotNull { binding.cheatList.getChildAt(it) }
                    .lastOrNull()?.requestFocus()
            }
        }, 40L)
    }

    private fun focusedCheatPosition(): Int {
        val child = binding.cheatList.focusedChild ?: return -1
        return binding.cheatList.getChildAdapterPosition(child)
    }

    private fun focusIsLastCheatRow(): Boolean =
        focusedCheatPosition().let { it >= 0 && it == cheatAdapter.itemCount - 1 }

    private fun focusIsFirstCheatRow(): Boolean = focusedCheatPosition() == 0

    private fun toggleCheat(pos: Int) {
        if (isArcade) {
            val o = arcadeOptions.getOrNull(pos) ?: return
            if (o.values.isEmpty()) return
            // 环切取值：native 标 dirty，下一帧核心重读并打补丁
            val next = (o.currentIndex + 1) % o.values.size
            core.setCoreOption(o, next)
            CheatStore.saveArcadeIndex(this, gameId, o.key, next)
            cheatAdapter.update(pos, arcadeRow(o))
            updateCheatSubtitle()
            return
        }
        if (pos !in cheats.indices) return
        if (pos in enabledCheats) enabledCheats.remove(pos) else enabledCheats.add(pos)
        cheatAdapter.update(pos, fcRow(pos))
        applyCheats()
        saveEnabledCheats()
        updateCheatSubtitle()
    }

    private fun onCheatLongPress(pos: Int) {
        if (isArcade) return
        val c = cheats.getOrNull(pos) ?: return
        if (!c.key.startsWith(MANUAL_PREFIX)) return
        Nav.confirm(
            this,
            getString(R.string.cheat_manual_delete_title),
            c.raw,
            getString(R.string.cheat_delete),
            getString(R.string.common_cancel)
        ) { deleteManualCheat(pos) }
    }

    private fun deleteManualCheat(pos: Int) {
        val c = cheats.getOrNull(pos) ?: return
        val enabledKeys = enabledCheats.mapNotNull { cheats.getOrNull(it)?.key }.toSet() - c.key
        CheatStore.removeManualCode(this, gameId, c.raw)
        cheats = cheats.toMutableList().also { it.removeAt(pos) }
        enabledCheats.clear()
        cheats.forEachIndexed { i, ch -> if (ch.key in enabledKeys) enabledCheats.add(i) }
        CheatStore.saveEnabled(this, gameId, enabledKeys)
        applyCheats()
        renderCheats()
        updateCheatSubtitle()
        if (cheats.isEmpty()) binding.btnCheatAdd.requestFocus() else focusRow(pos)
        toast(getString(R.string.cheat_manual_deleted))
    }

    /**
     * 手动输入：按当前核心校验码型（各核心接受的格式差异很大，见 CheatCodec）。
     * 输入用自绘十六进制键盘（[CheatCodeDialog]），不依赖系统输入法——TV 盒子上
     * 弹 EditText 基本等于死路。格式不合法时对话框不关，避免用户以为加上了。
     */
    private fun showManualCheatDialog() {
        val platform = cheatPlatform ?: return
        CheatCodeDialog(
            activity = this,
            subtitle = formatName(),
            validate = { raw -> CheatCodec.normalize(platform, raw) },
            onConfirm = { code -> addManualCheat(code) },
        ).show()
    }

    /** 加一条手动码并立即开启；同一条码重复输入只打开已有行，不再加行 */
    private fun addManualCheat(code: String) {
        val existing = cheats.indexOfFirst { it.key == MANUAL_PREFIX + code }
        if (existing >= 0) {
            enabledCheats.add(existing)
            applyCheats()
            saveEnabledCheats()
            renderCheats()
            updateCheatSubtitle()
            focusRow(existing)
            toast(getString(R.string.cheat_manual_added))
            return
        }
        CheatStore.addManualCode(this, gameId, code)
        cheats = cheats + manualCheat(code)
        enabledCheats.add(cheats.lastIndex)
        applyCheats()
        saveEnabledCheats()
        showEmptyOrList(false)
        renderCheats()
        updateCheatSubtitle()
        focusRow(cheats.lastIndex)
        toast(getString(R.string.cheat_manual_added))
    }

    private fun clearCheats() {
        if (isArcade) {
            if (arcadeOptions.all { it.currentIndex == 0 }) {
                toast(getString(R.string.cheat_none_enabled))
                return
            }
            arcadeOptions.forEach {
                core.setCoreOption(it, 0)   // 0 = Disabled
                CheatStore.saveArcadeIndex(this, gameId, it.key, 0)
            }
            renderArcadeRows()
            updateCheatSubtitle()
            focusRow(0)
            toast(getString(R.string.cheat_all_off))
            return
        }
        if (enabledCheats.isEmpty()) {
            toast(getString(R.string.cheat_none_enabled))
            return
        }
        enabledCheats.clear()
        renderCheats()
        applyCheats()
        saveEnabledCheats()
        updateCheatSubtitle()
        focusCheatDefault()
        toast(getString(R.string.cheat_all_off))
    }

    /** 整表下发：RetroCore 只排队，真正的 retro_cheat_reset/set 在仿真线程执行 */
    private fun applyCheats() {
        // 一条金手指可能由多段码组成（库里的 cht 用 `A+B+C`，MD 的 GG 码尤其常见），
        // 逐段下发；核心按 index 存放，同一条的多段共用同一个开关状态。
        core.setCheats(cheats.filterIndexed { i, _ -> i in enabledCheats }.flatMap { it.codes })
    }

    private fun confirmExit() {
        Nav.confirm(
            this,
            getString(R.string.game_exit_title),
            getString(R.string.game_exit_message_fmt, gameName),
            getString(R.string.game_exit_confirm),
            getString(R.string.game_exit_cancel)
        ) { exitGame() }
    }

    /** 退出前按设置自动存档；存档完成后再 finish，避免页面销毁把协程取消。 */
    private fun exitGame() {
        if (!core.running || !DisplaySettings.autoSaveOnExit(this)) {
            finish()
            return
        }
        toast(getString(R.string.game_exit_saving))
        lifecycleScope.launch {
            val ok = saveQuickStateNow()
            if (!ok) Log.w("NativeGame", "auto save on exit failed id=$gameId")
            finish()
        }
    }

    private fun toast(t: String) = Nav.toast(this, t)

    // ── 玩家分配 ───────────────────────────────────────────────────────
    /**
     * 设备 → 玩家。手柄按 0→3 占最小空位，4 个都占满后轮转共享（第 5 个手柄也能一起玩）；
     * 遥控器/键盘固定 1P 且不占槽位，否则真手柄接入时只能排到 2P。
     */
    private fun getPlayerId(deviceId: Int): Int {
        deviceToPlayer[deviceId]?.let { return it }
        if (deviceId in softDevices) return 0
        val dev = inputManager?.getInputDevice(deviceId)
        val isPad = dev != null && gamepads.isGamepad(dev)
        if (!isPad) {
            softDevices.add(deviceId)
            return 0
        }
        val used = deviceToPlayer.values.toSet()
        val free = (0 until MAX_PLAYER).firstOrNull { it !in used }
        val player = free ?: run {
            val shared = nextSharedPlayer
            nextSharedPlayer = (nextSharedPlayer + 1) % MAX_PLAYER
            shared
        }
        deviceToPlayer[deviceId] = player
        Log.d("PlayerMap", "手柄 device=$deviceId → player=$player" + (if (free == null) "（共享）" else ""))
        return player
    }

    /** 设备归属的玩家；遥控器/键盘算 1P，未登记返回 -1 */
    private fun playerOfDevice(deviceId: Int): Int =
        deviceToPlayer[deviceId] ?: if (deviceId in softDevices) 0 else -1

    /** 手柄拔出：释放槽位并清掉该设备的按键/轴，避免卡键与槽位泄漏 */
    private fun releaseDevice(deviceId: Int) {
        softDevices.remove(deviceId)
        deviceButtons.remove(deviceId)
        deviceAxisBits.remove(deviceId)
        val player = deviceToPlayer.remove(deviceId) ?: return
        pushBits(player)   // 重新聚合仍连在这个玩家上的其他设备
        Log.d("PlayerMap", "手柄移除 device=$deviceId 释放 player=$player")
    }

    private fun registerDeviceListener() {
        runCatching { inputManager?.registerInputDeviceListener(deviceListener, handler) }.onFailure { }
    }

    /** 记录/释放某设备按住的逻辑键（设备级状态，聚合时按位 OR） */
    private fun setDeviceButton(deviceId: Int, btn: GameButton, down: Boolean) {
        val held = deviceButtons.getOrPut(deviceId) { HashSet() }
        if (down) held.add(btn) else held.remove(btn)
        if (held.isEmpty()) deviceButtons.remove(deviceId)
    }

    /** 把该玩家名下所有设备的按键/轴按位 OR 后下发；一个设备松键不会清掉另一个 */
    private fun pushBits(player: Int) {
        var bits = 0
        for (deviceId in deviceButtons.keys + deviceAxisBits.keys) {
            if (playerOfDevice(deviceId) != player) continue
            deviceAxisBits[deviceId]?.let { bits = bits or it }
            deviceButtons[deviceId]?.let { held ->
                for (b in held) RETRO_BIT[b]?.let { bit -> bits = bits or (1 shl bit) }
            }
        }
        if (bits != padBits[player]) {
            padBits[player] = bits
            core.setInput(player, bits)
        }
    }

    /** 按该玩家的物理映射解释键码；摇杆 AXIS 也复用同一张表 */
    private fun mappedBit(player: Int, keyCode: Int): Int {
        val btn = KeySettings.logicalOf(player, keyCode) ?: return 0
        val bit = RETRO_BIT[btn] ?: return 0
        return 1 shl bit
    }

    private fun clearAllPad() {
        deviceButtons.clear()
        deviceAxisBits.clear()
        for (p in 0 until MAX_PLAYER) {
            if (padBits[p] != 0) {
                padBits[p] = 0
                core.setInput(p, 0)
            }
        }
    }

    // ── 按键路由 ───────────────────────────────────────────────────────
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (isFinishing) return super.dispatchKeyEvent(event)
        // 加载中 / 加载失败：任何退出意图直接 finish。原来这两段逐字重复，
        // 且加载中 BACK 会被 loading 层挡住，手柄用户"退不出去"。
        if (loadFailed || (!core.running && isLoading())) return handleExitWhileLoading(event)
        return when {
            cheatPanelVisible -> onKeyInCheatPanel(event)
            toolbarVisible -> onKeyInToolbar(event)
            else -> onKeyInGame(event)
        }
    }

    private fun isLoading(): Boolean = binding.loadingOverlay.isVisible

    /** 系统 BACK 统一走 OnBackPressedDispatcher（targetSdk 36 预测性返回兼容） */
    private fun handleSystemBack() {
        if (isFinishing) return
        if (loadFailed || (!core.running && isLoading())) {
            finish()
            return
        }
        when {
            cheatPanelVisible -> hideCheatPanel()
            toolbarVisible -> hideToolbar()
            else -> confirmExit()
        }
    }

    /** TV 遥控器 BACK 仍以按键事件到达，这里只用于放行给系统返回分发器 */
    @SuppressLint("GestureBackNavigation")
    private fun isSystemBack(event: KeyEvent): Boolean = event.keyCode == KeyEvent.KEYCODE_BACK

    private fun isExitIntent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_UP) return false
        return when (event.keyCode) {
            KeyEvent.KEYCODE_BUTTON_B,
            KeyEvent.KEYCODE_BUTTON_START,
            KeyEvent.KEYCODE_MENU -> true
            else -> false
        }
    }

    /** 加载阶段：只放行退出，其余按键全吞（避免未映射键乱焦点） */
    private fun handleExitWhileLoading(event: KeyEvent): Boolean {
        if (isSystemBack(event)) return super.dispatchKeyEvent(event)
        if (isExitIntent(event)) finish()
        return true
    }

    /**
     * 工具条模式：焦点交给按钮，只保留收起键。
     * 单行工具条，上/下方向键全部吞掉——否则焦点会掉到全屏的 SurfaceView 上，
     * 屏幕上没有任何焦点框，玩家会以为卡死。
     */
    private fun onKeyInToolbar(event: KeyEvent): Boolean {
        when (event.keyCode) {
            KeyEvent.KEYCODE_MENU -> {
                if (event.action == KeyEvent.ACTION_UP) hideToolbar()
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> return true
        }
        if (event.keyCode == KeySettings.menuHotkey && event.action == KeyEvent.ACTION_UP) {
            hideToolbar()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    /** 金手指面板模式：焦点在列表/按钮间，BACK 与菜单键关闭 */
    private fun onKeyInCheatPanel(event: KeyEvent): Boolean {
        when (event.keyCode) {
            KeyEvent.KEYCODE_MENU -> {
                if (event.action == KeyEvent.ACTION_UP) hideCheatPanel()
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                // 末行再按下：RecyclerView 会把搜索吞回自己肚子里，显式交给按钮
                if (event.action == KeyEvent.ACTION_UP && focusIsLastCheatRow()) {
                    if (binding.btnCheatAdd.isVisible) {
                        binding.btnCheatAdd.requestFocus()
                    } else {
                        binding.btnCheatOffAll.requestFocus()
                    }
                    return true
                }
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (event.action != KeyEvent.ACTION_UP) return super.dispatchKeyEvent(event)
                when {
                    // 首行再按上：标题不可聚焦，吞掉免得焦点流落到面板外
                    focusIsFirstCheatRow() -> return true
                    binding.btnCheatAdd.isFocused || binding.btnCheatOffAll.isFocused -> {
                        focusRow(cheatAdapter.itemCount - 1)
                        return true
                    }
                }
            }
        }
        if (event.keyCode == KeySettings.menuHotkey && event.action == KeyEvent.ACTION_UP) {
            hideCheatPanel()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    /** 游戏模式：按键 → 玩家位图；菜单键 / 遥控器 MENU / 长按 START 单击即呼出工具条 */
    private fun onKeyInGame(event: KeyEvent): Boolean {
        val devId = event.deviceId

        // ★ 还原 v0.0.16 的呼出方案（用户明确要求）：菜单热键整键归工具条，
        //   单击 UP 立刻呼出，**不再下发**给模拟器，也不要求长按。
        //   v0.0.19 曾改成"菜单键若也是游戏键 → 短按下发、长按呼出"，实测手感更差：
        //   玩家按了没反应（要按住 550ms），因此回退。
        if (event.keyCode == KeySettings.menuHotkey ||
            event.keyCode == KeyEvent.KEYCODE_MENU ||
            (event.keyCode == KeyEvent.KEYCODE_BUTTON_START &&
                event.repeatCount >= START_LONG_PRESS_REPEAT)
        ) {
            if (event.action == KeyEvent.ACTION_UP) {
                if (event.keyCode == KeyEvent.KEYCODE_BUTTON_START) {
                    // START 是游戏键：只有长按（repeat 够数）才算菜单
                    if (event.repeatCount >= START_LONG_PRESS_REPEAT) showToolbar()
                } else {
                    showToolbar()
                }
            }
            return true
        }

        // HOME 家族键（遥控器 KEYCODE_HOME 多数 ROM 被系统截走，能到达就一并处理；
        // 手柄 Guide/Home 键标准上报为 BUTTON_MODE）→ 呼出工具条：先存档/读档再退出才安全
        if (event.keyCode == KeyEvent.KEYCODE_HOME ||
            event.keyCode == KeyEvent.KEYCODE_BUTTON_MODE
        ) {
            if (event.action == KeyEvent.ACTION_UP) showToolbar()
            return true
        }

        if (isSystemBack(event)) return super.dispatchKeyEvent(event)

        // 只有该键在任意玩家映射里有意义时才分配玩家槽位：BACK/MENU/工具条键
        // 走的是各自的路由，先分配会让遥控器白占一个 P 位。
        if (KeySettings.isMappedForAnyPlayer(event.keyCode)) {
            val player = getPlayerId(devId)
            val btn = KeySettings.logicalOf(player, event.keyCode)
            if (btn != null) {
                when (event.action) {
                    KeyEvent.ACTION_DOWN -> setDeviceButton(devId, btn, true)
                    KeyEvent.ACTION_UP -> setDeviceButton(devId, btn, false)
                }
                pushBits(player)
                return true
            }
        }

        // ★ USB 手柄键兜底：任何来自手柄/摇杆、未被映射的键码一律吞掉，
        //   绝不放行给系统（放行 = 焦点乱跳/黑屏，就是"部分按键失灵"的根源）
        val isGamepad = event.source and (android.view.InputDevice.SOURCE_GAMEPAD or
                android.view.InputDevice.SOURCE_JOYSTICK) != 0
        return if (isGamepad && event.keyCode != KeyEvent.KEYCODE_UNKNOWN) true
        else super.dispatchKeyEvent(event)
    }

    /** 摇杆/方向轴 → 方向位（很多 USB 手柄的"方向"是 AXIS 不是 DPAD 键码） */
    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        val src = event.source and (android.view.InputDevice.SOURCE_JOYSTICK or
                android.view.InputDevice.SOURCE_GAMEPAD or
                android.view.InputDevice.SOURCE_DPAD)
        // 工具条/金手指面板打开时方向输入归焦点系统：这里必须放行给 super，
        // 系统才会把摇杆/十字键(hat 轴)合成 DPAD 按键驱动列表换行；
        // 若在此吞成游戏输入，面板里方向键完全失灵（街机金手指"无法聚焦"的根因）
        if (src == 0 || toolbarVisible || cheatPanelVisible) return super.onGenericMotionEvent(event)

        val devId = event.deviceId
        val player = getPlayerId(devId)
        var bits = 0
        val x = event.getAxisValue(MotionEvent.AXIS_X)
        val y = event.getAxisValue(MotionEvent.AXIS_Y)
        val hx = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hy = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        val dead = 0.45f
        if (x < -dead || hx < -dead) bits = bits or mappedBit(player, KeyEvent.KEYCODE_DPAD_LEFT)
        if (x > dead || hx > dead) bits = bits or mappedBit(player, KeyEvent.KEYCODE_DPAD_RIGHT)
        if (y < -dead || hy < -dead) bits = bits or mappedBit(player, KeyEvent.KEYCODE_DPAD_UP)
        if (y > dead || hy > dead) bits = bits or mappedBit(player, KeyEvent.KEYCODE_DPAD_DOWN)
        // 扳机：不少手柄把 L2/R2 报成 AXIS_BRAKE/AXIS_GAS 而不是按键码。
        // 只认这两根标准扳机轴（Z/RZ 在部分手柄上是右摇杆，会误触发 R）。
        val trigger = 0.75f
        if (event.getAxisValue(MotionEvent.AXIS_BRAKE) > trigger) {
            bits = bits or mappedBit(player, KeyEvent.KEYCODE_BUTTON_L1)
        }
        if (event.getAxisValue(MotionEvent.AXIS_GAS) > trigger) {
            bits = bits or mappedBit(player, KeyEvent.KEYCODE_BUTTON_R1)
        }
        if (bits == 0) deviceAxisBits.remove(devId) else deviceAxisBits[devId] = bits
        pushBits(player)
        return true
    }

    // ── 生命周期 ───────────────────────────────────────────────────────
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // 弹确认框/对话框会丢窗口焦点：此时按住的键收不到 UP，必须清掉，否则角色一直跑
        if (!hasFocus) clearAllPad()
    }

    override fun onResume() {
        super.onResume()
        // 切回来自动续玩：工具条是收起状态，玩家找不到"继续"，很容易以为卡死
        if (core.running && paused) {
            paused = false
            core.setPaused(false)
            binding.btnPause.text = getString(R.string.game_pause)
        }
    }

    override fun onPause() {
        super.onPause()
        clearAllPad()
        if (core.running) {
            paused = true
            core.setPaused(true)
            binding.btnPause.text = getString(R.string.game_resume)
        }
    }

    override fun onDestroy() {
        stopped = true
        handler.removeCallbacksAndMessages(null)
        binding.hintBar.removeCallbacks(hideHintBar)
        runCatching { inputManager?.unregisterInputDeviceListener(deviceListener) }.onFailure { }
        // 关键：等加载流水线（含 IO 里的 loadCore/start）彻底结束后再 stop，
        // 否则 nativeStop 的 dlclose 会和正在跑的 retro_run / load_game 并发 → UAF 崩溃。
        val job = loadJob
        val c = core
        Thread({
            runCatching { runBlocking { job?.join() } }.onFailure { }
            // 收尾线程里异常必须自己兜住：裸抛会走默认 UncaughtHandler 直接崩进程
            runCatching { c.stop() }.onFailure { }   // nativeStop 内部先落 SRAM，再 join 线程、dlclose
        }, "XbwCoreStop").start()
        super.onDestroy()
    }
}
