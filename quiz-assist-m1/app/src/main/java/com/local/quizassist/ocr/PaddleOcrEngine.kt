package com.local.quizassist.ocr

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.local.quizassist.QuizApp
import com.local.quizassist.engine.OcrScreenParser
import com.local.quizassist.engine.OcrTextCleaner
import com.local.quizassist.engine.model.Point
import com.local.quizassist.ocr.ppocr.DetParams
import com.local.quizassist.ocr.ppocr.OnnxOrtRunner
import com.local.quizassist.ocr.ppocr.PpOcrCore
import com.local.quizassist.ocr.ppocr.RecParams
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * PaddleOCR Mobile/Slim 轻量引擎（PP-OCRv6 tiny，官方 ONNX 导出）。
 *
 * 模型来源（PaddlePaddle 官方仓库，随 APK assets 打包，端侧离线推理，无网络权限）：
 * - PaddlePaddle/PP-OCRv6_tiny_det_onnx  (1.7 MB)
 * - PaddlePaddle/PP-OCRv6_tiny_rec_onnx  (4.3 MB)
 * 推理后端：官方 `com.microsoft.onnxruntime:onnxruntime-android`。
 *
 * 输出契约与旧引擎完全一致：`recognizeLines` 返回**已完成通用清洗**、
 * 带像素中心坐标的 [OcrScreenParser.OcrLine]，下游解析/匹配/点击零修改。
 *
 * 移动端性能参数（见 docs/ocr-engine-comparison.md 真机基准）：
 * - det 长边 960、boxThresh 0.4、unclip 1.4（官方默认，漏框可放宽）
 * - rec 高 48 / 宽 ≤320、置信度下限 0.30、4 推理线程
 */
