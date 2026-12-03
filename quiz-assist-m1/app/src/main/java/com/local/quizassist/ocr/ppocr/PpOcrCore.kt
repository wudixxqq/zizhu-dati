package com.local.quizassist.ocr.ppocr

import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * PP-OCR（PaddleOCR Mobile/Slim 轻量线）推理管线核心——**纯 Kotlin，零 Android 依赖**。
 *
 * 复刻 PaddleOCR 官方 pipeline（PP-OCRv6 tiny ONNX 版）：
 * 1. det 预处理：BGR + /255 + ImageNet 归一化 + 长边限制 + 32 对齐
 * 2. det 推理 → 概率图
 * 3. DB 后处理：二值化 → 连通域 → 凸包 → 最小外接矩形 → unclip 扩张 → 坐标回映射
 * 4. rec 预处理：四边形透视裁剪（48 高，宽按比例 ≤320）+ (x/255-0.5)/0.5 归一化
 * 5. rec 推理 → CTC 贪心解码（blank=0，字典索引 +1）
 *
 * 与推理后端解耦：[OrtRunner] 由 Android（onnxruntime-android）
 * 与 JVM 测试（onnxruntime 桌面版）分别提供，管线代码完全共用。
 */

/** 文本检测（DB）参数——默认值取自 PP-OCRv6_tiny_det inference.yml 的 PostProcess */
data class DetParams(
    /** 长边限制：越大越准越慢；960 为官方默认，兼顾手机时效（200~1500ms） */
    val limitSideLen: Int = 960,
    /** 概率图二值化阈值（官方 0.2；漏框可降到 0.15） */
    val thresh: Float = 0.2f,
    /** 框内平均置信度过滤（官方 0.4；漏框可降到 0.3） */
    val boxThresh: Float = 0.4f,
    /** unclip 扩张比例（官方 1.4） */
    val unclipRatio: Float = 1.4f,
    val maxCandidates: Int = 3000,
    /** 连通域最小像素数（过滤图标噪点） */
    val minArea: Int = 16,
    /** 检测框最小高度（原图像素），低于此视为装饰线/噪点 */
    val minBoxSize: Float = 6f,
    /** det 输入尺寸对齐桶位：同桶复用 ORT 执行计划，消除动态 shape 重优化 */
    val alignSideLen: Int = 128
)

/** 文本识别（CRNN/CTC）参数 */
data class RecParams(
    val imgH: Int = 48,
    val maxImgW: Int = 320,
    /** CTC 平均置信度下限：低于此的框视为乱码丢弃 */
    val minScore: Float = 0.30f
)

/** 一个识别结果：四边形（原图像素坐标，TL,TR,BR,BL 8 元素）+ 文本 + 置信度 */
data class OcrBox(val quad: FloatArray, val text: String, val score: Float) {
    val centerX: Int get() = ((quad[0] + quad[2] + quad[4] + quad[6]) / 4).roundToInt()
    val centerY: Int get() = ((quad[1] + quad[3] + quad[5] + quad[7]) / 4).roundToInt()
}

/** 推理会话抽象：输入 [1,3,h,w] CHW float，返回（输出维度，展平数据） */
interface OrtRunner : AutoCloseable {
    /** 模型第 4 维（宽）固定时的取值；动态则 null */
    val fixedInputWidth: Int?
    fun run(input: FloatArray, h: Int, w: Int): Pair<IntArray, FloatArray>
}

object PpOcrCore {

    // ---------------- det 预处理 ----------------

    class DetInput(val data: FloatArray, val h: Int, val w: Int, val contentH: Int, val contentW: Int)

    /**
     * 官方 DetResizeForTest(max) + NormalizeImage(mean=[.485,.456,.406], std=[.229,.224,.225], scale=1/255) + ToCHW。
     * 输入为 ARGB_8888 像素数组；输出补零到 align 的整数倍（DB 网络下采样要求）。
     *
     * align 取大值（默认 128）的原因：动态 shape 的 ONNX 模型在 ORT CPU EP 上
     * 每遇到新输入尺寸都要重新做图优化（真机实测 det 首次 13.8s / 复用 0.5s），
     * 把尺寸量化到固定桶位可让全部截图复用同一执行计划。
     *
     * 性能（docs/paddleocr-performance-optimization.md §五.2）：双线性权重定点化（1/1024），
     * 4 个邻域像素每输出像素只读一次并共享给 3 个通道（原实现每通道重复读 4 次），
     * 归一化融合为 v*mul−sub 预计算常数。scale=1 时权重退化为恒等取整像素，数值与原实现一致。
     */
    fun detPreprocess(argb: IntArray, imgW: Int, imgH: Int, p: DetParams): DetInput {
        val scale = min(1f, p.limitSideLen.toFloat() / max(imgW, imgH))
        val cW = max(1, (imgW * scale).roundToInt())
        val cH = max(1, (imgH * scale).roundToInt())
        val padW = ceil(cW / p.alignSideLen.toFloat()).toInt() * p.alignSideLen
        val padH = ceil(cH / p.alignSideLen.toFloat()).toInt() * p.alignSideLen
        val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
        val std = floatArrayOf(0.229f, 0.224f, 0.225f)
        // (v/255 - mean)/std = v*mul - sub
        val mul = FloatArray(3) { 1f / (255f * std[it]) }
        val sub = FloatArray(3) { mean[it] / std[it] }
        val out = FloatArray(3 * padH * padW) // 补零 = 归一化空间的 0
        val plane = padH * padW
        // 源坐标步长（1/1024 像素定点）
        val stepQ = max(1024, (1024f / scale).roundToInt())
        for (y in 0 until padH) {
            if (y >= cH) break
            val syQ = y * stepQ
            val y0 = (syQ shr 10).coerceAtMost(imgH - 1)
            val fy = syQ and 1023
            val y1 = min(y0 + 1, imgH - 1)
            val rowBase0 = y0 * imgW
            val rowBase1 = y1 * imgW
            val w00Y = 1024 - fy; val w10Y = fy
            for (x in 0 until padW) {
                if (x >= cW) continue
                val sxQ = x * stepQ
                val x0 = (sxQ shr 10).coerceAtMost(imgW - 1)
                val fx = sxQ and 1023
                val x1 = min(x0 + 1, imgW - 1)
                val p00 = argb[rowBase0 + x0]; val p01 = argb[rowBase0 + x1]
                val p10 = argb[rowBase1 + x0]; val p11 = argb[rowBase1 + x1]
                val w00 = (1024 - fx) * w00Y
                val w01 = fx * w00Y
                val w10 = (1024 - fx) * w10Y
                val w11 = fx * w10Y
                val idx = y * padW + x
                // BGR 通道序；权重和恒为 1024*1024，右移即除；先掩码再乘，避免 alpha 位污染
                val b = (((p00 and 0xFF) * w00 + (p01 and 0xFF) * w01 +
                    (p10 and 0xFF) * w10 + (p11 and 0xFF) * w11) ushr 20).toFloat()
                val g = (((p00 ushr 8) and 0xFF) * w00 + ((p01 ushr 8) and 0xFF) * w01 +
                    ((p10 ushr 8) and 0xFF) * w10 + ((p11 ushr 8) and 0xFF) * w11) ushr 20
                val r = (((p00 ushr 16) and 0xFF) * w00 + ((p01 ushr 16) and 0xFF) * w01 +
                    ((p10 ushr 16) and 0xFF) * w10 + ((p11 ushr 16) and 0xFF) * w11) ushr 20
                out[idx] = b * mul[0] - sub[0]
                out[plane + idx] = g * mul[1] - sub[1]
                out[2 * plane + idx] = r * mul[2] - sub[2]
            }
        }
        return DetInput(out, padH, padW, cH, cW)
    }

