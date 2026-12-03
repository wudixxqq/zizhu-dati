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
            "面板区域 6 行 + 顶部带 1 行（统计数 195@454）应被剔除",
            frame.size - 7, filtered.size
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
    fun `边界未知时仍按文本黑名单剔除自家UI`() {
        // 面板边界未知（bounds=null）时，坐标过滤失效，但自家 UI 文本黑名单仍生效：
        // 「已暂停」「总题…匹配率…」是面板专属文案，无论坐标都不该进解析。
        val filtered = PanelMask.filterOut(frame, null)
        assertTrue("已暂停应被文本黑名单剔除", filtered.none { it.text == "已暂停" })
        assertTrue("统计行应被文本黑名单剔除", filtered.none { it.text.startsWith("总题") })
        // 真实页面题干/选项/按钮不受影响
        assertTrue("新题干保留", filtered.any { it.text.startsWith("4.人体四大") })
        assertTrue("翻页按钮保留", filtered.any { it.text == "下一题" })
    }

    @Test
    fun `区域识别中幻影即使不在面板内也剔除`() {
        // 真机 2026-11-29 13:57 q18：区域 LOCK 标签「区域识别中」画在区域框上沿外、
        // 叠在青色进度卡上，被 OCR 读成「区域识别4」→ 幻影选项 idx=0 → 点前校验误停。
        val phantom = listOf(
            line("区域识别4", 119, 479),
            line("区域识别中", 119, 479),
            line("A. 体温、脉搏、呼吸、血压", 300, 900)
        )
        // 即使 bounds=null（幻影坐标在面板外），文本黑名单也必须剔除它
        val filtered = PanelMask.filterOut(phantom, null)
        assertEquals("两条区域标签都应被剔除", 1, filtered.size)
        assertTrue("只剩真实选项", filtered[0].text.startsWith("A."))
    }

    @Test
    fun `长题干含暂停字样不误杀`() {
        // 保守规则：>14 字的行不按短文本黑名单过滤，避免误杀真实题干
        val stem = line("某装置因检修已暂停进料，恢复前应确认安全条件", 300, 700)
        assertEquals(1, PanelMask.filterOut(listOf(stem), null).size)
    }

    @Test
    fun `页面行不在面板区域内时全部保留`() {
        // 顶部带 [0,475] 之外的页面行（本场景面板在底部，顶部带独立生效）
        val pageOnly = frame.filter { it.center.y in 476..1500 }
        assertEquals(pageOnly.size, PanelMask.filterOut(pageOnly, bounds).size)
    }

    @Test
    fun `顶部固定带边界值0与475`() {
        val at0 = line("4.题干在y0", 300, 0)
        val at475 = line("4.题干在带底", 300, 475)
        val at476 = line("4.题干在带外", 300, 476)
        val out = PanelMask.filterOut(listOf(at0, at475, at476), null)
        assertEquals("0 与 475（含）抛弃，476 保留", listOf("4.题干在带外"), out.map { it.text })
    }

    @Test
    fun `固定带与面板边界无关`() {
        // 方案1 语义：即使 bounds 在底部（不覆盖顶部），0~475 带内行仍被抛弃
        val top = line("195", 193, 454)
        assertEquals(0, PanelMask.filterOut(listOf(top), PanelMask.RectI(170, 1830, 1030, 2160)).size)
    }

    @Test
    fun `策略接口可替换为动态实现且无需改动filterOut`() {
        val saved = PanelMask.topBandPolicy
        try {
            // 预留升级路径示例：动态取 bounds.bottom + 50
            PanelMask.topBandPolicy = PanelMask.TopBandPolicy { y, b -> b != null && y <= b.bottom + 50 }
            val topBounds = PanelMask.RectI(16, 0, 1052, 425)
            assertEquals(0, PanelMask.filterOut(listOf(line("4.题干", 300, 470)), topBounds).size)
            assertEquals(1, PanelMask.filterOut(listOf(line("4.题干", 300, 476)), topBounds).size)
            // 动态策略在 bounds=null 时不剔除（区别于固定带）
            assertEquals(1, PanelMask.filterOut(listOf(line("4.题干", 300, 470)), null).size)
            // 裁剪本地坐标场景可整体关闭顶部带
            PanelMask.topBandPolicy = PanelMask.NoTopBand
            assertEquals(1, PanelMask.filterOut(listOf(line("195", 193, 454)), null).size)
        } finally {
            PanelMask.topBandPolicy = saved
        }
    }
}
