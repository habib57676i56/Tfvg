package com.example.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "translation_history")
data class TranslationHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val sourceText: String,
    val translatedText: String,
    val sourceLanguageCode: String,
    val targetLanguageCode: String,
    val detectedLanguageName: String? = null,
    val toneId: String,
    val isFavorite: Boolean = false,
    val timestampMillis: Long = System.currentTimeMillis()
)
