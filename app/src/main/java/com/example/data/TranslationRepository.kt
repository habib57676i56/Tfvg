package com.example.data

import android.graphics.Bitmap
import com.example.ai.GeminiTranslatorService
import com.example.data.local.TranslationDao
import com.example.data.local.TranslationHistoryEntity
import com.example.data.local.TranslatorPreferences
import com.example.data.local.UserPreferencesRepository
import com.example.domain.ImageTranslationResult
import com.example.domain.SupportedLanguage
import com.example.domain.TranslationInsights
import com.example.domain.TranslationTone
import com.example.domain.VideoTranslationResult
import com.example.video.ExtractedMediaChunk
import kotlinx.coroutines.flow.Flow

class TranslationRepository(
    private val aiService: GeminiTranslatorService,
    private val dao: TranslationDao,
    private val preferencesRepository: UserPreferencesRepository
) {
    val allHistory: Flow<List<TranslationHistoryEntity>> = dao.observeAll()
    val favoriteHistory: Flow<List<TranslationHistoryEntity>> = dao.observeFavorites()
    val preferences: Flow<TranslatorPreferences> = preferencesRepository.preferences

    suspend fun streamTranslation(
        text: String,
        sourceLang: SupportedLanguage,
        targetLang: SupportedLanguage,
        tone: TranslationTone,
        onPartialUpdate: (String) -> Unit
    ): String = aiService.streamTranslation(
        text = text,
        sourceLang = sourceLang,
        targetLang = targetLang,
        tone = tone,
        onPartialUpdate = onPartialUpdate
    )

    suspend fun fetchInsights(
        sourceText: String,
        translatedText: String,
        targetLang: SupportedLanguage
    ): TranslationInsights = aiService.fetchInsights(
        sourceText = sourceText,
        translatedText = translatedText,
        targetLang = targetLang
    )

    suspend fun translateImage(
        bitmap: Bitmap,
        targetLang: SupportedLanguage,
        tone: TranslationTone
    ): ImageTranslationResult = aiService.translateImage(
        bitmap = bitmap,
        targetLang = targetLang,
        tone = tone
    )

    suspend fun translateVideoChunks(
        chunks: List<ExtractedMediaChunk>,
        targetLang: SupportedLanguage,
        tone: TranslationTone,
        onChunkProgress: (current: Int, total: Int) -> Unit
    ): VideoTranslationResult = aiService.translateVideoChunks(
        chunks = chunks,
        targetLang = targetLang,
        tone = tone,
        onChunkProgress = onChunkProgress
    )

    suspend fun saveHistory(entry: TranslationHistoryEntity): Long = dao.insert(entry)

    suspend fun setFavorite(id: Long, isFavorite: Boolean) = dao.setFavorite(id, isFavorite)

    suspend fun deleteHistoryItem(id: Long) = dao.deleteById(id)

    suspend fun clearNonFavorites() = dao.clearNonFavorites()

    suspend fun clearAllHistory() = dao.clearAll()

    suspend fun updateLanguages(sourceCode: String, targetCode: String) =
        preferencesRepository.updateLanguages(sourceCode, targetCode)

    suspend fun updateTone(toneId: String) = preferencesRepository.updateTone(toneId)

    suspend fun setAutoTranslateTyping(enabled: Boolean) =
        preferencesRepository.setAutoTranslateTyping(enabled)

    suspend fun setAutoSpeakConversation(enabled: Boolean) =
        preferencesRepository.setAutoSpeakConversation(enabled)
}
