package com.local.quizassist

import com.local.quizassist.engine.OcrScreenParser
import com.local.quizassist.engine.PanelMask
import com.local.quizassist.engine.model.Point
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 悬浮窗遮罩回归（2026-11-27 真机定位的翻页卡死根因）。
 *
 * 场景还原：答题完成后悬浮窗显示「上一题的题干」（onProgress 写入），
 * OCR 连页面带面板一起读出来；解析器选「最长的带题号行」当题干，
 * 面板上的旧题干（更长）覆盖了新页面的题干 → 翻页判定永远「未变化」。
 */
class PanelMaskTest {

    private fun line(text: String, x: Int, y: Int) =
        OcrScreenParser.OcrLine(text, Point(x, y))

    /** 真机场景：页面已是第 4 题，面板显示第 3 题的题干（更长） */
    private val frame = listOf(
        line("195", 193, 454),
        line("单选题", 104, 621),
        line("4.人体四大生命体征指的是：", 300, 700),        // 新页面题干（短）
        line("A. 呼吸、血压、心跳、瞳孔", 300, 800),
        line("B. 心跳、运动、呼吸、血压", 300, 860),
        line("C. 体温、呼吸、心跳、瞳孔", 300, 920),
        line("D. 体温、脉搏、呼吸、血压", 300, 980),
        line("上一题", 287, 1451), line("提交试卷", 545, 1452), line("下一题", 801, 1452),
        // 悬浮窗区域（右下角）：状态栏与面板消息里带上一题题干
        line("已暂停", 259, 1859),
        line("总题 4｜已答 3｜跳过 1｜歧义 0｜匹配率 76%", 400, 1954),
        line("3.创伤发生后,对颈部损伤患者,可使用()()", 500, 1994),   // 旧题干（更长！）
        line("开始", 270, 2101), line("继续", 419, 2101), line("停止", 568, 2101)
    )

    private val bounds = PanelMask.RectI(170, 1830, 1030, 2160)   // 真机面板位置

    @Test
    fun `不剔除面板时旧题干会污染解析结果`() {
        // 修复前的行为：旧题干（24 字）比新页面题干（13 字）长 → 被当成当前题干
        val snap = OcrScreenParser.parse(frame)!!
        assertEquals(
            "复现污染：旧题干被当成当前题干",
            "3.创伤发生后,对颈部损伤患者,可使用()()",
            snap.stem
        )
    }

    @Test
    fun `剔除面板区域后题干来自真实页面`() {
        val filtered = PanelMask.filterOut(frame, bounds)
        assertEquals(
            "面板区域 6 行应被剔除（已暂停/统计/旧题干/开始/继续/停止）",
            frame.size - 6, filtered.size
        )
        val snap = OcrScreenParser.parse(filtered)!!
        assertEquals("4.人体四大生命体征指的是：", snap.stem)
        assertEquals(4, snap.options.size)
        assertTrue("翻页按钮仍可识别", snap.nextButtonCenter != null)
    }

    @Test
    fun `边界带容差吸收OCR坐标误差`() {
        // 恰好贴着面板边界外 10px 的行：margin=12 时应被剔除
        val lines = listOf(line("3.上一题的残留", 175, 1825))
        assertEquals(0, PanelMask.filterOut(lines, bounds).size)
        // 远离面板的行不受影响
        val far = listOf(line("4.页面题干", 300, 700))
        assertEquals(1, PanelMask.filterOut(far, bounds).size)
    }

    @Test
    fun `边界未知时不过滤`() {
        assertEquals(frame.size, PanelMask.filterOut(frame, null).size)
    }

    @Test
    fun `页面行不在面板区域内时全部保留`() {
        val pageOnly = frame.filter { it.center.y < 1500 }
        assertEquals(pageOnly.size, PanelMask.filterOut(pageOnly, bounds).size)
    }
}
