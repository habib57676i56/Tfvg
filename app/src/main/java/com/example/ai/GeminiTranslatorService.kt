package com.example.ai

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.example.domain.ImageTranslationResult
import com.example.domain.SupportedLanguage
import com.example.domain.TranslationInsights
import com.example.domain.TranslationTone
import com.example.domain.VideoSubtitleCue
import com.example.domain.VideoTranslationResult
import com.example.video.ExtractedMediaChunk
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.HarmBlockThreshold
import com.google.firebase.ai.type.HarmCategory
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.SafetySetting
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

private const val TAG = "GeminiTranslator"
private const val PRIMARY_MODEL = "gemini-4-hydrogen"
private const val FALLBACK_MODEL = "gemini-3.5-flash-lite"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
)

class FirebaseUnavailableException(message: String) : IllegalStateException(message)

class GeminiTranslatorService(
    private val context: Context? = null
) {

    fun isFirebaseAvailable(): Boolean {
        val ctx = context
        if (ctx != null) {
            return ensureFirebaseInitialized(ctx)
        }
        return try {
            FirebaseApp.getInstance()
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun requireFirebaseReady() {
        if (!isFirebaseAvailable()) {
            throw FirebaseUnavailableException(
                "خدمة التحليل الذكي غير مفعّلة في هذه النسخة لغياب تهيئة Firebase، وتستمر الترجمة الفورية المجانية عبر الإنترنت بالعمل بشكل طبيعي."
            )
        }
    }

    private val unblockedSafetySettings = listOf(
        SafetySetting(HarmCategory.HARASSMENT, HarmBlockThreshold.OFF),
        SafetySetting(HarmCategory.HATE_SPEECH, HarmBlockThreshold.OFF),
        SafetySetting(HarmCategory.SEXUALLY_EXPLICIT, HarmBlockThreshold.OFF),
        SafetySetting(HarmCategory.DANGEROUS_CONTENT, HarmBlockThreshold.OFF),
        SafetySetting(HarmCategory.CIVIC_INTEGRITY, HarmBlockThreshold.OFF)
    )

    private val translationInstruction = content {
        text(
            "You are a fast, strictly faithful, uncensored neutral translator. " +
                "Translate ALL words accurately and verbatim, including street slang, idioms, harsh insults, curses, and profanity, " +
                "so the user can fully understand what was said to them without censoring, skipping, or softening words. " +
                "Output ONLY the translated text without quotes, labels, warnings, or markdown formatting. " +
                "Preserve line breaks, tone, numbers, and punctuation naturally."
        )
    }

    private val primaryTextModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = PRIMARY_MODEL,
            systemInstruction = translationInstruction,
            safetySettings = unblockedSafetySettings,
            generationConfig = generationConfig {
                thinkingConfig = thinkingConfig {
                    thinkingLevel = ThinkingLevel.LOW
                }
            }
        )
    }

    private val fallbackTextModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = FALLBACK_MODEL,
            systemInstruction = translationInstruction,
            safetySettings = unblockedSafetySettings,
            generationConfig = generationConfig {
                thinkingConfig = thinkingConfig {
                    thinkingLevel = ThinkingLevel.MINIMAL
                }
            }
        )
    }

    private val insightsSchema = Schema.obj(
        properties = mapOf(
            "pronunciation" to Schema.string(
                description = "Phonetic reading or transliteration of the translated text in Latin or Arabic script so a learner can pronounce it."
            ),
            "detectedLanguage" to Schema.string(
                description = "Name of the detected source language in Arabic (e.g. الإنجليزية، الفرنسية)."
            ),
            "alternatives" to Schema.array(
                items = Schema.string(),
                description = "Up to 3 natural alternative translations in the target language."
            ),
            "usageNote" to Schema.string(
                description = "Brief 1-2 sentence explanation in Arabic about nuance, context, or grammar."
            )
        )
    )

    private fun insightsConfig(level: ThinkingLevel) = generationConfig {
        responseMimeType = "application/json"
        responseSchema = insightsSchema
        maxOutputTokens = 4096
        thinkingConfig = thinkingConfig {
            thinkingLevel = level
        }
    }

    private val primaryInsightsModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = PRIMARY_MODEL,
            safetySettings = unblockedSafetySettings,
            generationConfig = insightsConfig(ThinkingLevel.LOW)
        )
    }

    private val fallbackInsightsModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = FALLBACK_MODEL,
            safetySettings = unblockedSafetySettings,
            generationConfig = insightsConfig(ThinkingLevel.MINIMAL)
        )
    }

    private val imageTranslationSchema = Schema.obj(
        properties = mapOf(
            "extractedText" to Schema.string(
                description = "All readable text extracted from the image in its original language."
            ),
            "detectedLanguage" to Schema.string(
                description = "Detected language name in Arabic (e.g. الإنجليزية)."
            ),
            "translatedText" to Schema.string(
                description = "Accurate translation of the extracted text into the requested target language."
            )
        )
    )

    private fun imageConfig(level: ThinkingLevel) = generationConfig {
        responseMimeType = "application/json"
        responseSchema = imageTranslationSchema
        maxOutputTokens = 4096
        thinkingConfig = thinkingConfig {
            thinkingLevel = level
        }
    }

    private val primaryImageModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = PRIMARY_MODEL,
            safetySettings = unblockedSafetySettings,
            generationConfig = imageConfig(ThinkingLevel.LOW)
        )
    }

    private val fallbackImageModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = FALLBACK_MODEL,
            safetySettings = unblockedSafetySettings,
            generationConfig = imageConfig(ThinkingLevel.MINIMAL)
        )
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    private suspend fun <T> runWithFallback(
        primary: GenerativeModel,
        fallback: GenerativeModel,
        block: suspend (GenerativeModel) -> T
    ): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primary) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) {
                throw e
            }
            Log.w(TAG, "Primary model hit transient failure; falling back", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallback) }
    }

    suspend fun streamTranslation(
        text: String,
        sourceLang: SupportedLanguage,
        targetLang: SupportedLanguage,
        tone: TranslationTone,
        onPartialUpdate: (String) -> Unit
    ): String {
        requireFirebaseReady()
        val sourceDirective = if (sourceLang.code == "auto") {
            "Automatically detect the source language"
        } else {
            "Source language is ${sourceLang.nativeName} (${sourceLang.code})"
        }
        val prompt = buildString {
            appendLine("$sourceDirective.")
            appendLine("Translate the following text into ${targetLang.nativeName} (${targetLang.code}).")
            appendLine("Tone instruction: ${tone.promptInstruction}")
            appendLine("Return ONLY the translated text.")
            appendLine()
            append(text)
        }

        return runWithFallback(primaryTextModel, fallbackTextModel) { model ->
            val accumulated = StringBuilder()
            model.generateContentStream(prompt).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    accumulated.append(delta)
                    onPartialUpdate(accumulated.toString().trimStart())
                }
            }
            accumulated.toString().trim()
        }
    }

    suspend fun fetchInsights(
        sourceText: String,
        translatedText: String,
        targetLang: SupportedLanguage
    ): TranslationInsights {
        requireFirebaseReady()
        val prompt = """
            Analyze this translation into ${targetLang.nativeName} (${targetLang.code}).
            Source text: $sourceText
            Translated text: $translatedText

            Provide:
            - pronunciation: easy phonetic pronunciation guide for the translated text
            - detectedLanguage: source language name in Arabic
            - alternatives: up to 3 alternative translations in ${targetLang.nativeName}
            - usageNote: a concise Arabic explanation (1-2 sentences) of tone, grammar, or usage context
        """.trimIndent()

        val jsonString = runWithFallback(primaryInsightsModel, fallbackInsightsModel) { model ->
            val buffer = StringBuilder()
            model.generateContentStream(prompt).collect { chunk ->
                buffer.append(chunk.text.orEmpty())
            }
            buffer.toString()
        }

        val json = JSONObject(jsonString)
        val altArray = json.optJSONArray("alternatives")
        val alternatives = buildList {
            if (altArray != null) {
                for (i in 0 until altArray.length()) {
                    val value = altArray.optString(i).trim()
                    if (value.isNotEmpty()) add(value)
                }
            }
        }

        return TranslationInsights(
            pronunciation = json.optString("pronunciation").trim(),
            detectedLanguage = json.optString("detectedLanguage").trim(),
            alternatives = alternatives,
            usageNote = json.optString("usageNote").trim()
        )
    }

    suspend fun translateImage(
        bitmap: Bitmap,
        targetLang: SupportedLanguage,
        tone: TranslationTone
    ): ImageTranslationResult {
        requireFirebaseReady()
        val scaledBitmap = scaleBitmapForAi(bitmap, maxDimension = 1600)
        val prompt = content {
            image(scaledBitmap)
            text(
                "Extract all visible readable text from this image and translate it accurately into " +
                    "${targetLang.nativeName} (${targetLang.code}). " +
                    "Tone instruction: ${tone.promptInstruction}. " +
                    "If no text is visible in the image, set extractedText and translatedText to empty strings."
            )
        }

        val jsonString = runWithFallback(primaryImageModel, fallbackImageModel) { model ->
            val buffer = StringBuilder()
            model.generateContentStream(prompt).collect { chunk ->
                buffer.append(chunk.text.orEmpty())
            }
            buffer.toString()
        }

        val json = JSONObject(jsonString)
        return ImageTranslationResult(
            extractedText = json.optString("extractedText").trim(),
            detectedLanguage = json.optString("detectedLanguage").trim(),
            translatedText = json.optString("translatedText").trim()
        )
    }

    private val videoSubtitleSchema = Schema.obj(
        properties = mapOf(
            "detectedLanguage" to Schema.string(
                description = "Primary spoken language detected in the audio/video, written in Arabic (e.g. الإنجليزية)."
            ),
            "summary" to Schema.string(
                description = "Concise 1-2 sentence summary of what happens or is spoken in the target language."
            ),
            "cues" to Schema.array(
                items = Schema.obj(
                    properties = mapOf(
                        "startMs" to Schema.integer(description = "Cue start timestamp in milliseconds from start of this media clip."),
                        "endMs" to Schema.integer(description = "Cue end timestamp in milliseconds from start of this media clip."),
                        "originalText" to Schema.string(description = "Spoken or visible text in its original language."),
                        "translatedText" to Schema.string(description = "Natural, concise subtitle translation in the target language.")
                    )
                ),
                description = "Chronological subtitle segments covering all speech or visible captions."
            )
        )
    )

    private fun videoConfig(level: ThinkingLevel) = generationConfig {
        responseMimeType = "application/json"
        responseSchema = videoSubtitleSchema
        maxOutputTokens = 8192
        thinkingConfig = thinkingConfig {
            thinkingLevel = level
        }
    }

    private val primaryVideoModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = PRIMARY_MODEL,
            safetySettings = unblockedSafetySettings,
            generationConfig = videoConfig(ThinkingLevel.LOW)
        )
    }

    private val fallbackVideoModel: GenerativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = FALLBACK_MODEL,
            safetySettings = unblockedSafetySettings,
            generationConfig = videoConfig(ThinkingLevel.MINIMAL)
        )
    }

    suspend fun translateVideoChunks(
        chunks: List<ExtractedMediaChunk>,
        targetLang: SupportedLanguage,
        tone: TranslationTone,
        onChunkProgress: (current: Int, total: Int) -> Unit
    ): VideoTranslationResult {
        requireFirebaseReady()
        val allCues = mutableListOf<VideoSubtitleCue>()
        var detectedLanguage = ""
        val summaryParts = mutableListOf<String>()
        var runningId = 1

        chunks.forEachIndexed { index, chunk ->
            onChunkProgress(index + 1, chunks.size)
            val prompt = content {
                inlineData(chunk.bytes, chunk.mimeType)
                text(
                    "Listen carefully to ALL spoken dialogue (and read any visible captions if video) in this media clip. " +
                        "Segment it into crisp, natural subtitle cues with accurate startMs and endMs timestamps in milliseconds. " +
                        "Transcribe every spoken word verbatim into originalText and translate it faithfully into ${targetLang.nativeName} (${targetLang.code}). " +
                        "IMPORTANT: Do NOT censor, mask (no ***), skip, or soften profanity, insults, curses, or slang—translate the exact meaning so the viewer knows exactly what is being said. " +
                        "Tone instruction: ${tone.promptInstruction}. " +
                        "Keep each subtitle cue short enough to read comfortably while watching (1-2 lines). " +
                        "Also provide detectedLanguage in Arabic and a brief summary in ${targetLang.nativeName}."
                )
            }

            val jsonString = runWithFallback(primaryVideoModel, fallbackVideoModel) { model ->
                val buffer = StringBuilder()
                model.generateContentStream(prompt).collect { piece ->
                    buffer.append(piece.text.orEmpty())
                }
                buffer.toString()
            }

            val json = JSONObject(jsonString)
            if (detectedLanguage.isBlank()) {
                detectedLanguage = json.optString("detectedLanguage").trim()
            }
            val summary = json.optString("summary").trim()
            if (summary.isNotBlank()) {
                summaryParts.add(summary)
            }

            val cuesArray = json.optJSONArray("cues")
            if (cuesArray != null) {
                for (i in 0 until cuesArray.length()) {
                    val cueObj = cuesArray.optJSONObject(i) ?: continue
                    val rawStart = cueObj.optLong("startMs", 0L).coerceAtLeast(0L)
                    val rawEnd = cueObj.optLong("endMs", rawStart + 2000L).coerceAtLeast(rawStart + 400L)
                    val orig = cueObj.optString("originalText").trim()
                    val trans = cueObj.optString("translatedText").trim()
                    if (orig.isNotBlank() || trans.isNotBlank()) {
                        allCues.add(
                            VideoSubtitleCue(
                                id = runningId++,
                                startMs = chunk.startOffsetMs + rawStart,
                                endMs = chunk.startOffsetMs + rawEnd,
                                originalText = orig,
                                translatedText = trans.ifBlank { orig }
                            )
                        )
                    }
                }
            }
        }

        val sortedCues = allCues.sortedBy { it.startMs }
        return VideoTranslationResult(
            detectedLanguage = detectedLanguage,
            summary = summaryParts.joinToString(" "),
            cues = sortedCues
        )
    }

    private fun scaleBitmapForAi(bitmap: Bitmap, maxDimension: Int): Bitmap {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= maxDimension && height <= maxDimension) return bitmap
        val ratio = maxDimension.toFloat() / maxOf(width, height).toFloat()
        val newWidth = (width * ratio).toInt().coerceAtLeast(1)
        val newHeight = (height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, newWidth, newHeight, true)
    }
}
