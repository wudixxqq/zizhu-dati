package com.local.quizassist

import com.local.quizassist.engine.OcrScreenParser
import com.local.quizassist.engine.model.Point
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「下一题」按钮识别回归。
 *
 * 真机证据（2026-11-27 xaga 截图原始 OCR 输出）：
 *   上一题@287,1394 / 提交试卷@545,1395 / 下一題@802,1396（「題」为繁体 U+984C）
 * 两个按钮的像素位图逐行一致（页面渲染的是简体），是 ML Kit 简繁判别摇摆。
 *
 * 方案（用户拍板）：只认「下一」，排除「题」字；并要求与「上一题/提交试卷」同行。
 * 教训：悬浮窗状态栏的短碎片也含「下一」，无锚点约束时会把坐标落到悬浮窗上，
 * 实测一次误点正好落在「停止」按钮上，把练习停掉了。
 */
class OcrNextButtonMatchTest {

    private fun line(text: String, x: Int = 100, y: Int = 100) =
        OcrScreenParser.OcrLine(text, Point(x, y))

    /** q22.png 真实帧：按钮行为繁体「下一題」，同行有「上一题」锚点 */
    @Test
    fun `繁体下一題与锚点同行时识别为翻页按钮`() {
        val snap = OcrScreenParser.parse(
            listOf(
                line("22.异常工况现场处置时,同一装置区内超过()人或无关", 547, 683),
                line("A.", 171, 941), line("7", 235, 937),
                line("B.", 144, 1042), line("5", 236, 1039),
                line("C.", 180, 1138), line("6", 237, 1136),
                line("上一题", 287, 1394),
                line("提交试卷", 545, 1395),
                line("下一題", 802, 1396)
            )
        )!!
        assertTrue("繁体按钮行必须命中", snap.hasNextButton)
        assertEquals("坐标取自按钮行", Point(802, 1396), snap.nextButtonCenter)
    }

    @Test
    fun `短行下一与粘连噪声行都能命中`() {
        val snap = OcrScreenParser.parse(
            listOf(
                line("1.测试题干", 100, 400),
                line("A. 甲", 100, 500), line("B. 乙", 100, 560),
                line("上一题", 200, 700), line("下一", 800, 700)
            )
        )!!
        assertTrue(snap.hasNextButton)
        assertEquals(Point(800, 700), snap.nextButtonCenter)

        val snap2 = OcrScreenParser.parse(
            listOf(
                line("1.测试题干", 100, 400),
                line("A. 甲", 100, 500), line("B. 乙", 100, 560),
                line("上一題", 287, 1394), line("G下一題", 802, 1396)
            )
        )!!
        assertTrue("噪声粘连但与锚点同行，应命中", snap2.hasNextButton)
        assertEquals(Point(802, 1396), snap2.nextButtonCenter)
    }

    @Test
    fun `题干长行包含下一题不会被当成按钮`() {
        val snap = OcrScreenParser.parse(
            listOf(
                line("做完这题再点下一题继续作答流程", 300, 400),  // 15 字长行
                line("A. 甲", 100, 500), line("B. 乙", 100, 560),
                line("上一题", 200, 700)
            )
        )!!
        assertFalse("长行必须排除，否则按钮坐标会落在题干上", snap.hasNextButton)
        assertNull(snap.nextButtonCenter)
    }

    /** 悬浮窗碎片场景：短碎片含「下一」但远离锚点行 → 不允许当按钮 */
    @Test
    fun `悬浮窗碎片因不在锚点行被排除`() {
        val snap = OcrScreenParser.parse(
            listOf(
                line("1.测试题干", 100, 400),
                line("A. 甲", 100, 500), line("B. 乙", 100, 560),
                line("上一题", 287, 1394), line("提交试卷", 545, 1395),
                line("已暂停", 259, 1859),
                line("下一题」但未", 609, 1954),        // 面板状态文字被拆出的短碎片
                line("停止", 671, 2101)
            )
        )!!
        assertFalse("面板碎片的坐标会把点击引到「停止」上", snap.hasNextButton)
        assertNull(snap.nextButtonCenter)
    }

    @Test
    fun `没有锚点行时不猜测`() {
        val snap = OcrScreenParser.parse(
            listOf(
                line("1.测试题干", 100, 400),
                line("A. 甲", 100, 500), line("B. 乙", 100, 560),
                line("下一題", 800, 700)   // 上一题/提交试卷都没识别到
            )
        )!!
        assertFalse("锚点缺失时不点，防止坐标不可信", snap.hasNextButton)
        assertNull(snap.nextButtonCenter)
    }

    @Test
    fun `按钮优先取锚点同行的短行而不是包含下一题的长行`() {
        val snap = OcrScreenParser.parse(
            listOf(
                line("做完这题再点下一题继续作答流程", 300, 400),
                line("A. 甲", 100, 500), line("B. 乙", 100, 560),
                line("上一题", 287, 1394),
                line("下一題", 802, 1396)
            )
        )!!
        assertEquals(Point(802, 1396), snap.nextButtonCenter)
    }

    @Test
    fun `简体下一题仍然命中且翻页判定不变`() {
        val snap = OcrScreenParser.parse(
            listOf(
                line("1.测试题干", 100, 400),
                line("A. 甲", 100, 500), line("B. 乙", 100, 560),
                line("上一题", 200, 700), line("下一题", 800, 700)
            )
        )!!
        assertTrue(snap.hasNextButton)
        assertEquals(Point(800, 700), snap.nextButtonCenter)
    }
}
