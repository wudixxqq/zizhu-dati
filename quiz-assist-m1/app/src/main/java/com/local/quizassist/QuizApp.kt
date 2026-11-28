package com.local.quizassist

import android.app.Application
import android.content.Context

/**
 * 应用入口：仅用于给 OCR 引擎提供进程级 Context（读取捆绑在 assets 的 PP-OCR 模型）。
 *
 * 背景：无 INTERNET 权限（合规硬约束），模型必须随 APK 打包，
 * 而 [com.local.quizassist.ocr.OcrRecognizer] 的既有构造契约是无参
 * （CaptureCoordinator 直接 `OcrRecognizer()`），故用进程级 Context 桥接。
 */
class QuizApp : Application() {

    companion object {
        lateinit var appContext: Context
            private set
    }

    override fun onCreate() {
        super.onCreate()
        appContext = this
    }
}
