package com.local.quizassist.ui

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 未收录题本地日志：记录题库未覆盖的题干原文，便于人工补充进题库。
 *
 * 全部写入应用私有目录，不申请存储权限、不上传任何数据。
 */
object UnmatchedLog {

    private const val FILE_NAME = "unmatched_questions.log"
    private const val MAX_LINES = 2000

    fun record(context: Context, stem: String) {
        runCatching {
            val file = File(context.filesDir, FILE_NAME)
            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
            file.appendText("$time\t${stem.replace('\n', ' ').trim()}\n")
            trimIfNeeded(file)
        }
    }

    /** 读取全部未收录题干 */
    fun readAll(context: Context): List<String> = runCatching {
        val file = File(context.filesDir, FILE_NAME)
        if (!file.exists()) return emptyList()
        file.readLines().mapNotNull { line ->
            line.substringAfter('\t', "").trim().ifEmpty { null }
        }
    }.getOrDefault(emptyList())

    /** 导出为纯文本，便于人工整理后回填题库 */
    fun export(context: Context, dest: File): Boolean = runCatching {
        dest.writeText(readAll(context).joinToString("\n"))
        true
    }.getOrDefault(false)

    fun clear(context: Context) {
        runCatching { File(context.filesDir, FILE_NAME).delete() }
    }

    private fun trimIfNeeded(file: File) {
        val lines = file.readLines()
        if (lines.size > MAX_LINES) {
            file.writeText(lines.takeLast(MAX_LINES).joinToString("\n"))
        }
    }
}
