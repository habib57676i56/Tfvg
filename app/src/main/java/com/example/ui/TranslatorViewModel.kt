package com.example.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.GeminiTranslatorService
import com.example.data.TranslationRepository
import com.example.data.local.AppDatabase
import com.example.data.local.TranslationHistoryEntity
import com.example.data.local.TranslatorPreferences
import com.example.data.local.UserPreferencesRepository
import com.example.domain.ConversationMessage
import com.example.domain.LanguageCatalog
import com.example.domain.SpeakerSide
import com.example.domain.SupportedLanguage
import com.example.domain.TranslationEngine
import com.example.domain.TranslationInsights
import com.example.domain.TranslationTone
import com.example.util.NetworkMonitor
import com.example.util.SpeechCaptureManager
import com.example.util.SpeechState
import com.example.util.TtsManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

private const val TAG = "TranslatorViewModel"
private const val TYPING_DEBOUNCE_MS = 520L
private const val AUTO_HISTORY_SAVE_DELAY_MS = 1_600L

sealed interface TranslationStreamState {
    data object Idle : TranslationStreamState
    data object Loading : TranslationStreamState
    data class Streaming(val text: String) : TranslationStreamState
    data class Success(
        val text: String,
        val historyId: Long? = null,
        val isFavorite: Boolean = false
    ) : TranslationStreamState
    data class Error(val message: String) : TranslationStreamState
}

sealed interface InsightsUiState {
    data object Idle : InsightsUiState
    data object Loading : InsightsUiState
    data class Success(val insights: TranslationInsights) : InsightsUiState
    data class Error(val message: String) : InsightsUiState
}

data class TranslatorUiState(
    val sourceText: String = "",
    val sourceLanguage: SupportedLanguage = LanguageCatalog.autoDetect,
    val targetLanguage: SupportedLanguage = LanguageCatalog.findByCode("en", allowAuto = false),
    val tone: TranslationTone = TranslationTone.NATURAL,
    val engine: TranslationEngine = TranslationEngine.FREE_WEB,
    val autoTranslateTyping: Boolean = true,
    val translationState: TranslationStreamState = TranslationStreamState.Idle,
    val insightsState: InsightsUiState = InsightsUiState.Idle,
    val isImageTranslating: Boolean = false,
    val isOnline: Boolean = true,
    val conversationLangA: SupportedLanguage = LanguageCatalog.findByCode("ar", allowAuto = false),
    val conversationLangB: SupportedLanguage = LanguageCatalog.findByCode("en", allowAuto = false),
    val autoSpeakConversation: Boolean = true,
    val conversationMessages: List<ConversationMessage> = emptyList(),
    val historySearchQuery: String = "",
    val showFavoritesOnly: Boolean = false,
    val statusBannerMessage: String? = null
)

class TranslatorViewModel(application: Application) : AndroidViewModel(application) {

    private val repository: TranslationRepository by lazy {
        val db = AppDatabase.getInstance(application)
        TranslationRepository(
            aiService = GeminiTranslatorService(application),
            dao = db.translationDao(),
            preferencesRepository = UserPreferencesRepository(application)
        )
    }

    private val networkMonitor = NetworkMonitor(application)
    val ttsManager = TtsManager(application)
    val speechManager = SpeechCaptureManager(application)

    private val _uiState = MutableStateFlow(TranslatorUiState())
    val uiState: StateFlow<TranslatorUiState> = _uiState.asStateFlow()

    val speechState: StateFlow<SpeechState> = speechManager.speechState
    val speakingUtteranceId: StateFlow<String?> = ttsManager.speakingUtteranceId

    private val historySearchFlow = MutableStateFlow("")
    private val favoritesOnlyFlow = MutableStateFlow(false)

