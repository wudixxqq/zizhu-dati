package com.local.quizassist.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.local.quizassist.R
import com.local.quizassist.engine.OcrTextCleaner
import com.local.quizassist.ocr.PaddleOcrEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * OCR 引擎探针（调试用）：对指定图片跑一次 PP-OCR 识别，打印逐行结果与耗时。
 *
 * 结果写入应用私有目录 ocr_probe.txt，便于 adb 拉取（真机性能/准确率验证入口）。
 *
 * 触发方式：
 *   adb shell am start -n com.local.quizassist/.ui.OcrProbeActivity \
 *       --es img /sdcard/Download/shot.jpg
 */
class OcrProbeActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_ocr_probe)

        val output = findViewById<TextView>(R.id.ocr_output)
        val path = intent.getStringExtra("img") ?: "/sdcard/Download/shot.jpg"
        // A/B 调参入口（性能优化实验，见 docs/paddleocr-performance-optimization.md）：
        //   --ez xnn true | --ei det 960 | --ei threads 6
        val xnn = intent.getBooleanExtra("xnn", false)
        val detSide = intent.getIntExtra("det", -1)
        val threads = intent.getIntExtra("threads", 4)

        lifecycleScope.launch {
            output.text = "识别中：$path"
            val result = withContext(Dispatchers.Default) {
                runCatching {
                    val bitmap = loadBitmap(this@OcrProbeActivity, path)
                        ?: error("无法读取图片: $path")
                    val engine = PaddleOcrEngine(
                        this@OcrProbeActivity,
                        detParamsOverride = if (detSide > 0)
                            PaddleOcrEngine.DEFAULT_DET_PARAMS.copy(limitSideLen = detSide) else null,
                        intraThreads = threads,
                        useXnnpack = xnn
                    )
                    if (intent.getBooleanExtra("profile", false)) {
                        engine.onStageTiming = { stage, ms -> println("[Stage] $stage = ${ms}ms") }
                    }
                    val r = LongArray(3)
                    // ROI 取证模式（--es roi "top-bottom"）：只跑选项区放大二次识别，看真实框/文字
                    val roi = intent.getStringExtra("roi")
                    val lines: List<com.local.quizassist.engine.OcrScreenParser.OcrLine> = if (roi != null) {
                        val parts = roi.split("-")
                        try {
                            engine.recognizeOptionsRegion(bitmap, parts[0].toInt(), parts[1].toInt())
                        } finally { engine.close() }
                    } else try {
                        var t = System.currentTimeMillis()
                        val first = engine.recognizeLines(bitmap)
                        r[0] = System.currentTimeMillis() - t
                        t = System.currentTimeMillis(); engine.recognizeLines(bitmap); r[1] = System.currentTimeMillis() - t
                        t = System.currentTimeMillis(); engine.recognizeLines(bitmap); r[2] = System.currentTimeMillis() - t
                        first
                    } finally {
                        engine.close()
                    }
                    r.toList() to lines
                }
            }
            result.onSuccess { (rounds, lines) ->
                val sb = StringBuilder()
                sb.appendLine("引擎: ${PaddleOcrEngine().name}")
                sb.appendLine("配置: det=$detSide xnn=$xnn threads=$threads")
                sb.appendLine("耗时: 首轮 ${rounds[0]}ms / 复用 ${rounds[1]}ms / 稳定 ${rounds[2]}ms（首轮含模型加载）")
                sb.appendLine("图片: $path")
                sb.appendLine("--- 识别行 (${lines.size})，文本@坐标 ---")
                lines.forEach { sb.appendLine("${it.text}@${it.center.x},${it.center.y}") }
                val cleaned = OcrTextCleaner.clean(lines.map { it.text })
                    .let { OcrTextCleaner.normalizeOptionLabels(it) }
                sb.appendLine("--- 清洗后 (${cleaned.size}) ---")
                cleaned.forEach { sb.appendLine(it) }

                val text = sb.toString()
                output.text = text
                // 落地便于 adb 拉取
                runCatching {
                    java.io.File(filesDir, "ocr_probe.txt").writeText(text)
                }
            }.onFailure { e ->
                output.text = "识别失败：${e.message}"
                runCatching {
                    java.io.File(filesDir, "ocr_probe.txt")
                        .writeText("FAILED: ${e.message}\n${e.stackTraceToString()}")
                }
            }
        }
    }

    /**
     * 读取图片。
     * 注意：Android 10+ 的 scoped storage 下，应用无法直接读 /sdcard/Download。
     * 这里按「content URI → 直读文件 → 复制到缓存」三级回退。
     */
    private fun loadBitmap(context: Context, path: String): Bitmap? {
        // 1) content:// URI
        if (path.startsWith("content://")) {
            runCatching {
                context.contentResolver.openInputStream(android.net.Uri.parse(path))?.use {
                    return BitmapFactory.decodeStream(it)
                }
            }
        }
        // 2) 直接读文件（应用私有目录 / 已授权路径）
        runCatching {
            java.io.File(path).inputStream().use { return BitmapFactory.decodeStream(it) }
        }
        // 3) 复制到缓存再读（需要 READ_MEDIA_IMAGES 之外的场景由 shell 预置）
        runCatching {
            val src = java.io.File(path)
            if (!src.exists()) return null
            val cache = java.io.File(context.cacheDir, "probe_img.jpg")
            src.inputStream().use { input -> cache.outputStream().use { output -> input.copyTo(output) } }
            return BitmapFactory.decodeFile(cache.absolutePath)
        }
        return null
    }
}
