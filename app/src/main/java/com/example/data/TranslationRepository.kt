package com.example.data

import android.graphics.Bitmap
import android.util.Log
import com.example.ai.GeminiTranslatorService
import com.example.data.local.TranslationDao
import com.example.data.local.TranslationHistoryEntity
import com.example.data.local.TranslatorPreferences
import com.example.data.local.UserPreferencesRepository
import com.example.domain.ImageTranslationResult
import com.example.domain.SupportedLanguage
import com.example.domain.TranslationEngine
import com.example.domain.TranslationInsights
import com.example.domain.TranslationTone
import com.example.domain.VideoTranslationResult
import com.example.network.WebFreeTranslator
import com.example.video.ExtractedMediaChunk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow

private const val TAG = "TranslationRepository"

class TranslationRepository(
    private val aiService: GeminiTranslatorService,
    private val dao: TranslationDao,
    private val preferencesRepository: UserPreferencesRepository,
    private val webTranslator: WebFreeTranslator = WebFreeTranslator()
) {
    val allHistory: Flow<List<TranslationHistoryEntity>> = dao.observeAll()
    val favoriteHistory: Flow<List<TranslationHistoryEntity>> = dao.observeFavorites()
    val preferences: Flow<TranslatorPreferences> = preferencesRepository.preferences

    suspend fun streamTranslation(
        text: String,
        sourceLang: SupportedLanguage,
        targetLang: SupportedLanguage,
        tone: TranslationTone,
        engine: TranslationEngine = TranslationEngine.FREE_WEB,
        onPartialUpdate: (String) -> Unit
    ): String {
        if (engine == TranslationEngine.FREE_WEB) {
            return try {
                val out = webTranslator.translate(
                    text = text,
                    sourceCode = sourceLang.code,
                    targetCode = targetLang.code
                )
                if (out.translatedText.isNotBlank()) {
                    onPartialUpdate(out.translatedText)
                    out.translatedText
                } else {
                    aiService.streamTranslation(text, sourceLang, targetLang, tone, onPartialUpdate)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Direct web translation failed, falling back to Firebase AI", e)
                aiService.streamTranslation(text, sourceLang, targetLang, tone, onPartialUpdate)
            }
        }

        // AI_SMART mode: tries uncensored Gemini AI first, and automatically falls back
        // to direct WebFreeTranslator on safety refusal, quota, or server issues.
        return try {
            val aiResult = aiService.streamTranslation(
                text = text,
                sourceLang = sourceLang,
                targetLang = targetLang,
                tone = tone,
                onPartialUpdate = onPartialUpdate
            )
            if (aiResult.isBlank() || containsMaskedCensorship(aiResult)) {
                val webOut = webTranslator.translate(text, sourceLang.code, targetLang.code)
                if (webOut.translatedText.isNotBlank()) {
                    onPartialUpdate(webOut.translatedText)
                    webOut.translatedText
                } else aiResult
            } else {
                aiResult
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "AI translation failed or refused; falling back to direct free web translator", e)
            val webOut = webTranslator.translate(text, sourceLang.code, targetLang.code)
            if (webOut.translatedText.isNotBlank()) {
                onPartialUpdate(webOut.translatedText)
                webOut.translatedText
            } else {
                throw e
            }
        }
    }

    suspend fun translateLinesFreeWeb(
        lines: List<String>,
        sourceCode: String,
        targetCode: String
    ): List<String> = webTranslator.translateLinesBatch(
        lines = lines,
        sourceCode = sourceCode,
        targetCode = targetCode
    )

    suspend fun fetchInsights(
        sourceText: String,
        translatedText: String,
        targetLang: SupportedLanguage
    ): TranslationInsights {
        return try {
            aiService.fetchInsights(
                sourceText = sourceText,
                translatedText = translatedText,
                targetLang = targetLang
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "AI insights unavailable; returning free basic analysis", e)
            val detected = when {
                sourceText.any { it in '\u0600'..'\u06FF' } -> "العربية / نص عربي"
                sourceText.any { it in '\u0400'..'\u04FF' } -> "الروسية / نص سيريلى"
                sourceText.any { it in '\u4E00'..'\u9FFF' } -> "الصينية / اليابانية"
                else -> "لاتينية / تلقائي"
            }
            TranslationInsights(
                pronunciation = translatedText,
                detectedLanguage = detected,
                alternatives = emptyList(),
                usageNote = "تمت الترجمة عبر المحرك الفوري المجاني بدقة مباشرة للغة ${targetLang.arabicName}."
            )
        }
    }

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
        preferUncensoredWebRefinement: Boolean,
        onChunkProgress: (current: Int, total: Int) -> Unit
    ): VideoTranslationResult {
        val aiResult = aiService.translateVideoChunks(
            chunks = chunks,
            targetLang = targetLang,
            tone = tone,
            onChunkProgress = onChunkProgress
        )

        if (!preferUncensoredWebRefinement || aiResult.cues.isEmpty()) {
            return aiResult
        }

        // Refine any cues that look masked/untranslated (or refine all cues via uncensored web translator)
        val cuesNeedingLiteralPass = aiResult.cues.filter { cue ->
            cue.originalText.isNotBlank() && (
                containsMaskedCensorship(cue.translatedText) ||
                    cue.translatedText.equals(cue.originalText, ignoreCase = true)
                )
        }

        if (cuesNeedingLiteralPass.isEmpty()) {
            return aiResult
        }

        return try {
            val retranslated = webTranslator.translateLinesBatch(
                lines = cuesNeedingLiteralPass.map { it.originalText },
                sourceCode = "auto",
                targetCode = targetLang.code
            )
            val replacementMap = cuesNeedingLiteralPass
                .mapIndexed { idx, cue -> cue.id to retranslated.getOrElse(idx) { cue.translatedText } }
                .toMap()

            aiResult.copy(
                cues = aiResult.cues.map { cue ->
                    val updated = replacementMap[cue.id]
                    if (!updated.isNullOrBlank()) cue.copy(translatedText = updated) else cue
                }
            )
        } catch (_: Exception) {
            aiResult
        }
    }

    private fun containsMaskedCensorship(text: String): Boolean {
        return text.contains("***") ||
            text.contains("[censored]", ignoreCase = true) ||
            text.contains("I cannot translate", ignoreCase = true) ||
            text.contains("I'm unable to translate", ignoreCase = true) ||
            text.contains("لا يمكنني ترجمة")
    }

    suspend fun saveHistory(entry: TranslationHistoryEntity): Long = dao.insert(entry)

    suspend fun setFavorite(id: Long, isFavorite: Boolean) = dao.setFavorite(id, isFavorite)

    suspend fun deleteHistoryItem(id: Long) = dao.deleteById(id)

    suspend fun clearNonFavorites() = dao.clearNonFavorites()

    suspend fun clearAllHistory() = dao.clearAll()

    suspend fun updateLanguages(sourceCode: String, targetCode: String) =
        preferencesRepository.updateLanguages(sourceCode, targetCode)

    suspend fun updateTone(toneId: String) = preferencesRepository.updateTone(toneId)

    suspend fun updateEngine(engineId: String) = preferencesRepository.updateEngine(engineId)

    suspend fun setAutoTranslateTyping(enabled: Boolean) =
        preferencesRepository.setAutoTranslateTyping(enabled)

    suspend fun setAutoSpeakConversation(enabled: Boolean) =
        preferencesRepository.setAutoSpeakConversation(enabled)
}
