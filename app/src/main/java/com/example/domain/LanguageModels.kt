package com.example.domain

data class SupportedLanguage(
    val code: String,
    val bcp47: String,
    val arabicName: String,
    val nativeName: String,
    val isRtl: Boolean = false
)

enum class TranslationTone(
    val id: String,
    val arabicLabel: String,
    val promptInstruction: String
) {
    NATURAL(
        id = "natural",
        arabicLabel = "طبيعي",
        promptInstruction = "Use natural, idiomatic, everyday phrasing that sounds native."
    ),
    FORMAL(
        id = "formal",
        arabicLabel = "رسمي",
        promptInstruction = "Use polite, formal, and professional register suitable for official communication."
    ),
    CASUAL(
        id = "casual",
        arabicLabel = "ودّي",
        promptInstruction = "Use warm, friendly, conversational phrasing."
    ),
    CONCISE(
        id = "concise",
        arabicLabel = "مختصر",
        promptInstruction = "Use crisp, direct, and concise wording without unnecessary filler."
    );

    companion object {
        fun fromId(id: String): TranslationTone =
            entries.firstOrNull { it.id == id } ?: NATURAL
    }
}

data class TranslationInsights(
    val pronunciation: String,
    val detectedLanguage: String,
    val alternatives: List<String>,
    val usageNote: String
)

data class ImageTranslationResult(
    val extractedText: String,
    val detectedLanguage: String,
    val translatedText: String
)

enum class SpeakerSide {
    PRIMARY,
    PARTNER
}

data class ConversationMessage(
    val id: String,
    val speaker: SpeakerSide,
    val originalText: String,
    val translatedText: String,
    val sourceLang: SupportedLanguage,
    val targetLang: SupportedLanguage,
    val timestampMillis: Long = System.currentTimeMillis(),
    val isStreaming: Boolean = false,
    val errorMessage: String? = null
)

data class VideoSubtitleCue(
    val id: Int,
    val startMs: Long,
    val endMs: Long,
    val originalText: String,
    val translatedText: String
)

data class VideoTranslationResult(
    val detectedLanguage: String,
    val summary: String,
    val cues: List<VideoSubtitleCue>
)

enum class TranslationEngine(
    val id: String,
    val arabicLabel: String
) {
    FREE_WEB("free_web", "نت مباشر (مجاني وحر)"),
    AI_SMART("ai_smart", "ذكاء اصطناعي (نبرة ذكية)");

    companion object {
        fun fromId(id: String): TranslationEngine =
            entries.firstOrNull { it.id == id } ?: FREE_WEB
    }
}

sealed interface ResolvedVideoSource {
    data class PlayableStream(
        val playableUrl: String,
        val originalInputUrl: String,
        val title: String? = null,
        val mimeType: String? = null
    ) : ResolvedVideoSource

    data class WebPageFallback(
        val pageUrl: String,
        val title: String?,
        val description: String?,
        val reasonMessage: String,
        val extractedCaptions: List<VideoSubtitleCue> = emptyList(),
        val captionsLanguageCode: String? = null
    ) : ResolvedVideoSource

    data class Failed(val errorMessage: String) : ResolvedVideoSource
}

sealed interface VideoProcessingState {
    data object Idle : VideoProcessingState
    data class Preparing(val stepMessage: String) : VideoProcessingState
    data class Ready(
        val result: VideoTranslationResult,
        val sourceLabel: String
    ) : VideoProcessingState
    data class Error(val message: String) : VideoProcessingState
}

sealed interface VideoExportState {
    data object Idle : VideoExportState
    data class Exporting(val stepMessage: String, val progressPercent: Int = 0) : VideoExportState
    data class Completed(val message: String, val savedFileName: String, val exportedUriString: String? = null) : VideoExportState
    data class Failed(val message: String) : VideoExportState
}

object LanguageCatalog {
    val autoDetect = SupportedLanguage(
        code = "auto",
        bcp47 = "und",
        arabicName = "كشف تلقائي",
        nativeName = "Auto",
        isRtl = false
    )

    val languages: List<SupportedLanguage> = listOf(
        SupportedLanguage("ar", "ar-SA", "العربية", "العربية", isRtl = true),
        SupportedLanguage("en", "en-US", "الإنجليزية", "English"),
        SupportedLanguage("fr", "fr-FR", "الفرنسية", "Français"),
        SupportedLanguage("es", "es-ES", "الإسبانية", "Español"),
        SupportedLanguage("de", "de-DE", "الألمانية", "Deutsch"),
        SupportedLanguage("tr", "tr-TR", "التركية", "Türkçe"),
        SupportedLanguage("it", "it-IT", "الإيطالية", "Italiano"),
        SupportedLanguage("ru", "ru-RU", "الروسية", "Русский"),
        SupportedLanguage("zh", "zh-CN", "الصينية", "中文"),
        SupportedLanguage("ja", "ja-JP", "اليابانية", "日本語"),
        SupportedLanguage("ko", "ko-KR", "الكورية", "한국어"),
        SupportedLanguage("pt", "pt-PT", "البرتغالية", "Português"),
        SupportedLanguage("hi", "hi-IN", "الهندية", "हिन्दी"),
        SupportedLanguage("fa", "fa-IR", "الفارسية", "فارسی", isRtl = true),
        SupportedLanguage("ur", "ur-PK", "الأردية", "اردو", isRtl = true),
        SupportedLanguage("id", "id-ID", "الإندونيسية", "Bahasa Indonesia"),
        SupportedLanguage("nl", "nl-NL", "الهولندية", "Nederlands"),
        SupportedLanguage("sv", "sv-SE", "السويدية", "Svenska"),
        SupportedLanguage("el", "el-GR", "اليونانية", "Ελληνικά"),
        SupportedLanguage("pl", "pl-PL", "البولندية", "Polski")
    )

    val sourceOptions: List<SupportedLanguage> = listOf(autoDetect) + languages
    val targetOptions: List<SupportedLanguage> = languages

    fun findByCode(code: String, allowAuto: Boolean = true): SupportedLanguage {
        if (allowAuto && code == autoDetect.code) return autoDetect
        return languages.firstOrNull { it.code == code }
            ?: if (allowAuto) autoDetect else languages.first()
    }
}
