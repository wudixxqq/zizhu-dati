package com.local.quizassist

import com.local.quizassist.core.TextNormalizer
import com.local.quizassist.core.model.QuestionType
import com.local.quizassist.data.import.BankTextExporter
import com.local.quizassist.data.import.BankTextParser
import com.local.quizassist.data.import.QuestionBankParser
import com.local.quizassist.data.xlsx.MiniXlsxReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** 明文题库格式（题干(答案) + 选项行）的解析与导出 */
class BankTextFormatTest {

    @Test
    fun `解析用户给出的样例`() {
        val text = """
            1.世界最高的山峰是(A)
            A.珠穆朗玛峰
            B.勃朗峰
            C.汉科乌马山峰
            D.腾格里峰
        """.trimIndent()
        val r = BankTextParser.parse(text)
        assertEquals(1, r.questions.size)
        val q = r.questions[0]
        assertEquals(QuestionType.SINGLE, q.type)
        assertEquals("世界最高的山峰是", q.stem)
        assertEquals(listOf("珠穆朗玛峰"), q.answerTexts)
        assertEquals(4, q.options.size)
        assertEquals("B", q.options[1].letter.toString())
    }

    @Test
    fun `多选题与判断题`() {
        val text = """
            1.以下哪些措施恰当(AB)
            A.立即涂抹药膏
            B.用无菌纱布包扎伤口

            2.骨折处固定要固定两端和上下两个关节。(对)
        """.trimIndent()
        val r = BankTextParser.parse(text)
        assertEquals(2, r.questions.size)
        assertEquals(QuestionType.MULTIPLE, r.questions[0].type)
        assertEquals(listOf("立即涂抹药膏", "用无菌纱布包扎伤口"), r.questions[0].answerTexts)
        assertEquals(QuestionType.JUDGE, r.questions[1].type)
        assertEquals(listOf("对"), r.questions[1].answerTexts)
    }

    @Test
    fun `缺答案标记的行被跳过并给出原因`() {
        val text = """
            1.没有答案标记的题干
            A.甲

            2.有答案标记的题干(A)
            A.甲
        """.trimIndent()
        val r = BankTextParser.parse(text)
        assertEquals(1, r.questions.size)
        assertEquals("有答案标记的题干", r.questions[0].stem)
        assertTrue(r.skipped.any { it.reason.contains("缺少答案标记") })
    }

    @Test
    fun `答案字母找不到对应选项时跳过`() {
        val r = BankTextParser.parse("1.题干(C)\nA.甲\nB.乙")
        assertTrue(r.questions.isEmpty())
        assertTrue(r.skipped.isNotEmpty())
    }

    @Test
    fun `全角括号与多余空格都能识别`() {
        val r = BankTextParser.parse("1.题干（ A ）\nA.甲")
        assertEquals(1, r.questions.size)
        assertEquals(listOf("甲"), r.questions[0].answerTexts)
    }

    /** 真实题库导出 → 重新解析，题数与答案文字必须一致（格式无损） */
    @Test
    fun `真实题库导出后可原样解析回来`() {
        val file = System.getProperty("quiz.bank")?.let { File(it) }?.takeIf { it.exists() }
        assumeTrue("题库不存在，跳过", file != null)
        val questions = MiniXlsxReader().read(file!!)
            .flatMap { QuestionBankParser.parse(it.name, it.rows).questions }
            .distinctBy { TextNormalizer.normalize(it.stem) }

        val text = BankTextExporter.export(questions)
        val parsed = BankTextParser.parse(text).questions
        assertEquals("题数应一致", questions.size, parsed.size)
        questions.zip(parsed).forEach { (a, b) ->
            assertEquals("题干应一致：${a.stem.take(20)}", TextNormalizer.normalize(a.stem), TextNormalizer.normalize(b.stem))
            assertEquals("答案应一致：${a.stem.take(16)}", a.answerTexts, b.answerTexts)
            assertEquals("题型应一致", a.type, b.type)
        }
    }

    /** 导出的文件放到 build/reports，供交付给用户 */
    @Test
    fun `导出明文题库文件`() {
        val file = System.getProperty("quiz.bank")?.let { File(it) }?.takeIf { it.exists() }
        assumeTrue("题库不存在，跳过", file != null)
        val questions = MiniXlsxReader().read(file!!)
            .flatMap { QuestionBankParser.parse(it.name, it.rows).questions }
            .distinctBy { TextNormalizer.normalize(it.stem) }
        val text = BankTextExporter.export(questions)
        val out = File("build/reports/bank_simple.txt")
        out.parentFile?.mkdirs()
        out.writeText(text, Charsets.UTF_8)
        println("已导出 ${questions.size} 题 → ${out.absolutePath}")
    }
}
