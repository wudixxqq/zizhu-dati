package com.local.quizassist.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import com.local.quizassist.engine.PanelMask
import com.local.quizassist.engine.RecognitionRegion

/**
 * 手动识别区域悬浮编辑层：全屏覆盖窗口 + 可交互矩形。
 *
 * EDIT 态：窗口可触摸——拖矩形内部移动、拖 4 角/4 边缩放、点矩形右上角「✔」确认；
 * LOCK 态：窗口透传（NOT_TOUCHABLE），仅保留细边框提示当前识别范围，不遮挡任何操作。
 * 矩形边界始终钳制在屏幕内（RecognitionRegion.clampRect）。
 */
class RegionOverlay(
    private val context: Context,
    private val onConfirmed: () -> Unit
) {
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var view: RegionView? = null

    private fun params(touchable: Boolean) = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            (if (touchable) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        android.graphics.PixelFormat.TRANSLUCENT
    ).apply { gravity = android.view.Gravity.TOP or android.view.Gravity.START }

    /** 进入/保持编辑态（可触摸） */
    fun showEdit() {
        val dm = context.resources.displayMetrics
        val v = view ?: RegionView(context, dm.widthPixels, dm.heightPixels, onConfirmed).also {
            view = it
            wm.addView(it, params(touchable = true))
        }
        v.editable = true
        runCatching { wm.updateViewLayout(v, params(touchable = true)) }
        v.invalidate()
    }

    /** 锁定态：透传触摸，只画细边框 */
    fun showLocked() {
        view?.let {
            it.editable = false
            runCatching { wm.updateViewLayout(it, params(touchable = false)) }
            it.invalidate()
        }
    }

    fun hide() {
        view?.let { runCatching { wm.removeView(it) } }
        view = null
    }
}

