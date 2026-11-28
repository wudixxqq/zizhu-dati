package com.local.quizassist

import com.local.quizassist.engine.FlowPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 翻页判定回归：同页 OCR 抖动不能误判为已翻页 */
class PageTurnedTest {

    @Test
    fun `不同题判定为已翻页`() {
        assertTrue(
            FlowPolicy.pageTurned(
                "15.创伤急救时,对失血伤员应该[]。",
                "16.按最新国际心肺复苏指南要求,胸外心脏按压"
            )
        )
    }

    @Test
    fun `同页OCR抖动判定为未翻页`() {
        // 真机实测：同一页两帧的差异（无关人/无美人、区内/区內、超过()/超过0）
        assertFalse(
            FlowPolicy.pageTurned(
                "30.异常工况现场处置时,同一装置区内超过()人或无关人员进入",
                "30.异常工況现场处置时,同一装置区內超过0人或无美人員进入"
            )
        )
    }

    @Test
    fun `新题干为空不算翻页`() {
        assertFalse(FlowPolicy.pageTurned("任意题干", ""))
        assertFalse(FlowPolicy.pageTurned("任意题干", "   "))
    }

    @Test
    fun `失败原因文案区分两种翻页失败`() {
        assertEquals(1, FlowPolicy.TURN_MAX_RETRY)
        val notFound = FlowPolicy.turnPauseReason(FlowPolicy.TurnOutcome.BUTTON_NOT_FOUND)
        assertTrue(notFound.contains("没有点击"))
        assertTrue(FlowPolicy.turnPauseReason(FlowPolicy.TurnOutcome.CLICKED_BUT_NOT_CHANGED).contains("已点"))
    }

    @Test
    fun `同句式相邻题-题号不同必须判定为已翻页`() {
        // 真机 q73→q74（2026-11-28 11:45）：两题干仅「特殊作业/变更」之别，
        // 相似度≈0.96 ≥ 0.90 → 旧逻辑误判「未翻页」→ 轮询15次全否 → 超时暂停。
        // 题号（73→74）是比句式相似度更强的翻页证据，应优先采信。
        assertTrue(
            FlowPolicy.pageTurned(
                "73.以下哪些关于特殊作业的条款，属于《化工和危险化学品生产经营企业重大生产安全事故隐患判定标准》中规定的重大生产安全事故隐患？",
                "74.以下哪些关于变更的条款，属于《化工和危险化学品生产经营企业重大生产安全事故隐患判定标准》中规定的重大生产安全事故隐患？"
            )
        )
    }

    @Test
    fun `同题号两帧不算翻页`() {
        // 数字相同 = 同一题（即使 OCR 读出了细微不同的正文）
        assertFalse(
            FlowPolicy.pageTurned(
                "74.以下哪些关于变更的条款，属于《化工和危险化学品…》",
                "74.以下哪些关于变更的条款，属于《化工和危险化学…》"
            )
        )
    }

    @Test
    fun `相似度阈值语义`() {
        assertEquals(0.90, FlowPolicy.SAME_PAGE_SIMILARITY, 1e-9)
    }
}
