package com.local.quizassist.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.local.quizassist.core.TextNormalizer
import com.local.quizassist.core.model.BankOption
import com.local.quizassist.core.model.Question
import com.local.quizassist.core.model.QuestionType

/**
 * 选项/答案文字的持久化编解码：行\t列 分隔。
 * 数据源是 xlsx 单元格与题库文本，不含换行/制表符；
 * 编码前仍做防御性替换，避免脏数据破坏行结构。
 */
object OptionCodec {

    private fun sanitize(s: String) = s.replace("\t", " ").replace("\n", " ")

    fun encodeOptions(options: List<BankOption>): String =
        options.joinToString("\n") { o ->
            "${o.letter?.toString() ?: ""}\t${sanitize(o.text)}"
        }

    fun decodeOptions(raw: String): List<BankOption> =
        raw.split('\n').filter { it.isNotEmpty() }.map { line ->
            val i = line.indexOf('\t')
            if (i < 0) BankOption(null, line)
            else BankOption(
                letter = line.substring(0, i).firstOrNull(),
                text = line.substring(i + 1)
            )
        }

    fun encodeTexts(texts: List<String>): String =
        texts.joinToString("\n") { sanitize(it) }

    fun decodeTexts(raw: String): List<String> =
        raw.split('\n').filter { it.isNotEmpty() }
}

@Entity(tableName = "questions")
data class QuestionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val type: QuestionType,
    val stem: String,
    val normalizedStem: String,
    val optionsJson: String,
    val answer: String,
    val answerTextsJson: String,
    val sourceSheet: String
) {
    fun toQuestion(): Question = Question(
        type = type,
        stem = stem,
        options = OptionCodec.decodeOptions(optionsJson),
        answer = answer,
        answerTexts = OptionCodec.decodeTexts(answerTextsJson)
    )

    companion object {
        fun fromQuestion(q: Question, sourceSheet: String) = QuestionEntity(
            type = q.type,
            stem = q.stem,
            normalizedStem = TextNormalizer.normalize(q.stem),
            optionsJson = OptionCodec.encodeOptions(q.options),
            answer = q.answer,
            answerTextsJson = OptionCodec.encodeTexts(q.answerTexts),
            sourceSheet = sourceSheet
        )
    }
}
