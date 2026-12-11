package com.xbw.tv.ui.settings

import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.xbw.tv.R
import com.xbw.tv.XbwApplication
import com.xbw.tv.data.local.AppDatabase
import com.xbw.tv.data.update.UpdateChecker
import com.xbw.tv.data.update.UpdatePrompt
import com.xbw.tv.data.update.UpdateSettings
import com.xbw.tv.databinding.ActivitySettingsBinding
import com.xbw.tv.input.GamepadManager
import com.xbw.tv.input.KeySettings
import com.xbw.tv.input.MotionKeyBridge
import com.xbw.tv.ui.common.Nav
import com.xbw.tv.data.plugin.PluginRepository
import com.xbw.tv.ui.diagnose.DiagnoseActivity
import android.content.Intent
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * 设置页（方案模块 4）：
 *  - 手柄状态（热插拔实时刷新：GamepadManager StateFlow + 焦点行 click 时再扫一次）；
 *  - 菜单呼出键捕获：点行后进入"捕获模式"，下一次按任意手柄键即成为菜单键（方案 7.3）；
 *  - 注入方式切换（合成 / 直通）；
 *  - 缓存与最近玩过管理；按键映射重置。
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var gamepads: GamepadManager
    private var capturingHotkey = false
    private var hotkeyArmedAt = 0L
    private val hatX = intArrayOf(0)
    private val hatY = intArrayOf(0)
    private val stickX = intArrayOf(0)
    private val stickY = intArrayOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        gamepads = GamepadManager.get(this)

        binding.rowGamepad.setOnClickListener { gamepads.refresh(); refreshGamepad() }
        binding.rowHotkey.setOnClickListener { pickHotkey() }
        // 长按直接进捕获（老用户习惯的"点一下就按键"路径保留，不必先过一层弹窗）
        binding.rowHotkey.setOnLongClickListener { startHotkeyCapture(); true }
        binding.rowMapping.setOnClickListener {
            startActivity(Intent(this, KeyMappingActivity::class.java))
        }
        binding.rowDiagnose.setOnClickListener {
            startActivity(Intent(this, DiagnoseActivity::class.java))
        }
        binding.rowClearCache.setOnClickListener {
            lifecycleScope.launch {
                XbwApplication.repository(application).clearCache()
                Nav.toast(this@SettingsActivity, getString(R.string.toast_cleared))
                refreshCounters()
            }
        }
        binding.rowClearRecent.setOnClickListener {
            lifecycleScope.launch {
                AppDatabase.get(this@SettingsActivity).recentPlayDao().clear()
                Nav.toast(this@SettingsActivity, getString(R.string.toast_cleared_recent))
                refreshCounters()
            }
        }
        binding.rowPlugins.setOnClickListener {
            startActivity(Intent(this, com.xbw.tv.ui.plugin.PluginsActivity::class.java))
        }
        binding.rowResetMap.setOnClickListener {
            KeySettings.resetAll()
            Nav.toast(this@SettingsActivity, getString(R.string.toast_reset_done))
            refreshStatic()
        }
        binding.rowAutoUpdate.setOnClickListener {
            val on = !UpdateSettings.isAutoCheck(this)
            UpdateSettings.setAutoCheck(this, on)
            refreshUpdateRows()
        }
        binding.rowCheckUpdate.setOnClickListener { UpdatePrompt.checkNow(this) }
        binding.rowAbout.setOnClickListener {
            val ver = try {
                packageManager.getPackageInfo(packageName, 0).versionName
            } catch (e: Exception) { "?" }
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(getString(R.string.settings_about))
                .setMessage(getString(R.string.settings_about_body, ver))
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }

        // 手柄热插拔时 StateFlow 会变，订阅后角标实时刷新（之前只写了 gamepads.state，没 collect）
        lifecycleScope.launch {
            gamepads.state.collect { refreshGamepad() }
        }
        refreshStatic()
        refreshGamepad()
        refreshCounters()
        refreshUpdateRows()
    }

    /** 升级开关状态 + 当前版本号（版本号来自 BuildConfig，CI 用 -PappVersion 注入） */
    private fun refreshUpdateRows() {
        binding.valAutoUpdate.setText(
            if (UpdateSettings.isAutoCheck(this)) R.string.settings_auto_update_on
            else R.string.settings_auto_update_off
        )
        binding.valCurrentVersion.text = getString(R.string.update_version_fmt, UpdateChecker.currentVersion)
    }

    private fun refreshStatic() {
        binding.valHotkey.text = KeySettings.describeKeyCode(KeySettings.menuHotkey)
        // 只统计用户自填的源，内置源固定存在、显示出来没信息量
        val userCount = PluginRepository.sources(application).count { !it.builtin }
        binding.valPlugins.text = if (userCount == 0) {
            getString(R.string.plugins_none)
        } else {
            getString(R.string.plugins_count_fmt, userCount)
        }
    }

    private fun refreshGamepad() {
        val pads = gamepads.state.value
        if (pads.isEmpty()) {
            binding.valGamepad.text = getString(R.string.gamepad_none)
        } else {
            val names = pads.joinToString(" / ") { it.name }
            binding.valGamepad.text = getString(R.string.gamepad_connected_fmt, pads.size, names)
        }
    }

    private fun refreshCounters() {
        lifecycleScope.launch {
            val (games, recents) = XbwApplication.repository(application).cacheStats()
            binding.valCacheCount.text = "$games 条"
            binding.valRecentCount.text = "$recents 款"
        }
    }

    // ------------------------------------------------------------------
    // 菜单热键捕获：进入捕获模式后，onKeyDown 抓第一个非 BACK 的物理键
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // 菜单热键：优先给"预设列表"，其次才是"按任意键捕获"
    //   —— HOME / MENU 这类遥控器键在很多盒子上会被系统先截走，
    //      捕获模式里根本收不到；用列表点选才能可靠落库。
    // ------------------------------------------------------------------

    private fun pickHotkey() {
        val labels = arrayOf(
            getString(R.string.hotkey_capture_entry),
            getString(R.string.hotkey_preset_select),
            getString(R.string.hotkey_preset_menu),
            getString(R.string.hotkey_preset_home),
            getString(R.string.hotkey_preset_mode)
        )
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.settings_menu_key))
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> startHotkeyCapture()
                    1 -> saveHotkey(KeyEvent.KEYCODE_BUTTON_SELECT)
                    2 -> saveHotkey(KeyEvent.KEYCODE_MENU)
                    3 -> confirmHomeHotkey()
                    4 -> saveHotkey(KeyEvent.KEYCODE_BUTTON_MODE)
                }
            }
            .show()
    }

    /** HOME 是系统键：绝大多数 ROM 由 WindowManager 先截走，App 收不到，选了也只能退到桌面 */
    private fun confirmHomeHotkey() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.settings_menu_key))
            .setMessage(getString(R.string.hotkey_home_warning))
            .setPositiveButton(getString(R.string.hotkey_home_still)) { _, _ ->
                saveHotkey(KeyEvent.KEYCODE_HOME)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun saveHotkey(keyCode: Int) {
        KeySettings.setMenuHotkey(keyCode)
        Nav.toast(this, getString(R.string.hotkey_saved, KeySettings.describeKeyCode(keyCode)))
        refreshStatic()
    }

    private fun startHotkeyCapture() {
        capturingHotkey = true
        hotkeyArmedAt = SystemClock.uptimeMillis() + 280
        binding.hotkeyCaptureHint.visibility = View.VISIBLE
        binding.hotkeyCaptureHint.text = "请按下菜单键（USB 手柄/键盘均可，BACK 取消）；HOME/MENU 若没反应说明被系统截走，请用列表选"
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (capturingHotkey) {
            if (event.action != KeyEvent.ACTION_DOWN) return true
            if (event.repeatCount > 0) return true
            applyHotkey(MotionKeyBridge.bindCode(event))
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (capturingHotkey) {
            MotionKeyBridge.dispatchMotion(event, hatX, hatY, stickX, stickY) { code, down ->
                if (down) applyHotkey(code)
            }
            return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    private fun applyHotkey(keyCode: Int) {
        // 任何按键都允许绑定（音量键也算）；只挡"既无键码也无扫描码"的空事件
        if (!MotionKeyBridge.canBindAsHotkey(keyCode)) return
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            capturingHotkey = false
            binding.hotkeyCaptureHint.visibility = View.GONE
            return
        }
        if (SystemClock.uptimeMillis() < hotkeyArmedAt) return
        KeySettings.setMenuHotkey(keyCode)
        capturingHotkey = false
        binding.hotkeyCaptureHint.visibility = View.GONE
        Nav.toast(this, getString(R.string.hotkey_saved, MotionKeyBridge.describeBind(keyCode)))
        refreshStatic()
    }
}
