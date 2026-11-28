package com.local.quizassist.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import com.local.quizassist.core.model.QuestionType

class Converters {
    @TypeConverter fun fromType(t: QuestionType): String = t.name
    @TypeConverter fun toType(s: String): QuestionType = QuestionType.valueOf(s)
}

@Database(entities = [QuestionEntity::class], version = 1, exportSchema = false)
@TypeConverters(Converters::class)
abstract class QuestionBankDatabase : RoomDatabase() {

    abstract fun questionDao(): QuestionDao

    companion object {
        @Volatile
        private var instance: QuestionBankDatabase? = null

        fun get(context: Context): QuestionBankDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    QuestionBankDatabase::class.java,
                    "question_bank.db"
                ).build().also { instance = it }
            }
    }
}
