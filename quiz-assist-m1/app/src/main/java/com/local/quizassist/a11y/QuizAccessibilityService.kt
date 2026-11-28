package com.local.quizassist.a11y

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.local.quizassist.engine.SelectionDetector
import com.local.quizassist.engine.model.ScreenOption
import com.local.quizassist.ocr.ScreenCapture
import java.util.LinkedList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * M2 无障碍服务：节点文本采集 + 点击执行 + 合规约束。
 *
 * 职责边界：
 * - 只负责「读节点」「点节点」这两个原子能力，不含业务流程。
 * - 业务流程由 QuizFlowController 驱动，通过本服务的 click* 方法发起动作。
 *
 * 合规硬约束：
 * - [clickSubmitGuard] 默认开启，任何「提交试卷/交卷/确认提交」文本的节点点击一律拒绝。
 */
class QuizAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "QuizA11y"

        /** 全局单例引用，控制器通过它调用原子能力（服务生命周期内有效） */
        @Volatile
        var instance: QuizAccessibilityService? = null
            private set

        /** 合规开关：为 true 时禁止点击任何提交类按钮（默认且应始终保持 true） */
        @Volatile
        var clickSubmitGuard: Boolean = true
    }

    /** 服务是否已连接并可用 */
    val isReady: AtomicBoolean = AtomicBoolean(false)

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        isReady.set(true)
        com.local.quizassist.engine.RunLog.init(applicationContext)
        com.local.quizassist.engine.RunLog.i("无障碍服务已连接")
        Log.i(TAG, "无障碍服务已连接")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // M2 采用「主动轮询 + 控制器驱动」模式，事件监听仅用于未来扩展（如页面变更唤醒）。
        // 这里刻意不做自动点击，避免与控制器主循环竞争。
    }

    override fun onInterrupt() {
        com.local.quizassist.engine.RunLog.w("无障碍服务被系统中断")
        Log.w(TAG, "无障碍服务被中断")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        com.local.quizassist.engine.RunLog.w("无障碍服务解绑")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        com.local.quizassist.engine.RunLog.w("无障碍服务销毁")
        isReady.set(false)
        if (instance === this) instance = null
        super.onDestroy()
    }

    // ---------------------------------------------------------------------
    // 采集：节点树 → 快照
    // ---------------------------------------------------------------------

    /**
     * 采集当前窗口的可点击/含文本节点，按屏幕阅读顺序（BFS）返回。
     * 注意：AccessibilityNodeInfo 不可跨线程持有，此处立即转为 [NodeSnapshot]。
     */
    fun collectNodes(): List<NodeSnapshot> {
        val root = try {
            rootInActiveWindow
        } catch (t: Throwable) {
            com.local.quizassist.engine.RunLog.e("rootInActiveWindow 获取异常", t)
            null
        }
        if (root == null) {
            // 小程序 WebView 页面 root 常为空，属正常现象（每轮轮询都会发生），不打到文件日志
            Log.d(TAG, "rootInActiveWindow 为空（无前台窗口或服务未就绪）")
            return emptyList()
        }
        val result = mutableListOf<NodeSnapshot>()
        val queue: LinkedList<Pair<AccessibilityNodeInfo, Int>> = LinkedList()
        queue.add(root to 0)
        val visited = mutableSetOf<Int>()

        while (queue.isNotEmpty()) {
            val (node, depth) = queue.removeFirst()
            if (visited.size > MAX_NODES) break
            try {
                val text = (node.text?.toString() ?: node.contentDescription?.toString() ?: "").trim()
                if (text.isNotEmpty()) {
                    val r = Rect()
                    node.getBoundsInScreen(r)
                    if (r.width() > 0 && r.height() > 0) {
                        result += NodeSnapshot(
                            text = text,
                            bounds = r,
                            isClickable = node.isClickable,
                            className = node.className?.toString(),
                            depth = depth
                        )
                    }
                    visited += System.identityHashCode(node)
                }
                if (depth < MAX_DEPTH) {
                    for (i in 0 until node.childCount) {
                        node.getChild(i)?.let { queue.add(it to depth + 1) }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "节点遍历异常: ${e.message}")
            }
        }
        // 关键诊断：节点数为 0 说明目标页面（可能是小程序 WebView）没有暴露无障碍文本，
        // 此时必须走 OCR 兜底路径。
        if (result.size <= 2) {
            com.local.quizassist.engine.RunLog.w(
                "仅采集到 ${result.size} 个文本节点" +
                    if (result.isEmpty()) "（可能未在小程序页面，或小程序未暴露节点文本）" else "（内容：${result.map { it.text.take(12) }}）"
            )
        }
        return result
    }

    /** 供 NodeScreenParser 消费的纯文本行（阅读顺序） */
    fun collectTextLines(): List<String> = collectNodes().map { it.text }

    /**
     * 当前前台应用的包名。
     * 用于「只在小程序页面答题」的校验——避免在自己 App 的界面上误点。
     */
    fun foregroundPackage(): String? = try {
        rootInActiveWindow?.packageName?.toString()
    } catch (t: Throwable) {
        com.local.quizassist.engine.RunLog.e("读取前台包名失败", t)
        null
    }

    /**
     * 采集节点文本并落盘（调试用）。
     * 用于在 PC 侧确认目标页面的文本能否被无障碍节点读到——
     * 若读不到，说明该小程序未暴露 WebView 文本，需走 OCR 兜底路径。
     */
    fun dumpNodesForDebug(): String {
        val nodes = collectNodes()
        val lines = nodes.map { "${it.text} | clickable=${it.isClickable} | cls=${it.className} | ${it.bounds}" }
        return com.local.quizassist.ui.NodeDump.dump(this, lines, "package=${applicationContext.packageName}")
    }

    // ---------------------------------------------------------------------
    // 点击：文本优先，坐标兜底
    // ---------------------------------------------------------------------

    /**
     * 按屏幕选项点击：优先找文本命中的可点击节点 ACTION_CLICK，
     * 不可点击则用节点中心 dispatchGesture 点击；都失败返回 false。
     *
     * @param option 屏幕选项（已剥离字母前缀）
     */
    fun clickOption(option: ScreenOption): Boolean {
        if (isSubmitText(option.text)) {
            Log.w(TAG, "合规拦截：拒绝点击提交类选项 ${option.text}")
            return false
        }
        val nodes = collectNodes()
        // 1) 文本包含答案文字的可点击节点（叶子节点优先，深度大者优先）
        val byText = nodes
            .filter { it.isClickable && textMatches(it.text, option.text) }
            .sortedByDescending { it.depth }
        if (byText.isNotEmpty()) {
            return performClick(byText.first())
        }
        // 2) 节点含文本但不可点击：取 bounds 中心手势点击
        val byBounds = nodes
            .filter { textMatches(it.text, option.text) }
            .sortedByDescending { it.depth }
        if (byBounds.isNotEmpty()) {
            return gestureClick(byBounds.first().centerX, byBounds.first().centerY)
        }
        // 3) M3 OCR 路径：节点匹配不到时用 OCR 坐标手势点击
        option.center?.let { p ->
            Log.d(TAG, "节点未命中，改用 OCR 坐标点击 (${p.x},${p.y})")
            return gestureClick(p.x, p.y)
        }
        return false
    }

    /** 按文本点击按钮（下一题等），同样带提交合规拦截 */
    fun clickButtonByText(keywords: List<String>): Boolean {
        val nodes = collectNodes()
        val target = nodes
            .filter { it.isClickable && it.containsAny(keywords) }
            .sortedByDescending { it.depth }
            .firstOrNull()
            ?: return false
        if (clickSubmitGuard && isSubmitText(target.text)) {
            Log.w(TAG, "合规拦截：拒绝点击提交类按钮 ${target.text}")
            return false
        }
        return performClick(target)
    }

    /**
     * 按坐标点击（OCR 路径用）。
     * 微信小程序的 WebView 不暴露无障碍节点，「下一题」按钮无法通过节点点击，
     * 只能依赖 OCR 识别出的坐标做手势点击。
     */
    fun clickAt(x: Int, y: Int): Boolean = gestureClick(x, y)

    /** 提交页检测：供控制器判断何时停止（不点击任何提交按钮） */
    fun hasSubmitButton(): Boolean =
        collectNodes().any { it.containsAny(SUBMIT_KEYWORDS) }

    private fun performClick(node: NodeSnapshot): Boolean {
        // 重新从可见节点中定位一个可点击的 AccessibilityNodeInfo 执行 ACTION_CLICK。
        // 由于 node 是快照，这里按 bounds 中心 + 文本二次查找真实节点。
        val real = findRealClickableNode(node) ?: return gestureClick(node.centerX, node.centerY)
        return try {
            val args = Bundle()
            real.performAction(AccessibilityNodeInfo.ACTION_CLICK, args)
        } catch (e: Exception) {
            Log.w(TAG, "ACTION_CLICK 失败，降级手势: ${e.message}")
            gestureClick(node.centerX, node.centerY)
        }
    }

    private fun findRealClickableNode(snapshot: NodeSnapshot): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val queue: LinkedList<AccessibilityNodeInfo> = LinkedList()
        queue.add(root)
        var count = 0
        while (queue.isNotEmpty() && count++ < MAX_NODES) {
            val node = queue.removeFirst()
            try {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (node.isClickable && r == snapshot.bounds && node.text?.toString()?.trim() == snapshot.text) {
                    return node
                }
                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let { queue.add(it) }
                }
            } catch (e: Exception) {
                // ignore
            }
        }
        return null
    }

    /** 手势点击（控制器在后台线程调用，回调在主线程，用 CompletableFuture 限时等待） */
    fun gestureClick(x: Int, y: Int): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val done = java.util.concurrent.CompletableFuture<Boolean>()
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, GESTURE_DURATION_MS))
            .build()
        val ok = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                done.complete(true)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                done.complete(false)
            }
        }, null)
        if (!ok) return false
        // 回调投递在主线程：若当前就在主线程，绝不能阻塞等待（等待回调 = 死锁，
        // 必然 1.5s 超时并误报失败，而手势其实已被系统注入——真机实测踩坑）。
        // 手势本身持续 GESTURE_DURATION_MS，调用方需自行等待后再做后续动作。
        if (Looper.myLooper() == Looper.getMainLooper()) return true
        return try {
            done.get(GESTURE_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            Log.w(TAG, "手势点击超时: ${e.message}")
            false
        }
    }

    // ---------------------------------------------------------------------
    // 选中状态：截屏读取选项左侧圆圈是否为蓝色实心
    // ---------------------------------------------------------------------

    /**
     * 截屏并检测各选项的选中状态（蓝色实心圆点 = 已选中）。
     *
     * 这是「点击是否真正生效」的独立校验，不依赖 OCR 文字：
     * 小程序不暴露节点，无法用 isChecked，只能看像素。
     *
     * @return 与 [options] 等长的状态列表；截屏失败时全部为 UNKNOWN
     */
    suspend fun readSelection(options: List<ScreenOption>): List<SelectionDetector.State> {
        if (options.isEmpty()) return emptyList()
        if (options.any { it.center == null }) return options.map { SelectionDetector.State.UNKNOWN }
        // maxAgeMs=500：若刚采集过题目（同一帧画面），直接复用内存位图，省一次截屏
        val software = try {
            ScreenCapture.captureByAccessibility(maxAgeMs = 500)
        } catch (e: Exception) {
            Log.w(TAG, "截屏读取选中态失败: ${e.message}")
            null
        } ?: return options.map { SelectionDetector.State.UNKNOWN }

        // 软件位图（ScreenCapture 缓存持有，调用方不可 recycle）
        // 扫描带自适应：圆圈总在选项文字左侧，但其绝对 x 随窗口模式变化
        // （全屏 x≈116，MIUI 小窗时右移到 ≈237），固定 [3%,20%] 在小窗下会漏检。
        val halfHeight = (software.height * 0.016f).toInt().coerceAtLeast(20)
        return options.map { option ->
            val c = option.center!!
            val (x0, x1) = SelectionDetector.scanBand(c.x)
            SelectionDetector.detect(
                pixel = { x, y -> software.getPixel(x, y) },
                x0 = x0, x1 = x1,
                y0 = (c.y - halfHeight).coerceAtLeast(0),
                y1 = (c.y + halfHeight).coerceAtMost(software.height - 1)
            )
        }
    }

    // ---------------------------------------------------------------------
    // 文本匹配与合规
    // ---------------------------------------------------------------------

    /** 节点文本与答案文字的宽松匹配：相等、包含或归一化后相等 */
    private fun textMatches(nodeText: String, answerText: String): Boolean {
        if (nodeText.equals(answerText, ignoreCase = true)) return true
        if (nodeText.contains(answerText) || answerText.contains(nodeText)) return true
        // 判断题同义
        val n = nodeText.trim()
        val a = answerText.trim()
        if (n in YES_TOKENS && a in YES_TOKENS) return true
        if (n in NO_TOKENS && a in NO_TOKENS) return true
        return false
    }

    private fun isSubmitText(text: String): Boolean {
        if (!clickSubmitGuard) return false
        return SUBMIT_KEYWORDS.any { text.contains(it) }
    }
}

private const val MAX_NODES = 300
private const val MAX_DEPTH = 12
private const val GESTURE_DURATION_MS = 60L
private const val GESTURE_TIMEOUT_MS = 1500L

private val YES_TOKENS = setOf("对", "正确", "√", "是")
private val NO_TOKENS = setOf("错", "错误", "×", "否")
private val SUBMIT_KEYWORDS = listOf("提交试卷", "交卷", "确认提交", "提交答题", "提交答卷")
