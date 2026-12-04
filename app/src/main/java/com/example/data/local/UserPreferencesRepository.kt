package com.example.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "translator_prefs")

data class TranslatorPreferences(
    val sourceLanguageCode: String = "auto",
    val targetLanguageCode: String = "en",
    val toneId: String = "natural",
    val engineId: String = "free_web",
    val autoTranslateTyping: Boolean = true,
    val autoSpeakConversation: Boolean = true
)

class UserPreferencesRepository(private val context: Context) {
    private object Keys {
        val SOURCE_LANG = stringPreferencesKey("source_lang")
        val TARGET_LANG = stringPreferencesKey("target_lang")
        val TONE_ID = stringPreferencesKey("tone_id")
        val ENGINE_ID = stringPreferencesKey("engine_id")
        val AUTO_TRANSLATE_TYPING = booleanPreferencesKey("auto_translate_typing")
        val AUTO_SPEAK_CONVERSATION = booleanPreferencesKey("auto_speak_conversation")
    }

    val preferences: Flow<TranslatorPreferences> = context.dataStore.data.map { prefs ->
        TranslatorPreferences(
            sourceLanguageCode = prefs[Keys.SOURCE_LANG] ?: "auto",
            targetLanguageCode = prefs[Keys.TARGET_LANG] ?: "en",
            toneId = prefs[Keys.TONE_ID] ?: "natural",
            engineId = prefs[Keys.ENGINE_ID] ?: "free_web",
            autoTranslateTyping = prefs[Keys.AUTO_TRANSLATE_TYPING] ?: true,
            autoSpeakConversation = prefs[Keys.AUTO_SPEAK_CONVERSATION] ?: true
        )
    }

    suspend fun updateLanguages(sourceCode: String, targetCode: String) {
        context.dataStore.edit { prefs ->
            prefs[Keys.SOURCE_LANG] = sourceCode
            prefs[Keys.TARGET_LANG] = targetCode
        }
    }

    suspend fun updateTone(toneId: String) {
        context.dataStore.edit { prefs ->
            prefs[Keys.TONE_ID] = toneId
        }
    }

    suspend fun updateEngine(engineId: String) {
        context.dataStore.edit { prefs ->
            prefs[Keys.ENGINE_ID] = engineId
        }
    }

    suspend fun setAutoTranslateTyping(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.AUTO_TRANSLATE_TYPING] = enabled
        }
    }

    suspend fun setAutoSpeakConversation(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.AUTO_SPEAK_CONVERSATION] = enabled
        }
    }
}