    // ---------------- DB 后处理 ----------------

    /**
     * 官方 DBPostProcess 的纯 Kotlin 等价实现（无 OpenCV）：
     * 二值化 → 8 连通域 → 凸包最小外接矩形 → boxThresh 过滤 → unclip 扩张 → 原图坐标回映射。
     * 返回按中心 y 自上而下排序的四边形列表（TL,TR,BR,BL）。
     */
    // DB 后处理跨调用复用的 scratch 缓冲（真机剖析 det-post 曾为最大耗时段：
    // 每帧 3MB+ 的 visited/stack 分配与逐像素对象分配是主因；调用方需自行串行化——
    // PaddleOcrEngine 已用锁保证，JVM 测试单线程）。
    private var dbVisited = BooleanArray(0)
    private var dbStack = IntArray(0)
    private var dbColTop = IntArray(0)
    private var dbColBot = IntArray(0)
    private var dbPts = IntArray(0)
    private var dbHull = IntArray(0)
    private var dbRect = DoubleArray(5)

    fun dbPostProcess(
        prob: FloatArray, mapH: Int, mapW: Int,
        contentH: Int, contentW: Int,
        imgW: Int, imgH: Int, p: DetParams
    ): List<FloatArray> {
        val n = mapH * mapW
        if (dbVisited.size < n) { dbVisited = BooleanArray(n); dbStack = IntArray(n) }
        val visited = dbVisited
        visited.fill(false, 0, n)
        val stack = dbStack
        if (dbColTop.size < mapW) {
            dbColTop = IntArray(mapW) { Int.MAX_VALUE }
            dbColBot = IntArray(mapW) { -1 }
        }
        val colTop = dbColTop
        val colBot = dbColBot
        val boxes = ArrayList<FloatArray>(64)
        for (i in 0 until n) {
            if (visited[i] || prob[i] <= p.thresh) { visited[i] = true; continue }
            // BFS 收集连通域（8 邻域）；逐列记录顶/底点（凸包仅需列极值点）
            var sp = 0
            stack[sp++] = i
            visited[i] = true
            var area = 0
            var scoreSum = 0f
            var minX = mapW; var maxX = -1
            while (sp > 0) {
                val idx = stack[--sp]
                val y = idx / mapW
                val x = idx % mapW
                area++
                scoreSum += prob[idx]
                if (x < minX) minX = x; if (x > maxX) maxX = x
                if (y < colTop[x]) colTop[x] = y
                if (y > colBot[x]) colBot[x] = y
                for (dy in -1..1) for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val nx = x + dx; val ny = y + dy
                    if (nx < 0 || ny < 0 || nx >= mapW || ny >= mapH) continue
                    val nb = ny * mapW + nx
                    if (!visited[nb] && prob[nb] > p.thresh) { visited[nb] = true; stack[sp++] = nb }
                }
            }
            if (area < p.minArea || scoreSum / area < p.boxThresh) {
                resetCols(colTop, colBot, minX, maxX)
                continue
            }
            val meanScore = scoreSum / area
            val rect = minAreaRectFromColumns(colTop, colBot, minX, maxX)
            resetCols(colTop, colBot, minX, maxX)
            if (rect == null) continue
            var cx = rect[0]; var cy = rect[1]; var rw = rect[2]; var rh = rect[3]; val ang = rect[4]
            if (min(rw, rh) < p.minBoxSize) continue
            // unclip：每边外扩 dist = area*ratio/perimeter（矩形闭式）
            val dist = (rw * rh) * p.unclipRatio / (2 * (rw + rh))
            rw += 2 * dist
            rh += 2 * dist
            val quad = rectCorners(cx, cy, rw, rh, ang)
            // 映射回原图坐标（去掉 det 缩放与填充）
            val sx = imgW.toFloat() / contentW
            val sy = imgH.toFloat() / contentH
            val out = FloatArray(8)
            for (k in 0 until 4) {
                out[k * 2] = (quad[k * 2] * sx).coerceIn(0f, (imgW - 1).toFloat())
                out[k * 2 + 1] = (quad[k * 2 + 1] * sy).coerceIn(0f, (imgH - 1).toFloat())
            }
            boxes.add(out)
            if (boxes.size >= p.maxCandidates) break
        }
        // 阅读顺序：自上而下（合并 pass 自己做全对扫描，不依赖列表邻接）
        return mergeAdjacent(boxes)
    }

    private fun resetCols(colTop: IntArray, colBot: IntArray, minX: Int, maxX: Int) {
        for (x in minX..maxX) { colTop[x] = Int.MAX_VALUE; colBot[x] = -1 }
    }

    /**
     * 由「每列顶/底极值点」构建凸包并求最小外接矩形。
     * 数学等价性：连通域内任意点 (x,y) 满足 colTop[x]≤y≤colBot[x]，
     * 必落在同列两个极值点构成的竖线段内 → 列极值点集的凸包 == 全点集凸包。
     * 点列按 x 天然字典序（同列顶先底后），免排序；全程整数交错数组，零分配。
     * @return 复用缓冲 [cx, cy, w, h, angle]，凸包退化时 null
     */
    private fun minAreaRectFromColumns(colTop: IntArray, colBot: IntArray, minX: Int, maxX: Int): DoubleArray? {
        val maxPts = (maxX - minX + 1) * 2
        if (dbPts.size < maxPts * 2) dbPts = IntArray(maxPts * 2)
        if (dbHull.size < maxPts * 2) dbHull = IntArray(maxPts * 2)
        var pc = 0
        for (x in minX..maxX) {
            val t = colTop[x]
            if (t == Int.MAX_VALUE) continue
            val b = colBot[x]
            dbPts[pc * 2] = x; dbPts[pc * 2 + 1] = t; pc++
            if (b != t) { dbPts[pc * 2] = x; dbPts[pc * 2 + 1] = b; pc++ }
        }
        if (pc == 0) return null
        if (pc == 1) {
            dbRect[0] = dbPts[0].toDouble(); dbRect[1] = dbPts[1].toDouble()
            dbRect[2] = 1.0; dbRect[3] = 1.0; dbRect[4] = 0.0
            return dbRect
        }
        // Andrew 单调链（交错数组版，nH 为点数）
        var nH = 0
        for (i in 0 until pc) {
            val x = dbPts[i * 2]; val y = dbPts[i * 2 + 1]
            while (nH >= 2 && hullCross(dbHull, nH - 2, nH - 1, x, y) <= 0) nH--
            dbHull[nH * 2] = x; dbHull[nH * 2 + 1] = y; nH++
        }
        val t = nH + 1
        for (i in pc - 2 downTo 0) {
            val x = dbPts[i * 2]; val y = dbPts[i * 2 + 1]
            while (nH >= t && hullCross(dbHull, nH - 2, nH - 1, x, y) <= 0) nH--
            dbHull[nH * 2] = x; dbHull[nH * 2 + 1] = y; nH++
        }
        nH-- // 末点与首点重合
        val h = nH
        if (h < 3) return null
        // 逐 hull 边求最小面积外接矩形
        var bestArea = Double.MAX_VALUE
        var bCx = 0.0; var bCy = 0.0; var bW = 1.0; var bH = 1.0; var bAng = 0.0
        for (e in 0 until h) {
            val ax = dbHull[e * 2].toDouble(); val ay = dbHull[e * 2 + 1].toDouble()
            val bx = dbHull[((e + 1) % h) * 2].toDouble(); val by = dbHull[((e + 1) % h) * 2 + 1].toDouble()
            val len = hypot(bx - ax, by - ay)
            if (len < 1e-9) continue
            val ux = (bx - ax) / len; val uy = (by - ay) / len
            val vx = -uy; val vy = ux
            var minU = Double.MAX_VALUE; var maxU = -Double.MAX_VALUE
            var minV = Double.MAX_VALUE; var maxV = -Double.MAX_VALUE
            for (j in 0 until h) {
                val px = dbHull[j * 2].toDouble(); val py = dbHull[j * 2 + 1].toDouble()
                val u = px * ux + py * uy; val v = px * vx + py * vy
                if (u < minU) minU = u; if (u > maxU) maxU = u
                if (v < minV) minV = v; if (v > maxV) maxV = v
            }
            val area = (maxU - minU) * (maxV - minV)
            if (area < bestArea) {
                bestArea = area
                val cu = (minU + maxU) / 2; val cv = (minV + maxV) / 2
                bCx = cu * ux + cv * vx
                bCy = cu * uy + cv * vy
                bW = maxU - minU; bH = maxV - minV; bAng = atan2(uy, ux)
            }
        }
        dbRect[0] = bCx; dbRect[1] = bCy; dbRect[2] = bW; dbRect[3] = bH; dbRect[4] = bAng
        return dbRect
    }

    /** 交错数组凸包叉积：(b-a)×(c-a)，整数值用 long 精确计算 */
    private fun hullCross(hull: IntArray, ia: Int, ib: Int, cx: Int, cy: Int): Long {
        val ax = hull[ia * 2].toLong(); val ay = hull[ia * 2 + 1].toLong()
        val bx = hull[ib * 2].toLong(); val by = hull[ib * 2 + 1].toLong()
        return (bx - ax) * (cy - ay) - (by - ay) * (cx - ax)
    }

    /**
     * 同行碎片框合并：真机实测按钮小字（白字蓝底）在缩放后会被 DB 拆成
     * 「下一」+「题」两个框，单框识别丢字 → 按几何规则并框后再整体识别。
     * 规则：高度相近（≤3×）、垂直中心差 < 0.7×min高、水平间隙 < min(0.5×min高, 48px)。
     * 全对扫描迭代到稳定——碎片可能因 y 差 1~2px 排在不同行，不能只比相邻项。
     */
    private fun mergeAdjacent(quads: List<FloatArray>): List<FloatArray> {
        val list = quads.toMutableList()
        while (true) {
            var merged = false
            outer@ for (i in list.indices) {
                for (j in i + 1 until list.size) {
                    if (shouldMerge(list[i], list[j])) {
                        val u = unionQuad(list[i], list[j])
                        list.removeAt(j)
                        list[i] = u
                        merged = true
                        break@outer
                    }
                }
            }
            if (!merged) break
        }
        list.sortWith(compareBy({ ((it[1] + it[3] + it[5] + it[7]) / 4).toInt() }, { (it[0] + it[2] + it[4] + it[6]) / 4 }))
        return list
    }

    private fun bounds(q: FloatArray): DoubleArray {
        var minX = Double.MAX_VALUE; var maxX = -Double.MAX_VALUE
        var minY = Double.MAX_VALUE; var maxY = -Double.MAX_VALUE
        for (i in 0 until 4) {
            val x = q[i * 2].toDouble(); val y = q[i * 2 + 1].toDouble()
            if (x < minX) minX = x; if (x > maxX) maxX = x
            if (y < minY) minY = y; if (y > maxY) maxY = y
        }
        return doubleArrayOf(minX, minY, maxX, maxY)
    }

    private fun shouldMerge(a: FloatArray, b: FloatArray): Boolean {
        val ba = bounds(a); val bb = bounds(b)
        val ha = ba[3] - ba[1]; val hb = bb[3] - bb[1]
        val minH = min(ha, hb)
        if (minH < 2 || max(ha, hb) > 3 * minH) return false
        val cya = (ba[1] + ba[3]) / 2; val cyb = (bb[1] + bb[3]) / 2
        if (kotlin.math.abs(cya - cyb) >= 0.7 * minH) return false
        val gap = max(ba[0], bb[0]) - min(ba[2], bb[2]) // 负值=水平重叠
        // 真机数据支撑（q6 高页面按钮行）：「下」[755-787,h25] 与「题」[813-869,h48] 间隙 26px
        // （中间「一」笔画太薄未被 DB 检出）；独立按钮间隙 ≥102px。
        // 阈值按 max(ha,hb) 计——碎片高度常参差（单字墨迹 bounding box 不同），
        // 0.6×48=28.8 能并「下」+「题」，0.6×48 < 102 不会误并相邻按钮
        return gap < min(0.6 * max(ha, hb), 48.0)
    }

    private fun unionQuad(a: FloatArray, b: FloatArray): FloatArray {
        val ba = bounds(a); val bb = bounds(b)
        val minX = min(ba[0], bb[0]).toFloat(); val minY = min(ba[1], bb[1]).toFloat()
        val maxX = max(ba[2], bb[2]).toFloat(); val maxY = max(ba[3], bb[3]).toFloat()
        return floatArrayOf(minX, minY, maxX, minY, maxX, maxY, minX, maxY)
    }

    /**
     * 矩形中心/宽高/角度 → TL,TR,BR,BL 四角。
     * 方向归一：长边 = 阅读方向 u（朝右），短边 = v（朝下），
     * 避免轴对齐矩形在等值比较时角点选择退化（真机踩坑：中心偏移+透视裁剪畸变）。
     */
    private fun rectCorners(cx: Double, cy: Double, w: Double, h: Double, ang: Double): FloatArray {
        var rw = w
        var rh = h
        var a = ang
        if (rh > rw) { val t = rw; rw = rh; rh = t; a += kotlin.math.PI / 2 }
        var ux = cos(a)
        var uy = sin(a)
        if (ux < 0) { ux = -ux; uy = -uy }
        val vx = -uy
        val vy = ux // u 朝右 ⇒ v 朝下
        val hw = rw / 2
        val hh = rh / 2
        return floatArrayOf(
            (cx - hw * ux - hh * vx).toFloat(), (cy - hw * uy - hh * vy).toFloat(), // TL
            (cx + hw * ux - hh * vx).toFloat(), (cy + hw * uy - hh * vy).toFloat(), // TR
            (cx + hw * ux + hh * vx).toFloat(), (cy + hw * uy + hh * vy).toFloat(), // BR
            (cx - hw * ux + hh * vx).toFloat(), (cy - hw * uy + hh * vy).toFloat()  // BL
        )
    }

    // ---------------- rec 预处理 ----------------

    /** rec 目标缩放宽（与 recPreprocess 内部规则严格一致，供分桶批处理预估） */
    fun recTargetWidth(quad: FloatArray, p: RecParams): Int {
        val h1 = hypot((quad[0] - quad[6]).toDouble(), (quad[1] - quad[7]).toDouble())
        val h2 = hypot((quad[2] - quad[4]).toDouble(), (quad[3] - quad[5]).toDouble())
        val w1 = hypot((quad[0] - quad[2]).toDouble(), (quad[1] - quad[3]).toDouble())
        val w2 = hypot((quad[6] - quad[4]).toDouble(), (quad[7] - quad[5]).toDouble())
        val ratio = p.imgH / max(1f, max(h1, h2).toFloat())
        return min(max(16, (max(w1, w2) * ratio).roundToInt()), p.maxImgW)
    }

    /**
     * 四边形区域透视裁剪 → (imgH × w) → BGR 归一化 (x/255-0.5)/0.5 → CHW。
     * 若模型输入宽度固定（如 320），右侧补 0（与官方 RecResizeImg 一致）。
     */
    fun recPreprocess(
        argb: IntArray, imgW: Int, imgH: Int,
        quad: FloatArray, p: RecParams, padTo: Int?
    ): Pair<FloatArray, Int> {
        val dstW = recTargetWidth(quad, p)
        val outW = max(padTo ?: dstW, dstW)
        val out = FloatArray(3 * p.imgH * dstW)
        // 单应矩阵：dst(0,0)-(dstW,imgH) → src 四边形
        val h = homography(
            floatArrayOf(0f, 0f, dstW.toFloat(), 0f, dstW.toFloat(), p.imgH.toFloat(), 0f, p.imgH.toFloat()),
            floatArrayOf(quad[0], quad[1], quad[2], quad[3], quad[4], quad[5], quad[6], quad[7])
        )
        // ocr_v1.0 项5.2：源框竖向高度 > imgH×1.5（2K 屏大字，缩到 48px 采样步长 >1px）时，
        // 单点双线性会「漏采」2~3px 细横杠（走样断裂）——改用 4 邻域等权平均（近似 2×2 盒滤波）。
        // 现机 1080p 行高 ≈40 < 72 不触发，主路径数值逐位不变（零回归前提）。
        val srcH = max(
            hypot((quad[0] - quad[6]).toDouble(), (quad[1] - quad[7]).toDouble()),
            hypot((quad[2] - quad[4]).toDouble(), (quad[3] - quad[5]).toDouble())
        ).toFloat()
        val boxAvg = srcH > p.imgH * 1.5f
        for (y in 0 until p.imgH) {
            for (x in 0 until dstW) {
                val d = h[6] * x + h[7] * y + 1.0
                val sx = (h[0] * x + h[1] * y + h[2]) / d
                val sy = (h[3] * x + h[4] * y + h[5]) / d
                val x0 = sx.toInt().coerceIn(0, imgW - 1)
                val y0 = sy.toInt().coerceIn(0, imgH - 1)
                val x1 = min(x0 + 1, imgW - 1)
                val y1 = min(y0 + 1, imgH - 1)
                val fx = (sx - x0).toFloat().coerceIn(0f, 1f)
                val fy = (sy - y0).toFloat().coerceIn(0f, 1f)
                val p00 = argb[y0 * imgW + x0]; val p01 = argb[y0 * imgW + x1]
                val p10 = argb[y1 * imgW + x0]; val p11 = argb[y1 * imgW + x1]
                for (c in 0 until 3) {
                    val shift = if (c == 0) 0 else if (c == 1) 8 else 16
                    val v = if (boxAvg) {
                        ((((p00 shr shift) and 0xFF) + ((p01 shr shift) and 0xFF) +
                            ((p10 shr shift) and 0xFF) + ((p11 shr shift) and 0xFF)) / 4f) / 255f
                    } else {
                        (((p00 shr shift) and 0xFF) * (1 - fx) * (1 - fy) +
                            ((p01 shr shift) and 0xFF) * fx * (1 - fy) +
                            ((p10 shr shift) and 0xFF) * (1 - fx) * fy +
                            ((p11 shr shift) and 0xFF) * fx * fy) / 255f
                    }
                    out[c * p.imgH * dstW + y * dstW + x] = (v - 0.5f) / 0.5f
                }
            }
        }
        if (outW > dstW) {
            // 补零到固定宽度：行宽从 dstW 重排为 outW
            val fixed = FloatArray(3 * p.imgH * outW)
            for (c in 0 until 3) for (y in 0 until p.imgH)
                System.arraycopy(out, (c * p.imgH + y) * dstW, fixed, (c * p.imgH + y) * outW, dstW)
            return fixed to outW
        }
        return out to dstW
    }

    /** 4 点 DLT 单应矩阵（dst→src，用于逆向采样），8 元组 h1..h8（h9=1） */
    fun homography(src4: FloatArray, dst4: FloatArray): DoubleArray {
        // 解 8x8 线性方程组（高斯消元）
        val a = Array(8) { DoubleArray(9) }
        for (i in 0 until 4) {
            val x = src4[i * 2].toDouble(); val y = src4[i * 2 + 1].toDouble()
            val u = dst4[i * 2].toDouble(); val v = dst4[i * 2 + 1].toDouble()
            a[i * 2] = doubleArrayOf(x, y, 1.0, 0.0, 0.0, 0.0, -u * x, -u * y, u)
            a[i * 2 + 1] = doubleArrayOf(0.0, 0.0, 0.0, x, y, 1.0, -v * x, -v * y, v)
        }
        for (col in 0 until 8) {
            var piv = col
            for (r in col + 1 until 8) if (kotlin.math.abs(a[r][col]) > kotlin.math.abs(a[piv][col])) piv = r
            val tmp = a[col]; a[col] = a[piv]; a[piv] = tmp
            val d = a[col][col]
            if (kotlin.math.abs(d) < 1e-12) continue
            for (c in col until 9) a[col][c] /= d
            for (r in 0 until 8) if (r != col) {
                val f = a[r][col]
                if (f != 0.0) for (c in col until 9) a[r][c] -= f * a[col][c]
            }
        }
        return DoubleArray(8) { a[it][8] }
    }

    // ---------------- CTC 解码 ----------------

    /**
     * 贪心 CTC 解码。约定（PaddleOCR CTCLabelDecode）：类别 0 = blank，
     * 类别 i (≥1) = dict[i-1]；输出若为 [T,C] 或 [1,C,T] 由调用方保证传入 [T,C]。
     *
     * 置信度自适应：官方 ONNX 导出已内置 softmax（全为非负概率），
     * 此时直接取 best/行和；若为 logits（存在负值）则现场 softmax。
     * 对同一数组重复 softmax 会把概率压到 1/C 量级（真机踩坑）。
     *
     * @return (文本, 平均置信度)
     */
    fun ctcDecode(out: FloatArray, t: Int, c: Int, dict: List<String>): Pair<String, Float> {
        var hasNeg = false
        for (v in out) if (v < 0f) { hasNeg = true; break }
        val sb = StringBuilder()
        var last = -1
        var confSum = 0f
        var confN = 0
        for (i in 0 until t) {
            val base = i * c
            var best = 0
            var bestV = out[base]
            var sum = if (hasNeg) expSafe(out[base].toDouble()) else out[base].toDouble()
            for (j in 1 until c) {
                val v = out[base + j]
                if (v > bestV) { bestV = v; best = j }
                sum += if (hasNeg) expSafe(v.toDouble()) else v.toDouble()
            }
            if (best != 0 && best != last) {
                val idx = best - 1
                if (idx in dict.indices) {
                    sb.append(dict[idx])
                    val p = if (hasNeg) (expSafe(bestV.toDouble()) / sum).toFloat()
                    else bestV / max(sum, 1e-9).toFloat()
                    confSum += p
                    confN++
                }
            }
            last = best
        }
        return sb.toString() to if (confN > 0) confSum / confN else 0f
    }

    private fun expSafe(v: Double): Double = if (v < -30) 0.0 else Math.exp(min(v, 30.0))

    /** 从（批量）输出中切出第 off 起的单样本并解码；transposed 时把 [C,T] 转置为 [T,C] */
    private fun decodeSlice(
        ro: FloatArray, off: Int, t: Int, c: Int, transposed: Boolean, dict: List<String>
    ): Pair<String, Float> {
        val data = if (!transposed) {
            if (off == 0 && ro.size == t * c) ro else ro.copyOfRange(off, off + t * c)
        } else {
            val f = FloatArray(t * c)
            for (i in 0 until t) for (j in 0 until c) f[i * c + j] = ro[off + j * t + i]
            f
        }
        return ctcDecode(data, t, c, dict)
    }

    // ---------------- ROI 二次识别（P0：超短/低对比选项召回） ----------------

    /**
     * 裁剪 [yTop, yBottom) 横带并放大 2 倍。
     * 超短选项（「一」「二」）缩放后笔画不足 1px 导致 DB 漏检——
     * 局部放大让笔画翻倍、概率回升，配合降阈值档恢复召回（docs/stall-loop-investigation.md）。
     *
     * ocr_v1.0 项5.1：`bilinear=true` 时改用半像素对齐双线性插值（平滑锯齿台阶），
     * 默认 false 保持最近邻复制（笔画端点锐利，DB 训练分布更近）——默认值以夹具 A/B
     * 实验结果为准（RoiUpscaleAbTest）。
     * @return (放大后像素, 新宽, 新高)，区域过小返回 null
     */
    fun cropUpscale2x(
        argb: IntArray, imgW: Int, imgH: Int, yTop: Int, yBottom: Int,
        bilinear: Boolean = false
    ): Triple<IntArray, Int, Int>? {
        val y0 = yTop.coerceIn(0, imgH - 1)
        val y1 = yBottom.coerceIn(y0 + 1, imgH)
        val rh = y1 - y0
        if (rh < 40) return null
        val ow = imgW * 2
        val out = IntArray(ow * rh * 2)
        if (!bilinear) {
            for (y in 0 until rh) {
                val srcRow = (y0 + y) * imgW
                val r0 = (y * 2) * ow
                val r1 = r0 + ow
                for (x in 0 until imgW) {
                    val p = argb[srcRow + x]
                    val x2 = x * 2
                    out[r0 + x2] = p; out[r0 + x2 + 1] = p
                    out[r1 + x2] = p; out[r1 + x2 + 1] = p
                }
            }
        } else {
            for (oy in 0 until rh * 2) {
                val sy = ((oy + 0.5f) * 0.5f - 0.5f).coerceIn(0f, (rh - 1).toFloat())
                val ya = sy.toInt().coerceIn(0, rh - 1)
                val yb = min(ya + 1, rh - 1)
                val fy = sy - ya
                val rowA = (y0 + ya) * imgW
                val rowB = (y0 + yb) * imgW
                val r0 = oy * ow
                for (ox in 0 until ow) {
                    val sx = ((ox + 0.5f) * 0.5f - 0.5f).coerceIn(0f, (imgW - 1).toFloat())
                    val xa = sx.toInt().coerceIn(0, imgW - 1)
                    val xb = min(xa + 1, imgW - 1)
                    val fx = sx - xa
                    val pa = argb[rowA + xa]; val pb = argb[rowA + xb]
                    val pc = argb[rowB + xa]; val pd = argb[rowB + xb]
                    val w00 = (1 - fx) * (1 - fy); val w01 = fx * (1 - fy)
                    val w10 = (1 - fx) * fy; val w11 = fx * fy
                    var res = (pa ushr 24) shl 24 and 0xFF000000.toInt()
                    for (shift in 0..16 step 8) {
                        // 通道线性插值（定点化避免逐像素浮点分配热点——此处 float 运算量小直算即可）
                        val v = (((pa shr shift) and 0xFF) * w00 + ((pb shr shift) and 0xFF) * w01 +
                            ((pc shr shift) and 0xFF) * w10 + ((pd shr shift) and 0xFF) * w11)
                            .toInt().coerceIn(0, 255)
                        res = res or (v shl shift)
                    }
                    // alpha 通道：取最近邻源像素的 alpha（截图全不透明，保原值即可）
                    res = res or (pa and 0xFF000000.toInt())
                    out[r0 + ox] = res
                }
            }
        }
        return Triple(out, ow, rh * 2)
    }

    // ---------------- 全链路 ----------------

    /** ARGB_8888 像素 → 识别结果（自上而下）。det/rec 会话与字典由调用方持有复用。 */
    fun recognize(
        argb: IntArray, imgW: Int, imgH: Int,
        det: OrtRunner, rec: OrtRunner, dict: List<String>,
        detParams: DetParams = DetParams(),
        recParams: RecParams = RecParams(),
        stageTiming: ((String, Long) -> Unit)? = null   // 临时：分阶段耗时（A/B 定位用）
    ): List<OcrBox> {
        var tMark = System.currentTimeMillis()
        val d = detPreprocess(argb, imgW, imgH, detParams)
        stageTiming?.let { it("det-pre", System.currentTimeMillis() - tMark); tMark = System.currentTimeMillis() }
        val (detShape, detOut) = det.run(d.data, d.h, d.w)
        stageTiming?.let { it("det-run", System.currentTimeMillis() - tMark); tMark = System.currentTimeMillis() }
        // 期望输出 [1,1,H,W]
        val mapH = detShape[detShape.size - 2]
        val mapW = detShape[detShape.size - 1]
        val quads = dbPostProcess(detOut, mapH, mapW, d.contentH, d.contentW, imgW, imgH, detParams)
        stageTiming?.let { it("det-post(${quads.size}q)", System.currentTimeMillis() - tMark); tMark = System.currentTimeMillis() }
        val numCls = dict.size + 1
        val out = ArrayList<OcrBox>(quads.size)
        // 单框顺序推理。分桶批处理已实测评估并否决：
        // 真机 A/B（q7 帧 27 框）批处理反而 +23ms——按桶宽补零的算力浪费
        // 超过会话调用开销的节省（单次 run 固定开销在本机仅 2~5ms）。
        for (quad in quads) {
            val (recIn, w) = recPreprocess(argb, imgW, imgH, quad, recParams, rec.fixedInputWidth)
            val (recShape, recOut) = rec.run(recIn, recParams.imgH, w)
            // 输出 [1,T,C] 或 [1,C,T]：类别数 = dict.size + 1
            val a = recShape[recShape.size - 2]
            val b = recShape[recShape.size - 1]
            val (t, c, transposed) = when {
                b == numCls -> Triple(a, b, false)
                a == numCls -> Triple(b, a, true)
                else -> continue
            }
            val (text, score) = decodeSlice(recOut, 0, t, c, transposed, dict)
            if (text.isEmpty() || score < recParams.minScore) continue
            out.add(OcrBox(quad, text, score))
        }
        stageTiming?.let { it("rec-loop(${out.size})", System.currentTimeMillis() - tMark); tMark = System.currentTimeMillis() }
        // 翻页按钮 ROI 兜底（docs/next-button-localization-research.md 方向1）：
        // 真机 q7 帧——白字亮青底「下一题」被 DB 整词漏检（只剩「题」），
        // 此时以同行「提交试卷」锚点右侧 ROI 跳过检测直接识别（PaddleOCR det=false 范式）。
        if (out.none { hasNextKeyword(it.text) }) {
            val anchor = out.firstOrNull { isSubmitAnchorText(it.text) }
            if (anchor != null) {
                navRoiFallback(argb, imgW, imgH, anchor, rec, dict, recParams)?.let { out.add(it) }
            }
        }
        stageTiming?.let { it("nav-fb", System.currentTimeMillis() - tMark) }
        return out
    }

    /** 是否含「下一题」关键词（与 OcrScreenParser.matchNextButton 同规则，但不限行长——合并框也计数） */
    private fun hasNextKeyword(text: String): Boolean =
        text.contains("下一") || text.contains("下题") || text.lowercase().contains("next")

    private fun isSubmitAnchorText(text: String): Boolean =
        text.contains("提交试卷") || text.contains("提交答卷") || text.contains("提交答题")

    /**
     * 「下一题」ROI 直识兜底：裁剪「提交试卷」框右侧一行高度的区域（按钮布局固定：
     * 上一题 | 提交试卷 | 下一题），跳过 DB 检测直接 rec。
     *
     * 保守门槛：文本须含「题/next」（确认那里确有按钮文字）、不含「上一」（方向防呆）、
     * 置信度 ≥0.5；识别文本缺「下一」关键词时（只读出「题」等碎片）按几何位置合成
     * 「下一题」——该 ROI 位置在本小程序就是下一题按钮本身。
     */
    fun navRoiFallback(
        argb: IntArray, imgW: Int, imgH: Int,
        anchor: OcrBox, rec: OrtRunner, dict: List<String>, p: RecParams = RecParams()
    ): OcrBox? {
        val xs = listOf(anchor.quad[0], anchor.quad[2], anchor.quad[4], anchor.quad[6])
        val ys = listOf(anchor.quad[1], anchor.quad[3], anchor.quad[5], anchor.quad[7])
        val x0 = (xs.maxOrNull()!! + 30f).coerceAtMost(imgW - 40f)
        val x1 = (x0 + 360f).coerceAtMost(imgW - 1f)
        val y0 = (ys.minOrNull()!! - 12f).coerceAtLeast(0f)
        val y1 = (ys.maxOrNull()!! + 12f).coerceAtMost(imgH - 1f)
        if (x1 - x0 < 60f || y1 - y0 < 16f) return null
        val quad = floatArrayOf(x0, y0, x1, y0, x1, y1, x0, y1)
        val (rin, rw) = recPreprocess(argb, imgW, imgH, quad, p, rec.fixedInputWidth)
        val (rs, ro) = rec.run(rin, p.imgH, rw)
        val numCls = dict.size + 1
        val a = rs[rs.size - 2]
        val b = rs[rs.size - 1]
        val (t, c, transposed) = when {
            b == numCls -> Triple(a, b, false)
            a == numCls -> Triple(b, a, true)
            else -> return null
        }
        val data = if (transposed) FloatArray(t * c) { i -> ro[(i % c) * t + (i / c)] } else ro
        val (text, score) = ctcDecode(data, t, c, dict)
        if (text.isBlank() || score < 0.5f) return null
        if (!text.contains("题") && !text.lowercase().contains("next")) return null
        if (text.contains("上一")) return null
        val finalText = if (hasNextKeyword(text)) text else "下一题"
        return OcrBox(quad, finalText, score)
    }

    /**
     * 行级直识兜底（真机 q41 13:10：C 行「一、二」被 DB **整行漏框**——
     * 单字中文数字笔画稀疏（「一」1 笔、「、」点），灰蓝低对比，主档与 ROI 放大档
     * 概率图都低于 thresh，检测框只剩「C.」标签；但截图像素证明正文完整渲染）。
     *
     * 策略：跳过 DB 检测，按行带几何直接喂 rec——
     * ① 对比度拉伸（auto-levels，灰字→满量程）改善 CTC 特征；
     * ② 行带左端含勾选圈/标签、右端到内容区边缘，rec 读出「C.一、二」整行；
     * 调用方剥离标签前缀后回填选项正文。
     */
    fun rowBandRecognize(
        argb: IntArray, imgW: Int, imgH: Int,
        x0i: Int, y0i: Int, x1i: Int, y1i: Int,
        rec: OrtRunner, dict: List<String>, p: RecParams = RecParams()
    ): Pair<String, Float>? {
        val x0 = x0i.coerceIn(0, imgW - 61)
        val x1 = x1i.coerceIn(x0 + 60, imgW - 1)
        val y0 = y0i.coerceIn(0, imgH - 21)
        val y1 = y1i.coerceIn(y0 + 20, imgH - 1)
        val quad = floatArrayOf(
            x0.toFloat(), y0.toFloat(), x1.toFloat(), y0.toFloat(),
            x1.toFloat(), y1.toFloat(), x0.toFloat(), y1.toFloat()
        )
        val stretched = stretchContrastBand(argb, imgW, imgH, x0, y0, x1, y1)
        val (rin, rw) = recPreprocess(stretched, imgW, imgH, quad, p, rec.fixedInputWidth)
        val (rs, ro) = rec.run(rin, p.imgH, rw)
        val numCls = dict.size + 1
        val a = rs[rs.size - 2]
        val b = rs[rs.size - 1]
        val (t, c, transposed) = when {
            b == numCls -> Triple(a, b, false)
            a == numCls -> Triple(b, a, true)
            else -> return null
        }
        val data = if (transposed) FloatArray(t * c) { i -> ro[(i % c) * t + (i / c)] } else ro
        val (text, score) = ctcDecode(data, t, c, dict)
        if (text.isBlank() || score < 0.35f) return null
        return text to score
    }

    /**
     * 像素行投影找文本带——**完全不依赖 DB 检测框**（真机 q41 13:10 帧：
     * A/C 行连标签框都没生成，基于「已检出选项」的直识修复覆盖不到）。
     *
     * 暗像素（灰度<180）数 ≥ minDarkPerRow 的行视为文本行；带间隙 ≤ mergeGap 合并；
     * 高度 < minBandH 的带丢弃（卡片圆角/按钮顶边等噪声）。
     * 返回 [y0, y1] 全屏（=传入坐标系）行带列表，自上而下。
     */
    fun findTextRowBands(
        argb: IntArray, imgW: Int, x0: Int, y0: Int, x1: Int, y1: Int,
        minDarkPerRow: Int = 3, minBandH: Int = 14, mergeGap: Int = 4
    ): List<Pair<Int, Int>> {
        val xa = x0.coerceIn(0, imgW - 2)
        val xb = x1.coerceIn(xa + 1, imgW - 1)
        val ya = y0.coerceIn(0, argb.size / imgW - 1)
        val yb = y1.coerceIn(ya + 1, argb.size / imgW - 1)
        val n = yb - ya + 1
        if (n < minBandH) return emptyList()
        val dark = IntArray(n)
        for (y in ya..yb) {
            val row = y * imgW
            var cnt = 0
            for (x in xa..xb) {
                val c = argb[row + x]
                val g = (((c shr 16 and 0xFF) * 77 + (c shr 8 and 0xFF) * 151 + (c and 0xFF) * 28) shr 8)
                if (g < 180) cnt++
            }
            dark[y - ya] = cnt
        }
        val bands = ArrayList<Pair<Int, Int>>()
        var i = 0
        while (i < n) {
            if (dark[i] < minDarkPerRow) { i++; continue }
            var last = i
            var j = i
            while (j + 1 < n && j - last <= mergeGap) {
                j++
                if (dark[j] >= minDarkPerRow) last = j
            }
            if (last - i + 1 >= minBandH) bands.add(ya + i to ya + last)
            i = last + 1
        }
        return bands
    }

    /** 行带灰度满量程线性拉伸（已是满量程则原样返回，噪声容错：两端各裁 1%） */
    private fun stretchContrastBand(
        argb: IntArray, imgW: Int, imgH: Int, x0: Int, y0: Int, x1: Int, y1: Int
    ): IntArray {
        val hist = IntArray(256)
        var total = 0
        for (y in y0..y1) {
            val row = y * imgW
            for (x in x0..x1) {
                val c = argb[row + x]
                val g = (((c shr 16 and 0xFF) * 77 + (c shr 8 and 0xFF) * 151 + (c and 0xFF) * 28) shr 8)
                hist[g]++; total++
            }
        }
        val clip = (total * 0.01f).toInt().coerceAtLeast(1)
        var lo = 0; var acc = 0
        while (lo < 255 && acc + hist[lo] < clip) { acc += hist[lo]; lo++ }
        var hi = 255; acc = 0
        while (hi > lo && acc + hist[hi] < clip) { acc += hist[hi]; hi-- }
        if (hi - lo >= 200) return argb
        val out = argb.copyOf()
        val scale = 255f / (hi - lo).coerceAtLeast(1)
        for (y in y0..y1) {
            val row = y * imgW
            for (x in x0..x1) {
                val i = row + x
                val c = out[i]
                fun st(v: Int): Int = ((v - lo) * scale + 0.5f).toInt().coerceIn(0, 255)
                out[i] = (c ushr 24 shl 24) or
                    (st(c shr 16 and 0xFF) shl 16) or (st(c shr 8 and 0xFF) shl 8) or st(c and 0xFF)
            }
        }
        return out
    }
}