/** 编辑层视图：矩形绘制 + 拖拽/缩放手势 */
private class RegionView(
    context: Context,
    private val screenW: Int,
    private val screenH: Int,
    private val onConfirmed: () -> Unit
) : View(context) {

    var editable = true

    private val density = context.resources.displayMetrics.density
    private val handle = 30f * density      // 角/边命中半径
    private val chip = 34f * density        // ✔ 按钮半径

    private val dimPaint = Paint().apply { color = Color.parseColor("#66000000"); style = Paint.Style.FILL }
    // 描边必须用**非蓝色**（橙色 #FF9500：b=0 不满足 SelectionDetector.isControlBlue）——
    // 真机教训：青蓝边框竖线穿过每个选项的扫描带，蓝像素计数 ≥250 → 所有选项被误判「已选中」
    // → 区域模式下每题都「答案未确认选中」。
    private val strokePaint = Paint().apply {
        color = Color.parseColor("#FF9500"); style = Paint.Style.STROKE; strokeWidth = 3f * density
    }
    private val fillPaint = Paint().apply { color = Color.parseColor("#22FF9500"); style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 14f * density
    }
    private val chipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#4CAF50") }
    private val checkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; strokeWidth = 3f * density; style = Paint.Style.STROKE
    }

    // 手势状态
    private var modeDrag = MODE_NONE
    private var downX = 0f
    private var downY = 0f
    private var startRect = RectF()

    private fun rectF(): RectF =
        RectF(RecognitionRegion.rect.left.toFloat(), RecognitionRegion.rect.top.toFloat(),
            RecognitionRegion.rect.right.toFloat(), RecognitionRegion.rect.bottom.toFloat())

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val r = rectF()
        if (editable) {
            // 框外压暗，框内保留原亮度（窗口透明，暗区只是视觉提示）
            canvas.drawRect(0f, 0f, screenW.toFloat(), r.top, dimPaint)
            canvas.drawRect(0f, r.bottom, screenW.toFloat(), screenH.toFloat(), dimPaint)
            canvas.drawRect(0f, r.top, r.left, r.bottom, dimPaint)
            canvas.drawRect(r.right, r.top, screenW.toFloat(), r.bottom, dimPaint)
            canvas.drawRect(r, fillPaint)
        }
        canvas.drawRect(r, strokePaint)
        if (editable) {
            // 四角手柄
            val corners = arrayOf(
                r.left to r.top, r.right to r.top, r.left to r.bottom, r.right to r.bottom
            )
            corners.forEach { (x, y) -> canvas.drawCircle(x, y, 9f * density, strokePaint) }
            // ✔ 确认按钮（右上角外侧）
            val cx = (r.right - chip).coerceAtLeast(r.left + chip)
            val cy = (r.top + chip).coerceAtMost(r.bottom - chip)
            canvas.drawCircle(cx, cy, chip, chipPaint)
            canvas.drawText("✔ 确认", cx - chip * 0.75f, cy + chip * 0.35f, textPaint)
            canvas.drawText("拖拽移动 · 边缘/角缩放 · ✔确认（再点面板「区域」关闭）",
                12f * density, r.top - 12f * density, textPaint)
        } else {
            canvas.drawText("区域识别中", r.left + 8f * density, (r.top - 8f * density).coerceAtLeast(20f * density), textPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!editable) return false
        val r = rectF()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val cx = (r.right - chip).coerceAtLeast(r.left + chip)
                val cy = (r.top + chip).coerceAtMost(r.bottom - chip)
                if (hypot(event.x - cx, event.y - cy) <= chip * 1.4f) {
                    onConfirmed()
                    return true
                }
                modeDrag = hitTest(r, event.x, event.y)
                downX = event.x; downY = event.y; startRect = RectF(r)
                return modeDrag != MODE_NONE
            }
            MotionEvent.ACTION_MOVE -> {
                if (modeDrag == MODE_NONE) return false
                val dx = event.x - downX
                val dy = event.y - downY
                var l = startRect.left; var t = startRect.top
                var rr = startRect.right; var b = startRect.bottom
                when (modeDrag) {
                    MODE_MOVE -> { l += dx; t += dy; rr += dx; b += dy }
                    MODE_LEFT -> l += dx
                    MODE_RIGHT -> rr += dx
                    MODE_TOP -> t += dy
                    MODE_BOTTOM -> b += dy
                    MODE_TL -> { l += dx; t += dy }
                    MODE_TR -> { rr += dx; t += dy }
                    MODE_BL -> { l += dx; b += dy }
                    MODE_BR -> { rr += dx; b += dy }
                }
                // 归一化（可能拖过对边）+ 钳制
                val nl = minOf(l, rr); val nt = minOf(t, b)
                val nw = kotlin.math.abs(rr - l); val nh = kotlin.math.abs(b - t)
                val clamped = RecognitionRegion.clampRect(nl.toInt(), nt.toInt(), nw.toInt(), nh.toInt(), screenW, screenH)
                RecognitionRegion.setRect(clamped)
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { modeDrag = MODE_NONE }
        }
        return false
    }

    private fun hypot(a: Float, b: Float) = kotlin.math.sqrt(a * a + b * b)

    private fun hitTest(r: RectF, x: Float, y: Float): Int {
        val inX = x >= r.left - handle && x <= r.right + handle
        val inY = y >= r.top - handle && y <= r.bottom + handle
        val nearL = kotlin.math.abs(x - r.left) <= handle
        val nearR = kotlin.math.abs(x - r.right) <= handle
        val nearT = kotlin.math.abs(y - r.top) <= handle
        val nearB = kotlin.math.abs(y - r.bottom) <= handle
        // 角优先
        if (nearL && nearT) return MODE_TL
        if (nearR && nearT) return MODE_TR
        if (nearL && nearB) return MODE_BL
        if (nearR && nearB) return MODE_BR
        if (nearL && y > r.top && y < r.bottom) return MODE_LEFT
        if (nearR && y > r.top && y < r.bottom) return MODE_RIGHT
        if (nearT && x > r.left && x < r.right) return MODE_TOP
        if (nearB && x > r.left && x < r.right) return MODE_BOTTOM
        if (x > r.left && x < r.right && y > r.top && y < r.bottom) return MODE_MOVE
        return MODE_NONE
    }

    companion object {
        private const val MODE_NONE = 0
        private const val MODE_MOVE = 1
        private const val MODE_LEFT = 2
        private const val MODE_RIGHT = 3
        private const val MODE_TOP = 4
        private const val MODE_BOTTOM = 5
        private const val MODE_TL = 6
        private const val MODE_TR = 7
        private const val MODE_BL = 8
        private const val MODE_BR = 9
    }
}
