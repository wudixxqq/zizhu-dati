package com.local.quizassist

import com.local.quizassist.ocr.ppocr.DetParams
import com.local.quizassist.ocr.ppocr.PpOcrCore
import com.local.quizassist.ocr.ppocr.RecParams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PP-OCR 管线核心（纯 Kotlin 部分）的合成数据单测：
 * det 预处理、DB 后处理、单应矩阵、透视裁剪、CTC 解码。
 */
class PpOcrCoreTest {

    // ---------- det 预处理 ----------

    @Test
    fun `det预处理-尺寸缩放与32对齐与归一化`() {
        // 200x100 均匀灰 (RGB 128,128,128)，limitSideLen=960 → 不缩放，pad 到 224x96? 200→224? 200/32=6.25→192? ceil→224
        val w = 200; val h = 100
        val argb = IntArray(w * h) { (0xFF shl 24) or (128 shl 16) or (128 shl 8) or 128 }
        val d = PpOcrCore.detPreprocess(argb, w, h, DetParams(limitSideLen = 960))
        assertEquals(0, d.w % 32)
        assertEquals(0, d.h % 32)
        assertTrue("pad 不小于内容", d.w >= 200 && d.h >= 100)
        // 通道 0 = B：(128/255 - 0.485)/0.229
        val expect = (128f / 255f - 0.485f) / 0.229f
        assertEquals(expect, d.data[0 * d.h * d.w], 0.01f)
        // 填充区保持 0
        assertEquals(0f, d.data[d.h * d.w - 1], 0f)
    }

    @Test
    fun `det预处理-长边限制`() {
        val w = 1080; val h = 2400
        val argb = IntArray(w * h) { 0xFFFFFFFF.toInt() }
        val d = PpOcrCore.detPreprocess(argb, w, h, DetParams(limitSideLen = 960))
        assertTrue("长边受限于 limitSideLen+align 容差", kotlin.math.max(d.w, d.h) <= 960 + 128)
        // 内容区比例保持（2400:1080 ≈ 2.22）
        val ratio = d.contentH.toFloat() / d.contentW
        assertTrue("宽高比近似不变: $ratio", kotlin.math.abs(ratio - 2400f / 1080f) < 0.05f)
    }

    // ---------- DB 后处理 ----------

    @Test
    fun `db后处理-两个矩形块按y排序返回`() {
        val mapW = 600; val mapH = 300
        val prob = FloatArray(mapW * mapH)
        fun blob(x0: Int, y0: Int, x1: Int, y1: Int, v: Float) {
            for (y in y0..y1) for (x in x0..x1) prob[y * mapW + x] = v
        }
        blob(50, 40, 250, 70, 0.9f)     // 上行
        blob(50, 120, 250, 150, 0.85f)  // 下行
        val boxes = PpOcrCore.dbPostProcess(prob, mapH, mapW, mapH, mapW, mapW, mapH, DetParams())
        assertEquals(2, boxes.size)
        // 自上而下
        val y0 = (boxes[0][1] + boxes[0][3] + boxes[0][5] + boxes[0][7]) / 4
        val y1 = (boxes[1][1] + boxes[1][3] + boxes[1][5] + boxes[1][7]) / 4
        assertTrue("排序 $y0 < $y1", y0 < y1)
        assertTrue("中心 y 接近 (55, 135)：$y0 $y1", kotlin.math.abs(y0 - 55) < 10 && kotlin.math.abs(y1 - 135) < 10)
        // unclip 后宽度应大于原块宽 200
        val bw = hypot(boxes[0][0] - boxes[0][2].toDouble(), boxes[0][1] - boxes[0][3].toDouble())
        assertTrue("unclip 扩张: $bw", bw > 200)
    }

    @Test
    fun `db后处理-低置信度块被过滤`() {
        val mapW = 400; val mapH = 200
        val prob = FloatArray(mapW * mapH)
        for (y in 30..60) for (x in 30..200) prob[y * mapW + x] = 0.3f // 高于 thresh(0.2) 低于 boxThresh(0.4)
        val boxes = PpOcrCore.dbPostProcess(prob, mapH, mapW, mapH, mapW, mapW, mapH, DetParams())
        assertTrue("boxThresh 应过滤", boxes.isEmpty())
    }

    @Test
    fun `db后处理-缩放回映射`() {
        // 概率图 480x960（对应原图 1080x2400 的缩放），块中心 (240, 480) → 原图约 (540, 1200)
        val mapW = 480; val mapH = 960
        val prob = FloatArray(mapW * mapH)
        for (y in 460..500) for (x in 140..340) prob[y * mapW + x] = 0.95f
        val boxes = PpOcrCore.dbPostProcess(prob, mapH, mapW, mapH, mapW, 1080, 2400, DetParams())
        assertEquals(1, boxes.size)
        val cx = (boxes[0][0] + boxes[0][2] + boxes[0][4] + boxes[0][6]) / 4
        val cy = (boxes[0][1] + boxes[0][3] + boxes[0][5] + boxes[0][7]) / 4
        assertTrue("cx≈540: $cx", kotlin.math.abs(cx - 540) < 30)
        assertTrue("cy≈1200: $cy", kotlin.math.abs(cy - 1200) < 30)
    }

