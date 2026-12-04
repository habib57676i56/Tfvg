package com.example.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.SmartDisplay
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.SmartDisplay
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.R
import com.example.ui.components.LiquidGlassBackdrop
import com.example.ui.screens.ConversationScreen
import com.example.ui.screens.HistoryScreen
import com.example.ui.screens.TranslateScreen
import com.example.ui.screens.VideoTranslateScreen

const val ROUTE_TRANSLATE = "translate"
const val ROUTE_VIDEO = "video"
const val ROUTE_CONVERSATION = "conversation"
const val ROUTE_HISTORY = "history"

private data class NavDestinationItem(
    val route: String,
    val labelResId: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String
)

private val navItems = listOf(
    NavDestinationItem(
        route = ROUTE_TRANSLATE,
        labelResId = R.string.tab_translate,
        selectedIcon = Icons.Rounded.Translate,
        unselectedIcon = Icons.Outlined.Translate,
        testTag = "nav_translate"
    ),
    NavDestinationItem(
        route = ROUTE_VIDEO,
        labelResId = R.string.tab_video,
        selectedIcon = Icons.Rounded.SmartDisplay,
        unselectedIcon = Icons.Outlined.SmartDisplay,
        testTag = "nav_video"
    ),
    NavDestinationItem(
        route = ROUTE_CONVERSATION,
        labelResId = R.string.tab_conversation,
        selectedIcon = Icons.Rounded.Forum,
        unselectedIcon = Icons.Outlined.Forum,
        testTag = "nav_conversation"
    ),
    NavDestinationItem(
        route = ROUTE_HISTORY,
        labelResId = R.string.tab_history,
        selectedIcon = Icons.Rounded.History,
        unselectedIcon = Icons.Outlined.History,
        testTag = "nav_history"
    )
)

