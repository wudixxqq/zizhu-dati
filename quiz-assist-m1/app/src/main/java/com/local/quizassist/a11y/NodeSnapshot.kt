package com.local.quizassist.a11y

import android.graphics.Rect

/**
 * 无障碍节点的可序列化快照。
 * AccessibilityNodeInfo 不能跨线程持有，采集时立即转成此纯数据对象。
 */
data class NodeSnapshot(
    val text: String,
    val bounds: Rect,
    val isClickable: Boolean,
    val className: String?,
    /** 节点在树中的深度，用于优先点击叶子节点 */
    val depth: Int = 0
) {
    val centerX: Int get() = bounds.centerX()
    val centerY: Int get() = bounds.centerY()

    /** 文本是否包含任一关键词 */
    fun containsAny(keys: List<String>): Boolean =
        keys.any { text.contains(it, ignoreCase = true) }
}
