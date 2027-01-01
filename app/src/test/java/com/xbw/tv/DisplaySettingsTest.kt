package com.xbw.tv

import com.xbw.tv.data.settings.DisplaySettings
import org.junit.Assert.assertEquals
import org.junit.Test

/** 画面比例 / 整数缩放的纯逻辑。 */
class DisplaySettingsTest {

    @Test
    fun `4比3 与 16比9 在 1080p 上居中留黑边`() {
        assertEquals(
            DisplaySettings.Size(1440, 1080),
            DisplaySettings.fitSize(1920, 1080, 256, 240, 0f, DisplaySettings.MODE_4_3)
        )
        assertEquals(
            DisplaySettings.Size(1920, 1080),
            DisplaySettings.fitSize(1920, 1080, 256, 240, 0f, DisplaySettings.MODE_16_9)
        )
        assertEquals(
            DisplaySettings.Size(960, 720),
            DisplaySettings.fitSize(1280, 720, 256, 240, 0f, DisplaySettings.MODE_4_3)
        )
    }

    @Test
    fun `自动模式优先使用核心上报比例`() {
        assertEquals(
            DisplaySettings.Size(1440, 1080),
            DisplaySettings.fitSize(1920, 1080, 304, 224, 4f / 3f, DisplaySettings.MODE_AUTO)
        )
        assertEquals(
            DisplaySettings.Size(1620, 1080),
            DisplaySettings.fitSize(1920, 1080, 240, 160, 3f / 2f, DisplaySettings.MODE_AUTO)
        )
    }

    @Test
    fun `自动模式核心未报比例时按 base 推断`() {
        // GBA 240x160 → 3:2
        assertEquals(
            DisplaySettings.Size(1620, 1080),
            DisplaySettings.fitSize(1920, 1080, 240, 160, 0f, DisplaySettings.MODE_AUTO)
        )
        // NES/SNES/MD/FBNeo 的 base 比例不是 4:3，但电视输出按 4:3 显示
        assertEquals(
            DisplaySettings.Size(1440, 1080),
            DisplaySettings.fitSize(1920, 1080, 256, 240, 0f, DisplaySettings.MODE_AUTO)
        )
    }

    @Test
    fun `像素完美按整数倍缩放`() {
        assertEquals(
            DisplaySettings.Size(1024, 960),
            DisplaySettings.fitSize(1920, 1080, 256, 240, 0f, DisplaySettings.MODE_PIXEL)
        )
        assertEquals(
            DisplaySettings.Size(1440, 960),
            DisplaySettings.fitSize(1920, 1080, 240, 160, 0f, DisplaySettings.MODE_PIXEL)
        )
    }

    @Test
    fun `无效尺寸安全兜底`() {
        assertEquals(
            DisplaySettings.Size(1, 1),
            DisplaySettings.fitSize(0, 0, 256, 240, 0f, DisplaySettings.MODE_AUTO)
        )
        assertEquals(
            DisplaySettings.Size(1920, 1080),
            DisplaySettings.fitSize(1920, 1080, 0, 0, 0f, DisplaySettings.MODE_AUTO)
        )
    }
}
