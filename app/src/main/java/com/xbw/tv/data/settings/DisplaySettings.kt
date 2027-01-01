package com.xbw.tv.data.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlin.math.roundToInt

/**
 * 游戏画面与自动存读档设置。
 *
 * 画面比例：
 *  - auto：优先用核心上报的 aspect_ratio；核心没报时按 base 宽高推断（GBA 3:2，其余 4:3）；
 *  - 4:3 / 16:9：强制按指定比例居中显示，左右/上下留黑边；
 *  - pixel：按核心 base 宽高做整数倍缩放（像素完美，不拉伸）。
 */
object DisplaySettings {

    const val MODE_AUTO = "auto"
    const val MODE_4_3 = "4:3"
    const val MODE_16_9 = "16:9"
    const val MODE_PIXEL = "pixel"
    val MODES = listOf(MODE_AUTO, MODE_4_3, MODE_16_9, MODE_PIXEL)

    private const val PREFS = "xbw_display"
    private const val KEY_ASPECT = "aspect_mode"
    private const val KEY_AUTO_SAVE = "auto_save_on_exit"
    private const val KEY_AUTO_LOAD = "auto_load_on_start"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun aspectMode(context: Context): String =
        prefs(context).getString(KEY_ASPECT, MODE_AUTO)?.takeIf { it in MODES } ?: MODE_AUTO

    fun setAspectMode(context: Context, mode: String) {
        prefs(context).edit {
            putString(KEY_ASPECT, mode.takeIf { it in MODES } ?: MODE_AUTO)
        }
    }

    fun autoSaveOnExit(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_SAVE, true)

    fun setAutoSaveOnExit(context: Context, on: Boolean) {
        prefs(context).edit { putBoolean(KEY_AUTO_SAVE, on) }
    }

    fun autoLoadOnStart(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_LOAD, true)

    fun setAutoLoadOnStart(context: Context, on: Boolean) {
        prefs(context).edit { putBoolean(KEY_AUTO_LOAD, on) }
    }

    data class Size(val width: Int, val height: Int)

    /**
     * 纯逻辑：在 [screenW]×[screenH] 的容器里，按 [mode] 计算 SurfaceView 的目标尺寸。
     * 居中由布局的 layout_gravity=center 完成，这里只算宽高。
     */
    fun fitSize(
        screenW: Int,
        screenH: Int,
        baseW: Int,
        baseH: Int,
        coreAspect: Float,
        mode: String
    ): Size {
        if (screenW <= 0 || screenH <= 0) {
            return Size(screenW.coerceAtLeast(1), screenH.coerceAtLeast(1))
        }
        if (mode == MODE_PIXEL && baseW > 0 && baseH > 0) {
            val scale = minOf(screenW / baseW, screenH / baseH).coerceAtLeast(1)
            return Size(
                (baseW * scale).coerceAtMost(screenW),
                (baseH * scale).coerceAtMost(screenH)
            )
        }
        val aspect = when (mode) {
            MODE_4_3 -> 4f / 3f
            MODE_16_9 -> 16f / 9f
            else -> autoAspect(baseW, baseH, coreAspect)
        }
        if (aspect <= 0f) return Size(screenW, screenH)
        val screenAspect = screenW.toFloat() / screenH
        return if (screenAspect > aspect) {
            val h = screenH
            val w = (h * aspect).roundToInt().coerceIn(1, screenW)
            Size(w, h)
        } else {
            val w = screenW
            val h = (w / aspect).roundToInt().coerceIn(1, screenH)
            Size(w, h)
        }
    }

    private fun autoAspect(baseW: Int, baseH: Int, coreAspect: Float): Float {
        if (coreAspect > 0.01f) return coreAspect
        if (baseW > 0 && baseH > 0) {
            val ratio = baseW.toFloat() / baseH
            return if (ratio in 1.45f..1.55f) 3f / 2f else 4f / 3f
        }
        return 0f
    }
}
