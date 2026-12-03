package com.local.quizassist

import com.local.quizassist.ocr.ppocr.DetParams
import com.local.quizassist.ocr.ppocr.OnnxOrtRunner
import com.local.quizassist.ocr.ppocr.PpOcrCore
import com.local.quizassist.ocr.ppocr.RecParams
import org.junit.AfterClass
import org.junit.Assume
import org.junit.BeforeClass
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.util.zip.GZIPInputStream

/**
 * ocr_v1.0 项5.1：ROI 放大滤波 A/B 实验（最近邻 vs 双线性）。
 * 对真机疑难帧的选项横带跑生产 ROI 参数组，对比检出框数与置信度。
 * 结论驱动 cropUpscale2x 默认值——本测试打印指标，不设硬断言（实验性质）。
 */
class RoiUpscaleAbTest {

    companion object {
        private var det: OnnxOrtRunner? = null
        private var rec: OnnxOrtRunner? = null
        private var dict: List<String> = emptyList()

        /** 与 PaddleOcrEngine.ROI_DET_PARAMS 一致 */
        private val ROI = DetParams(limitSideLen = 1920, thresh = 0.12f, boxThresh = 0.25f, unclipRatio = 1.6f)

        @JvmStatic
        @BeforeClass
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

        @JvmStatic
        @AfterClass
        fun release() { runCatching { det?.close() }; runCatching { rec?.close() } }
    }

    private fun fixture(name: String): Triple<IntArray, Int, Int> {
        val file = File("src/test/resources/ocr_fixtures/$name")
        Assume.assumeTrue("夹具缺失: $name", file.exists())
        DataInputStream(GZIPInputStream(FileInputStream(file))).use { in_ ->
            val magic = ByteArray(4).also { in_.readFully(it) }
            check(String(magic) == "QAF1")
            val w = in_.readInt(); val h = in_.readInt()
            return Triple(IntArray(w * h) { in_.readInt() }, w, h)
        }
    }

    private fun runVariant(argb: IntArray, w: Int, h: Int, yTop: Int, yBottom: Int, bilinear: Boolean)
        : Pair<Int, Double> {
        val roi = PpOcrCore.cropUpscale2x(argb, w, h, yTop, yBottom, bilinear) ?: return 0 to 0.0
        val boxes = PpOcrCore.recognize(roi.first, roi.second, roi.third, det!!, rec!!, dict, ROI, RecParams())
        println(
            "  ${if (bilinear) "双线性" else "最近邻"}: " +
                boxes.joinToString(" | ") { "${it.text}#${String.format("%.2f", it.score)}" }
        )
        return boxes.size to boxes.sumOf { it.score.toDouble() }
    }

    @Test
    fun `ROI放大滤波AB-真机疑难帧选项带对比`() {
        val cases = listOf(
            Triple("q28_pause.argb.gz", 0.30f, 0.85f),
            Triple("q41_clost.argb.gz", 0.30f, 0.85f),
            Triple("q7_navrow_lost.argb.gz", 0.30f, 0.80f),
            Triple("q87_frame.argb.gz", 0.30f, 0.85f)
        )
        val report = StringBuilder("\n===== ROI 放大滤波 A/B =====\n")
        for ((name, topF, botF) in cases) {
            val (argb, w, h) = fixture(name)
            val yTop = (h * topF).toInt()
            val yBottom = (h * botF).toInt()
            val (nN, sN) = runVariant(argb, w, h, yTop, yBottom, bilinear = false)
            val (nB, sB) = runVariant(argb, w, h, yTop, yBottom, bilinear = true)
            report.appendLine(
                String.format(
                    java.util.Locale.US,
                    "%-24s 最近邻: %2d框 均分%.3f | 双线性: %2d框 均分%.3f",
                    name, nN, if (nN > 0) sN / nN else 0.0, nB, if (nB > 0) sB / nB else 0.0
                )
            )
        }
        println(report)
    }
}
