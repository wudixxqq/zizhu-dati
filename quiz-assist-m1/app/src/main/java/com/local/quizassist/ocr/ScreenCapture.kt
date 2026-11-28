package com.local.quizassist.ocr

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import androidx.core.content.ContextCompat
import com.local.quizassist.a11y.QuizAccessibilityService
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume

/**
 * M3 屏幕采集：
 * - Android 11+（API 30）：用无障碍服务自带的 [android.accessibilityservice.AccessibilityService.takeScreenshot]，
 *   无需任何授权弹窗，是最干净的路径。
 * - Android 10 及以下：MediaProjection 需用户授权一次，此后可持续取帧。
 */
object ScreenCapture {

    private const val TAG = "QuizCapture"

    /** 截屏超时（毫秒）——回调不触发时兜底，避免主循环永久挂起 */
    private const val SCREENSHOT_TIMEOUT_MS = 3000L

    /**
     * 最近一帧软件位图缓存。
     *
     * 用途：同一步骤内复用内存图像，避免重复截屏——
     * 例如「采集题目」与「读取选项选中态」只隔几百毫秒且画面未变，
     * 直接复用最近一帧可省一次截屏（省约 10MB 显存 + 10MB 内存分配）。
     *
     * 所有权约定：本缓存持有位图，调用方**不得 recycle**；
     * 新帧到来时旧帧自动回收。maxAgeMs=0 表示总是取新帧。
     */
    @Volatile
    private var cachedBitmap: Bitmap? = null

    @Volatile
    private var cachedAtMs: Long = 0L

    /**
     * Android 11+ 无障碍截屏。
     *
     * @param maxAgeMs 允许复用的缓存帧最大年龄；0 = 总是重新截屏
     * @return 软件位图（ARGB_8888，可 getPixel），失败返回 null
     */
    suspend fun captureByAccessibility(maxAgeMs: Long = 0): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        if (maxAgeMs > 0) {
            val cached = cachedBitmap
            if (cached != null && android.os.SystemClock.elapsedRealtime() - cachedAtMs <= maxAgeMs) {
                return cached
            }
        }
        val service = QuizAccessibilityService.instance ?: return null
        val fresh = try {
            // 双重超时保护：外层协程超时 + 内部回调超时。
            // 原因：takeScreenshot 的回调在极少数情况下不会触发，
            // 若不设超时，主循环会永久挂起（表现为界面一直显示「识别中」）。
            withTimeout(SCREENSHOT_TIMEOUT_MS) {
                suspendCancellableCoroutine<Bitmap?> { cont ->
                    val executor = ContextCompat.getMainExecutor(service)
                    try {
                        service.takeScreenshot(
                            android.view.Display.DEFAULT_DISPLAY,
                            executor,
                            object : android.accessibilityservice.AccessibilityService.TakeScreenshotCallback {
                                override fun onSuccess(screenshot: android.accessibilityservice.AccessibilityService.ScreenshotResult) {
                                    // 关键：硬件位图必须立刻转软件位图。
                                    // 1) OCR 引擎需 getPixels()，HARDWARE 位图不可靠且必须 ARGB_8888；
                                    // 2) HardwareBuffer 持有约 10MB 图形内存，此前从不 close，
                                    //    轮询阶段每题可累积上百 MB，导致内存持续增长。
                                    var soft: Bitmap? = null
                                    try {
                                        val wrapped = Bitmap.wrapHardwareBuffer(
                                            screenshot.hardwareBuffer, screenshot.colorSpace
                                        )
                                        soft = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                                        wrapped?.recycle()
                                    } catch (e: Exception) {
                                        Log.w(TAG, "HardwareBuffer 转 Bitmap 失败: ${e.message}")
                                    } finally {
                                        runCatching { screenshot.hardwareBuffer.close() }
                                    }
                                    cont.resume(soft)
                                }

                                override fun onFailure(errorCode: Int) {
                                    Log.w(TAG, "无障碍截屏失败，错误码=$errorCode")
                                    cont.resume(null)
                                }
                            }
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "takeScreenshot 调用异常: ${e.message}")
                        cont.resume(null)
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "截屏超时或异常: ${t.message}")
            null
        }
        if (fresh != null) {
            cachedBitmap?.recycle()
            cachedBitmap = fresh
            cachedAtMs = android.os.SystemClock.elapsedRealtime()
        }
        return fresh
    }

    /**
     * 检测截屏左右边缘是否为桌面暗条（MIUI 小窗/自由窗口的特征）。
     * 小窗模式下注入点击会错位（实测会选错选项），调用方必须暂停点击。
     */
    fun hasDarkSideStrip(bmp: Bitmap): Boolean {
        val samples = mutableListOf<Int>()
        val y0 = (bmp.height * 0.55f).toInt()
        val y1 = (bmp.height * 0.75f).toInt()
        var y = y0
        while (y <= y1) {
            for (x in 0..40 step 8) samples.add(lum(bmp.getPixel(x, y)))
            for (x in bmp.width - 41..bmp.width - 1 step 8) samples.add(lum(bmp.getPixel(x, y)))
            y += 10
        }
        return com.local.quizassist.engine.WindowMode.isDarkStrip(samples)
    }

    private fun lum(p: Int): Int {
        val r = (p shr 16) and 0xFF
        val g = (p shr 8) and 0xFF
        val b = p and 0xFF
        return (r * 299 + g * 587 + b * 114) / 1000
    }

    /** MediaProjection 采集器（Android 10 及以下） */
    class ProjectionCapture(private val context: Context) {

        private var projection: MediaProjection? = null
        private var virtualDisplay: VirtualDisplay? = null
        private var imageReader: ImageReader? = null
        private var latestBitmap: Bitmap? = null

        /** 启动投影，需要用户先通过 MediaProjectionManager 授权 */
        fun start(resultCode: Int, data: Intent?) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) return
            val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            if (resultCode != Activity.RESULT_OK || data == null) {
                Log.w(TAG, "MediaProjection 未授权")
                return
            }
            projection = mpm.getMediaProjection(resultCode, data) ?: return
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
                .defaultDisplay.getRealMetrics(metrics)

            imageReader = ImageReader.newInstance(
                metrics.widthPixels, metrics.heightPixels,
                PixelFormat.RGBA_8888, 2
            )
            imageReader?.setOnImageAvailableListener({ reader ->
                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                latestBitmap = image.toBitmap()
                image.close()
            }, null)

            virtualDisplay = projection?.createVirtualDisplay(
                "quiz-assist",
                metrics.widthPixels, metrics.heightPixels, metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader?.surface, null, null
            )
            Log.i(TAG, "MediaProjection 采集已启动")
        }

        /** 取最近一帧 */
        fun latest(): Bitmap? = latestBitmap

        fun stop() {
            runCatching { virtualDisplay?.release() }
            runCatching { imageReader?.close() }
            runCatching { projection?.stop() }
            virtualDisplay = null; imageReader = null; projection = null
        }
    }

    /** Image → Bitmap */
    private fun Image.toBitmap(): Bitmap {
        val buffer = planes[0].buffer
        val width = width
        val height = height
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.copyPixelsFromBuffer(buffer)
        return bitmap
    }

    /** 请求 MediaProjection 授权的 Intent */
    fun createProjectionRequestIntent(context: Context): Intent =
        (context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager)
            .createScreenCaptureIntent()
}
