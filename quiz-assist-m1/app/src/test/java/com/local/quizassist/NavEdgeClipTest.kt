package com.local.quizassist

import com.local.quizassist.ocr.ppocr.DetParams
import com.local.quizassist.ocr.ppocr.OnnxOrtRunner
import com.local.quizassist.ocr.ppocr.PpOcrCore
import com.local.quizassist.ocr.ppocr.RecParams
import org.junit.AfterClass
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.BeforeClass
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.util.zip.GZIPInputStream

/**
 * 区域裁剪底边贴按钮行整行漏检（新设备 2026-11-29 14:42 q5，BUTTON_NOT_FOUND）。
 *
 * 取证：区域框底边 y=1775，按钮行 y=1626-1754（净边距仅 21px）；
 * 主档 DB 在裁剪图上因**图像边缘截断效应**丢掉三个按钮框（「提交试卷」锚点同丢，
 * 引擎内 rec-only 兜底无锚不触发）；放大 ROI 档同帧实测可读出「下一题@801,1688」。
 * 夹具 q5_navclip.argb.gz = 真机 debug_capture.png 按区域 (0,458,1080,1317) 裁剪。
 */
class NavEdgeClipTest {

    companion object {
        private var det: OnnxOrtRunner? = null
        private var rec: OnnxOrtRunner? = null
        private var dict: List<String> = emptyList()

        @BeforeClass
        @JvmStatic
        fun loadModels() {
            val dir = File("src/main/assets/ocr")
            val detFile = File(dir, "ppocrv6_tiny_det.onnx")
            val recFile = File(dir, "ppocrv6_tiny_rec.onnx")
            val dictFile = File(dir, "ppocrv6_tiny_dict.txt")
            Assume.assumeTrue("模型未就位", detFile.exists() && recFile.exists() && dictFile.exists())
            det = OnnxOrtRunner.create(detFile.readBytes(), intraOpThreads = 4)
            rec = OnnxOrtRunner.create(recFile.readBytes(), intraOpThreads = 4)
            dict = dictFile.readLines()
        }

        @AfterClass
        @JvmStatic
        fun releaseModels() {
            runCatching { det?.close() }
            runCatching { rec?.close() }
        }
    }

    private fun fixture(): Triple<IntArray, Int, Int> {
        val file = File("src/test/resources/ocr_fixtures/q5_navclip.argb.gz")
        Assume.assumeTrue("夹具缺失: q5_navclip.argb.gz", file.exists())
        DataInputStream(GZIPInputStream(FileInputStream(file))).use { `in_` ->
            val magic = ByteArray(4).also { `in_`.readFully(it) }
            check(String(magic) == "QAF1")
            val w = `in_`.readInt()
            val h = `in_`.readInt()
            val px = IntArray(w * h) { `in_`.readInt() }
            return Triple(px, w, h)
        }
    }

    @Test
    fun `风险记录-按钮行贴裁剪图底边`() {
        val (argb, w, h) = fixture()
        // 生产主档参数（DEFAULT_DET_PARAMS：limitSideLen=1280）
        val boxes = PpOcrCore.recognize(argb, w, h, det!!, rec!!, dict, DetParams(limitSideLen = 1280), RecParams())
        val nav = boxes.filter { it.text.contains("下一") || it.text.contains("上一") || it.text.contains("提交试卷") }
        assertTrue("该帧主档检出按钮行", nav.isNotEmpty())
        // 几何风险记录：按钮框底边距裁剪图底边 ≤45px——DB 边缘截断效应区，
        // 真机多帧实测时检时漏（14:42:10 帧漏检 → 快照无翻页坐标；本帧检出）。
        val maxBottom = nav.maxOf { b -> listOf(b.quad[1], b.quad[3], b.quad[5], b.quad[7]).max() }
        println("按钮框最低边=$maxBottom 裁剪图高=$h 净距=${h - maxBottom}px")
        assertTrue("贴边净距应 ≤80px（漏检风险区；按钮像素净距仅 21px）", h - maxBottom <= 80f)
    }

