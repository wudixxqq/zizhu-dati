package com.local.quizassist.engine

import java.util.concurrent.atomic.AtomicInteger

/**
 * 防御与救援通道触发计数器（升级计划 P2，诊断报告第 10 节数据源）。
 *
 * 背景：并框/漏行/冲突/自愈等通道的触发情况原先只散落在 RunLog 环形日志里，
 * 3000 行裁剪会淘汰早期记录，且无法直接量化「救援成功率」。本对象在各通道
 * **既有日志行的同一触发点**旁计数，行为判定零改动（只加计数，不加/减分支）。
 *
 * 线程安全：全部 AtomicInteger；主循环（协程）写、报告导出（主线程）读。
 * 生命周期：进程启动起累计；[reset] 仅供单测隔离使用。
 */
object DefenseCounters {

    /** OCR 兜底成功次数（节点路径失败/退化后走 OCR 出快照） */
    val ocrFallback = AtomicInteger()

    /** ROI 放大档补齐/恢复选项次数（q7/q41/q63 型坏帧救援成功） */
    val roiRestored = AtomicInteger()

    /** 投影行带兜底恢复次数（q41 整行丢框型救援成功） */
    val rowBandRestored = AtomicInteger()

    /** 区域底带补识别恢复翻页坐标次数（q5 型按钮贴边漏检救援） */
    val navBandRestored = AtomicInteger()

    /** 并框防御触发（暂停报人工） */
    val mergedBoxPause = AtomicInteger()

    /** 包含窃取防御触发（暂停报人工） */
    val stolenPause = AtomicInteger()

    /** 冲突暂停（一对一分配无法消解） */
    val conflictPause = AtomicInteger()

    /** 渲染自愈重采启动·缺字类（屏幕未找到答案文字/题干命中） */
    val missRetryChar = AtomicInteger()

    /** 渲染自愈重采启动·冲突类（答案文字命中多个屏幕选项） */
    val missRetryConflict = AtomicInteger()

    /** 渲染自愈重采成功解开（判定变化，按新帧处理） */
    val missResolved = AtomicInteger()

    /** 消歧通道：答案共识 */
    val disambigConsensus = AtomicInteger()

    /** 消歧通道：命中数唯一 */
    val disambigHits = AtomicInteger()

    /** 消歧通道：题干得分差 */
    val disambigScore = AtomicInteger()

    /** 优化项4：精确通道命中同形多题（进入消歧三通道） */
    val exactSameShape = AtomicInteger()

    /** 优化项5：closeRace 数字/否定词关键信号消歧采纳 */
    val disambigKeySignal = AtomicInteger()

    /** 优化项3：题干零命中时选项反查救援成功 */
    val rescueZeroHit = AtomicInteger()

    /** 优化项6：选项单字容错（编辑距离≤1 唯一命中）采纳次数 */
    val optionEditRescue = AtomicInteger()

    /** ocr_v1.0 项3：Skip 半帧自愈重采启动 */
    val skipRetry = AtomicInteger()

    /** ocr_v1.0 项3：Skip 半帧自愈重采后判定变化（解开） */
    val skipResolved = AtomicInteger()

    /** 报告导出用：键 → 计数（顺序即报告输出顺序） */
    fun snapshot(): List<Pair<String, Int>> = listOf(
        "OCR兜底成功" to ocrFallback.get(),
        "ROI放大档恢复" to roiRestored.get(),
        "投影行带兜底恢复" to rowBandRestored.get(),
        "底带补识别恢复翻页" to navBandRestored.get(),
        "并框防御触发" to mergedBoxPause.get(),
        "包含窃取防御触发" to stolenPause.get(),
        "冲突暂停(重采后仍冲突)" to conflictPause.get(),
        "自愈重采启动·缺字类" to missRetryChar.get(),
        "自愈重采启动·冲突类" to missRetryConflict.get(),
        "自愈重采成功解开" to missResolved.get(),
        "消歧·答案共识" to disambigConsensus.get(),
        "消歧·命中数唯一" to disambigHits.get(),
        "消歧·题干得分差" to disambigScore.get(),
        "同形题精确命中进消歧" to exactSameShape.get(),
        "消歧·数字/否定词信号" to disambigKeySignal.get(),
        "零命中选项反查救援" to rescueZeroHit.get(),
        "选项单字容错命中" to optionEditRescue.get(),
        "Skip半帧自愈启动" to skipRetry.get(),
        "Skip半帧自愈解开" to skipResolved.get()
    )

    /** 仅供单测：全量清零 */
    fun reset() {
        listOf(
            ocrFallback, roiRestored, rowBandRestored, navBandRestored,
            mergedBoxPause, stolenPause, conflictPause,
            missRetryChar, missRetryConflict, missResolved,
            disambigConsensus, disambigHits, disambigScore,
            exactSameShape, disambigKeySignal, rescueZeroHit, optionEditRescue,
            skipRetry, skipResolved
        ).forEach { it.set(0) }
    }
}