@Composable
fun TranslatorApp(
    viewModel: TranslatorViewModel = viewModel(),
    videoViewModel: VideoViewModel = viewModel()
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val speechState by viewModel.speechState.collectAsStateWithLifecycle()
    val speakingUtteranceId by viewModel.speakingUtteranceId.collectAsStateWithLifecycle()
    val historyItems by viewModel.historyItems.collectAsStateWithLifecycle()

    val videoUiState by videoViewModel.uiState.collectAsStateWithLifecycle()
    val videoSpeakingId by videoViewModel.speakingUtteranceId.collectAsStateWithLifecycle()

    val navController = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route ?: ROUTE_TRANSLATE

    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(uiState.statusBannerMessage) {
        val message = uiState.statusBannerMessage
        if (!message.isNullOrBlank()) {
            snackbarHostState.showSnackbar(message)
            viewModel.clearStatusBanner()
        }
    }

    LaunchedEffect(videoUiState.statusMessage) {
        val message = videoUiState.statusMessage
        if (!message.isNullOrBlank()) {
            snackbarHostState.showSnackbar(message)
            videoViewModel.clearStatusMessage()
        }
    }

    fun navigateToTab(route: String) {
        navController.navigate(route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    val isDark = isSystemInDarkTheme()
    val glassNavColor = if (isDark) {
        Color(0xFF102036).copy(alpha = 0.84f)
    } else {
        Color.White.copy(alpha = 0.80f)
    }

    LiquidGlassBackdrop {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val useRail = maxWidth >= 600.dp

            Scaffold(
                modifier = Modifier.fillMaxSize(),
                containerColor = Color.Transparent,
                contentWindowInsets = WindowInsets.safeDrawing,
                snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
                bottomBar = {
                    if (!useRail) {
                        NavigationBar(
                            containerColor = glassNavColor,
                            tonalElevation = 0.dp,
                            windowInsets = WindowInsets.navigationBars,
                            modifier = Modifier.clip(
                                RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)
                            )
                        ) {
                            navItems.forEach { item ->
                                val selected = currentRoute == item.route
                                NavigationBarItem(
                                    selected = selected,
                                    onClick = { navigateToTab(item.route) },
                                    icon = {
                                        Icon(
                                            imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                                            contentDescription = stringResource(item.labelResId)
                                        )
                                    },
                                    label = { Text(stringResource(item.labelResId)) },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = MaterialTheme.colorScheme.primary,
                                        selectedTextColor = MaterialTheme.colorScheme.primary,
                                        indicatorColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f)
                                    ),
                                    modifier = Modifier.testTag(item.testTag)
                                )
                            }
                        }
                    }
                }
            ) { innerPadding ->
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                ) {
                    if (useRail) {
                        NavigationRail(
                            containerColor = glassNavColor,
                            modifier = Modifier.fillMaxHeight()
                        ) {
                            navItems.forEach { item ->
                                val selected = currentRoute == item.route
                                NavigationRailItem(
                                    selected = selected,
                                    onClick = { navigateToTab(item.route) },
                                    icon = {
                                        Icon(
                                            imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                                            contentDescription = stringResource(item.labelResId)
                                        )
                                    },
                                    label = { Text(stringResource(item.labelResId)) },
                                    modifier = Modifier.testTag(item.testTag)
                                )
                            }
                        }
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                        contentAlignment = Alignment.TopCenter
                    ) {
                        NavHost(
                            navController = navController,
                            startDestination = ROUTE_TRANSLATE,
                            modifier = Modifier
                                .fillMaxSize()
                                .widthIn(max = 780.dp)
                        ) {
                            composable(ROUTE_TRANSLATE) {
                                TranslateScreen(
                                    uiState = uiState,
                                    speechState = speechState,
                                    speakingUtteranceId = speakingUtteranceId,
                                    onSourceTextChanged = viewModel::onSourceTextChanged,
                                    onTranslateNow = viewModel::translateImmediately,
                                    onClearSource = viewModel::clearSourceText,
                                    onSelectSourceLanguage = viewModel::selectSourceLanguage,
                                    onSelectTargetLanguage = viewModel::selectTargetLanguage,
                                    onSwapLanguages = viewModel::swapLanguages,
                                    onSelectTone = viewModel::selectTone,
                                    onSelectEngine = viewModel::selectEngine,
                                    onToggleAutoTranslate = viewModel::toggleAutoTranslateTyping,
                                    onStartVoiceInput = viewModel::startVoiceTranslationForMain,
                                    onImageUriSelected = viewModel::translateImageUri,
                                    onCameraBitmapCaptured = viewModel::translateBitmap,
                                    onSpeakText = viewModel::speakText,
                                    onToggleFavorite = viewModel::toggleCurrentTranslationFavorite,
                                    onRequestInsights = viewModel::requestInsights,
                                    onShowToastMessage = viewModel::showStatusMessage
                                )
                            }

                            composable(ROUTE_VIDEO) {
                                VideoTranslateScreen(
                                    uiState = videoUiState,
                                    speakingUtteranceId = videoSpeakingId,
                                    onUrlInputChanged = videoViewModel::onUrlInputChanged,
                                    onLoadAndTranslateLink = videoViewModel::loadAndTranslateLink,
                                    onLocalVideoSelected = videoViewModel::loadLocalVideo,
                                    onSelectTargetLanguage = videoViewModel::selectTargetLanguage,
                                    onSelectTone = videoViewModel::selectTone,
                                    onToggleSubtitles = videoViewModel::toggleSubtitles,
                                    onToggleLiveDubbing = videoViewModel::toggleLiveDubbing,
                                    onToggleShowOriginal = videoViewModel::toggleShowOriginal,
                                    onSpeakCue = videoViewModel::speakCue,
                                    onStopSpeaking = { videoViewModel.ttsManager.stop() },
                                    onRetryTranslation = videoViewModel::retryActiveVideoTranslation,
                                    onExportSrt = videoViewModel::exportSrt,
                                    onExportMp4 = videoViewModel::exportMp4,
                                    onDismissExportState = videoViewModel::dismissExportState,
                                    buildShareTranscript = videoViewModel::buildShareTranscript,
                                    onShowMessage = { msg ->
                                        videoViewModel.ttsManager.stop()
                                        viewModel.showStatusMessage(msg)
                                    }
                                )
                            }

                            composable(ROUTE_CONVERSATION) {
                                ConversationScreen(
                                    uiState = uiState,
                                    speechState = speechState,
                                    speakingUtteranceId = speakingUtteranceId,
                                    onSelectLangA = viewModel::setConversationLanguageA,
                                    onSelectLangB = viewModel::setConversationLanguageB,
                                    onSwapLanguages = viewModel::swapConversationLanguages,
                                    onToggleAutoSpeak = viewModel::toggleAutoSpeakConversation,
                                    onStartVoiceForSpeaker = viewModel::startConversationVoice,
                                    onSendTextTurn = viewModel::sendConversationTurn,
                                    onSpeakMessage = viewModel::speakText,
                                    onClearConversation = viewModel::clearConversation,
                                    onShowToastMessage = viewModel::showStatusMessage
                                )
                            }

                            composable(ROUTE_HISTORY) {
                                HistoryScreen(
                                    items = historyItems,
                                    searchQuery = uiState.historySearchQuery,
                                    showFavoritesOnly = uiState.showFavoritesOnly,
                                    speakingUtteranceId = speakingUtteranceId,
                                    onSearchQueryChanged = viewModel::onHistorySearchQueryChanged,
                                    onToggleFavoritesOnly = viewModel::toggleFavoritesFilter,
                                    onClearNonFavorites = viewModel::clearNonFavoriteHistory,
                                    onToggleFavorite = viewModel::toggleHistoryFavorite,
                                    onDeleteItem = viewModel::deleteHistoryItem,
                                    onOpenItem = { entry ->
                                        viewModel.loadHistoryEntryIntoTranslator(entry)
                                        navigateToTab(ROUTE_TRANSLATE)
                                    },
                                    onSpeakText = viewModel::speakText,
                                    onShowToastMessage = viewModel::showStatusMessage
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
