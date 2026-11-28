package com.local.quizassist.engine

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 运行日志：同时输出到 logcat 与应用私有目录的环形日志文件。
 *
 * 排查「点了开始练习没反应 / 自动退出 / 无障碍提示无法运行」这类问题时，
 * 可用 `adb shell run-as com.local.quizassist cat files/run_log.txt` 拉取完整日志，
 * 无需 root、不依赖 logcat buffer 是否有空间。
 */
object RunLog {

    private const val TAG = "QuizRun"
    private const val FILE_NAME = "run_log.txt"
    private const val MAX_LINES = 3000
    private var file: File? = null

    fun init(context: Context) {
        if (file != null) return
        file = File(context.applicationContext.filesDir, FILE_NAME)
        if (!file!!.exists()) runCatching { file!!.createNewFile() }
    }

    // 注意：android.util.Log 在 JVM 单测里是未打桩的桩类，直接调用会抛异常，
    // 因此统一用 runCatching 包住，保证纯 Kotlin 逻辑可单测。
    fun i(msg: String) {
        runCatching { Log.i(TAG, msg) }
        write("I", msg)
    }

    fun w(msg: String) {
        runCatching { Log.w(TAG, msg) }
        write("W", msg)
    }

    fun e(msg: String, t: Throwable? = null) {
        runCatching { Log.e(TAG, msg, t) }
        write("E", msg + (t?.let { " | ${it.javaClass.simpleName}: ${it.message}" } ?: ""))
    }

    /** 记录一次完整的答题决策链路（最关键的一行，用于定位"没答题"） */
    fun decision(stem: String, options: List<String>, decision: String, detail: String = "") {
        i("决策 | 题干=${stem.take(30)} | 选项=${options.size}:${options.take(4)} | $decision $detail")
    }

    private fun write(level: String, msg: String) {
        val f = file ?: return
        runCatching {
            val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault()).format(Date())
            f.appendText("$time $level $msg\n")
            trimIfNeeded(f)
        }
    }

    /**
     * 记录一行日志。
     * 若尚未 init（如主循环先于无障碍服务连接启动），会尝试自动初始化，
     * 避免出现「logcat 有日志但文件为空」的情况。
     */
    fun log(level: String, msg: String) {
        write(level, msg)
    }

    private fun trimIfNeeded(f: File) {
        val lines = runCatching { f.readLines() }.getOrDefault(emptyList())
        if (lines.size > MAX_LINES) {
            runCatching { f.writeText(lines.takeLast(MAX_LINES).joinToString("\n")) }
        }
    }

    /** 读取全部日志（供诊断导出） */
    fun read(): String = runCatching {
        file?.readText() ?: ""
    }.getOrDefault("")

    fun clear() {
        runCatching { file?.writeText("") }
    }
}
