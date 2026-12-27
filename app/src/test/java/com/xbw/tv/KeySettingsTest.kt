package com.xbw.tv

import android.view.KeyEvent
import com.xbw.tv.input.GameButton
import com.xbw.tv.input.KeySettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 按键映射默认表（只读路径）：不依赖 SharedPreferences，直接验证
 * 物理键 → 逻辑键、玩家继承全局、未映射键判定与默认网页码。
 */
class KeySettingsTest {

    @Test
    fun `默认物理键映射到逻辑键`() {
        assertEquals(GameButton.A, KeySettings.logicalOf(0, KeyEvent.KEYCODE_BUTTON_A))
        assertEquals(GameButton.B, KeySettings.logicalOf(0, KeyEvent.KEYCODE_BUTTON_B))
        assertEquals(GameButton.START, KeySettings.logicalOf(0, KeyEvent.KEYCODE_BUTTON_START))
        assertEquals(GameButton.SELECT, KeySettings.logicalOf(0, KeyEvent.KEYCODE_BUTTON_SELECT))
        assertEquals(GameButton.UP, KeySettings.logicalOf(0, KeyEvent.KEYCODE_DPAD_UP))
        assertEquals(GameButton.RIGHT, KeySettings.logicalOf(0, KeyEvent.KEYCODE_DPAD_RIGHT))
    }

    @Test
    fun `未改键的玩家继承全局映射`() {
        for (player in 0 until KeySettings.PLAYER_COUNT) {
            assertEquals(GameButton.A, KeySettings.logicalOf(player, KeyEvent.KEYCODE_BUTTON_A))
            assertEquals(GameButton.START, KeySettings.logicalOf(player, KeyEvent.KEYCODE_BUTTON_START))
        }
    }

    @Test
    fun `任意玩家映射判定覆盖默认键且排除未映射键`() {
        assertTrue(KeySettings.isMappedForAnyPlayer(KeyEvent.KEYCODE_BUTTON_A))
        assertTrue(KeySettings.isMappedForAnyPlayer(KeyEvent.KEYCODE_DPAD_UP))
        assertFalse(KeySettings.isMappedForAnyPlayer(KeyEvent.KEYCODE_VOLUME_UP))
    }

    @Test
    fun `逻辑键默认网页码与站点约定一致`() {
        assertEquals("KeyX", KeySettings.webKeyOf(GameButton.A).code)
        assertEquals("KeyZ", KeySettings.webKeyOf(GameButton.B).code)
        assertEquals("Enter", KeySettings.webKeyOf(GameButton.START).code)
        assertEquals("ShiftLeft", KeySettings.webKeyOf(GameButton.SELECT).code)
    }
}
