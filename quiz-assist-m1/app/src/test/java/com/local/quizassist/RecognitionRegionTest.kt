package com.local.quizassist

import com.local.quizassist.engine.RecognitionRegion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 手动识别区域状态机与钳制逻辑（docs 需求：三态切换 + 边界限制） */
class RecognitionRegionTest {

    @Test
    fun `默认关闭-全屏自动识别`() {
        RecognitionRegion.clear()
        assertEquals(RecognitionRegion.Mode.OFF, RecognitionRegion.mode)
        assertFalse(RecognitionRegion.isActive())
    }

    @Test
    fun `beginEdit给合理默认区域并激活`() {
        RecognitionRegion.clear()
        RecognitionRegion.beginEdit(1080, 2400)
        assertEquals(RecognitionRegion.Mode.EDIT, RecognitionRegion.mode)
        assertTrue(RecognitionRegion.isActive())
        val r = RecognitionRegion.rect
        assertTrue("默认区域必须在屏内", r.left >= 0 && r.top >= 0 && r.right <= 1080 && r.bottom <= 2400)
        assertTrue("默认区域宽高足够识别题干+选项", r.right - r.left > 600 && r.bottom - r.top > 600)
    }

    @Test
    fun `三态流转 关-调-开`() {
        RecognitionRegion.clear()
        RecognitionRegion.beginEdit(1080, 2400)
        RecognitionRegion.lock()
        assertEquals(RecognitionRegion.Mode.LOCK, RecognitionRegion.mode)
        RecognitionRegion.clear()
        assertEquals(RecognitionRegion.Mode.OFF, RecognitionRegion.mode)
    }

    @Test
    fun `OFF态不接受矩形更新`() {
        RecognitionRegion.clear()
        val before = RecognitionRegion.rect
        RecognitionRegion.setRect(com.local.quizassist.engine.PanelMask.RectI(10, 10, 500, 500))
        assertEquals("OFF 态 setRect 应无效", before, RecognitionRegion.rect)
    }

    @Test
    fun `clampRect-拖出屏幕被钳回边界`() {
        val r = RecognitionRegion.clampRect(900, 2200, 500, 500, 1080, 2400)
        assertEquals(1080, r.right)
        assertEquals(2400, r.bottom)
        assertTrue(r.left >= 0 && r.top >= 0)
    }

    @Test
    fun `clampRect-负坐标与零宽高兜底最小尺寸`() {
        val r = RecognitionRegion.clampRect(-300, -200, 50, 10, 1080, 2400)
        assertEquals(0, r.left)
        assertEquals(0, r.top)
        assertTrue(r.right - r.left >= RecognitionRegion.minSizePx)
        assertTrue(r.bottom - r.top >= RecognitionRegion.minSizePx)
    }

    @Test
    fun `clampRect-拖过对边反向仍可归一`() {
        // 右边缘拖到左边以左（模拟反向拖拽）：宽度按 abs 传入后仍须 ≥ 最小尺寸
        val r = RecognitionRegion.clampRect(400, 300, 20, 600, 1080, 2400)
        assertTrue(r.right - r.left >= RecognitionRegion.minSizePx)
        assertTrue(r.bottom - r.top >= RecognitionRegion.minSizePx)
        assertTrue(r.right <= 1080 && r.bottom <= 2400)
    }

    @Test
    fun `最小尺寸语义`() {
        assertEquals(120, RecognitionRegion.minSizePx)
    }
}
