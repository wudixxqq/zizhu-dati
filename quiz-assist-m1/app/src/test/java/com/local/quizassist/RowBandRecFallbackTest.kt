package com.local.quizassist

import com.local.quizassist.core.TextNormalizer
import com.local.quizassist.engine.OcrScreenParser
import com.local.quizassist.engine.OcrTextCleaner
import com.local.quizassist.engine.model.Point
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
 * 投影行带兜底端到端验证（真机 q41「一、二」C 行**整行漏框**帧，2026-11-29 13:10 采集）。
 *
 * 取证结论（清洗前原始输出）：主档 DB 检测在整个选项区只生成过一个「B」字母框，
 * A/C 行连标签框都没有——正文「一」「二」「一、二」从未进入任何检测框，
 * **丢失发生在检测阶段，而非清洗**。因此兜底必须不依赖检测框：
 * 像素行投影找文本带 → 逐带跳过 DB 直接 rec（含对比度拉伸）→ 回填选项。
 */
class RowBandRecFallbackTest {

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
            Assume.assumeTrue(
                "PP-OCR 模型未就位，跳过真实推理测试",
                detFile.exists() && recFile.exists() && dictFile.exists()
            )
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
        val file = File("src/test/resources/ocr_fixtures/q41_clost.argb.gz")
        Assume.assumeTrue("夹具缺失: q41_clost.argb.gz", file.exists())
        DataInputStream(GZIPInputStream(FileInputStream(file))).use { `in_` ->
            val magic = ByteArray(4).also { `in_`.readFully(it) }
            check(String(magic) == "QAF1")
            val w = `in_`.readInt()
            val h = `in_`.readInt()
            val px = IntArray(w * h) { `in_`.readInt() }
            return Triple(px, w, h)
        }
    }

    /** 与 PaddleOcrEngine.recognizeRowBandsPixels 完全一致的投影行带直识（JVM 无法实例化 Android 引擎） */
    private fun projectionLines(argb: IntArray, w: Int, h: Int): List<OcrScreenParser.OcrLine> {
        val sx0 = 140; val sx1 = 700; val sy0 = 964; val sy1 = 1398
        val bands = PpOcrCore.findTextRowBands(argb, w, sx0, sy0, sx1, sy1)
        println("投影行带 = $bands")
        val out = ArrayList<OcrScreenParser.OcrLine>()
        for ((by0, by1) in bands) {
            val res = PpOcrCore.rowBandRecognize(
                argb, w, h, sx0, (by0 - 14).coerceAtLeast(0), sx1, (by1 + 14).coerceAtMost(h - 1),
                rec!!, dict, RecParams()
            )
            println("带 y$by0-$by1 直识 = $res")
            if (res == null) continue
            var line = OcrTextCleaner.cleanLine(res.first, removeDecoration = true, fixCjkSpacing = false) ?: continue
            line = OcrTextCleaner.fixMislabelledOptions(listOf(line)).first()
            line = OcrTextCleaner.normalizeOptionLabels(listOf(line)).first()
            if (line.isEmpty()) continue
            out += OcrScreenParser.OcrLine(line, Point((sx0 + sx1) / 2, (by0 + by1) / 2))
        }
        return out
    }

    @Test
    fun `真机q41帧-清洗前主档检测框不含C正文`() {
        val (argb, w, h) = fixture()
        val boxes = PpOcrCore.recognize(argb, w, h, det!!, rec!!, dict, DetParams(), RecParams())
        val optBoxes = boxes.filter { b -> Regex("^[A-Fa-f]").containsMatchIn(b.text.trim()) && b.centerY in 950..1400 }
        println("选项区检测框(清洗前) = " + optBoxes.joinToString(" | ") { "${it.text}@${it.centerY}" })
        // 复现取证结论：C 行正文「一、二」从未进入任何检测框
        assertTrue("C 行正文不应出现在清洗前输出", optBoxes.none { it.text.contains("、") })
    }

    @Test
    fun `真机q41帧-投影找带覆盖全部三行选项`() {
        val (argb, w, h) = fixture()
        val bands = PpOcrCore.findTextRowBands(argb, w, 140, 964, 700, 1398)
        println("投影行带 = $bands")
        assertTrue("应找到 ≥3 个文本带（A/B/C 行）", bands.size >= 3)
        // 三行中心 y 应≈998/1097/1193
        val centers = bands.map { (it.first + it.second) / 2 }
        assertTrue("应覆盖 A 行：$centers", centers.any { it in 970..1030 })
        assertTrue("应覆盖 B 行：$centers", centers.any { it in 1070..1130 })
        assertTrue("应覆盖 C 行：$centers", centers.any { it in 1160..1230 })
    }

    @Test
    fun `真机q41帧-投影行带直识读出答案一二`() {
        val (argb, w, h) = fixture()
        val lines = projectionLines(argb, w, h)
        println("投影直识行 = ${lines.map { it.text }}")
        assertTrue("必须读出含「一、二」的 C 行正文",
            lines.any { TextNormalizer.normalizeOption(it.text.replace(Regex("^\\s*[A-Fa-f]\\s*[.、．:：]?\\s*"), "")).contains("二") &&
                TextNormalizer.normalizeOption(it.text).contains("一") })
    }

    @Test
    fun `真机q41帧-合并重解析后选项含一、二`() {
        val (argb, w, h) = fixture()
        val main = PpOcrCore.recognize(argb, w, h, det!!, rec!!, dict, DetParams(), RecParams())
            .mapNotNull { b ->
                val t = OcrTextCleaner.cleanLine(b.text, removeDecoration = true, fixCjkSpacing = false) ?: return@mapNotNull null
                if (t.isEmpty()) null else OcrScreenParser.OcrLine(t, Point(b.centerX, b.centerY))
            }
        val proj = projectionLines(argb, w, h)
        val labelRe = Regex("^\\s*[A-Fa-f]\\s*[.、．:：]?\\s*")
        val bodyOf = { l: OcrScreenParser.OcrLine -> TextNormalizer.normalizeOption(l.text.replace(labelRe, "")) }
        val kept = main.filter { l ->
            if (l.center.y !in 964..1398) return@filter true
            val p = proj.firstOrNull { kotlin.math.abs(it.center.y - l.center.y) <= 30 } ?: return@filter true
            bodyOf(l).isNotEmpty() && bodyOf(l).length >= bodyOf(p).length
        }
        val added = proj.filter { p -> kept.none { kotlin.math.abs(it.center.y - p.center.y) <= 30 } }
        val snap = OcrScreenParser.parse(kept + added)
        assertTrue("应解析出快照", snap != null)
        println("合并后选项 = ${snap!!.options.map { "${it.label}:${it.text}" }}")
        assertTrue("选项应含正文「一、二」（C 行恢复）",
            snap.options.any { TextNormalizer.normalizeOption(it.text) == TextNormalizer.normalizeOption("一、二") })
    }
}
