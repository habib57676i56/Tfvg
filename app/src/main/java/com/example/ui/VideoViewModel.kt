package com.example.ui

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.GeminiTranslatorService
import com.example.data.TranslationRepository
import com.example.data.local.AppDatabase
import com.example.data.local.UserPreferencesRepository
import com.example.domain.LanguageCatalog
import com.example.domain.ResolvedVideoSource
import com.example.domain.SupportedLanguage
import com.example.domain.TranslationEngine
import com.example.domain.TranslationTone
import com.example.domain.VideoExportState
import com.example.domain.VideoProcessingState
import com.example.domain.VideoSubtitleCue
import com.example.domain.VideoTranslationResult
import com.example.util.NetworkMonitor
import com.example.util.TtsManager
import com.example.video.VideoLinkResolver
import com.example.video.VideoMediaProcessor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val TAG = "VideoViewModel"

data class VideoTranslatorUiState(
    val urlInput: String = "",
    val activePlayableUri: Uri? = null,
    val webFallback: ResolvedVideoSource.WebPageFallback? = null,
    val videoTitle: String = "",
    val targetLanguage: SupportedLanguage = LanguageCatalog.findByCode("ar", allowAuto = false),
    val tone: TranslationTone = TranslationTone.NATURAL,
    val processingState: VideoProcessingState = VideoProcessingState.Idle,
    val exportState: VideoExportState = VideoExportState.Idle,
    val subtitlesEnabled: Boolean = true,
    val liveDubbingEnabled: Boolean = false,
    val showOriginalSubtitles: Boolean = true,
    val isResolvingLink: Boolean = false,
    val isOnline: Boolean = true,
    val statusMessage: String? = null
)

class VideoViewModel(application: Application) : AndroidViewModel(application) {

    private val repository: TranslationRepository by lazy {
        val db = AppDatabase.getInstance(application)
        TranslationRepository(
            aiService = GeminiTranslatorService(application),
            dao = db.translationDao(),
            preferencesRepository = UserPreferencesRepository(application)
        )
    }

    private val linkResolver = VideoLinkResolver()
    private val mediaProcessor = VideoMediaProcessor(application)
    private val networkMonitor = NetworkMonitor(application)
    val ttsManager = TtsManager(application)

    private val _uiState = MutableStateFlow(VideoTranslatorUiState())
    val uiState: StateFlow<VideoTranslatorUiState> = _uiState.asStateFlow()

    val speakingUtteranceId: StateFlow<String?> = ttsManager.speakingUtteranceId

    private var translationJob: Job? = null
    private var exportJob: Job? = null

    init {
        viewModelScope.launch {
            networkMonitor.isOnlineFlow.collect { online ->
                _uiState.update { it.copy(isOnline = online) }
            }
        }
    }

    fun onUrlInputChanged(value: String) {
        _uiState.update { it.copy(urlInput = value) }
    }

    fun clearStatusMessage() {
        _uiState.update { it.copy(statusMessage = null) }
    }

    fun dismissExportState() {
        _uiState.update { it.copy(exportState = VideoExportState.Idle) }
    }

    fun selectTargetLanguage(language: SupportedLanguage) {
        if (language.code == "auto") return
        _uiState.update { it.copy(targetLanguage = language) }
        val playable = _uiState.value.activePlayableUri
        val fallback = _uiState.value.webFallback
        if (playable != null && _uiState.value.processingState is VideoProcessingState.Ready) {
            translatePlayableVideo(playable, _uiState.value.videoTitle)
        } else if (fallback != null) {
            translationJob?.cancel()
            translationJob = viewModelScope.launch {
                if (fallback.extractedCaptions.isNotEmpty()) {
                    translateWebCaptions(fallback)
                } else {
                    val metaText = listOfNotNull(fallback.title, fallback.description)
                        .filter { it.isNotBlank() }
                        .joinToString("\n")
                    if (metaText.isNotBlank()) {
                        translateWebPageMetadata(metaText, fallback.title ?: "صفحة فيديو")
                    }
                }
            }
        }
    }

    fun selectTone(tone: TranslationTone) {
        _uiState.update { it.copy(tone = tone) }
    }

    fun toggleSubtitles(enabled: Boolean) {
        _uiState.update { it.copy(subtitlesEnabled = enabled) }
    }

    fun toggleLiveDubbing(enabled: Boolean) {
        if (!enabled) ttsManager.stop()
        _uiState.update { it.copy(liveDubbingEnabled = enabled) }
    }

    fun toggleShowOriginal(enabled: Boolean) {
        _uiState.update { it.copy(showOriginalSubtitles = enabled) }
    }

