package com.local.quizassist

import com.local.quizassist.core.TextNormalizer
import com.local.quizassist.core.TraditionalSimplified
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 繁体→简体归一测试。
 * 背景：真机实测 ML Kit 输出繁简混排（「特种设設备全总监」「主要负責人」），
 * 题库是纯简体，不归一会因一字之差失配。
 */
class TraditionalSimplifiedTest {

    @Test
    fun `繁体字转换为基础简体`() {
        assertEquals("特种设备全总监", TraditionalSimplified.convert("特种設備全总监"))
        assertEquals("主要负责人", TraditionalSimplified.convert("主要負責人"))
        assertEquals("检查", TraditionalSimplified.convert("檢查"))
        assertEquals("设备", TraditionalSimplified.convert("設備"))
    }

    @Test
    fun `归一化后繁简题干可匹配`() {
        // 题库（简体）vs OCR（繁体混排）
        val bank = TextNormalizer.normalize("特种设备使用单位的主要负责人")
        val ocr = TextNormalizer.normalize("特种設備使用单位的主要負責人")
        assertEquals("繁简混排的题干应归一化到同一结果", bank, ocr)
    }

    @Test
    fun `归一化不影响简体原文`() {
        val s = "特种设备使用单位的主要负责人"
        assertEquals(TextNormalizer.normalize(s), TextNormalizer.normalize(TraditionalSimplified.convert(s)))
    }

    @Test
    fun `检测繁体字存在`() {
        assertTrue(TraditionalSimplified.hasTraditional("特种設備"))
        assertTrue(!TraditionalSimplified.hasTraditional("特种设备"))
    }
}
