package com.example.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.R
import com.example.domain.ConversationMessage
import com.example.domain.LanguageCatalog
import com.example.domain.SpeakerSide
import com.example.domain.SupportedLanguage
import com.example.ui.TranslatorUiState
import com.example.ui.components.LanguagePairBar
import com.example.ui.components.LanguagePickerSheet
import com.example.ui.components.LiquidGlassCard
import com.example.util.SpeechState

private enum class ConvPickerSide {
    LANG_A,
    LANG_B
}

@Composable
fun ConversationScreen(
    uiState: TranslatorUiState,
    speechState: SpeechState,
    speakingUtteranceId: String?,
    onSelectLangA: (SupportedLanguage) -> Unit,
    onSelectLangB: (SupportedLanguage) -> Unit,
    onSwapLanguages: () -> Unit,
    onToggleAutoSpeak: (Boolean) -> Unit,
    onStartVoiceForSpeaker: (SpeakerSide) -> Unit,
    onSendTextTurn: (SpeakerSide, String) -> Unit,
    onSpeakMessage: (text: String, bcp47: String, tag: String) -> Unit,
    onClearConversation: () -> Unit,
    onShowToastMessage: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var pickerSide by remember { mutableStateOf<ConvPickerSide?>(null) }
    var pendingSpeakerAfterPermission by remember { mutableStateOf<SpeakerSide?>(null) }
    var quickInputText by remember { mutableStateOf("") }
    var activeQuickSpeaker by remember { mutableStateOf(SpeakerSide.PRIMARY) }

    val listState = rememberLazyListState()
    LaunchedEffect(uiState.conversationMessages.size) {
        if (uiState.conversationMessages.isNotEmpty()) {
            listState.animateScrollToItem(uiState.conversationMessages.lastIndex)
        }
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        val speaker = pendingSpeakerAfterPermission
        pendingSpeakerAfterPermission = null
        if (granted && speaker != null) {
            onStartVoiceForSpeaker(speaker)
        } else if (!granted) {
            onShowToastMessage(context.getString(R.string.mic_permission_needed))
        }
    }

    fun launchSpeakerMic(speaker: SpeakerSide) {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            onStartVoiceForSpeaker(speaker)
        } else {
            pendingSpeakerAfterPermission = speaker
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header Row
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = stringResource(R.string.conversation_title),
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onBackground
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilterChip(
                    selected = uiState.autoSpeakConversation,
                    onClick = { onToggleAutoSpeak(!uiState.autoSpeakConversation) },
                    label = { Text(stringResource(R.string.conversation_auto_speak)) },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.VolumeUp,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                )
                if (uiState.conversationMessages.isNotEmpty()) {
                    IconButton(
                        onClick = onClearConversation,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("clear_conversation_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = stringResource(R.string.conversation_clear),
                            tint = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }

        // Dual Language Selector
        LanguagePairBar(
            sourceLanguage = uiState.conversationLangA,
            targetLanguage = uiState.conversationLangB,
            onSourceClick = { pickerSide = ConvPickerSide.LANG_A },
            onTargetClick = { pickerSide = ConvPickerSide.LANG_B },
            onSwapClick = onSwapLanguages
        )

        // Messages Area
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            if (uiState.conversationMessages.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f),
                        modifier = Modifier.size(72.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Rounded.Forum,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(34.dp)
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        text = stringResource(R.string.conversation_empty_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.conversation_empty_desc),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(uiState.conversationMessages, key = { it.id }) { message ->
                        ConversationBubble(
                            message = message,
                            speakingUtteranceId = speakingUtteranceId,
                            onSpeak = {
                                onSpeakMessage(
                                    message.translatedText,
                                    message.targetLang.bcp47,
                                    "conv_tts_${message.id}"
                                )
                            }
                        )
                    }
                }
            }
        }

        // Quick Text Input Bar (for quiet environments or emulators)
        LiquidGlassCard(
            shape = RoundedCornerShape(20.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = true,
                    onClick = {
                        activeQuickSpeaker = if (activeQuickSpeaker == SpeakerSide.PRIMARY) {
                            SpeakerSide.PARTNER
                        } else {
                            SpeakerSide.PRIMARY
                        }
                    },
                    label = {
                        val lang = if (activeQuickSpeaker == SpeakerSide.PRIMARY) {
                            uiState.conversationLangA
                        } else {
                            uiState.conversationLangB
                        }
                        Text(
                            text = lang.code.uppercase(),
                            fontWeight = FontWeight.Bold
                        )
                    },
                    modifier = Modifier.testTag("conv_quick_speaker_toggle")
                )

                OutlinedTextField(
                    value = quickInputText,
                    onValueChange = { quickInputText = it },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("conv_quick_text_input"),
                    placeholder = {
                        Text(
                            text = stringResource(R.string.conversation_type_hint),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp)
                )

                IconButton(
                    onClick = {
                        if (quickInputText.isNotBlank()) {
                            onSendTextTurn(activeQuickSpeaker, quickInputText)
                            quickInputText = ""
                        }
                    },
                    enabled = quickInputText.isNotBlank(),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("conv_quick_send_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.Send,
                        contentDescription = stringResource(R.string.translate_now),
                        tint = if (quickInputText.isNotBlank()) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
            }
        }

        // Dual Speaker Voice Dock
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            val listeningPrimary = speechState.isListening &&
                speechState.targetTag == "conv_${SpeakerSide.PRIMARY.name}"
            val listeningPartner = speechState.isListening &&
                speechState.targetTag == "conv_${SpeakerSide.PARTNER.name}"

            SpeakerMicButton(
                language = uiState.conversationLangA,
                isListening = listeningPrimary,
                isPrimarySide = true,
                onClick = { launchSpeakerMic(SpeakerSide.PRIMARY) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("conv_mic_primary")
            )

            SpeakerMicButton(
                language = uiState.conversationLangB,
                isListening = listeningPartner,
                isPrimarySide = false,
                onClick = { launchSpeakerMic(SpeakerSide.PARTNER) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("conv_mic_partner")
            )
        }
    }

    pickerSide?.let { side ->
        LanguagePickerSheet(
            title = stringResource(R.string.select_target_language),
            languages = LanguageCatalog.targetOptions,
            selectedCode = if (side == ConvPickerSide.LANG_A) {
                uiState.conversationLangA.code
            } else {
                uiState.conversationLangB.code
            },
            onSelect = { selected ->
                if (side == ConvPickerSide.LANG_A) {
                    onSelectLangA(selected)
                } else {
                    onSelectLangB(selected)
                }
            },
            onDismiss = { pickerSide = null }
        )
    }
}

@Composable
private fun SpeakerMicButton(
    language: SupportedLanguage,
    isListening: Boolean,
    isPrimarySide: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val containerColor = when {
        isListening -> MaterialTheme.colorScheme.secondary
        isPrimarySide -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.tertiary
    }
    val contentColor = when {
        isListening -> MaterialTheme.colorScheme.onSecondary
        isPrimarySide -> MaterialTheme.colorScheme.onPrimary
        else -> MaterialTheme.colorScheme.onTertiary
    }

    Button(
        onClick = onClick,
        shape = RoundedCornerShape(18.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = containerColor,
            contentColor = contentColor
        ),
        contentPadding = PaddingValues(vertical = 14.dp, horizontal = 12.dp),
        modifier = modifier
    ) {
        Icon(
            imageVector = if (isListening) Icons.Rounded.Stop else Icons.Rounded.Mic,
            contentDescription = language.arabicName,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = if (isListening) "استماع..." else language.arabicName,
            style = MaterialTheme.typography.titleSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun ConversationBubble(
    message: ConversationMessage,
    speakingUtteranceId: String?,
    onSpeak: () -> Unit
) {
    val isPrimary = message.speaker == SpeakerSide.PRIMARY
    val isSpeaking = speakingUtteranceId == "conv_tts_${message.id}"

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isPrimary) Arrangement.Start else Arrangement.End
    ) {
        LiquidGlassCard(
            modifier = Modifier.fillMaxWidth(0.88f),
            shape = RoundedCornerShape(22.dp),
            accentBorder = if (isPrimary) MaterialTheme.colorScheme.primary.copy(alpha = 0.55f) else null
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "${message.sourceLang.arabicName} ← ${message.targetLang.arabicName}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold
                    )

                    if (!message.isStreaming && message.translatedText.isNotBlank()) {
                        IconButton(
                            onClick = onSpeak,
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(
                                imageVector = if (isSpeaking) Icons.Rounded.Stop else Icons.AutoMirrored.Rounded.VolumeUp,
                                contentDescription = stringResource(R.string.action_speak),
                                tint = if (isSpeaking) {
                                    MaterialTheme.colorScheme.secondary
                                } else {
                                    MaterialTheme.colorScheme.primary
                                },
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }

                val srcDir = if (message.sourceLang.isRtl) LayoutDirection.Rtl else LayoutDirection.Ltr
                CompositionLocalProvider(LocalLayoutDirection provides srcDir) {
                    Text(
                        text = message.originalText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                )

                when {
                    message.errorMessage != null -> {
                        Text(
                            text = message.errorMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    message.isStreaming && message.translatedText.isBlank() -> {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(CircleShape)
                        )
                    }
                    else -> {
                        val tgtDir = if (message.targetLang.isRtl) LayoutDirection.Rtl else LayoutDirection.Ltr
                        CompositionLocalProvider(LocalLayoutDirection provides tgtDir) {
                            Text(
                                text = message.translatedText,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
            }
        }
    }
}
