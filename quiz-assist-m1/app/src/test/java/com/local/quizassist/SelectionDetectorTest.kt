package com.local.quizassist

import com.local.quizassist.engine.SelectionDetector
import com.local.quizassist.engine.SelectionDetector.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 选中状态检测测试。
 * 像素模型取自真机截图实测（1080×2460）：选中圆圈 #0075FF、直径 50px；未选中灰色空心圈。
 */
class SelectionDetectorTest {

    private val blue = 0x0075FF
    private val grey = 0xFFBDBDBD.toInt()
    private val white = 0xFFFFFFFF.toInt()
    private val black = 0xFF212121.toInt()

    /** 在 (cx,cy) 画一个直径 50 的蓝色实心圆，其余白底 */
    private fun selectedImage(cx: Int = 116, cy: Int = 1031): (Int, Int) -> Int = { x, y ->
        val dx = x - cx; val dy = y - cy
        if (dx * dx + dy * dy <= 25 * 25) blue else white
    }

    /** 灰色空心圈（描边 4px），内部白底，右侧有黑色文字 */
    private fun unselectedImage(cx: Int = 116, cy: Int = 1031): (Int, Int) -> Int = { x, y ->
        val dx = x - cx; val dy = y - cy
        val d2 = dx * dx + dy * dy
        when {
            d2 <= 25 * 25 && d2 >= 21 * 21 -> grey
            x > 170 -> black
            else -> white
        }
    }

    private val x0 = 32      // 1080 * 0.03
    private val x1 = 216     // 1080 * 0.20
    private fun y0(y: Int) = y - 39
    private fun y1(y: Int) = y + 39

    @Test
    fun `蓝色实心圆点判定为已选中`() {
        val st = SelectionDetector.detect(selectedImage(), x0, x1, y0(1031), y1(1031))
        assertEquals(State.SELECTED, st)
    }

    @Test
    fun `灰色空心圈判定为未选中`() {
        val st = SelectionDetector.detect(unselectedImage(), x0, x1, y0(1031), y1(1031))
        assertEquals(State.UNSELECTED, st)
    }

    @Test
    fun `选中行不影响相邻行`() {
        val img = selectedImage(cy = 1031)
        // 相邻行（上一题选项，y=931）同列扫描：圆点不在其行带内
        val neighbour = SelectionDetector.detect(img, x0, x1, y0(931), y1(931))
        assertEquals(State.UNSELECTED, neighbour)
    }

    @Test
    fun `无像素来源时为UNKNOWN`() {
        assertEquals(State.UNKNOWN, SelectionDetector.detect(null, x0, x1, y0(1031), y1(1031)))
        assertEquals(State.UNKNOWN, SelectionDetector.detect(selectedImage(), 100, 100, 0, 10))
    }

    @Test
    fun `蓝色判定规则`() {
        // 控件蓝 #0075FF 是；白/灰/黑/青色标题栏都不是。
        // 页面蓝色按钮 (#2196F3 系) 也会被判蓝，因此扫描区域必须限制在选项行左侧（由调用方保证）。
        assertEquals(true, SelectionDetector.isControlBlue(0x0075FF))
        assertEquals(false, SelectionDetector.isControlBlue(0xFFFFFFFF.toInt()))
        assertEquals(false, SelectionDetector.isControlBlue(0xFFBDBDBD.toInt()))
        assertEquals(false, SelectionDetector.isControlBlue(0xFF212121.toInt()))
        // 青色标题栏 (31,110,140)：b=140 < 150 → 不是
        assertEquals(false, SelectionDetector.isControlBlue(0x1F6E8C))
    }

    @Test
    fun `全部选中判定`() {
        assertEquals(true, SelectionDetector.allSelected(listOf(State.SELECTED, State.SELECTED)))
        assertEquals(false, SelectionDetector.allSelected(listOf(State.SELECTED, State.UNSELECTED)))
        assertEquals(false, SelectionDetector.allSelected(listOf(State.SELECTED, State.UNKNOWN)))
        assertEquals(false, SelectionDetector.allSelected(emptyList()))
    }

    /** 真机教训：MIUI 小窗下整页右移（圆圈 x≈237），固定扫描带会漏检 */
    @Test
    fun `扫描带自适应覆盖小窗偏移`() {
        // 全屏：文字中心 230 → 带内含圆圈 116
        var (x0, x1) = SelectionDetector.scanBand(230)
        assertEquals(0, x0); assertEquals(218, x1)
        // 小窗：文字中心 361 → 带内含圆圈 237（旧的 [3%,20%]=[32,216] 恰好漏掉它）
        val band = SelectionDetector.scanBand(361)
        assertEquals(0, band.first); assertEquals(349, band.second)
        assertTrue("圆圈必须落在扫描带内", 237 in band.first..band.second)
        // 极短文字也不至于把带压到 0 以下
        assertEquals(40, SelectionDetector.scanBand(20).second)
    }
}
