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
    fun `相似度阈值语义`() {
        assertEquals(0.90, FlowPolicy.SAME_PAGE_SIMILARITY, 1e-9)
    }
}
