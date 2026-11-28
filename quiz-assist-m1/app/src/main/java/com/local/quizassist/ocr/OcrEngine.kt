package com.local.quizassist.ocr

import android.graphics.Bitmap
import com.local.quizassist.engine.OcrScreenParser

/**
 * OCR 引擎抽象接口。
 *
 * 目的：引擎可替换，下游解析/匹配逻辑完全共用，切换引擎不影响业务。
 *
 * 实现类：
 * - [PaddleOcrEngine]：PaddleOCR PP-OCRv6 tiny（Mobile/Slim 轻量线，官方 ONNX，端侧离线，默认）
 */
interface OcrEngine {

    /** 引擎标识，用于日志与 UI 展示 */
    val name: String

    /** 是否可用（模型是否就绪） */
    suspend fun isReady(): Boolean

    /**
     * 识别位图中的文字行（**已完成通用清洗**，可直接喂给 OcrScreenParser）。
     * @return 带坐标的行列表
     */
    suspend fun recognizeLines(bitmap: Bitmap): List<OcrScreenParser.OcrLine>

    /** 一步到位：位图 → 题目快照 */
    suspend fun recognizeSnapshot(bitmap: Bitmap) =
        OcrScreenParser.parse(recognizeLines(bitmap))

    /**
     * P0（docs/stall-loop-investigation.md）：选项区放大二次识别——
     * 题干正常但选项为 0（超短/低对比选项漏检）时由 CaptureCoordinator 调用。
     * 不支持 ROI 的引擎返回空列表。
     */
    suspend fun recognizeOptionsRegion(
        bitmap: android.graphics.Bitmap, yTop: Int, yBottom: Int
    ): List<OcrScreenParser.OcrLine> = emptyList()

    /** 释放资源 */
    fun close() {}
}