    @Test
    fun `全链路-裁剪帧解析应给出翻页坐标`() {
        val (argb, w, h) = fixture()
        val boxes = PpOcrCore.recognize(argb, w, h, det!!, rec!!, dict, DetParams(limitSideLen = 1280), RecParams())
        // 与 PaddleOcrEngine.boxesToLines 同规则清洗
        val lines = boxes.mapNotNull { b ->
            var line = com.local.quizassist.engine.OcrTextCleaner.cleanLine(b.text, true, false) ?: return@mapNotNull null
            line = com.local.quizassist.engine.OcrTextCleaner.fixMislabelledOptions(listOf(line)).first()
            line = com.local.quizassist.engine.OcrTextCleaner.normalizeOptionLabels(listOf(line)).first()
            line = com.local.quizassist.engine.OcrTextCleaner.mergeCjkSpacing(line)
            if (line.isEmpty()) return@mapNotNull null
            com.local.quizassist.engine.OcrScreenParser.OcrLine(
                line, com.local.quizassist.engine.model.Point(b.centerX, b.centerY)
            )
        }
        println("清洗后行 = " + lines.joinToString(" | ") { "${it.text}@${it.center.x},${it.center.y}" })
        // 与生产同规则的面板遮罩（失败帧面板顶边实测 1806）。
        // 注意：本夹具是裁剪图本地坐标，全屏固定顶部带 [0,475] 不适用 → 该用例关闭顶部带
        val savedPolicy = com.local.quizassist.engine.PanelMask.topBandPolicy
        com.local.quizassist.engine.PanelMask.topBandPolicy = com.local.quizassist.engine.PanelMask.NoTopBand
        val filtered = try {
            com.local.quizassist.engine.PanelMask.filterOut(
                lines, com.local.quizassist.engine.PanelMask.RectI(0, 1806, 1080, 2340)
            )
        } finally {
            com.local.quizassist.engine.PanelMask.topBandPolicy = savedPolicy
        }
        val snap = com.local.quizassist.engine.OcrScreenParser.parse(filtered)
        assertTrue("应解析出快照", snap != null)
        println("解析结果：选项=${snap!!.options.size} hasNext=${snap.hasNextButton} 翻页坐标=${snap.nextButtonCenter}")
        assertTrue("全链路应给出「下一题」翻页坐标（裁剪图本地 y≈1228）",
            snap.nextButtonCenter != null && kotlin.math.abs(snap.nextButtonCenter!!.y - 1228) < 80)
    }

    @Test
    fun `放大ROI档恢复按钮行坐标`() {
        val (argb, w, h) = fixture()
        // 生产修复档：区域底部 400px 带 ×2 放大 + ROI_DET_PARAMS
        val bandTop = (h - 400).coerceAtLeast(0)
        val roi = PpOcrCore.cropUpscale2x(argb, w, h, bandTop, h)
        assertTrue("ROI 裁剪失败", roi != null)
        val (rargb, rw, rh) = roi!!
        val boxes = PpOcrCore.recognize(
            rargb, rw, rh, det!!, rec!!, dict,
            DetParams(limitSideLen = 1920, thresh = 0.12f, boxThresh = 0.25f, unclipRatio = 1.6f),
            RecParams()
        )
        // 坐标映射回裁剪图：bandTop + y/2
        val nav = boxes.filter { b -> b.text.contains("下一") || b.text.contains("提交试卷") || b.text.contains("上一") }
            .map { b ->
                val ys = listOf(b.quad[1], b.quad[3], b.quad[5], b.quad[7])
                val xs = listOf(b.quad[0], b.quad[2], b.quad[4], b.quad[6])
                // ROI 是 2x 空间：映射回裁剪图 = bandTop + y/2、x/2（与 PaddleOcrEngine 同规则）
                Triple(b.text, (xs.min() + xs.max()) / 4f, bandTop + (ys.min() + ys.max()) / 4f)
            }
        println("ROI 档导航行 = $nav")
        assertTrue("应恢复「下一题」", nav.any { it.first.contains("下一") })
        assertTrue("应恢复「上一题」锚点", nav.any { it.first.contains("上一") })
        val next = nav.firstOrNull { it.first.contains("下一") }!!
        // 裁剪图本地坐标：全屏 1686 - 区域 top 458 ≈ 1228
        assertTrue("「下一题」y 应≈1228：${next.third}", next.third in 1150f..1300f)
    }
}
