package com.example.util

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.UUID

class TtsManager(context: Context) {
    private var tts: TextToSpeech? = null
    private var isReady = false

    private val _speakingUtteranceId = MutableStateFlow<String?>(null)
    val speakingUtteranceId: StateFlow<String?> = _speakingUtteranceId.asStateFlow()

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            isReady = status == TextToSpeech.SUCCESS
            if (isReady) {
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        _speakingUtteranceId.value = utteranceId
                    }

                    override fun onDone(utteranceId: String?) {
                        if (_speakingUtteranceId.value == utteranceId) {
                            _speakingUtteranceId.value = null
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        if (_speakingUtteranceId.value == utteranceId) {
                            _speakingUtteranceId.value = null
                        }
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        if (_speakingUtteranceId.value == utteranceId) {
                            _speakingUtteranceId.value = null
                        }
                    }
                })
            }
        }
    }

    fun speak(
        text: String,
        bcp47Tag: String,
        utteranceTag: String = UUID.randomUUID().toString(),
        onUnsupported: () -> Unit = {}
    ) {
        val engine = tts
        if (!isReady || engine == null || text.isBlank()) {
            onUnsupported()
            return
        }

        if (_speakingUtteranceId.value == utteranceTag) {
            stop()
            return
        }

        val locale = Locale.forLanguageTag(bcp47Tag)
        val langResult = engine.setLanguage(locale)
        if (langResult == TextToSpeech.LANG_MISSING_DATA ||
            langResult == TextToSpeech.LANG_NOT_SUPPORTED
        ) {
            // Try base language fallback before reporting unsupported
            val fallbackResult = engine.setLanguage(Locale(locale.language))
            if (fallbackResult == TextToSpeech.LANG_MISSING_DATA ||
                fallbackResult == TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                onUnsupported()
                return
            }
        }

        engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceTag)
    }

    fun stop() {
        tts?.stop()
        _speakingUtteranceId.value = null
    }

    fun shutdown() {
        tts?.stop()
        tts?.shutdown()
        tts = null
        isReady = false
    }
}
