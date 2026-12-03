package com.local.quizassist

import com.local.quizassist.engine.StemPostProcessor
import com.local.quizassist.engine.StemPostProcessor.WrapLine
import com.local.quizassist.engine.model.Point
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 优化项1（题干匹配 v3.0）：断行智能拼接增强。
 * - 左对齐误差校验：居中/右对齐元素（统计卡、按钮）左缘明显偏移 → 拒绝并入题干；
 * - 新题号截断：`^\d+[.、．]` 任意位数——防跨题并框（年份 2026. 开头的续行保守不并）。
 */
class WrapMergeAlignTest {

    private val head = "48.电梯有下列哪些情形之一仍继续使用的，应"
    private val tail = "判定为重大事故隐患？"

    @Test
    fun `左对齐一致-句中换行正常合并`() {
        val merged = StemPostProcessor.mergeWrappedBoxes(
            listOf(
                WrapLine(head, Point(240, 380), 60),
                WrapLine(tail, Point(160, 430), 62)
            )
        )
        assertEquals(1, merged.size)
        assertEquals(head + tail, merged[0].text)
    }

    @Test
    fun `左缘明显偏移-拒绝并入防跨元素误拼`() {
        // 续行左缘 300（居中元素）与前行 60 相差 >40px → 不合并，留给截断容错通道
        val merged = StemPostProcessor.mergeWrappedBoxes(
            listOf(
                WrapLine(head, Point(240, 380), 60),
                WrapLine(tail, Point(540, 430), 300)
            )
        )
        assertEquals("左缘偏移必须拒绝合并", 2, merged.size)
    }

    @Test
    fun `左缘未知-保持既有行为不拦截`() {
        val merged = StemPostProcessor.mergeWrappedBoxes(
            listOf(
                WrapLine(head, Point(240, 380)),
                WrapLine(tail, Point(160, 430))
            )
        )
        assertEquals(1, merged.size)
    }

    @Test
    fun `任意位数新题号截断-防跨题并框`() {
        // 下一行以「49.」新题号开头 → 截断
        val merged = StemPostProcessor.mergeWrappedBoxes(
            listOf(
                WrapLine(head, Point(240, 380), 60),
                WrapLine("49.起重机械定期检查要求", Point(240, 430), 60)
            )
        )
        assertEquals(2, merged.size)
        // 4 位数字+点号（年份形态）同样保守截断
        val merged2 = StemPostProcessor.mergeWrappedBoxes(
            listOf(
                WrapLine("该标准自", Point(240, 380), 60),
                WrapLine("2026.9.30起施行", Point(240, 430), 60)
            )
        )
        assertEquals(2, merged2.size)
    }

    @Test
    fun `旧pair入口行为不变`() {
        val merged = StemPostProcessor.mergeWrapped(
            listOf(head to Point(240, 380), tail to Point(160, 430))
        )
        assertEquals(1, merged.size)
        assertEquals(head + tail, merged[0].first)
    }
}
