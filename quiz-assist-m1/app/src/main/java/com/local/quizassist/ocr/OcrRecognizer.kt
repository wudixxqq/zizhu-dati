package com.local.quizassist.ocr

import android.graphics.Bitmap
import com.local.quizassist.engine.OcrScreenParser
import com.local.quizassist.engine.model.ScreenSnapshot

/**
 * OCR 识别器门面：现由 [PaddleOcrEngine]（PaddleOCR PP-OCRv6 tiny，Mobile/Slim 轻量线）驱动。
 *
 * 保留类名与无参构造契约，[com.local.quizassist.engine.CaptureCoordinator] 等
 * 上层业务代码零修改；输入输出规范与旧引擎完全一致：
 * 产出的 [ScreenSnapshot] 与节点路径同构，选项带像素坐标，
 * 点击走 [com.local.quizassist.a11y.QuizAccessibilityService.gestureClick]。
 */
class OcrRecognizer(
    private val engine: OcrEngine = PaddleOcrEngine.shared
) : OcrEngine {

    override val name: String get() = engine.name

    override suspend fun isReady(): Boolean = engine.isReady()

    override suspend fun recognizeLines(bitmap: Bitmap): List<OcrScreenParser.OcrLine> =
        engine.recognizeLines(bitmap)

    override suspend fun recognizeOptionsRegion(
        bitmap: Bitmap, yTop: Int, yBottom: Int
    ): List<OcrScreenParser.OcrLine> = engine.recognizeOptionsRegion(bitmap, yTop, yBottom)

    override suspend fun recognizeRowBand(
        bitmap: Bitmap, x0: Int, y0: Int, x1: Int, y1: Int
    ): Pair<String, Float>? = engine.recognizeRowBand(bitmap, x0, y0, x1, y1)

    override suspend fun recognizeTextRowBands(
        bitmap: Bitmap, x0: Int, y0: Int, x1: Int, y1: Int
    ): List<OcrScreenParser.OcrLine> = engine.recognizeTextRowBands(bitmap, x0, y0, x1, y1)

    override suspend fun recognizeSnapshot(bitmap: Bitmap): ScreenSnapshot? =
        engine.recognizeSnapshot(bitmap)

    override fun close() {
        // 门面不关闭进程级共享会话；仅当显式持有独立引擎时才释放
        if (engine !== PaddleOcrEngine.shared) engine.close()
    }
}
