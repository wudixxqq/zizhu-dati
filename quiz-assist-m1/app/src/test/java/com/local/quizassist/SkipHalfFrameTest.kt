package com.local.quizassist

import com.local.quizassist.engine.FlowPolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ocr_v1.0 优化项3：Skip 半帧自愈的判据（纯函数）。
 * 主循环侧重采编排依赖 Android 服务不在此测；判据与常量全部可 JVM 回归。
 */
class SkipHalfFrameTest {

    @Test
    fun `选项不足2个判半帧`() {
        assertTrue(FlowPolicy.isHalfRenderedFrame("这是一道足够长的完整题干应当判定为完整帧？", 1))
        assertTrue(FlowPolicy.isHalfRenderedFrame("这是一道足够长的完整题干应当判定为完整帧？", 0))
    }

    @Test
    fun `题干过短判半帧`() {
        assertTrue(FlowPolicy.isHalfRenderedFrame("下列哪些是隐患？", 4))
    }

    @Test
    fun `尾部无结束符判半帧`() {
        // 长题干但末尾还在渲染（无标点收尾）
        assertTrue(
            FlowPolicy.isHalfRenderedFrame("生产经营单位应当对从业人员进行安全生产教育和培", 4)
        )
    }

    @Test
    fun `完整帧不触发重采`() {
        assertFalse(
            FlowPolicy.isHalfRenderedFrame("生产经营单位应当对从业人员进行安全生产教育（ ）", 4)
        )
        assertFalse(
            FlowPolicy.isHalfRenderedFrame("下列哪些情形应判定为重大事故隐患？", 4)
        )
        assertFalse(
            FlowPolicy.isHalfRenderedFrame("骨折伤员固定伤处力求稳妥牢固。", 2)
        )
    }

    @Test
    fun `重采参数为单次450ms`() {
        assertTrue(FlowPolicy.SKIP_RETRY_DELAY_MS in 300L..800L)
    }
}