class PaddleOcrEngine(
    private val context: Context = QuizApp.appContext,
    /** 实例级参数覆盖：供真机探针 A/B 调参（默认取 companion 生产值） */
    private val detParamsOverride: DetParams? = null,
    private val recParamsOverride: RecParams? = null,
    private val intraThreads: Int = INTRA_THREADS,
    private val useXnnpack: Boolean = false
) : OcrEngine {

    private val detParams get() = detParamsOverride ?: DEFAULT_DET_PARAMS
    private val recParams get() = recParamsOverride ?: DEFAULT_REC_PARAMS

    companion object {
        private const val TAG = "QuizOcr"
        private const val DET_ASSET = "ocr/ppocrv6_tiny_det.onnx"
        private const val REC_ASSET = "ocr/ppocrv6_tiny_rec.onnx"
        private const val DICT_ASSET = "ocr/ppocrv6_tiny_dict.txt"

        /** 进程级共享实例：ONNX 会话是重量级对象，跨练习会话复用 */
        val shared: PaddleOcrEngine by lazy { PaddleOcrEngine() }

        // 推理性能/准确率平衡参数（真机调优入口）
        val DEFAULT_DET_PARAMS = DetParams(
            // 真机实测：960 时按钮小字（白字蓝底）检测框只盖住末字 → 1280 恢复整词
            limitSideLen = 1280,
            thresh = 0.2f,
            boxThresh = 0.4f,
            unclipRatio = 1.4f
        )
        val DEFAULT_REC_PARAMS = RecParams(
            imgH = 48,
            maxImgW = 320,
            minScore = 0.30f
        )
        /** ORT 单算子线程数：移动端 4 为速度/功耗平衡点 */
        private const val INTRA_THREADS = 4

        /**
         * P0 选项区 ROI 二次识别档：放大 2 倍后长边放到 1920（净放大约 1.8x），
         * thresh/boxThresh 按官方漏检参数组下调（仅异常场景触发，噪声容忍度高）。
         * 单字符数字专项调优（2026-11-29，数字6漏找排查）：官方文档建议小字/稀疏笔画
         * 降 box_thresh 提升召回——boxThresh 0.3→0.25、thresh 0.15→0.12；
         * unclipRatio 1.4→1.6 让单字框扩张更充分，避免粘连边框被面积过滤。
         */
        val ROI_DET_PARAMS = DetParams(
            limitSideLen = 1920,
            thresh = 0.12f,
            boxThresh = 0.25f,
            unclipRatio = 1.6f
        )
    }

    override val name: String get() = "PaddleOCR PP-OCRv6 tiny (ONNX, mobile/slim)"

    private val lock = Any()
    private var det: OnnxOrtRunner? = null
    private var rec: OnnxOrtRunner? = null
    private var dict: List<String>? = null

    /** 分阶段耗时回调（探针 A/B 定位用；生产为 null 零开销） */
    var onStageTiming: ((String, Long) -> Unit)? = null

    override suspend fun isReady(): Boolean = withContext(Dispatchers.IO) {
        synchronized(lock) {
            runCatching { ensureInit() }.isSuccess
        }
    }

    private fun ensureInit() {
        if (det != null && rec != null && dict != null) return
        val assets = context.assets
        Log.i(TAG, "加载 PP-OCRv6 tiny 模型…")
        val t0 = System.currentTimeMillis()
        det = OnnxOrtRunner.create(assets.open(DET_ASSET).readBytes(), intraThreads, useXnnpack)
        rec = OnnxOrtRunner.create(assets.open(REC_ASSET).readBytes(), intraThreads, useXnnpack)
        dict = assets.open(DICT_ASSET).bufferedReader().use { it.readLines() }
        Log.i(TAG, "模型就绪（${System.currentTimeMillis() - t0}ms，字典 ${dict?.size} 项）")
    }

    /**
     * 识别位图中的文字行（自上而下），带清洗与坐标。
     *
     * 清洗与旧管线 fullPipeline 同规则，但逐行进行（cleanLine），
     * 保证「文本↔坐标」不因整行过滤而错位。
     */
    override suspend fun recognizeLines(bitmap: Bitmap): List<OcrScreenParser.OcrLine> {
        val argb = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(argb, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return recognizePixels(argb, bitmap.width, bitmap.height)
    }

    /** 像素级入口（JVM 测试与 Bitmap 路径共用同一管线） */
    suspend fun recognizePixels(argb: IntArray, w: Int, h: Int): List<OcrScreenParser.OcrLine> =
        withContext(Dispatchers.Default) {
            val boxes = try {
                synchronized(lock) {
                    ensureInit()
                    PpOcrCore.recognize(argb, w, h, det!!, rec!!, dict!!, detParams, recParams, onStageTiming)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "PP-OCR 推理失败: ${t.message}")
                emptyList()
            }
            dumpRawBoxes(boxes)
            boxesToLines(boxes)
        }

    /**
     * 诊断升级 P3：最近一帧**清洗前**原始框清单落盘（报告第 12 节数据源）。
     * 每主识别帧覆盖写 ~2KB；失败静默——绝不影响识别主链路。
     * ROI/投影等救援帧不覆盖（保留主档帧，才能对照「漏行/并框」原始证据）。
     */
    private fun dumpRawBoxes(boxes: List<com.local.quizassist.ocr.ppocr.OcrBox>) {
        runCatching {
            java.io.File(context.filesDir, "last_ocr_boxes.txt").writeText(
                boxes.joinToString("\n") { b ->
                    "「${b.text}」 conf=${String.format(java.util.Locale.US, "%.3f", b.score)} 中心=(${b.centerX},${b.centerY})"
                }
            )
        }
    }

    /**
     * P0（docs/stall-loop-investigation.md）：选项区放大二次识别。
     * 题干正常但选项 0（超短选项「一/二」笔画稀疏、灰色低对比，主档 DB 漏检）时，
     * 裁剪 [yTop, yBottom) 横带放大 2 倍 + 降阈值档重跑，坐标映射回原图。
     */
    override suspend fun recognizeOptionsRegion(
        bitmap: Bitmap, yTop: Int, yBottom: Int
    ): List<OcrScreenParser.OcrLine> {
        val argb = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(argb, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return recognizeOptionsPixels(argb, bitmap.width, bitmap.height, yTop, yBottom)
    }

    /** 像素级 ROI 入口（JVM 测试共用） */
    suspend fun recognizeOptionsPixels(
        argb: IntArray, w: Int, h: Int, yTop: Int, yBottom: Int
    ): List<OcrScreenParser.OcrLine> = withContext(Dispatchers.Default) {
        // ocr_v1.0 项5.1：双线性插值（夹具 A/B 实锤：q28 帧找回最近邻完全漏检的「二」选项框，
        // q41 帧 +2 框，q7/q87 均分持平或更高；RoiUpscaleAbTest 数据驱动切换）
        val roi = PpOcrCore.cropUpscale2x(argb, w, h, yTop, yBottom, bilinear = true)
            ?: return@withContext emptyList()
        val boxes = try {
            synchronized(lock) {
                ensureInit()
                PpOcrCore.recognize(roi.first, roi.second, roi.third, det!!, rec!!, dict!!, ROI_DET_PARAMS, recParams)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "PP-OCR ROI 二次识别失败: ${t.message}")
            emptyList()
        }
        // 坐标映射回原图：x/2、yTop + y/2
        val mapped = boxes.map { box ->
            val q = FloatArray(8)
            for (k in 0 until 4) {
                q[k * 2] = box.quad[k * 2] / 2f
                q[k * 2 + 1] = yTop + box.quad[k * 2 + 1] / 2f
            }
            com.local.quizassist.ocr.ppocr.OcrBox(q, box.text, box.score)
        }
        boxesToLines(mapped)
    }

    /** 行级直识（跳过 DB 检测，整行带 + 对比度拉伸直接 rec）：正文漏框行修复用 */
    override suspend fun recognizeRowBand(
        bitmap: Bitmap, x0: Int, y0: Int, x1: Int, y1: Int
    ): Pair<String, Float>? {
        val argb = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(argb, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return recognizeRowBandPixels(argb, bitmap.width, bitmap.height, x0, y0, x1, y1)
    }

    /** 像素级行直识入口（JVM 测试共用） */
    suspend fun recognizeRowBandPixels(
        argb: IntArray, w: Int, h: Int, x0: Int, y0: Int, x1: Int, y1: Int
    ): Pair<String, Float>? = withContext(Dispatchers.Default) {
        try {
            synchronized(lock) {
                ensureInit()
                PpOcrCore.rowBandRecognize(argb, w, h, x0, y0, x1, y1, rec!!, dict!!, recParams)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "行级直识失败: ${t.message}")
            null
        }
    }

    /**
     * 投影行带兜底（真机 q41 13:10：A/C 行连标签框都没生成，box 驱动的行级直识覆盖不到）。
     * 用像素行投影在 [y0,y1] 找文本带，逐带「松几何」直识（x0→x1 含字母标签、竖向 ±14、
     * 对比度拉伸），清洗成带坐标的 OcrLine 返回，供上层合并重解析。
     */
    override suspend fun recognizeTextRowBands(
        bitmap: Bitmap, x0: Int, y0: Int, x1: Int, y1: Int
    ): List<OcrScreenParser.OcrLine> {
        val argb = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(argb, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return recognizeRowBandsPixels(argb, bitmap.width, bitmap.height, x0, y0, x1, y1)
    }

    /** 像素级投影行带入口（JVM 测试共用） */
    suspend fun recognizeRowBandsPixels(
        argb: IntArray, w: Int, h: Int, x0: Int, y0: Int, x1: Int, y1: Int
    ): List<OcrScreenParser.OcrLine> = withContext(Dispatchers.Default) {
        val bands = try {
            PpOcrCore.findTextRowBands(argb, w, x0, y0, x1, y1)
        } catch (t: Throwable) {
            Log.w(TAG, "投影找带失败: ${t.message}"); emptyList()
        }
        val out = ArrayList<OcrScreenParser.OcrLine>()
        for ((by0, by1) in bands) {
            val res = try {
                synchronized(lock) {
                    ensureInit()
                    // 竖向 ±14、横向 x0→x1（含字母标签、排除勾选圈），与实验最优几何一致
                    PpOcrCore.rowBandRecognize(
                        argb, w, h, x0, (by0 - 14).coerceAtLeast(0), x1, (by1 + 14).coerceAtMost(h - 1),
                        rec!!, dict!!, recParams
                    )
                }
            } catch (t: Throwable) {
                Log.w(TAG, "投影行带直识失败: ${t.message}"); null
            } ?: continue
            var line = OcrTextCleaner.cleanLine(res.first, removeDecoration = true, fixCjkSpacing = false)
                ?: continue
            line = OcrTextCleaner.fixMislabelledOptions(listOf(line)).first()
            line = OcrTextCleaner.normalizeOptionLabels(listOf(line)).first()
            if (line.isEmpty()) continue
            out += OcrScreenParser.OcrLine(line, Point(((x0 + x1) / 2), (by0 + by1) / 2), x0, by1 - by0)
        }
        out
    }

    /** 逐行清洗并保持坐标对应（主识别与 ROI 二次识别共用） */
    private fun boxesToLines(boxes: List<com.local.quizassist.ocr.ppocr.OcrBox>): List<OcrScreenParser.OcrLine> {        val out = ArrayList<OcrScreenParser.OcrLine>(boxes.size)
        for (box in boxes) {
            var line = OcrTextCleaner.cleanLine(box.text, removeDecoration = true, fixCjkSpacing = false)
                ?: continue
            line = OcrTextCleaner.fixMislabelledOptions(listOf(line)).first()
            line = OcrTextCleaner.normalizeOptionLabels(listOf(line)).first()
            line = OcrTextCleaner.mergeCjkSpacing(line)
            if (line.isEmpty()) continue
            // 同行多按钮被并成一个检测框 → 按框内水平范围拆回多条带坐标的行
            val segs = OcrScreenParser.splitMergedNavLine(line)
            if (segs != null) {
                val xs = floatArrayOf(box.quad[0], box.quad[2], box.quad[4], box.quad[6])
                val minX = xs.minOrNull()!!.toFloat()
                val maxX = xs.maxOrNull()!!.toFloat()
                for ((seg, rel) in segs) {
                    out += OcrScreenParser.OcrLine(
                        seg,
                        Point((minX + (maxX - minX) * rel).toInt(), box.centerY)
                    )
                }
            } else {
                val leftX = floatArrayOf(box.quad[0], box.quad[2], box.quad[4], box.quad[6]).minOrNull()?.toInt()
                // ocr_v1.0 项2：检测框竖向高度（供中位行高与顶部锚点缓冲）
                val boxH = (floatArrayOf(box.quad[1], box.quad[3], box.quad[5], box.quad[7]).maxOrNull()
                    ?: 0f) - (floatArrayOf(box.quad[1], box.quad[3], box.quad[5], box.quad[7]).minOrNull() ?: 0f)
                out += OcrScreenParser.OcrLine(line, Point(box.centerX, box.centerY), leftX, boxH.toInt())
            }
        }
        return out
    }

    /** 释放原生会话；下次调用自动重新加载（练习会话间隔较长时归还内存） */
    override fun close() {
        synchronized(lock) {
            runCatching { det?.close() }
            runCatching { rec?.close() }
            det = null
            rec = null
        }
    }
}
