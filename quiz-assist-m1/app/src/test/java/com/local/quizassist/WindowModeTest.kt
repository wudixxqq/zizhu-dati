package com.local.quizassist

import com.local.quizassist.engine.WindowMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** MIUI 小窗检测回归：小窗时截屏边缘是桌面暗条，点击会错位，必须暂停 */
class WindowModeTest {

    @Test
    fun `桌面暗条判定为小窗`() {
        // 黑色桌面边缘：亮度 ≈ 0-30
        assertTrue(WindowMode.isDarkStrip(List(20) { 10 }))
        assertTrue(WindowMode.isDarkStrip(List(20) { 25 }))
    }

    @Test
    fun `全屏页面边缘为亮色不算小窗`() {
        assertFalse(WindowMode.isDarkStrip(List(20) { 245 }))   // 白色页面
        assertFalse(WindowMode.isDarkStrip(List(20) { 180 }))   // 浅灰卡片
    }

    @Test
    fun `样本不足不判定`() {
        assertEquals(false, WindowMode.isDarkStrip(List(4) { 10 }))
    }

    @Test
    fun `阈值语义`() {
        assertEquals(60.0, WindowMode.DARK_STRIP_LUM_THRESHOLD, 1e-9)
        assertEquals(8, WindowMode.MIN_SAMPLES)
    }
}