    fun loadLocalVideo(uri: Uri) {
        val displayName = resolveDisplayName(uri) ?: "فيديو محلي"
        ttsManager.stop()
        _uiState.update {
            it.copy(
                activePlayableUri = uri,
                webFallback = null,
                videoTitle = displayName,
                processingState = VideoProcessingState.Idle,
                exportState = VideoExportState.Idle
            )
        }
        translatePlayableVideo(uri, displayName)
    }

    fun loadAndTranslateLink() {
        val rawUrl = _uiState.value.urlInput.trim()
        if (rawUrl.isEmpty()) {
            _uiState.update { it.copy(statusMessage = "يرجى لصق رابط الفيديو أولاً") }
            return
        }
        if (!networkMonitor.isCurrentlyOnline()) {
            _uiState.update {
                it.copy(
                    processingState = VideoProcessingState.Error(
                        "لا يوجد اتصال بالإنترنت. يرجى الاتصال بالشبكة لتحليل الرابط وترجمته."
                    )
                )
            }
            return
        }

        ttsManager.stop()
        translationJob?.cancel()
        translationJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isResolvingLink = true,
                    webFallback = null,
                    exportState = VideoExportState.Idle,
                    processingState = VideoProcessingState.Preparing("جاري فحص الرابط واستخراج مصدر الفيديو...")
                )
            }

            when (val resolved = linkResolver.resolve(rawUrl)) {
                is ResolvedVideoSource.PlayableStream -> {
                    val uri = Uri.parse(resolved.playableUrl)
                    val title = resolved.title ?: "فيديو من الرابط"
                    _uiState.update {
                        it.copy(
                            isResolvingLink = false,
                            activePlayableUri = uri,
                            webFallback = null,
                            videoTitle = title
                        )
                    }
                    translatePlayableVideo(uri, title)
                }

                is ResolvedVideoSource.WebPageFallback -> {
                    val hasCaptions = resolved.extractedCaptions.isNotEmpty()
                    _uiState.update {
                        it.copy(
                            isResolvingLink = false,
                            activePlayableUri = null,
                            webFallback = resolved,
                            videoTitle = resolved.title ?: "صفحة فيديو",
                            processingState = if (hasCaptions) {
                                VideoProcessingState.Preparing("تم العثور على نصوص الفيديو (${resolved.extractedCaptions.size} جملة)، جاري الترجمة الفورية عبر الإنترنت...")
                            } else {
                                VideoProcessingState.Idle
                            }
                        )
                    }
                    if (hasCaptions) {
                        translateWebCaptions(resolved)
                    } else {
                        // Translate available title/description context automatically if present
                        val metaText = listOfNotNull(resolved.title, resolved.description)
                            .filter { s -> s.isNotBlank() }
                            .joinToString("\n")
                        if (metaText.isNotBlank()) {
                            translateWebPageMetadata(metaText, resolved.title ?: "صفحة فيديو")
                        }
                    }
                }

                is ResolvedVideoSource.Failed -> {
                    _uiState.update {
                        it.copy(
                            isResolvingLink = false,
                            processingState = VideoProcessingState.Error(resolved.errorMessage)
                        )
                    }
                }
            }
        }
    }

    private suspend fun translateWebCaptions(fallback: ResolvedVideoSource.WebPageFallback) {
        val state = _uiState.value
        val rawCaptions = fallback.extractedCaptions
        if (rawCaptions.isEmpty()) return

        _uiState.update {
            it.copy(
                processingState = VideoProcessingState.Preparing(
                    "جاري ترجمة نصوص الفيديو (${rawCaptions.size} جملة) عبر الإنترنت..."
                )
            )
        }

        try {
            val translatedLines = repository.translateLinesFreeWeb(
                lines = rawCaptions.map { it.originalText },
                sourceCode = fallback.captionsLanguageCode ?: "auto",
                targetCode = state.targetLanguage.code
            )
            val translatedCues = rawCaptions.mapIndexed { idx, cue ->
                cue.copy(
                    translatedText = translatedLines.getOrElse(idx) { cue.originalText }
                        .ifBlank { cue.originalText }
                )
            }
            val detectedName = fallback.captionsLanguageCode
                ?.let { code -> LanguageCatalog.findByCode(code.substringBefore("-"), allowAuto = true).arabicName }
                ?: "تلقائي"
            val summaryText = translatedCues.take(3).joinToString(" • ") { it.translatedText }

            _uiState.update {
                it.copy(
                    processingState = VideoProcessingState.Ready(
                        result = VideoTranslationResult(
                            detectedLanguage = detectedName,
                            summary = summaryText,
                            cues = translatedCues
                        ),
                        sourceLabel = fallback.title ?: "فيديو ويب"
                    ),
                    statusMessage = "تم استخراج وترجمة ${translatedCues.size} جملة متزامنة من الفيديو"
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Web caption translation failed", e)
            val metaText = listOfNotNull(fallback.title, fallback.description)
                .filter { s -> s.isNotBlank() }
                .joinToString("\n")
            if (metaText.isNotBlank()) {
                translateWebPageMetadata(metaText, fallback.title ?: "صفحة فيديو")
            } else {
                _uiState.update { it.copy(processingState = VideoProcessingState.Idle) }
            }
        }
    }

    private suspend fun translateWebPageMetadata(metaText: String, title: String) {
        val state = _uiState.value
        try {
            val translated = repository.streamTranslation(
                text = metaText,
                sourceLang = LanguageCatalog.autoDetect,
                targetLang = state.targetLanguage,
                tone = state.tone,
                engine = TranslationEngine.FREE_WEB,
                onPartialUpdate = {}
            )
            if (translated.isNotBlank()) {
                val cue = VideoSubtitleCue(
                    id = 1,
                    startMs = 0L,
                    endMs = 10_000L,
                    originalText = metaText,
                    translatedText = translated
                )
                _uiState.update {
                    it.copy(
                        processingState = VideoProcessingState.Ready(
                            result = VideoTranslationResult(
                                detectedLanguage = "تلقائي",
                                summary = translated,
                                cues = listOf(cue)
                            ),
                            sourceLabel = title
                        )
                    )
                }
            }
        } catch (_: Exception) {
            // Webpage fallback player stays active even if metadata translation fails
        }
    }

    fun retryActiveVideoTranslation() {
        val uri = _uiState.value.activePlayableUri
        if (uri != null) {
            translatePlayableVideo(uri, _uiState.value.videoTitle)
        } else if (_uiState.value.urlInput.isNotBlank()) {
            loadAndTranslateLink()
        }
    }

    private fun translatePlayableVideo(uri: Uri, sourceLabel: String) {
        if (!networkMonitor.isCurrentlyOnline()) {
            _uiState.update {
                it.copy(
                    processingState = VideoProcessingState.Error(
                        "ترجمة الفيديو بالذكاء الاصطناعي تتطلب اتصالاً بالإنترنت."
                    )
                )
            }
            return
        }

        translationJob?.cancel()
        translationJob = viewModelScope.launch {
            val snapshot = _uiState.value
            _uiState.update {
                it.copy(
                    processingState = VideoProcessingState.Preparing("جاري تجهيز الصوت من الفيديو...")
                )
            }

            try {
                val embeddedCues = mediaProcessor.extractEmbeddedSubtitlesIfPresent(uri)
                if (embeddedCues.isNotEmpty()) {
                    _uiState.update {
                        it.copy(
                            processingState = VideoProcessingState.Preparing(
                                "تم العثور على ترجمة مدمجة (${embeddedCues.size} جملة)، جاري ترجمتها مجاناً عبر الإنترنت..."
                            )
                        )
                    }
                    val translatedLines = repository.translateLinesFreeWeb(
                        lines = embeddedCues.map { it.originalText },
                        sourceCode = "auto",
                        targetCode = snapshot.targetLanguage.code
                    )
                    val translatedCues = embeddedCues.mapIndexed { idx, cue ->
                        cue.copy(
                            translatedText = translatedLines.getOrElse(idx) { cue.originalText }
                                .ifBlank { cue.originalText }
                        )
                    }
                    _uiState.update {
                        it.copy(
                            processingState = VideoProcessingState.Ready(
                                result = VideoTranslationResult(
                                    detectedLanguage = "تلقائي",
                                    summary = translatedCues.take(3).joinToString(" • ") { it.translatedText },
                                    cues = translatedCues
                                ),
                                sourceLabel = sourceLabel
                            ),
                            statusMessage = "تمت ترجمة الفيديو (${translatedCues.size} جملة متزامنة)"
                        )
                    }
                    return@launch
                }

                val chunks = mediaProcessor.extractAudioChunksForTranslation(uri) { step ->
                    _uiState.update {
                        it.copy(processingState = VideoProcessingState.Preparing(step))
                    }
                }

                val result = repository.translateVideoChunks(
                    chunks = chunks,
                    targetLang = snapshot.targetLanguage,
                    tone = snapshot.tone,
                    preferUncensoredWebRefinement = true
                ) { current, total ->
                    val stepMsg = if (total > 1) {
                        "جاري ترجمة المقطع $current من $total عبر الإنترنت بدقة..."
                    } else {
                        "جاري تفريغ الصوت وترجمته زمنياً بدقة..."
                    }
                    _uiState.update {
                        it.copy(processingState = VideoProcessingState.Preparing(stepMsg))
                    }
                }

                if (result.cues.isEmpty()) {
                    _uiState.update {
                        it.copy(
                            processingState = VideoProcessingState.Error(
                                "لم يتم اكتشاف كلام أو نص واضح قابل للترجمة في هذا الفيديو."
                            )
                        )
                    }
                    return@launch
                }

                _uiState.update {
                    it.copy(
                        processingState = VideoProcessingState.Ready(
                            result = result,
                            sourceLabel = sourceLabel
                        ),
                        statusMessage = "تمت ترجمة الفيديو (${result.cues.size} جملة متزامنة)"
                    )
                }
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Video translation timed out", e)
                _uiState.update {
                    it.copy(
                        processingState = VideoProcessingState.Error(
                            "انتهت مهلة تحليل الفيديو. جرب مقطعاً أقصر أو تحقق من سرعة الإنترنت."
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Video translation failed", e)
                _uiState.update {
                    it.copy(
                        processingState = VideoProcessingState.Error(
                            e.localizedMessage ?: "تعذر تحليل أو ترجمة هذا الفيديو."
                        )
                    )
                }
            }
        }
    }

    fun speakCue(cue: VideoSubtitleCue) {
        ttsManager.speak(
            text = cue.translatedText,
            bcp47Tag = _uiState.value.targetLanguage.bcp47,
            utteranceTag = "video_cue_${cue.id}",
            onUnsupported = {
                _uiState.update {
                    it.copy(statusMessage = "حزمة النطق لهذه اللغة غير متوفرة على هذا الجهاز")
                }
            }
        )
    }

    fun exportSrt() {
        val ready = _uiState.value.processingState as? VideoProcessingState.Ready ?: return
        viewModelScope.launch {
            _uiState.update {
                it.copy(exportState = VideoExportState.Exporting("جاري حفظ ملف الترجمة SRT...", 60))
            }
            try {
                val (fileName, uri) = mediaProcessor.exportSrtToDownloads(
                    cues = ready.result.cues,
                    baseFileName = _uiState.value.videoTitle
                )
                _uiState.update {
                    it.copy(
                        exportState = VideoExportState.Completed(
                            message = "تم حفظ ملف الترجمة في مجلد التنزيلات (Downloads/InstantTranslate)",
                            savedFileName = fileName,
                            exportedUriString = uri?.toString()
                        )
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "SRT export failed", e)
                _uiState.update {
                    it.copy(
                        exportState = VideoExportState.Failed(
                            e.localizedMessage ?: "تعذر حفظ ملف الترجمة."
                        )
                    )
                }
            }
        }
    }

    fun exportMp4(
        includeDubbing: Boolean,
        includeSubtitles: Boolean,
        playerDurationMs: Long
    ) {
        val uri = _uiState.value.activePlayableUri
        val ready = _uiState.value.processingState as? VideoProcessingState.Ready
        if (uri == null || ready == null) return

        exportJob?.cancel()
        exportJob = viewModelScope.launch {
            _uiState.update {
                it.copy(exportState = VideoExportState.Exporting("جاري بدء تجهيز الفيديو...", 5))
            }
            try {
                val (fileName, savedUri) = mediaProcessor.exportDubbedSubtitledMp4(
                    videoUri = uri,
                    cues = ready.result.cues,
                    targetBcp47 = _uiState.value.targetLanguage.bcp47,
                    isTargetRtl = _uiState.value.targetLanguage.isRtl,
                    includeDubbedVoice = includeDubbing,
                    includeBurnedSubtitles = includeSubtitles,
                    totalDurationMs = playerDurationMs
                ) { msg, pct ->
                    _uiState.update {
                        it.copy(exportState = VideoExportState.Exporting(msg, pct))
                    }
                }

                _uiState.update {
                    it.copy(
                        exportState = VideoExportState.Completed(
                            message = if (includeDubbing) {
                                "تم حفظ الفيديو المدبلج والمترجم في معرض الأفلام (Movies/InstantTranslate)"
                            } else {
                                "تم حفظ الفيديو مع الترجمة المدمجة في معرض الأفلام (Movies/InstantTranslate)"
                            },
                            savedFileName = fileName,
                            exportedUriString = savedUri?.toString()
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "MP4 export failed", e)
                _uiState.update {
                    it.copy(
                        exportState = VideoExportState.Failed(
                            e.localizedMessage ?: "تعذر تصدير الفيديو. يمكنك حفظ ملف الترجمة SRT فوراً."
                        )
                    )
                }
            }
        }
    }

    fun buildShareTranscript(): String? {
        val ready = _uiState.value.processingState as? VideoProcessingState.Ready ?: return null
        return mediaProcessor.buildSrtContent(ready.result.cues)
    }

    private fun resolveDisplayName(uri: Uri): String? {
        return try {
            getApplication<Application>().contentResolver
                .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) cursor.getString(idx) else null
                    } else null
                }
        } catch (_: Exception) {
            null
        }
    }

    override fun onCleared() {
        super.onCleared()
        ttsManager.shutdown()
    }
}
