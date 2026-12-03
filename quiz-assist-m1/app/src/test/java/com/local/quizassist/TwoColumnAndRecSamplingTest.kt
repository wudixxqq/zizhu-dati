package com.local.quizassist

import com.local.quizassist.engine.OcrScreenParser
import com.local.quizassist.engine.model.Point
import com.local.quizassist.ocr.ppocr.PpOcrCore
import com.local.quizassist.ocr.ppocr.RecParams
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ocr_v1.0 第三批：
 * 项4.1 双列并排选项的续行隔离；
 * 项5.2 recPreprocess 大字框（srcH > imgH×1.5）4 邻域等权平均防细笔画走样断裂。
 */
class TwoColumnAndRecSamplingTest {

    private fun line(t: String, x: Int, y: Int) = OcrScreenParser.OcrLine(t, Point(x, y))

    @Test
    fun `双列并排选项-左列续行不再被右列吞掉`() {
        // 同一水平行左右两列：A.(150,450) B.(650,450)；各自折行续行在 y=490（dy=40 贴行距）
        // 旧实现只跟踪「最近选项」= B → 左列续行「保持呼吸道通畅」被错拼进 B
        val snap = OcrScreenParser.parse(
            listOf(
                line("触电急救应分秒必争，一经明确心跳呼吸停止的诊断，应立即", 300, 300),
                line("A.清除口腔内异物", 150, 450),
                line("B.心脏按压", 650, 450),
                line("保持呼吸道通畅", 150, 490),
                line("频率每分钟一百次", 650, 490),
                line("上一题", 120, 700),
                line("提交试卷", 250, 700),
                line("下一题", 380, 700)
            )
        )!!
        val a = snap.options.first { it.label == "A" }
        val b = snap.options.first { it.label == "B" }
        assertTrue("左列续行应并入A：text=${a.text}", a.text.contains("保持呼吸道通畅"))
        assertTrue("右列续行应并入B：text=${b.text}", b.text.contains("频率每分钟一百次"))
        assertTrue("A 不应混入右列文字", !a.text.contains("频率"))
        assertTrue("B 不应混入左列文字", !b.text.contains("呼吸道"))
    }

    @Test
    fun `大字框面积平均采样-单像素细线不再被双线性漏采`() {
        // 200×120 源框（srcH=119 > 48×1.5=72 → 面积平均档生效）：
        // 白色背景 + 第 61 行 1px 黑色细横线。输出第 25 行采样点 sy≈61.98：
        // 单点双线性 98% 权重落在 62 行白区（细线几乎消失，归一化≈0.96）；
        // 4 邻域等权平均把 61 行黑线计入一半（归一化≈0）。
        val w = 200; val h = 120
        val argb = IntArray(w * h) { 0xFFFFFFFF.toInt() }
        for (x in 0 until w) argb[61 * w + x] = 0xFF000000.toInt()
        val quad = floatArrayOf(0f, 0f, (w - 1).toFloat(), 0f, (w - 1).toFloat(), (h - 1).toFloat(), 0f, (h - 1).toFloat())
        val (out, dstW) = PpOcrCore.recPreprocess(argb, w, h, quad, RecParams(), null)
        // 通道 c=1（G）第 25 行中段像素
        val idx = 1 * 48 * dstW + 25 * dstW + dstW / 2
        val v = out[idx]
        assertTrue("细线应被面积平均保留（v=$v，双线性单点会≈0.96 漏采）", v < 0.6f)
    }

    @Test
    fun `现机行高不触发面积平均-小字框数值不变`() {
        // 200×60 源框（srcH=59 < 72 → 保持单点双线性）：同一细线场景仅作冒烟，
        // 输出尺寸与无 NaN 即合格（真实回归由 12 项推理夹具测试把关）
        val w = 200; val h = 60
        val argb = IntArray(w * h) { 0xFFFFFFFF.toInt() }
        for (x in 0 until w) argb[30 * w + x] = 0xFF000000.toInt()
        val quad = floatArrayOf(0f, 0f, (w - 1).toFloat(), 0f, (w - 1).toFloat(), (h - 1).toFloat(), 0f, (h - 1).toFloat())
        val (out, dstW) = PpOcrCore.recPreprocess(argb, w, h, quad, RecParams(), null)
        assertTrue(out.size == 3 * 48 * dstW)
        assertTrue(out.none { it.isNaN() })
    }
}
