package com.local.quizassist

import com.local.quizassist.engine.OcrScreenParser
import com.local.quizassist.engine.SelectionDetector
import com.local.quizassist.engine.model.Point
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 导航按钮碎片 → 幻影选项 → 点前选中校验误报（真机 q90，2026-11-28 12:07）。
 *
 * 根因链（debug_capture.png 探针实锤）：
 * 1. 「上一题」按钮被 OCR 误读成 `F@253,1792` + `题@330,1791` 两个碎片；
 * 2. 「F」命中「独立字母块」规则 → pendingLabel=F → 「题」被登记为第 5 个幻影选项；
 * 3. 点前选中校验复用同一帧（maxAge 500ms），幻影选项扫描带 [0,318]×±45px
 *    正落在蓝色「上一题」按钮上 → 误判 SELECTED → 「点前已有非目标选项被选中(idx=4)」误报暂停。
 *
 * 修复：① 解析器丢弃导航行带（锚点±45px）内的非关键词碎片；
 * ② SelectionDetector 拒绝宽幅蓝色横条（圆点 ≤50px，按钮 ≥200px）。
 */
class NavFragmentPhantomTest {

    private fun line(t: String, x: Int, y: Int) = OcrScreenParser.OcrLine(t, Point(x, y))

    /** 真机 12:07 场景帧 OCR 行（悬浮窗区域 7 行已在运行时剔除，此处不含） */
    private val q90SceneLines = listOf(
        line("12:073", 124, 66), line("674", 955, 68),
        line("在线练习", 538, 161), line("00:13:30", 541, 319),
        line("总题目", 191, 396), line("已完成", 542, 396), line("未完成", 886, 396),
        line("195", 193, 454), line("89", 538, 454), line("106", 887, 454),
        line("多选题", 104, 623),
        line("90.以下哪些关于特殊作业的条款，属于《化工", 548, 685),
        line("和危险化学品生产经营企业重大生产安全事故", 532, 741),
        line("隐患判定标准》中规定的重大生产安全事故隐", 532, 800),
        line("患？", 86, 857),
        line("A. 受限空间作业未连续监测可燃气体、有", 586, 940),
        line("毒气体及氧气浓度", 240, 1038),
        line("B. 动火作业或受限空间作业未按要求进行", 600, 1137),
        line("气体分析", 145, 1237),
        line("C. 动火作业未按GB 30871的要求进行升", 594, 1335),
        line("级管理", 117, 1434),
        line("D. 特级动火作业未实现全过程视频监控", 575, 1533),
        line("提交试卷", 546, 1790),
        line("下一题", 813, 1790),
        line("题", 330, 1791),
        line("F", 253, 1792)
    )

    @Test
    fun `真机q90场景帧-导航碎片不再产生幻影选项`() {
        val snap = OcrScreenParser.parse(q90SceneLines)
        assertTrue("应解析出快照", snap != null)
        assertEquals("应只有 4 个真实选项（修复前为 5：F+题 幻影）", 4, snap!!.options.size)
        assertEquals(listOf(0, 1, 2, 3), snap.options.map { it.index })
        assertTrue("不应存在单字幻影选项", snap.options.none { it.text.length <= 1 })
        assertEquals("下一题按钮坐标不受影响", Point(813, 1790), snap.nextButtonCenter)
        assertTrue(snap.hasNextButton)
    }

    @Test
    fun `同帧变体-误读为L时同样无幻影`() {
        // 12:11 复采帧：同一按钮误读成「L」+「题」——防御不应依赖碎片的具体字形
        val lines = q90SceneLines.map { if (it.text == "F") line("L", 254, 1790) else it }
        val snap = OcrScreenParser.parse(lines)!!
        assertEquals(4, snap.options.size)
    }

    @Test
    fun `导航关键词缺失时不误删真实选项`() {
        // anchorY 无法确定（提交试卷/下一题都不在）：防御不生效，但真实选项解析不受影响
        val lines = q90SceneLines.filter {
            it.text != "提交试卷" && it.text != "下一题" && it.text != "题" && it.text != "F"
        }
        val snap = OcrScreenParser.parse(lines)!!
        assertEquals(4, snap.options.size)
    }

    // ---------- 修复②：SelectionDetector 宽幅蓝色横条防御 ----------

    @Test
    fun `导航按钮蓝色宽条不误判为选中`() {
        // 幻影选项扫描带 [0,318]×[1752,1830] 覆盖「上一题」按钮（x180..480 实心蓝）
        val button: (Int, Int) -> Int = { x, y ->
            if (x in 180..480 && y in 1745..1835) 0x2196F3 else 0xFFFFFFFF.toInt()
        }
        assertEquals(
            "横贯扫描带的蓝色按钮必须判未选中（修复前误判 SELECTED）",
            SelectionDetector.State.UNSELECTED,
            SelectionDetector.detect(button, 0, 318, 1752, 1830)
        )
    }

    @Test
    fun `真实圆点不受宽度防御影响`() {
        // 直径 50 的实心蓝点（真机实测尺寸）
        val dot: (Int, Int) -> Int = { x, y ->
            val dx = x - 116; val dy = y - 1031
            if (dx * dx + dy * dy <= 25 * 25) 0x0075FF else 0xFFFFFFFF.toInt()
        }
        assertEquals(
            SelectionDetector.State.SELECTED,
            SelectionDetector.detect(dot, 0, 218, 992, 1070)
        )
    }

    @Test
    fun `宽度阈值语义`() {
        // 圆点直径 ≈50 < 阈值 120 < 按钮宽 ≥200
        assertTrue(SelectionDetector.DOT_MAX_RUN_PX > 60)
        assertTrue(SelectionDetector.DOT_MAX_RUN_PX < 180)
    }
}
