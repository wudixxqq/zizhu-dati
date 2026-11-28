package com.local.quizassist

import com.local.quizassist.engine.FlowPolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 翻页判定回归——同模板仅题号不同的相邻题（真机 q33→q34，2026-11-28 14:03:34~14:04:01）。
 *
 * 根因：TextNormalizer.normalize 会剥掉「数字+分隔符」题号前缀，
 * 而「構成（）級重大危険源…」模板族相邻两题剥号后正文**逐字相同** →
 * pageTurned 的 `a == b` 提前 return false，题号证据检查根本没执行 →
 * 轮询 15 次全部误判「未变化」（屏幕与 OCR 数据明明已是新题 34）。
 * 修复：题号证据前置到 a==b 之前。
 */
class PageTurnedSameTemplateTest {

    private val body = "构成（）级重大危险源危险化学品罐区各储罐进、出液相物料管道未实现紧急切断功能或功能失效，属于《化工和危险化学品生产经营企业重大生产安全事故隐患判定准则》中规定的重大事故隐患判定情形"

    @Test
    fun `同模板仅题号不同-必须判已翻页`() {
        assertTrue(
            "剥号后正文全同、题号 33→34，必须以题号为准判翻页",
            FlowPolicy.pageTurned("33.$body", "34.$body")
        )
    }

    @Test
    fun `同模板同题号两帧仍判同页`() {
        // OCR 抖动不改题号 → 保守判未翻页（防连跳语义不变）
        assertFalse(FlowPolicy.pageTurned("33.$body", "33.$body"))
        assertFalse(FlowPolicy.pageTurned("33.$body", "33." + body.replace("罐区", "罐区区")))
    }

    @Test
    fun `无题号退回相似度通道不受影响`() {
        assertFalse(FlowPolicy.pageTurned(body, body))
        assertTrue(
            FlowPolicy.pageTurned(body, "心肺复苏的按压部位是胸骨中下三分之一")
        )
    }

    @Test
    fun `新题干为空不算翻页`() {
        assertFalse(FlowPolicy.pageTurned("33.$body", ""))
        assertFalse(FlowPolicy.pageTurned("33.$body", "   "))
    }
}
