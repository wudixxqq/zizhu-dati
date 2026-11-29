package com.local.quizassist

import com.local.quizassist.ui.AlertText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 悬浮窗提示区文本规范（docs/ui-mockup-floating-panel.html） */
class AlertTextTest {

    @Test
    fun `题干50字内原样展示`() {
        val s = "28.构成（）级重大危险源危险化学品罐区" // 21 字
        assertEquals(s, AlertText.stem(s))
    }

    @Test
    fun `题干超50字直接截断不加后缀`() {
        val s = "90.以下哪些关于特殊作业的条款，属于《化工和危险化学品生产经营企业重大生产安全事故隐患判定标准》中规定的重大生产安全事故隐患？"
        val out = AlertText.stem(s)
        assertEquals(s.take(50), out)
        assertEquals("严格 ≤50 字", 50, out.length)
    }

    @Test
    fun `截断阈值恰为50`() {
        val s50 = "一".repeat(50)
        val s51 = "一".repeat(51)
        assertEquals(s50, AlertText.stem(s50))
        assertEquals(s50, AlertText.stem(s51))
    }

    @Test
    fun `多选答案分隔展示并附屏幕字母`() {
        assertEquals(
            "一、二（C）",
            AlertText.answers(listOf("一、二"), "C")
        )
        assertEquals(
            "技术/安全/生产/设备（ABCD）",
            AlertText.answers(listOf("技术", "安全", "生产", "设备"), "ABCD")
        )
    }

    @Test
    fun `所有正确答案完整展示不截断`() {
        val a1 = "受限空间作业未连续监测可燃气体、有毒气体及氧气浓度" // 23 字
        val a2 = "动火作业或受限空间作业未按要求进行气体分析"
        val out = AlertText.answers(listOf(a1, a2), "AB")!!
        assertEquals("$a1/$a2（AB）", out)
    }

    @Test
    fun `无答案数据返回null由界面兜底`() {
        assertNull(AlertText.answers(emptyList(), ""))
    }

    @Test
    fun `规范常量`() {
        assertEquals(50, AlertText.STEM_MAX)
    }
}