    val historyItems: StateFlow<List<TranslationHistoryEntity>> = combine(
        repository.allHistory,
        historySearchFlow,
        favoritesOnlyFlow
    ) { items, query, favOnly ->
        val trimmed = query.trim().lowercase()
        items.filter { item ->
            val matchesFav = !favOnly || item.isFavorite
            val matchesQuery = trimmed.isEmpty() ||
                item.sourceText.lowercase().contains(trimmed) ||
                item.translatedText.lowercase().contains(trimmed)
            matchesFav && matchesQuery
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = emptyList()
    )

    private var translationJob: Job? = null
    private var debounceJob: Job? = null
    private var autoSaveJob: Job? = null
    private var insightsJob: Job? = null
    private var lastSavedPair: Pair<String, String>? = null

    init {
        viewModelScope.launch {
            networkMonitor.isOnlineFlow.collect { online ->
                _uiState.update { it.copy(isOnline = online) }
            }
        }

        viewModelScope.launch {
            repository.preferences.collect { prefs: TranslatorPreferences ->
                val src = LanguageCatalog.findByCode(prefs.sourceLanguageCode, allowAuto = true)
                val tgt = LanguageCatalog.findByCode(prefs.targetLanguageCode, allowAuto = false)
                val tone = TranslationTone.fromId(prefs.toneId)
                val engine = TranslationEngine.fromId(prefs.engineId)
                _uiState.update { state ->
                    state.copy(
                        sourceLanguage = src,
                        targetLanguage = tgt,
                        tone = tone,
                        engine = engine,
                        autoTranslateTyping = prefs.autoTranslateTyping,
                        autoSpeakConversation = prefs.autoSpeakConversation
                    )
                }
            }
        }
    }

    fun clearStatusBanner() {
        _uiState.update { it.copy(statusBannerMessage = null) }
    }

    fun showStatusMessage(message: String) {
        _uiState.update { it.copy(statusBannerMessage = message) }
    }

    fun onSourceTextChanged(newText: String) {
        _uiState.update {
            it.copy(
                sourceText = newText,
                insightsState = InsightsUiState.Idle
            )
        }

        if (newText.isBlank()) {
            debounceJob?.cancel()
            translationJob?.cancel()
            autoSaveJob?.cancel()
            _uiState.update { it.copy(translationState = TranslationStreamState.Idle) }
            return
        }

        if (_uiState.value.autoTranslateTyping) {
            debounceJob?.cancel()
            debounceJob = viewModelScope.launch {
                delay(TYPING_DEBOUNCE_MS)
                executeTranslation(autoSave = true)
            }
        }
    }

    fun translateImmediately() {
        debounceJob?.cancel()
        if (_uiState.value.sourceText.isBlank()) return
        executeTranslation(autoSave = true, immediateSave = true)
    }

    fun clearSourceText() {
        debounceJob?.cancel()
        translationJob?.cancel()
        autoSaveJob?.cancel()
        insightsJob?.cancel()
        ttsManager.stop()
        _uiState.update {
            it.copy(
                sourceText = "",
                translationState = TranslationStreamState.Idle,
                insightsState = InsightsUiState.Idle
            )
        }
    }

    fun selectSourceLanguage(language: SupportedLanguage) {
        val currentTarget = _uiState.value.targetLanguage
        val newTarget = if (language.code != "auto" && language.code == currentTarget.code) {
            _uiState.value.sourceLanguage.takeIf { it.code != "auto" && it.code != language.code }
                ?: LanguageCatalog.languages.first { it.code != language.code }
        } else {
            currentTarget
        }
        _uiState.update {
            it.copy(
                sourceLanguage = language,
                targetLanguage = newTarget,
                insightsState = InsightsUiState.Idle
            )
        }
        viewModelScope.launch {
            repository.updateLanguages(language.code, newTarget.code)
        }
        if (_uiState.value.sourceText.isNotBlank()) {
            executeTranslation(autoSave = true)
        }
    }

    fun selectTargetLanguage(language: SupportedLanguage) {
        if (language.code == "auto") return
        val currentSource = _uiState.value.sourceLanguage
        val newSource = if (currentSource.code == language.code) {
            _uiState.value.targetLanguage.takeIf { it.code != language.code }
                ?: LanguageCatalog.autoDetect
        } else {
            currentSource
        }
        _uiState.update {
            it.copy(
                sourceLanguage = newSource,
                targetLanguage = language,
                insightsState = InsightsUiState.Idle
            )
        }
        viewModelScope.launch {
            repository.updateLanguages(newSource.code, language.code)
        }
        if (_uiState.value.sourceText.isNotBlank()) {
            executeTranslation(autoSave = true)
        }
    }

    fun swapLanguages() {
        val state = _uiState.value
        val currentSource = state.sourceLanguage
        val currentTarget = state.targetLanguage

        val newSource = currentTarget
        val newTarget = if (currentSource.code == "auto") {
            LanguageCatalog.languages.firstOrNull { it.code != currentTarget.code }
                ?: LanguageCatalog.findByCode("ar", allowAuto = false)
        } else {
            currentSource
        }

        val currentTranslated = (state.translationState as? TranslationStreamState.Success)?.text
        val nextSourceText = if (!currentTranslated.isNullOrBlank()) currentTranslated else state.sourceText

        _uiState.update {
            it.copy(
                sourceLanguage = newSource,
                targetLanguage = newTarget,
                sourceText = nextSourceText,
                insightsState = InsightsUiState.Idle
            )
        }
        viewModelScope.launch {
            repository.updateLanguages(newSource.code, newTarget.code)
        }
        if (nextSourceText.isNotBlank()) {
            executeTranslation(autoSave = true)
        }
    }

    fun selectTone(tone: TranslationTone) {
        _uiState.update { it.copy(tone = tone, insightsState = InsightsUiState.Idle) }
        viewModelScope.launch {
            repository.updateTone(tone.id)
        }
        if (_uiState.value.sourceText.isNotBlank()) {
            executeTranslation(autoSave = true)
        }
    }

    fun selectEngine(engine: TranslationEngine) {
        _uiState.update { it.copy(engine = engine, insightsState = InsightsUiState.Idle) }
        viewModelScope.launch {
            repository.updateEngine(engine.id)
        }
        if (_uiState.value.sourceText.isNotBlank()) {
            executeTranslation(autoSave = true)
        }
    }

    fun toggleAutoTranslateTyping(enabled: Boolean) {
        _uiState.update { it.copy(autoTranslateTyping = enabled) }
        viewModelScope.launch {
            repository.setAutoTranslateTyping(enabled)
        }
    }

    private fun executeTranslation(autoSave: Boolean, immediateSave: Boolean = false) {
        val snapshot = _uiState.value
        val text = snapshot.sourceText.trim()
        if (text.isEmpty()) return

        if (!networkMonitor.isCurrentlyOnline()) {
            _uiState.update {
                it.copy(
                    translationState = TranslationStreamState.Error(
                        "لا يوجد اتصال بالإنترنت حالياً. يرجى الاتصال بالشبكة لإتمام الترجمة الفورية."
                    )
                )
            }
            return
        }

        translationJob?.cancel()
        autoSaveJob?.cancel()
        insightsJob?.cancel()

        translationJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    translationState = TranslationStreamState.Loading,
                    insightsState = InsightsUiState.Idle
                )
            }
            try {
                val finalTranslation = repository.streamTranslation(
                    text = text,
                    sourceLang = snapshot.sourceLanguage,
                    targetLang = snapshot.targetLanguage,
                    tone = snapshot.tone,
                    engine = snapshot.engine
                ) { partialText ->
                    if (partialText.isNotEmpty()) {
                        _uiState.update {
                            it.copy(translationState = TranslationStreamState.Streaming(partialText))
                        }
                    }
                }

                if (finalTranslation.isBlank()) {
                    _uiState.update {
                        it.copy(
                            translationState = TranslationStreamState.Error(
                                "لم يُرجع نموذج الترجمة نتيجة، يرجى إعادة المحاولة."
                            )
                        )
                    }
                    return@launch
                }

                _uiState.update {
                    it.copy(translationState = TranslationStreamState.Success(text = finalTranslation))
                }

                if (autoSave) {
                    scheduleHistorySave(
                        sourceText = text,
                        translatedText = finalTranslation,
                        sourceCode = snapshot.sourceLanguage.code,
                        targetCode = snapshot.targetLanguage.code,
                        toneId = snapshot.tone.id,
                        immediate = immediateSave
                    )
                }
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Translation timed out after fallback", e)
                _uiState.update {
                    it.copy(
                        translationState = TranslationStreamState.Error(
                            "انتهت مهلة الاتصال بخدمة الترجمة. تحقق من جودة الإنترنت وحاول مجدداً."
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Translation failed", e)
                _uiState.update {
                    it.copy(
                        translationState = TranslationStreamState.Error(
                            e.localizedMessage ?: "حدث خطأ أثناء الترجمة عبر الإنترنت."
                        )
                    )
                }
            }
        }
    }

    private fun scheduleHistorySave(
        sourceText: String,
        translatedText: String,
        sourceCode: String,
        targetCode: String,
        toneId: String,
        immediate: Boolean
    ) {
        val pair = sourceText to translatedText
        if (lastSavedPair == pair) return

        autoSaveJob?.cancel()
        autoSaveJob = viewModelScope.launch {
            if (!immediate) {
                delay(AUTO_HISTORY_SAVE_DELAY_MS)
            }
            val currentState = _uiState.value.translationState
            if (currentState is TranslationStreamState.Success &&
                currentState.text == translatedText &&
                currentState.historyId == null
            ) {
                val id = repository.saveHistory(
                    TranslationHistoryEntity(
                        sourceText = sourceText,
                        translatedText = translatedText,
                        sourceLanguageCode = sourceCode,
                        targetLanguageCode = targetCode,
                        toneId = toneId,
                        isFavorite = false
                    )
                )
                lastSavedPair = pair
                _uiState.update { state ->
                    val ts = state.translationState
                    if (ts is TranslationStreamState.Success && ts.text == translatedText) {
                        state.copy(translationState = ts.copy(historyId = id))
                    } else {
                        state
                    }
                }
            }
        }
    }

    fun toggleCurrentTranslationFavorite() {
        val snapshot = _uiState.value
        val successState = snapshot.translationState as? TranslationStreamState.Success ?: return
        viewModelScope.launch {
            val existingId = successState.historyId
            if (existingId != null) {
                val nextFav = !successState.isFavorite
                repository.setFavorite(existingId, nextFav)
                _uiState.update { state ->
                    val ts = state.translationState
                    if (ts is TranslationStreamState.Success) {
                        state.copy(translationState = ts.copy(isFavorite = nextFav))
                    } else state
                }
            } else {
                val insertedId = repository.saveHistory(
                    TranslationHistoryEntity(
                        sourceText = snapshot.sourceText.trim(),
                        translatedText = successState.text,
                        sourceLanguageCode = snapshot.sourceLanguage.code,
                        targetLanguageCode = snapshot.targetLanguage.code,
                        toneId = snapshot.tone.id,
                        isFavorite = true
                    )
                )
                lastSavedPair = snapshot.sourceText.trim() to successState.text
                _uiState.update { state ->
                    val ts = state.translationState
                    if (ts is TranslationStreamState.Success) {
                        state.copy(
                            translationState = ts.copy(historyId = insertedId, isFavorite = true)
                        )
                    } else state
                }
            }
        }
    }

    fun requestInsights() {
        val snapshot = _uiState.value
        val translated = (snapshot.translationState as? TranslationStreamState.Success)?.text ?: return
        val source = snapshot.sourceText.trim()
        if (source.isEmpty()) return

        if (!networkMonitor.isCurrentlyOnline()) {
            _uiState.update {
                it.copy(insightsState = InsightsUiState.Error("يتطلب التحليل اللغوي اتصالاً بالإنترنت."))
            }
            return
        }

        insightsJob?.cancel()
        insightsJob = viewModelScope.launch {
            _uiState.update { it.copy(insightsState = InsightsUiState.Loading) }
            try {
                val insights = repository.fetchInsights(
                    sourceText = source,
                    translatedText = translated,
                    targetLang = snapshot.targetLanguage
                )
                _uiState.update { it.copy(insightsState = InsightsUiState.Success(insights)) }
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Insights request timed out", e)
                _uiState.update {
                    it.copy(insightsState = InsightsUiState.Error("انتهت مهلة جلب التحليل اللغوي."))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Insights failed", e)
                _uiState.update {
                    it.copy(
                        insightsState = InsightsUiState.Error(
                            e.localizedMessage ?: "تعذر تحليل الترجمة."
                        )
                    )
                }
            }
        }
    }

    fun translateImageUri(uri: Uri) {
        viewModelScope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                decodeBitmapFromUri(uri)
            }
            if (bitmap == null) {
                showStatusMessage("تعذر قراءة الصورة المختارة")
                return@launch
            }
            translateBitmap(bitmap)
        }
    }

