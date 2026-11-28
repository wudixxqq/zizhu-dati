package com.local.quizassist

import com.local.quizassist.core.TextNormalizer
import com.local.quizassist.core.Similarity
import org.junit.Assert.assertEquals
import org.junit.Test

class CoreTextTest {

    @Test
    fun `去题号与占位符`() {
        assertEquals(
            "在心肺复苏急救中推荐的每次吹气时间为",
            TextNormalizer.normalize("1.在心肺复苏急救中推荐的每次吹气时间为[  ]。（）")
        )
        assertEquals(
            "在处理烧伤患者时以下哪些措施恰当的有",
            TextNormalizer.normalize("12、在处理烧伤患者时，以下哪些措施恰当的有(   )")
        )
    }

    @Test
    fun `全角转半角并去标点`() {
        assertEquals("a小于1秒", TextNormalizer.normalize("Ａ．小于１秒"))
        assertEquals("12秒", TextNormalizer.normalize("1-2秒"))
        assertEquals("100120次分", TextNormalizer.normalize("100—120次/分"))
    }

    @Test
    fun `OCR题干与题库题干归一化一致`() {
        // 截图题干 vs 题库题干写法差异（空格、占位符、题号）应归一化为同一串
        val ocr = "1.在心肺复苏急救中推荐的每次吹气时间为 [  ] 。 （ ）"
        val bank = "在心肺复苏急救中推荐的每次吹气时间为[ ]。"
        assertEquals(TextNormalizer.normalize(bank), TextNormalizer.normalize(ocr))
    }

    @Test
    fun `LCS比率`() {
        assertEquals(1.0, Similarity.lcsRatio("abcd", "abcd"), 1e-9)
        assertEquals(0.75, Similarity.lcsRatio("abcd", "abxd"), 1e-9)
        assertEquals(0.0, Similarity.lcsRatio("abc", ""), 1e-9)
        assertEquals(1.0, Similarity.lcsRatio("", ""), 1e-9)
    }
}