    @Test
    fun `db后处理-同行碎片框合并`() {
        val mapW = 600; val mapH = 200
        val prob = FloatArray(mapW * mapH)
        fun blob(x0: Int, y0: Int, x1: Int, y1: Int, v: Float) {
            for (y in y0..y1) for (x in x0..x1) prob[y * mapW + x] = v
        }
        blob(50, 60, 140, 100, 0.9f)   // 碎片1
        blob(145, 60, 180, 100, 0.9f)  // 碎片2：间隙 5px < 0.5×高 → 应合并
        blob(400, 60, 500, 100, 0.9f)  // 远处独立块
        val boxes = PpOcrCore.dbPostProcess(prob, mapH, mapW, mapH, mapW, mapW, mapH, DetParams())
        assertEquals("碎片应合并为 2 框", 2, boxes.size)
        val b0x = (boxes[0][0] + boxes[0][2] + boxes[0][4] + boxes[0][6]) / 4
        assertTrue("合并框中心≈115: $b0x", b0x in 90f..145f)
    }

    // ---------- 单应 / 透视裁剪 ----------

    @Test
    fun `单应矩阵-恒等映射`() {
        val h = PpOcrCore.homography(
            floatArrayOf(0f, 0f, 100f, 0f, 100f, 50f, 0f, 50f),
            floatArrayOf(0f, 0f, 100f, 0f, 100f, 50f, 0f, 50f)
        )
        val d = h[6] * 30 + h[7] * 20 + 1
        assertEquals(30.0, (h[0] * 30 + h[1] * 20 + h[2]) / d, 1e-6)
        assertEquals(20.0, (h[3] * 30 + h[4] * 20 + h[5]) / d, 1e-6)
    }

    @Test
    fun `rec预处理-黑白分界保持`() {
        // 100x100：左半黑(0)右半白(255)；取整幅为四边形 → 输出 48 高，左负右正
        val w = 100; val h = 100
        val argb = IntArray(w * h) { x ->
            val col = if (x % w < w / 2) 0 else 255
            (0xFF shl 24) or (col shl 16) or (col shl 8) or col
        }
        val quad = floatArrayOf(0f, 0f, 99f, 0f, 99f, 99f, 0f, 99f)
        val (data, outW) = PpOcrCore.recPreprocess(argb, w, h, quad, RecParams(), padTo = null)
        assertEquals("100x100 四边形 → 48x48", 48, outW)
        // 左侧像素 → (0/255-0.5)/0.5 = -1；右侧 → +1
        assertEquals(-1f, data[0], 0.15f)
        assertEquals(1f, data[47 * outW + outW - 1], 0.15f)
    }

    // ---------- CTC 解码 ----------

    @Test
    fun `ctc解码-blank0且索引偏移1`() {
        val dict = listOf("a", "b", "c") // 类别：0=blank,1=a,2=b,3=c
        val c = dict.size + 1
        val seq = intArrayOf(0, 1, 1, 0, 2, 3, 3, 0)
        val t = seq.size
        val logits = FloatArray(t * c)
        for (i in 0 until t) logits[i * c + seq[i]] = 10f
        val (text, conf) = PpOcrCore.ctcDecode(logits, t, c, dict)
        assertEquals("abc", text)
        assertTrue("置信度接近 1: $conf", conf > 0.99f)
    }

    @Test
    fun `ctc解码-相邻不同字符不折叠`() {
        val dict = listOf("a", "b", "c")
        val c = dict.size + 1
        // a b a → "aba"（无 blank 隔开但字符不同，不折叠）
        val seq = intArrayOf(1, 2, 1)
        val logits = FloatArray(seq.size * c)
        for (i in seq.indices) logits[i * c + seq[i]] = 5f
        val (text, _) = PpOcrCore.ctcDecode(logits, seq.size, c, dict)
        assertEquals("aba", text)
    }

    @Test
    fun `ROI裁剪放大-尺寸与像素复制正确`() {
        val w = 4; val h = 100
        val argb = IntArray(w * h) { it }
        val roi = com.local.quizassist.ocr.ppocr.PpOcrCore.cropUpscale2x(argb, w, h, 40, 90)!!
        val (px, nw, nh) = roi
        assertEquals(8, nw)
        assertEquals(100, nh)
        // 源行 y=40（相对第 0 行）像素 x=0 → 值 160 → 输出行 0/1 列 0/1（横向复制）
        assertEquals(160, px[0]); assertEquals(160, px[1]); assertEquals(160, px[nw]); assertEquals(160, px[nw + 1])
        // 源行 y=41（相对第 1 行）像素 x=2 → 值 41*4+2=166 → 输出行 2/3 列 4/5
        assertEquals(166, px[2 * nw + 4]); assertEquals(166, px[2 * nw + 5])
        assertEquals(166, px[3 * nw + 4]); assertEquals(166, px[3 * nw + 5])
        // 区域过小（<40 行）返回 null
        assertEquals(null, com.local.quizassist.ocr.ppocr.PpOcrCore.cropUpscale2x(argb, w, h, 40, 45))
    }

    // ---------- 合并导航行拆分 ----------

    @Test
    fun `拆分合并导航行-三按钮`() {
        val segs = com.local.quizassist.engine.OcrScreenParser.splitMergedNavLine("上一题 下一题 提交试卷")!!
        assertEquals(3, segs.size)
        assertEquals("上一题", segs[0].first)
        assertEquals("下一题", segs[1].first)
        assertEquals("提交试卷", segs[2].first)
        assertTrue(segs[0].second < segs[1].second)
        assertTrue(segs[1].second < segs[2].second)
    }

    @Test
    fun `单按钮或无按钮行不拆分`() {
        assertEquals(null, com.local.quizassist.engine.OcrScreenParser.splitMergedNavLine("下一题"))
        assertEquals(null, com.local.quizassist.engine.OcrScreenParser.splitMergedNavLine("提交试卷"))
        assertEquals(null, com.local.quizassist.engine.OcrScreenParser.splitMergedNavLine("1-2秒"))
        assertEquals(null, com.local.quizassist.engine.OcrScreenParser.splitMergedNavLine("下题"))
    }
}

private fun hypot(a: Double, b: Double) = kotlin.math.hypot(a, b)
