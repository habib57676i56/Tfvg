package com.example.util

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class SpeechState(
    val isListening: Boolean = false,
    val partialText: String = "",
    val targetTag: String? = null
)

class SpeechCaptureManager(private val context: Context) {
    private var recognizer: SpeechRecognizer? = null

    private val _speechState = MutableStateFlow(SpeechState())
    val speechState: StateFlow<SpeechState> = _speechState.asStateFlow()

    fun isAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(context)

    fun startListening(
        bcp47Tag: String,
        targetTag: String,
        onPartialOrFinalText: (text: String, isFinal: Boolean) -> Unit,
        onError: (String) -> Unit
    ) {
        if (!isAvailable()) {
            onError("خدمة التعرف على الصوت غير متوفرة على هذا الجهاز")
            return
        }

        stopListening()

        val sr = SpeechRecognizer.createSpeechRecognizer(context)
        recognizer = sr

        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                _speechState.value = SpeechState(
                    isListening = true,
                    partialText = "",
                    targetTag = targetTag
                )
            }

            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
                _speechState.value = _speechState.value.copy(isListening = false)
            }

            override fun onError(error: Int) {
                _speechState.value = SpeechState()
                val msg = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH -> "لم يتم التقاط كلام واضح، حاول مرة أخرى"
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "انتهى وقت الاستماع دون صوت"
                    SpeechRecognizer.ERROR_AUDIO -> "تعذر الوصول إلى الميكروفون"
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "تأكد من اتصال الإنترنت للتعرف الصوتي"
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "يرجى السماح بصلاحية الميكروفون"
                    else -> "تعذر التعرف على الصوت (رمز $error)"
                }
                onError(msg)
            }

            override fun onResults(results: Bundle?) {
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val finalText = matches?.firstOrNull().orEmpty().trim()
                _speechState.value = SpeechState()
                if (finalText.isNotEmpty()) {
                    onPartialOrFinalText(finalText, true)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val partial = matches?.firstOrNull().orEmpty().trim()
                if (partial.isNotEmpty()) {
                    _speechState.value = _speechState.value.copy(partialText = partial)
                    onPartialOrFinalText(partial, false)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            if (bcp47Tag != "und") {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, bcp47Tag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, bcp47Tag)
            }
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }

        try {
            _speechState.value = SpeechState(isListening = true, targetTag = targetTag)
            sr.startListening(intent)
        } catch (e: Exception) {
            _speechState.value = SpeechState()
            onError(e.localizedMessage ?: "تعذر تشغيل الميكروفون")
        }
    }

    fun stopListening() {
        try {
            recognizer?.stopListening()
            recognizer?.destroy()
        } catch (_: Exception) {
        } finally {
            recognizer = null
            _speechState.value = SpeechState()
        }
    }
}
