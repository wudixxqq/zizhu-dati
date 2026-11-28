package com.local.quizassist.ui

import android.content.Context
import java.io.File

/**
 * 节点快照导出（调试用）。
 *
 * 把无障碍节点树抓到的文本写到应用私有目录，便于在 PC 侧用 adb pull 出来分析，
 * 判断目标页面的文本是否能被无障碍节点读到（决定走节点路径还是 OCR 兜底）。
 */
object NodeDump {

    private const val FILE_NAME = "node_dump.txt"

    fun dump(context: Context, lines: List<String>, extra: String = ""): String {
        val file = File(context.filesDir, FILE_NAME)
        val content = buildString {
            if (extra.isNotEmpty()) {
                append(extra)
                append("\n")
            }
            append("--- nodes (${lines.size}) ---\n")
            lines.forEachIndexed { i, l -> append("[%03d] %s\n".format(i, l)) }
        }
        runCatching { file.writeText(content) }
        return file.absolutePath
    }

    fun read(context: Context): String = runCatching {
        File(context.filesDir, FILE_NAME).readText()
    }.getOrDefault("")
}
