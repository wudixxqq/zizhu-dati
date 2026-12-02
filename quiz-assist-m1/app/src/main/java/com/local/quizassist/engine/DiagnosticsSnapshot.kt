package com.local.quizassist.engine

import com.local.quizassist.engine.model.ScreenSnapshot
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 最近一次成功采集的题目快照摘要（升级计划 P3，诊断报告第 11 节数据源）。
 *
 * 背景：识别类故障（漏行/并框/冲突）的根因判定需要「报告生成时刻屏幕上的题目
 * 被解析成了什么」——此前只能靠 RunLog 环形日志里的决策行反推，且早期记录会被裁剪。
 *
 * 线程模型：主循环协程写、报告导出（主线程）读；全部 @Volatile 字符串快照，
 * 单字段可能新旧交替但无撕裂，报告用途可接受。
 */
object DiagnosticsSnapshot {

    @Volatile var updatedAt = ""
        private set
    @Volatile var source = ""
        private set
    @Volatile var stem = ""
        private set
    @Volatile var type = ""
        private set
    @Volatile var optionsSummary = ""
        private set
    @Volatile var nextButton = ""
        private set

    /** 每轮采集成功后调用（QuizFlowController） */
    fun update(snap: ScreenSnapshot, source: String) {
        updatedAt = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        this.source = source
        stem = snap.stem.take(60)
        type = snap.type.name
        optionsSummary = snap.options.joinToString(" | ") {
            "${it.label ?: "?"}「${it.text.take(10)}」@(${it.center?.x ?: -1},${it.center?.y ?: -1})"
        }.take(300)
        nextButton = snap.nextButtonCenter?.let { "(${it.x},${it.y})" } ?: "<未识别>"
    }

    /** 仅供单测隔离 */
    fun reset() {
        updatedAt = ""; source = ""; stem = ""; type = ""; optionsSummary = ""; nextButton = ""
    }
}