    fun translateBitmap(bitmap: Bitmap) {
        if (!networkMonitor.isCurrentlyOnline()) {
            _uiState.update {
                it.copy(
                    translationState = TranslationStreamState.Error(
                        "ترجمة الصور تتطلب اتصالاً بالإنترنت."
                    )
                )
            }
            return
        }

        val snapshot = _uiState.value
        translationJob?.cancel()
        debounceJob?.cancel()
        autoSaveJob?.cancel()

        translationJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isImageTranslating = true,
                    translationState = TranslationStreamState.Loading,
                    insightsState = InsightsUiState.Idle
                )
            }
            try {
                val result = repository.translateImage(
                    bitmap = bitmap,
                    targetLang = snapshot.targetLanguage,
                    tone = snapshot.tone
                )
                if (result.extractedText.isBlank() && result.translatedText.isBlank()) {
                    _uiState.update {
                        it.copy(
                            isImageTranslating = false,
                            translationState = TranslationStreamState.Error(
                                "لم يتم العثور على نص واضح في الصورة."
                            )
                        )
                    }
                    return@launch
                }

                val savedId = repository.saveHistory(
                    TranslationHistoryEntity(
                        sourceText = result.extractedText,
                        translatedText = result.translatedText,
                        sourceLanguageCode = snapshot.sourceLanguage.code,
                        targetLanguageCode = snapshot.targetLanguage.code,
                        detectedLanguageName = result.detectedLanguage.ifBlank { null },
                        toneId = snapshot.tone.id
                    )
                )
                lastSavedPair = result.extractedText to result.translatedText

                _uiState.update {
                    it.copy(
                        isImageTranslating = false,
                        sourceText = result.extractedText,
                        translationState = TranslationStreamState.Success(
                            text = result.translatedText,
                            historyId = savedId,
                            isFavorite = false
                        ),
                        statusBannerMessage = if (result.detectedLanguage.isNotBlank()) {
                            "تم استخراج النص (${result.detectedLanguage}) وترجمته"
                        } else {
                            "تمت ترجمة النص من الصورة"
                        }
                    )
                }
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Image translation timed out", e)
                _uiState.update {
                    it.copy(
                        isImageTranslating = false,
                        translationState = TranslationStreamState.Error(
                            "انتهت مهلة ترجمة الصورة. حاول بصورة أوضح أو مجدداً."
                        )
                    )
                }
            } catch (e: CancellationException) {
                _uiState.update { it.copy(isImageTranslating = false) }
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Image translation failed", e)
                _uiState.update {
                    it.copy(
                        isImageTranslating = false,
                        translationState = TranslationStreamState.Error(
                            e.localizedMessage ?: "تعذر ترجمة الصورة."
                        )
                    )
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun decodeBitmapFromUri(uri: Uri): Bitmap? {
        return try {
            val resolver = getApplication<Application>().contentResolver
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val source = ImageDecoder.createSource(resolver, uri)
                ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.isMutableRequired = true
                }
            } else {
                MediaStore.Images.Media.getBitmap(resolver, uri)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to decode bitmap from uri", e)
            null
        }
    }

    fun startVoiceTranslationForMain() {
        val currentSpeech = speechState.value
        if (currentSpeech.isListening && currentSpeech.targetTag == "main_mic") {
            speechManager.stopListening()
            return
        }

        val sourceLang = _uiState.value.sourceLanguage
        val localeTag = if (sourceLang.code == "auto") "ar-SA" else sourceLang.bcp47
        speechManager.startListening(
            bcp47Tag = localeTag,
            targetTag = "main_mic",
            onPartialOrFinalText = { spokenText, isFinal ->
                _uiState.update { it.copy(sourceText = spokenText, insightsState = InsightsUiState.Idle) }
                if (isFinal) {
                    executeTranslation(autoSave = true, immediateSave = true)
                }
            },
            onError = { errMsg ->
                showStatusMessage(errMsg)
            }
        )
    }

    // Conversation Mode

    fun setConversationLanguageA(language: SupportedLanguage) {
        if (language.code == "auto") return
        _uiState.update { it.copy(conversationLangA = language) }
    }

    fun setConversationLanguageB(language: SupportedLanguage) {
        if (language.code == "auto") return
        _uiState.update { it.copy(conversationLangB = language) }
    }

    fun swapConversationLanguages() {
        _uiState.update {
            it.copy(
                conversationLangA = it.conversationLangB,
                conversationLangB = it.conversationLangA
            )
        }
    }

    fun toggleAutoSpeakConversation(enabled: Boolean) {
        _uiState.update { it.copy(autoSpeakConversation = enabled) }
        viewModelScope.launch {
            repository.setAutoSpeakConversation(enabled)
        }
    }

    fun startConversationVoice(speaker: SpeakerSide) {
        val tag = "conv_${speaker.name}"
        val currentSpeech = speechState.value
        if (currentSpeech.isListening && currentSpeech.targetTag == tag) {
            speechManager.stopListening()
            return
        }

        val state = _uiState.value
        val sourceLang = if (speaker == SpeakerSide.PRIMARY) state.conversationLangA else state.conversationLangB

        speechManager.startListening(
            bcp47Tag = sourceLang.bcp47,
            targetTag = tag,
            onPartialOrFinalText = { spokenText, isFinal ->
                if (isFinal && spokenText.isNotBlank()) {
                    sendConversationTurn(speaker = speaker, text = spokenText)
                }
            },
            onError = { errMsg ->
                showStatusMessage(errMsg)
            }
        )
    }

    fun sendConversationTurn(speaker: SpeakerSide, text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return

        val state = _uiState.value
        val sourceLang = if (speaker == SpeakerSide.PRIMARY) state.conversationLangA else state.conversationLangB
        val targetLang = if (speaker == SpeakerSide.PRIMARY) state.conversationLangB else state.conversationLangA
        val messageId = UUID.randomUUID().toString()

        val initialMsg = ConversationMessage(
            id = messageId,
            speaker = speaker,
            originalText = trimmed,
            translatedText = "",
            sourceLang = sourceLang,
            targetLang = targetLang,
            isStreaming = true
        )

        _uiState.update {
            it.copy(conversationMessages = it.conversationMessages + initialMsg)
        }

        if (!networkMonitor.isCurrentlyOnline()) {
            updateConversationMessage(messageId) {
                it.copy(
                    isStreaming = false,
                    errorMessage = "لا يوجد اتصال بالإنترنت للترجمة."
                )
            }
            return
        }

        viewModelScope.launch {
            try {
                val result = repository.streamTranslation(
                    text = trimmed,
                    sourceLang = sourceLang,
                    targetLang = targetLang,
                    tone = state.tone,
                    engine = state.engine
                ) { partial ->
                    updateConversationMessage(messageId) {
                        it.copy(translatedText = partial, isStreaming = true)
                    }
                }

                updateConversationMessage(messageId) {
                    it.copy(translatedText = result, isStreaming = false, errorMessage = null)
                }

                if (result.isNotBlank() && _uiState.value.autoSpeakConversation) {
                    ttsManager.speak(
                        text = result,
                        bcp47Tag = targetLang.bcp47,
                        utteranceTag = "conv_tts_$messageId"
                    )
                }
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Conversation translation timed out", e)
                updateConversationMessage(messageId) {
                    it.copy(isStreaming = false, errorMessage = "انتهت مهلة الترجمة.")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Conversation translation failed", e)
                updateConversationMessage(messageId) {
                    it.copy(
                        isStreaming = false,
                        errorMessage = e.localizedMessage ?: "تعذرت الترجمة."
                    )
                }
            }
        }
    }

    private fun updateConversationMessage(
        id: String,
        transform: (ConversationMessage) -> ConversationMessage
    ) {
        _uiState.update { state ->
            state.copy(
                conversationMessages = state.conversationMessages.map { msg ->
                    if (msg.id == id) transform(msg) else msg
                }
            )
        }
    }

    fun clearConversation() {
        ttsManager.stop()
        _uiState.update { it.copy(conversationMessages = emptyList()) }
    }

    // History Actions

    fun onHistorySearchQueryChanged(query: String) {
        historySearchFlow.value = query
        _uiState.update { it.copy(historySearchQuery = query) }
    }

    fun toggleFavoritesFilter(onlyFavorites: Boolean) {
        favoritesOnlyFlow.value = onlyFavorites
        _uiState.update { it.copy(showFavoritesOnly = onlyFavorites) }
    }

    fun toggleHistoryFavorite(item: TranslationHistoryEntity) {
        viewModelScope.launch {
            repository.setFavorite(item.id, !item.isFavorite)
        }
    }

    fun deleteHistoryItem(item: TranslationHistoryEntity) {
        viewModelScope.launch {
            repository.deleteHistoryItem(item.id)
        }
    }

    fun clearNonFavoriteHistory() {
        viewModelScope.launch {
            repository.clearNonFavorites()
            showStatusMessage("تم مسح السجل غير المحفوظ")
        }
    }

    fun loadHistoryEntryIntoTranslator(item: TranslationHistoryEntity) {
        val src = LanguageCatalog.findByCode(item.sourceLanguageCode, allowAuto = true)
        val tgt = LanguageCatalog.findByCode(item.targetLanguageCode, allowAuto = false)
        val tone = TranslationTone.fromId(item.toneId)
        _uiState.update {
            it.copy(
                sourceText = item.sourceText,
                sourceLanguage = src,
                targetLanguage = tgt,
                tone = tone,
                translationState = TranslationStreamState.Success(
                    text = item.translatedText,
                    historyId = item.id,
                    isFavorite = item.isFavorite
                ),
                insightsState = InsightsUiState.Idle
            )
        }
    }

    fun speakText(text: String, bcp47Tag: String, tag: String) {
        ttsManager.speak(
            text = text,
            bcp47Tag = bcp47Tag,
            utteranceTag = tag,
            onUnsupported = {
                showStatusMessage("النطق الصوتي لهذه اللغة غير متوفر على هذا الجهاز")
            }
        )
    }

    override fun onCleared() {
        super.onCleared()
        speechManager.stopListening()
        ttsManager.shutdown()
    }
}
