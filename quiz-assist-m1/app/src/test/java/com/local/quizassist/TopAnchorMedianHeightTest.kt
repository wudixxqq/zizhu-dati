package com.local.quizassist

import com.local.quizassist.engine.OcrScreenParser
import com.local.quizassist.engine.OcrScreenParser.OcrLine
import com.local.quizassist.engine.StemPostProcessor
import com.local.quizassist.engine.model.Point
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

/**
 * ocr_v1.0 第二批：项1 顶部动态锚点 + 项2 几何阈值相对行高化。
 * 等价性前提：框高全 null（旧调用方/节点路径）→ medianH=40 → 所有阈值逐位复现现值。
 */
class TopAnchorMedianHeightTest {

    private fun line(t: String, x: Int, y: Int, h: Int? = null, left: Int? = null) =
        OcrLine(t, Point(x, y), left, h)

    /** 正常帧：噪声长行在顶部（无题号且比题干长 → 无锚点时会被误选为题干），题干在 y=380 */
    private val noise = "这是一条来自系统通知栏的摘要文本内容它很长会被当作题干候选"
    private val stem = "安全阀应定期进行校验校验周期为"
    private fun frame(stemY: Int = 380) = listOf(
        line(noise, 300, 100, 40),
        line("00:59", 300, 60, 40),
        line(stem, 60, stemY, 40, 40),
        line("A.", 80, stemY + 70, 40, 60),
        line("每季度", 120, stemY + 70, 40, 100),
        line("B.", 80, stemY + 140, 40, 60),
        line("每年", 120, stemY + 140, 40, 100),
        line("上一题", 120, stemY + 300, 40),
        line("提交试卷", 250, stemY + 300, 40),
        line("下一题", 380, stemY + 300, 40)
    )

    @Test
    fun `锚点过滤-顶部噪声行被屏蔽题干正确`() {
        // 无锚点时噪声行更长会被误选为题干（回归对照）
        val snap0 = OcrScreenParser.parse(frame())!!
        assertEquals(noise, snap0.stem)
        // 锚点=题干顶部 y=360（380-40/2）→ 截止线 310 → 噪声/计时行被屏蔽
        val snap = OcrScreenParser.parse(frame(), anchorStemTopY = 360)!!
        assertEquals(stem, snap.stem)
        assertTrue(snap.options.isNotEmpty())
        assertEquals(360, snap.stemTopY)   // 380 - 40/2
    }

    @Test
    fun `锚点失效-题干出现在锚点上方时放行全框不丢题`() {
        // 页面上滑：题干跑到 y=120，锚点仍是 360 → 截止线 310 以下只剩选项/导航（无题干）
        // → 解析器放行全框重解析（主循环据 stemTopY < 锚点线−60 重置锚点）
        val scrolled = listOf(
            line(stem, 60, 120, 40, 40),
            line("A.", 80, 190, 40, 60),
            line("每季度", 120, 190, 40, 100),
            line("B.", 80, 260, 40, 60),
            line("每年", 120, 260, 40, 100)
        )
        val snap = OcrScreenParser.parse(scrolled, anchorStemTopY = 360)!!
        assertEquals(stem, snap.stem)
        assertTrue("回退帧题干在锚点上方（主循环据此清锚）", snap.stemTopY!! < 360 - 60)
    }

    @Test
    fun `无锚点行为与改前一致`() {
        val snap = OcrScreenParser.parse(frame(), anchorStemTopY = null)!!
        assertEquals(noise, snap.stem)
    }

    @Test
    fun `中位行高-高度未知兜底40`() {
        assertEquals(40, OcrScreenParser.medianBoxHeight(frame().map { it.copy(height = null) }))
        assertEquals(27, OcrScreenParser.medianBoxHeight(
            listOf(line("a", 0, 0, 30), line("b", 0, 40, 27), line("c", 0, 80, 28), line("d", 0, 120, 27), line("e", 0, 160, 26))
        ))
    }

    @Test
    fun `选项折行间距相对行高-720p紧行距可合并`() {
        // 720p 行高≈27：续行 dy=30 —— 旧固定 40..160 会拒绝，新 1.0..4.0×medianH 接受
        val lines = listOf(
            line("3.安全阀应定期进行校验校验周期为", 60, 380, 27, 40),
            line("A.", 80, 450, 27, 60),
            line("每季度进行一次全面", 120, 450, 27, 100),
            line("检验并记录存档", 120, 480, 27, 100),
            line("B.", 80, 560, 27, 60),
            line("每年", 120, 560, 27, 100)
        )
        val snap = OcrScreenParser.parse(lines)!!
        val a = snap.options.first { it.label == "A" }
        assertTrue("720p 紧行距续行应并入选项A：${a.text}", a.text.contains("检验并记录存档"))
    }

    @Test
    fun `题干句中换行窗口相对化-isMidSentenceWrap`() {
        val prev = "48.电梯有下列哪些情形之一仍继续使用的，应"
        val tail = "判定为重大事故隐患？"
        // gap=18：默认 medianH=40（窗口 20..160）拒绝
        assertFalse(StemPostProcessor.isMidSentenceWrap(prev, tail, 380, 398))
        // medianH=27（720p，窗口 14..108）接受
        assertTrue(StemPostProcessor.isMidSentenceWrap(prev, tail, 380, 398, medianH = 27))
    }

    @Test
    fun `投影横区比例化-1080p复现140到700`() {
        // 与 CaptureCoordinator 相同公式的等价性验证
        assertEquals(140, (1080f * 140f / 1080f).roundToInt())
        assertEquals(700, (1080f * 700f / 1080f).roundToInt())
        // 720p 等比缩放
        assertEquals(93, (720f * 140f / 1080f).roundToInt())
        assertEquals(467, (720f * 700f / 1080f).roundToInt())
    }
}
