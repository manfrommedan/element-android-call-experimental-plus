/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

@file:OptIn(ExperimentalLayoutApi::class)

package io.element.android.call.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.accessibility.AccessibilityManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsIgnoringVisibility
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.systemBarsIgnoringVisibility
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.element.android.call.api.ElementCallConnection
import io.element.android.call.api.ElementCallHandRequestFailure
import io.element.android.call.api.audio.CallAudioDeviceType
import io.element.android.call.api.rtc.MatrixRtcStreamKind
import io.element.android.call.api.rtc.MatrixRtcStreamRef
import io.element.android.call.ui.preview.ElementCallPreview
import io.element.android.call.ui.preview.PreviewsDayNight
import io.element.android.call.ui.theme.ElementCallAvatar
import io.element.android.call.ui.theme.ElementCallTheme

/**
 * The call, as a product rather than as an instrument.
 *
 * Spotlight above a strip, per the design: one member large - whoever is talking - and everyone else
 * in a grid below. The diagnostics screen this replaces is still reachable from developer settings,
 * because it is what the RTC library feedback was written from.
 */
@Composable
fun ElementCallScreen(
    state: ElementCallScreenState,
    modifier: Modifier = Modifier,
) {
    // Painted from this component's palette, not Material's default, which comes from the host's
    // theme: in a light-themed app the call screen would otherwise be white wherever the tiles do not
    // cover it - the connecting placeholder, and the letterboxing around a portrait video.
    Surface(
        modifier = modifier.fillMaxSize(),
        color = ElementCallTheme.colors.bgCanvas,
    ) {
        // A failed call is over: nothing of it is left to draw but why, and the way out (034 R27).
        val failed = state.connection as? ElementCallConnection.Failed
        if (failed != null) {
            // The bars as the call drew them: left to the window, the status bar's icons went dark on the dark canvas.
            CallSystemBars(isStatusBarHidden = false)
            CallFailure(
                failed = failed,
                joiningFormat = state.joiningFormat,
                onClose = { state.eventSink(ElementCallScreenEvent.HangUp) },
                onUseRoomState = { state.eventSink(ElementCallScreenEvent.UseRoomStateAndClose) },
                // The call is over before the user leaves: nothing resumes on the way back (042 C3).
                onOpenSettings = {
                    state.eventSink(ElementCallScreenEvent.OpenAppSettings)
                    state.eventSink(ElementCallScreenEvent.HangUp)
                },
            )
            return@Surface
        }
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val isLandscape = maxWidth > maxHeight
            // The control bar floats over the bottom of the stage in both orientations (spec 003
            // R43), so the stage is told how much of its bottom the bar covers and scrolls its last
            // row clear of it (R44).
            val nativeDock = state.isNativePlusEnabled && state.lobby == null
            val canInspect = nativeDock && state.isDm && state.memberCount <= 2 && state.connection == ElementCallConnection.Connected &&
                !state.isLeavingForPictureInPicture
            var showReception by remember(canInspect, state.connectedAtElapsedMs) { mutableStateOf(false) }
            val inspect = if (canInspect) {
                Modifier.clickable(onClickLabel = stringResource(R.string.element_call_reception_android)) { showReception = true }
            } else {
                Modifier
            }
            if (showReception) ReceptionDialog(state, onDismiss = { showReception = false })
            val controlInsets = if (nativeDock) {
                WindowInsets.systemBarsIgnoringVisibility.union(WindowInsets.displayCutout)
            } else {
                WindowInsets.systemBarsIgnoringVisibility
            }
            val systemBars = controlInsets.asPaddingValues()
            val bottomInset = LocalCallStageTestHooks.current?.bottomInset ?: if (nativeDock) {
                systemBars.calculateBottomPadding()
            } else {
                WindowInsets.systemBars.asPaddingValues().calculateBottomPadding()
            }
            // Sideways, under the preview, the lobby's controls left it a strip: they take a column at the end instead.
            val isLobbySplit = isLandscape && state.lobby != null
            val lobbyPanelWidth = minOf(LOBBY_PANEL_WIDTH, maxWidth / 2)
            // Grown back to the full width at Join, never on a rotation; the same stage, so our renderer stays (045 R49).
            val lobbyPanelShare = remember(isLandscape) { Animatable(if (isLobbySplit) 1f else 0f) }
            LaunchedEffect(isLobbySplit) { lobbyPanelShare.animateTo(if (isLobbySplit) 1f else 0f) }
            val stageWidth = maxWidth - lobbyPanelWidth * lobbyPanelShare.value
            val availableWidth = maxWidth - systemBars.calculateLeftPadding(LayoutDirection.Ltr) - systemBars.calculateRightPadding(LayoutDirection.Ltr)
            val dock = if (nativeDock) {
                videoDockLayout(availableWidth, maxHeight - systemBars.calculateTopPadding() - bottomInset, isLandscape, LocalDensity.current.fontScale)
            } else {
                VideoDockLayout.Compact
            }
            val showLocalAudio = nativeDock && state.isDm && state.memberCount <= 2 && state.connection == ElementCallConnection.Connected
            val compactAudio = maxHeight < 360.dp || LocalDensity.current.fontScale > 1.5f || availableWidth < 280.dp
            // The lobby's Join line sits under the bar, and the preview's frame stays clear of both (045 R9).
            val controlsClearance = when {
                isLobbySplit -> bottomInset
                state.lobby != null -> CONTROLS_HEIGHT + bottomInset + JOIN_SECTION_HEIGHT
                dock == VideoDockLayout.Narrow -> CONTROLS_HEIGHT + bottomInset + BUTTON_SIZE + BUTTON_GAP
                dock.labelled -> CONTROLS_HEIGHT + bottomInset + CAPTION_HEIGHT
                else -> CONTROLS_HEIGHT + bottomInset
            } + if (showLocalAudio) LOCAL_AUDIO_HEIGHT else 0.dp
            // The stage has the same bounds in every arrangement, fullscreen included, and the chrome
            // floats over it: a stage that moved or resized when a tile went fullscreen would take the
            // whole grid with it on the first frame of the move (spec 000 R7). Held upright, the top
            // bar is opaque and the grid is arranged below it; held sideways it floats over the tiles,
            // because stacked, the two bars take about two fifths of a phone's landscape height,
            // which is exactly the height the video wanted. One call site, so the scroll offset, the
            // linger and the rest of what the stage remembers survive rotation and fullscreen (003 R63, R66).
            // Ignoring visibility, because the status bar comes and goes with the chrome in landscape
            // (spec 014 R8) and nothing the stage is given may change with the chrome (R4).
            val statusBarTop = if (nativeDock) {
                systemBars.calculateTopPadding()
            } else {
                WindowInsets.statusBarsIgnoringVisibility.asPaddingValues().calculateTopPadding()
            }
            // Kept while the bar is not drawn, so the grid does not move under a fullscreen tile.
            var bannerHeight by remember { mutableStateOf(0.dp) }
            // Kept for the whole lobby, empty or not, so the preview never moves as people come and go (045 R9, R42).
            val lobbySummaryHeight = if (state.lobby != null) LOBBY_SUMMARY_HEIGHT else 0.dp
            val topClearance = if (isLandscape) 0.dp else statusBarTop + TOP_BAR_HEIGHT + bannerHeight + lobbySummaryHeight
            val density = LocalDensity.current
            // Opened by a tap on the lobby's refused microphone or its blocked Join (045 R27).
            var isMicrophoneDialogShown by remember { mutableStateOf(false) }
            // The picker outlives the animated controls, including a change between compact and labelled layouts.
            var showAudioPicker by remember(state.audioDevices.isEmpty(), state.isLeavingForPictureInPicture) { mutableStateOf(false) }
            if (showAudioPicker) {
                AudioDevicePicker(
                    devices = state.audioDevices,
                    nativePlus = state.isNativePlusEnabled,
                    selectedDevice = state.selectedAudioDevice,
                    onSelect = { state.eventSink(ElementCallScreenEvent.SelectAudioDevice(it)) },
                    onDismiss = { showAudioPicker = false },
                )
            }
            val controls = @Composable { controlsModifier: Modifier ->
                Box(
                    modifier = controlsModifier
                        .fillMaxWidth()
                        // Behind the floating controls, so they stay readable over a bright tile.
                        .background(Brush.verticalGradient(listOf(Color.Transparent, ElementCallTheme.colors.controlsScrim))),
                ) {
                    Column(
                        modifier = Modifier.windowInsetsPadding(controlInsets),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        AnimatedVisibility(visible = state.showsRaisedHandBanner, enter = fadeIn(), exit = fadeOut()) {
                            ElementCallRaisedHandBanner(
                                isEnabled = state.isRaiseHandEnabled,
                                onLower = { state.eventSink(ElementCallScreenEvent.ToggleRaisedHand) },
                            )
                        }
                        if (showLocalAudio) {
                            LocalAudioStatus(state, compact = compactAudio)
                        }
                        CallControlsBar(
                            state = state,
                            onExplainMicrophone = { isMicrophoneDialogShown = true },
                            onPickAudio = { showAudioPicker = true },
                            dock = dock,
                        )
                        // Fades at the tap, with the bar growing its other buttons in place (045 R24).
                        var lastLobby by remember { mutableStateOf(state.lobby) }
                        state.lobby?.let { lastLobby = it }
                        AnimatedVisibility(visible = state.lobby != null, enter = fadeIn(), exit = fadeOut() + shrinkVertically()) {
                            lastLobby?.let {
                                CallLobbyJoinSection(
                                    lobby = it,
                                    eventSink = state.eventSink,
                                    onExplainMicrophone = { isMicrophoneDialogShown = true },
                                    nativePlus = state.isNativePlusEnabled,
                                )
                            }
                        }
                    }
                }
            }
            val reduceMotion = rememberReduceMotion()
            val microphoneAction = (state.lobby as? ElementCallLobbyState.Ready)?.microphoneAction
            if (isMicrophoneDialogShown && microphoneAction != null) {
                MicrophoneNeededDialog(
                    action = microphoneAction,
                    onAction = {
                        isMicrophoneDialogShown = false
                        state.eventSink(
                            when (microphoneAction) {
                                ElementCallLobbyMicrophoneAction.ALLOW -> ElementCallScreenEvent.RequestMicrophonePermission
                                ElementCallLobbyMicrophoneAction.OPEN_SETTINGS -> ElementCallScreenEvent.OpenAppSettings
                            }
                        )
                    },
                    onDismiss = { isMicrophoneDialogShown = false },
                )
            }
            ReportScreenReader(state.eventSink)
            ReportScreenStopped {
                showAudioPicker = false
                state.eventSink(it)
            }
            val fullscreen = state.fullscreenTile
            // One to one, the picture is the whole screen, so upright too the top bar goes with the
            // control bar; with any other count it stays (019 R30, 014 R30).
            val isFullBleed = SmallCallLayout.isFullBleed(state.tiles)
            val isTopBarHideable = isLandscape || isFullBleed
            // Held sideways the status bar stays away, chrome or not: over the picture it has no
            // background of its own, and it tells nothing worth the strip it takes (014 R8, as proposed).
            // One to one upright, it leaves with the top bar.
            CallSystemBars(isStatusBarHidden = isLandscape || isFullBleed && !state.isStageChromeVisible)
            val keepMuteVisible = showLocalAudio && (state.isMicrophoneMuted || state.microphoneCaptureFailed) &&
                !state.isStageChromeVisible && fullscreen == null
            val floatingInsets = FloatingInsets(
                left = systemBars.calculateLeftPadding(LayoutDirection.Ltr),
                top = when {
                    isLandscape -> if (state.isStageChromeVisible) statusBarTop + TOP_BAR_HEIGHT else 0.dp
                    // Into the room the top bar leaves, short of the status bar's strip.
                    isFullBleed && !state.isStageChromeVisible -> statusBarTop - topClearance
                    else -> 0.dp
                },
                right = if (isLobbySplit) 0.dp else systemBars.calculateRightPadding(LayoutDirection.Ltr),
                bottom = when {
                    state.isStageChromeVisible -> controlsClearance
                    showLocalAudio -> bottomInset + LOCAL_AUDIO_HEIGHT
                    else -> bottomInset
                },
            )

            Box(modifier = Modifier.fillMaxSize()) {
                if (state.tiles.isEmpty()) {
                    ConnectingPlaceholder(state)
                } else {
                    ReportStageOrientation(isLandscape = isLandscape, eventSink = state.eventSink)
                    // Across the panel too, or the stage's edge would cut it.
                    val isGlowShared = lobbyPanelShare.value > 0f
                    if (isGlowShared) StageGlowBand(Modifier.align(Alignment.BottomCenter))
                    CallStage(
                        state = state,
                        controlsClearance = controlsClearance,
                        topClearance = topClearance,
                        fullscreenTop = statusBarTop,
                        floatingInsets = floatingInsets,
                        modifier = Modifier.fillMaxHeight().width(stageWidth),
                        drawsGlow = !isGlowShared,
                    )
                }
                // All the chrome, gone at once rather than slid away when the system is about to shrink the
                // screen into the floating window: what it shrinks should be the call, not its controls.
                val chromeAlpha = if (state.isLeavingForPictureInPicture) 0f else 1f
                // Over the stage and a fullscreen tile, under the controls, with or without them (037 R8).
                // Not at all with animations removed: the sounds still play, from the controller (R6).
                if (!reduceMotion) {
                    ElementCallReactionsOverlay(
                        reactions = state.reactions,
                        modifier = Modifier.fillMaxSize().graphicsLayer { alpha = chromeAlpha },
                    )
                }
                Box(modifier = Modifier.fillMaxSize().graphicsLayer { alpha = chromeAlpha }) {
                    if (!isTopBarHideable) {
                        // Faded rather than removed when a tile goes fullscreen, in step with the stage's scrim: removed
                        // at once, the rows scrolled under it showed until the growing tile covered them (000 R7).
                        AnimatedVisibility(
                            visible = fullscreen == null,
                            enter = fadeIn(tween(FULLSCREEN_SCRIM_OUT_MS)),
                            exit = fadeOut(tween(FULLSCREEN_SCRIM_IN_MS)),
                        ) {
                            // Opaque, so a row scrolled up passes under it; a drag on it is its own, as on the controls (003 B10).
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(ElementCallTheme.colors.bgCanvas)
                                    .scrollable(rememberScrollableState { it }, Orientation.Vertical)
                                    .statusBarsPadding(),
                            ) {
                                CallTopBar(state, inspect, modifier = Modifier.height(TOP_BAR_HEIGHT))
                                ScreenShareBanner(
                                    state = state,
                                    modifier = Modifier
                                        .align(Alignment.CenterHorizontally)
                                        .onSizeChanged { bannerHeight = with(density) { it.height.toDp() } },
                                )
                                // Above the preview, in a space the lobby always keeps (045 R41, Q8).
                                CallLobbySummary(state, modifier = Modifier.align(Alignment.CenterHorizontally))
                            }
                        }
                    }
                    if (fullscreen != null) {
                        // A tile filling the stage, with no chrome but the HUD when asked for (spec 000 R1, R8).
                        // The status bar keeps the canvas behind it rather than the grid rows under the bar.
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .windowInsetsTopHeight(WindowInsets.statusBarsIgnoringVisibility)
                                .background(ElementCallTheme.colors.bgCanvas),
                        )
                        if (state.isFullscreenChromeVisible) {
                            Box(modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBarsIgnoringVisibility)) {
                                CallFullscreenChrome(
                                    tile = fullscreen,
                                    onExitFullscreen = { state.eventSink(ElementCallScreenEvent.ExitFullscreen) },
                                    controls = controls,
                                )
                            }
                        }
                    } else if (isTopBarHideable) {
                        // Both bars over the picture, shown and hidden as one (014 R1, R2; 019 R30).
                        StageChrome(isVisible = state.isStageChromeVisible, edge = Alignment.Top, reduceMotion = reduceMotion) {
                            Box {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(statusBarTop + TOP_BAR_HEIGHT + TOP_SCRIM_EXTENT)
                                        .background(Brush.verticalGradient(listOf(ElementCallTheme.colors.controlsScrim, Color.Transparent))),
                                )
                                CallTopBar(state, inspect, modifier = Modifier.windowInsetsPadding(controlInsets))
                            }
                        }
                        // The banner is not chrome: it stays, and takes the top bar's place while that is away (R3).
                        val bannerTop by animateDpAsState(
                            targetValue = if (state.isStageChromeVisible) TOP_BAR_HEIGHT else 0.dp,
                            animationSpec = tween(CHROME_SLIDE_MS),
                            label = "bannerTop",
                        )
                        // Stacked so a share that is still running when the call becomes one-to-one does
                        // not draw its banner through the duration.
                        Column(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .windowInsetsPadding(WindowInsets.systemBarsIgnoringVisibility)
                                .padding(top = bannerTop),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            ScreenShareBanner(state = state)
                            if (!isLobbySplit) CallLobbySummary(state)
                            AnimatedVisibility(
                                visible = state.isStageChromeVisible,
                                enter = fadeIn(tween(CHROME_SLIDE_MS)),
                                exit = fadeOut(tween(CHROME_SLIDE_MS))
                            ) {
                                CallDurationLabel(state = state)
                            }
                        }
                        if (isLobbySplit) {
                            CallLobbyPanel(
                                state = state,
                                onExplainMicrophone = { isMicrophoneDialogShown = true },
                                modifier = Modifier
                                    .align(Alignment.CenterEnd)
                                    .width(lobbyPanelWidth),
                            )
                        } else {
                            StageChrome(
                                isVisible = state.isStageChromeVisible,
                                edge = Alignment.Bottom,
                                reduceMotion = reduceMotion,
                                modifier = Modifier.align(Alignment.BottomCenter),
                            ) {
                                controls(Modifier)
                            }
                        }
                    } else {
                        CallDurationLabel(
                            state = state,
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = topClearance + 12.dp),
                        )
                        // Upright only the control bar goes; the top bar stays (014 R30).
                        StageChrome(
                            isVisible = state.isStageChromeVisible,
                            edge = Alignment.Bottom,
                            reduceMotion = reduceMotion,
                            modifier = Modifier.align(Alignment.BottomCenter),
                        ) {
                            controls(Modifier)
                        }
                    }
                }
                if (keepMuteVisible && !state.isLeavingForPictureInPicture) {
                    Box(Modifier.align(Alignment.BottomCenter).padding(bottom = bottomInset)) {
                        LocalAudioStatus(state, compact = true)
                    }
                }
                // Over the stage, under what sits at its top: the duration, or the fullscreen tile's exit (034 R35).
                CallInterruptions(
                    interruptions = state.interruptions,
                    isIndicatorVisible = if (fullscreen != null) state.isFullscreenChromeVisible else state.isStageChromeVisible,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(
                            top = when {
                                fullscreen != null -> statusBarTop + 8.dp
                                isTopBarHideable -> statusBarTop + TOP_BAR_HEIGHT + INTERRUPTIONS_BELOW_DURATION
                                else -> topClearance + INTERRUPTIONS_BELOW_DURATION
                            },
                        ),
                )
            }
        }
    }
    if (state.isSettingsSheetDrawn) {
        when (state.settingsSheet) {
            ElementCallSettingsSheet.PREFERENCES -> ElementCallPreferencesSheet(state = state)
            ElementCallSettingsSheet.DEVELOPER_OPTIONS -> ElementCallDeveloperOptionsSheet(state = state)
            null -> Unit
        }
    }
    when (state.presentedSheet) {
        ElementCallSheet.MORE -> ElementCallMoreSheet(state = state)
        ElementCallSheet.REACTIONS -> ElementCallReactionPicker(state = state)
        null -> Unit
    }
    state.handRequestFailure?.let { failure ->
        HandRequestFailureDialog(failure = failure, onDismiss = { state.eventSink(ElementCallScreenEvent.DismissHandRequestFailure) })
    }
}

/**
 * Chrome that slides off the [edge] it sits on, or fades with animations removed (spec 014 R25).
 *
 * Removed once hidden, so it takes no touches and TalkBack cannot reach it, and moved as a whole, so
 * the buttons travel with their background.
 */
@Composable
private fun StageChrome(
    isVisible: Boolean,
    edge: Alignment.Vertical,
    reduceMotion: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val fromTop = edge == Alignment.Top
    val enter: EnterTransition
    val exit: ExitTransition
    if (reduceMotion) {
        enter = fadeIn(tween(CHROME_SLIDE_MS))
        exit = fadeOut(tween(CHROME_SLIDE_MS))
    } else {
        enter = slideInVertically(tween(CHROME_SLIDE_MS)) { if (fromTop) -it else it } + fadeIn(tween(CHROME_SLIDE_MS))
        exit = slideOutVertically(tween(CHROME_SLIDE_MS)) { if (fromTop) -it else it } + fadeOut(tween(CHROME_SLIDE_MS))
    }
    AnimatedVisibility(visible = isVisible, modifier = modifier, enter = enter, exit = exit) {
        content()
    }
}

/** Tells the presenter the stage is up, and each time it changes shape after that (014 R10 to R12). */
@Composable
private fun ReportStageOrientation(isLandscape: Boolean, eventSink: (ElementCallScreenEvent) -> Unit) {
    val currentEventSink by rememberUpdatedState(eventSink)
    val hasAppeared = remember { mutableStateOf(false) }
    LaunchedEffect(isLandscape) {
        currentEventSink(if (hasAppeared.value) StageChromeEvent.StageRotated(isLandscape) else StageChromeEvent.StageAppeared(isLandscape))
        hasAppeared.value = true
    }
}

/** Tells the presenter whether TalkBack is exploring the screen, which keeps the chrome up (014 R24). */
@Composable
private fun ReportScreenReader(eventSink: (ElementCallScreenEvent) -> Unit) {
    val context = LocalContext.current
    val currentEventSink by rememberUpdatedState(eventSink)
    DisposableEffect(context) {
        val manager = context.getSystemService(AccessibilityManager::class.java)
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { currentEventSink(StageChromeEvent.ScreenReaderChanged(it)) }
        currentEventSink(StageChromeEvent.ScreenReaderChanged(manager?.isTouchExplorationEnabled == true))
        manager?.addTouchExplorationStateChangeListener(listener)
        onDispose { manager?.removeTouchExplorationStateChangeListener(listener) }
    }
}

/** Tells the presenter the screen has gone to the background, which closes the bar's sheets (009 R27). */
@Composable
private fun ReportScreenStopped(eventSink: (ElementCallScreenEvent) -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentEventSink by rememberUpdatedState(eventSink)
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) currentEventSink(StageChromeEvent.ScreenStopped) }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
}

/**
 * The screen's system bars: light icons, since the call is always dark, and the status bar hidden
 * while asked to (014 R8). The host's appearance and its status bar come back when the screen goes.
 *
 * The icons are asked for again on every change, because a rotation or the status bar coming back
 * can restore the window's own appearance underneath us.
 */
@Composable
private fun CallSystemBars(isStatusBarHidden: Boolean) {
    if (LocalInspectionMode.current) return
    val view = LocalView.current
    val window = remember(view) { view.context.findActivity()?.window } ?: return
    val controller = remember(window, view) { WindowCompat.getInsetsController(window, view) }
    DisposableEffect(controller) {
        val wasLightStatusBars = controller.isAppearanceLightStatusBars
        val wasLightNavigationBars = controller.isAppearanceLightNavigationBars
        onDispose {
            controller.show(WindowInsetsCompat.Type.statusBars())
            controller.isAppearanceLightStatusBars = wasLightStatusBars
            controller.isAppearanceLightNavigationBars = wasLightNavigationBars
        }
    }
    val orientation = LocalConfiguration.current.orientation
    DisposableEffect(controller, isStatusBarHidden, orientation) {
        if (isStatusBarHidden) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.statusBars())
        } else {
            controller.show(WindowInsetsCompat.Type.statusBars())
        }
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
        onDispose {}
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** Settings, Accessibility, Remove animations: Android's reduce motion (014 R25). */
@Composable
internal fun rememberReduceMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) { Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }
}

/**
 * Who the call is with, centred as the design has it, with the way out of the screen at the start
 * and the overflow menu at the end.
 *
 * In a DM the room's name *is* the other person's name, but it arrives asynchronously, so until it
 * does the person in the spotlight stands in for it rather than leaving the bar blank.
 */
@Composable
private fun CallTopBar(state: ElementCallScreenState, inspect: Modifier, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 4.dp),
    ) {
        val buttonBackground = when {
            state.isNativePlusEnabled && state.lobby == null -> Modifier.callSurface(CircleShape)
            state.isNativePlusEnabled -> Modifier.background(Color.Black.copy(alpha = 0.48f), CircleShape)
            else -> Modifier
        }
        if (state.lobby != null && state.isNativePlusEnabled) {
            IconButton(
                onClick = { state.eventSink(ElementCallScreenEvent.HangUp) },
                modifier = Modifier.align(Alignment.CenterStart).then(buttonBackground).testTag(ElementCallTestTags.LOBBY_CLOSE),
            ) {
                Icon(
                    imageVector = ElementCallTheme.icons.close,
                    contentDescription = stringResource(R.string.element_call_action_close),
                    tint = ElementCallTheme.colors.iconPrimary,
                )
            }
        } else if (state.lobby != null) {
            // "Close", never minimise: the lobby is not a call to come back to (045 R20).
            TextButton(
                onClick = { state.eventSink(ElementCallScreenEvent.HangUp) },
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .testTag(ElementCallTestTags.LOBBY_CLOSE),
            ) {
                Text(
                    text = stringResource(R.string.element_call_action_close),
                    style = ElementCallTheme.typography.bodyLgMedium,
                    color = ElementCallTheme.colors.textPrimary,
                )
            }
        } else {
            IconButton(
                onClick = { state.eventSink(ElementCallScreenEvent.Minimize) },
                modifier = Modifier.align(Alignment.CenterStart).then(buttonBackground),
            ) {
                Icon(
                    imageVector = ElementCallTheme.icons.minimize,
                    contentDescription = stringResource(R.string.element_call_a11y_minimize_call),
                    tint = ElementCallTheme.colors.iconPrimary,
                )
            }
        }
        CallSettingsMenu(
            state = state,
            modifier = Modifier.align(Alignment.CenterEnd).then(buttonBackground),
        )
        if (state.hasVideoTitle) {
            VideoIdentity(
                state = state,
                modifier = Modifier.align(Alignment.Center).padding(horizontal = TOP_BAR_BUTTON_ROOM).then(inspect),
            )
            return@Box
        }
        val calling = state.connection as? ElementCallConnection.Calling
        val directHeader = state.isNativePlusEnabled && calling != null && !state.isLeavingForPictureInPicture
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .align(Alignment.Center)
                // Room for the buttons on both sides, so the title is centred on the screen rather
                // than on what is left of it.
                .padding(horizontal = TOP_BAR_BUTTON_ROOM)
                .then(inspect)
                .then(
                    if (directHeader) {
                        Modifier.callSurface(RoundedCornerShape(18.dp))
                            .padding(horizontal = 12.dp, vertical = 3.dp)
                    } else {
                        Modifier
                    }
                ),
        ) {
            val showCount = state.showsGroupCountInTitle
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Text(
                    text = state.headerTitle(),
                    modifier = if (showCount) Modifier.weight(1f, fill = false) else Modifier,
                    style = if (directHeader) ElementCallTheme.typography.bodyMdMedium else ElementCallTheme.typography.bodyLgMedium,
                    color = if (directHeader) ElementCallTheme.colors.onOverlay else ElementCallTheme.colors.textPrimary,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (showCount) MemberCountPill(state.memberCount)
            }
            if (calling != null) {
                CallingLabel(isAudioCall = state.isAudioCall, waitingForAnswer = state.isNativePlusEnabled && calling.isRinging)
            }
            // From the lobby our tile is already on the stage, so the joining state is said here, not by a placeholder (045 R23).
            if (state.isJoiningFromLobby) {
                Text(
                    text = state.connection.label(),
                    style = ElementCallTheme.typography.bodySmRegular,
                    color = ElementCallTheme.colors.textSecondary,
                )
            }
        }
    }
}

@Composable
private fun VideoIdentity(state: ElementCallScreenState, modifier: Modifier) {
    val peer = state.tiles.firstOrNull { !it.isLocal && !it.isScreenShare && it.ring == null }
    val colors = ElementCallTheme.colors
    val inlineDetails = state.inlineVideoDetails
    val speaking = peer != null && peer.isActiveSpeaker && peer.hasDetail && !peer.isMuted && !peer.isMediaInterrupted
    Row(
        modifier = modifier.width(288.dp).height(48.dp).callSurface(CircleShape).padding(start = 6.dp, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (peer != null && LocalConfiguration.current.screenWidthDp >= 320 && LocalDensity.current.fontScale <= 1.5f) {
            val ring = if (speaking) colors.borderSpeakingAvatar else remember(colors.onOverlay) { SolidColor(colors.onOverlay.copy(alpha = 0.24f)) }
            Box(
                modifier = Modifier.size(36.dp).border(1.5.dp, ring, CircleShape).clearAndSetSemantics {},
                contentAlignment = Alignment.Center,
            ) {
                ElementCallAvatar(peer.userId, peer.roomMember, 30.dp)
            }
        }
        Column(Modifier.weight(1f)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    state.headerTitle(),
                    modifier = Modifier.weight(1f, fill = false),
                    color = colors.onOverlay,
                    style = if (LocalDensity.current.fontScale > 1.5f) ElementCallTheme.typography.bodySmMedium else ElementCallTheme.typography.bodyMdMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (peer != null && peer.hasDetail && peer.isMuted) {
                    Icon(
                        imageVector = ElementCallTheme.icons.microphoneOff,
                        contentDescription = stringResource(R.string.element_call_peer_mic_off_android),
                        tint = colors.onOverlay,
                        modifier = Modifier.size(14.dp),
                    )
                } else if (peer != null && !peer.isMediaInterrupted && !rememberReduceMotion()) {
                    VoiceMeter(peer.backdropLevel(true, state.audioLevels[peer.memberId]?.level)?.voiceIntensity() ?: 0f)
                }
            }
            if (inlineDetails) DurationAndOutput(state, compact = true)
        }
    }
}

@Composable
private fun ElementCallScreenState.headerTitle(): String {
    if (!isNativePlusEnabled || !isDm) return roomName ?: spotlightTile?.displayName.orEmpty()
    // The local preview may be the only tile before the remote member arrives.
    return roomName?.takeIf(String::isNotBlank)
        ?: tiles.firstOrNull { !it.isLocal && !it.isScreenShare }?.displayName?.takeIf(String::isNotBlank)
        ?: stringResource(if (isAudioCall && !isCameraEnabled) R.string.element_call_voice_title_android else R.string.element_call_video_title_android)
}

/** "Calling…" with the call's type, under the room's name while a DM call rings (030 R14). */
@Composable
private fun CallingLabel(isAudioCall: Boolean, waitingForAnswer: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            imageVector = if (isAudioCall) ElementCallTheme.icons.voiceCall else ElementCallTheme.icons.cameraOn,
            contentDescription = null,
            tint = ElementCallTheme.colors.iconSecondary,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = stringResource(if (waitingForAnswer) R.string.element_call_waiting_for_answer_android else R.string.element_call_calling),
            style = ElementCallTheme.typography.bodySmRegular,
            color = ElementCallTheme.colors.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 4.dp),
        )
    }
}

private val ElementCallScreenState.hasVideoTitle: Boolean
    get() = isNativePlusEnabled && isDm && memberCount <= 2 && connection == ElementCallConnection.Connected && !isLeavingForPictureInPicture

private val ElementCallScreenState.inlineVideoDetails: Boolean
    @Composable get() = hasVideoTitle && LocalDensity.current.fontScale <= 1.05f && LocalConfiguration.current.screenWidthDp >= 360

/**
 * How long the call has run, over the top of the stage.
 *
 * Only in a direct message. The design puts it there because there is nothing else to say about a
 * call with two people in it; a group call has the member count in the spotlight instead.
 */
@Composable
private fun CallDurationLabel(state: ElementCallScreenState, modifier: Modifier = Modifier) {
    val isConnected = state.connection is ElementCallConnection.Connected
    if (!state.isDm || !isConnected || state.inlineVideoDetails) return
    DurationAndOutput(
        state = state,
        compact = state.hasVideoTitle,
        modifier = modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(ElementCallTheme.colors.overlayScrim)
            .padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

@Composable
private fun ReceptionDialog(state: ElementCallScreenState, onDismiss: () -> Unit) {
    val peer = state.tiles.firstOrNull { !it.isLocal && !it.isScreenShare && it.hasDetail && it.ring == null }
    val audio = peer?.let { state.receiveStats[MatrixRtcStreamRef(it.memberId, MatrixRtcStreamKind.MICROPHONE)] }
    val loss = audio?.intervalLossPercent
    val video = peer?.let { state.receiveStats[MatrixRtcStreamRef(it.memberId, MatrixRtcStreamKind.CAMERA)] }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.element_call_reception_android)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    when {
                        peer?.isMuted == true -> stringResource(R.string.element_call_peer_mic_off_android)
                        peer?.isMediaInterrupted == true || audio == null || audio.isStalled || audio.packetsReceived == 0L ->
                            stringResource(R.string.element_call_no_audio_android)
                        loss != null && audio.jitter.isFinite() && audio.jitter >= 0 ->
                            stringResource(R.string.element_call_audio_quality_android, audio.jitter * 1000, loss)
                        else -> stringResource(R.string.element_call_received_audio_android)
                    }
                )
                Text(
                    when {
                        peer?.hasVideo == false -> stringResource(R.string.element_call_a11y_camera_off)
                        peer?.isMediaInterrupted == true || video == null || video.isStalled || video.framesDecoded == 0L ->
                            stringResource(R.string.element_call_no_video_android)
                        else -> stringResource(R.string.element_call_received_video_android)
                    }
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.element_call_action_close)) }
        },
        containerColor = ElementCallTheme.colors.bgSubtlePrimary,
        titleContentColor = ElementCallTheme.colors.textPrimary,
        textContentColor = ElementCallTheme.colors.textPrimary,
    )
}

/** A visual summary of the last measured audio interval, not a radio signal or a latency estimate. */
internal fun receptionBars(lossPercent: Double?): Int? = when {
    lossPercent == null || !lossPercent.isFinite() || lossPercent !in 0.0..100.0 -> null
    lossPercent >= 10 -> 1
    lossPercent >= 5 -> 2
    lossPercent >= 2 -> 3
    else -> 4
}

@Composable
private fun ReceptionBars(state: ElementCallScreenState) {
    val peer = state.tiles.firstOrNull { !it.isLocal && !it.isScreenShare && it.hasDetail && !it.isMuted }
    val audio = peer?.let { state.receiveStats[MatrixRtcStreamRef(it.memberId, MatrixRtcStreamKind.MICROPHONE)] }
    val loss = audio?.intervalLossPercent
    val bars = receptionBars(loss)
    val colors = ElementCallTheme.colors
    if (bars == null || loss == null) {
        Spacer(Modifier.size(6.dp).background(colors.onOverlay.copy(alpha = 0.45f), CircleShape))
        return
    }
    val description = stringResource(R.string.element_call_audio_loss_android, loss)
    Row(
        modifier = Modifier.clearAndSetSemantics { contentDescription = description },
        horizontalArrangement = Arrangement.spacedBy(1.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.element_call_dock_audio_android),
            style = ElementCallTheme.typography.bodyXsMedium,
            color = colors.onOverlay,
            maxLines = 1,
        )
        Row(Modifier.padding(start = 3.dp), horizontalArrangement = Arrangement.spacedBy(1.dp), verticalAlignment = Alignment.Bottom) {
            repeat(4) { index ->
                val color = when {
                    index >= bars -> colors.onOverlay.copy(alpha = 0.26f)
                    bars <= 2 -> colors.iconCritical
                    else -> colors.sharingAccent
                }
                Spacer(Modifier.size(width = 3.dp, height = (4 + index * 3).dp).background(color, CircleShape))
            }
        }
    }
}

@Composable
private fun DurationAndOutput(state: ElementCallScreenState, compact: Boolean, modifier: Modifier = Modifier) {
    val incoming = if (state.isNativePlusEnabled && state.isDm && state.memberCount <= 2) state.incomingMedia() else null
    if (incoming != null && incoming != IncomingMedia.Received) {
        Text(
            text = stringResource(
                when (incoming) {
                    IncomingMedia.Interrupted -> R.string.element_call_a11y_media_reconnecting
                    IncomingMedia.AudioStalled -> R.string.element_call_no_audio_android
                    IncomingMedia.VideoStalled -> R.string.element_call_no_video_android
                    IncomingMedia.WaitingAudio -> R.string.element_call_waiting_audio_android
                    IncomingMedia.WaitingVideo -> R.string.element_call_waiting_video_android
                    IncomingMedia.BothOff -> R.string.element_call_peer_muted_android
                    else -> R.string.element_call_waiting_media_android
                }
            ),
            modifier = modifier,
            style = ElementCallTheme.typography.bodySmMedium,
            color = ElementCallTheme.colors.onOverlay,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        return
    }
    val route = state.selectedAudioDevice?.takeIf { device ->
        state.isNativePlusEnabled && state.audioDevices.any { it.id == device.id && it.type == device.type }
    }
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (state.connectedAtElapsedMs != null) {
            if (compact && LocalDensity.current.fontScale <= 1.5f) ReceptionBars(state)
            Text(
                text = rememberCallDuration(state.connectedAtElapsedMs),
                style = if (compact) ElementCallTheme.typography.bodySmMedium else ElementCallTheme.typography.bodyMdMedium,
                color = ElementCallTheme.colors.onOverlay,
                maxLines = 1,
            )
        }
        if (route != null) {
            Icon(route.type.icon(nativePlus = true), contentDescription = null, tint = ElementCallTheme.colors.onOverlay, modifier = Modifier.size(14.dp))
            Text(
                text = route.label(nativePlus = true),
                style = ElementCallTheme.typography.bodySmMedium,
                color = ElementCallTheme.colors.onOverlay,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false).widthIn(max = 160.dp),
            )
        }
    }
}

/**
 * That your screen is going out, and how to stop it.
 *
 * A banner rather than a tile, and deliberately not a preview in the spotlight. `MediaProjection`
 * captures the whole display *including this app*, so a self view of your own screen contains itself:
 * an infinite corridor of call screens, redrawn thirty times a second, costing a decode and a GL
 * surface to tell you nothing. Every desktop and mobile client avoids it for the same reason.
 *
 * What the person sharing actually needs is confirmation and a way out, both of which are cheap and
 * neither of which needs a frame of video. The system's own screen-recording indicator covers the
 * case where they have left the app entirely - which, when sharing a screen, is most of the time.
 */
@Composable
private fun ScreenShareBanner(state: ElementCallScreenState, modifier: Modifier = Modifier) {
    AnimatedVisibility(
        visible = state.isScreenSharing,
        modifier = modifier,
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically(),
    ) {
        Row(
            modifier = Modifier
                .padding(horizontal = 16.dp, vertical = 6.dp)
                .clip(RoundedCornerShape(percent = 50))
                .background(ElementCallTheme.colors.sharingBanner)
                .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = ElementCallTheme.icons.shareScreenActive,
                contentDescription = null,
                tint = ElementCallTheme.colors.onOverlay,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = stringResource(R.string.element_call_sharing_your_screen),
                style = ElementCallTheme.typography.bodySmMedium,
                color = ElementCallTheme.colors.onOverlay,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            TextButton(
                onClick = { state.eventSink(ElementCallScreenEvent.ToggleScreenShare) },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            ) {
                Text(
                    text = stringResource(R.string.element_call_action_stop),
                    style = ElementCallTheme.typography.bodySmMedium,
                    color = ElementCallTheme.colors.onOverlay,
                )
            }
        }
    }
}

/**
 * What is happening before there is anyone to show.
 *
 * Distinct from an empty grid on purpose: "connecting" and "a call with nobody in it" look identical
 * if both render as blank, and the first is by far the more common.
 */
@Composable
private fun ConnectingPlaceholder(state: ElementCallScreenState) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (state.isNativePlusEnabled && !state.isLeavingForPictureInPicture) {
            val showEmblem = when (state.connection) {
                is ElementCallConnection.Calling,
                ElementCallConnection.Connected,
                ElementCallConnection.RequestingPermission,
                ElementCallConnection.Joining,
                ElementCallConnection.ConnectingMedia -> true
                else -> false
            }
            CallTileBackdrop(userId = null, waiting = false)
            if (showEmblem) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    modifier = Modifier.padding(horizontal = 24.dp),
                ) {
                    Box(
                        modifier = Modifier.size(88.dp).background(ElementCallTheme.colors.borderSpeakingAvatar, CircleShape)
                            .padding(3.dp).background(ElementCallTheme.colors.bgCanvas, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = when {
                                !state.isDm -> ElementCallTheme.icons.participants
                                state.isAudioCall -> ElementCallTheme.icons.voiceCall
                                else -> ElementCallTheme.icons.cameraOn
                            },
                            contentDescription = null,
                            tint = ElementCallTheme.colors.iconPrimary,
                            modifier = Modifier.size(36.dp),
                        )
                    }
                    // The header already carries the ringing state or the live duration.
                    if (state.connection !is ElementCallConnection.Calling && state.connection != ElementCallConnection.Connected) {
                        Text(
                            text = state.connection.label(),
                            style = ElementCallTheme.typography.bodyLgMedium,
                            color = ElementCallTheme.colors.onOverlay,
                            modifier = Modifier.background(ElementCallTheme.colors.overlayScrim, CircleShape).padding(horizontal = 16.dp, vertical = 7.dp),
                        )
                    }
                }
                return@Box
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = state.connection.label(),
                style = ElementCallTheme.typography.headingMdBold,
                color = ElementCallTheme.colors.textPrimary,
            )
        }
    }
}

/**
 * The buttons sit together in a pill in the middle, as the design has them, in both orientations:
 * spread across the phone they read as unrelated buttons rather than one bar.
 */
@Composable
private fun CallLobbyPanel(state: ElementCallScreenState, onExplainMicrophone: () -> Unit, modifier: Modifier = Modifier) {
    val lobby = state.lobby ?: return
    Column(
        modifier = modifier
            .fillMaxHeight()
            .windowInsetsPadding(WindowInsets.systemBarsIgnoringVisibility.only(WindowInsetsSides.End + WindowInsetsSides.Vertical))
            .padding(top = TOP_BAR_HEIGHT),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CallLobbySummary(state)
        CallControlsBar(state, onExplainMicrophone = onExplainMicrophone)
        CallLobbyJoinSection(lobby = lobby, eventSink = state.eventSink, onExplainMicrophone = onExplainMicrophone, nativePlus = state.isNativePlusEnabled)
    }
}

@Composable
private fun Modifier.callSurface(shape: RoundedCornerShape): Modifier {
    val base = ElementCallTheme.colors.barBackground
    val edge = ElementCallTheme.colors.onOverlay
    val accent = ElementCallTheme.colors.sharingAccent
    val fill = remember(base) {
        Brush.verticalGradient(listOf(base.copy(alpha = 0.78f), base.copy(alpha = 0.94f)))
    }
    val rim = remember(edge, accent) {
        Brush.linearGradient(listOf(edge.copy(alpha = 0.44f), edge.copy(alpha = 0.1f), accent.copy(alpha = 0.48f)))
    }
    return shadow(6.dp, shape, clip = false).background(fill, shape).border(1.dp, rim, shape)
}

private val LOCAL_AUDIO_HEIGHT = 32.dp

@Composable
private fun LocalAudioStatus(state: ElementCallScreenState, compact: Boolean) {
    val own = state.tiles.firstOrNull { it.isLocal && !it.isScreenShare }
    val sample = own?.let { state.audioLevels[it.memberId] }
    val muted = state.isMicrophoneMuted || state.microphoneCaptureFailed
    val label = stringResource(
        when {
            state.microphoneCaptureFailed -> R.string.element_call_mic_failed_android
            muted -> R.string.element_call_a11y_microphone_muted
            sample == null || sample.frameCount == 0L -> R.string.element_call_mic_pending_android
            else -> R.string.element_call_mic_active_android
        }
    )
    Row(
        modifier = Modifier.height(LOCAL_AUDIO_HEIGHT).padding(horizontal = 12.dp).callSurface(CircleShape).padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!state.isCameraEnabled) {
            Icon(
                ElementCallTheme.icons.cameraOff,
                contentDescription = stringResource(R.string.element_call_a11y_camera_off),
                tint = ElementCallTheme.colors.onOverlay,
                modifier = Modifier.size(16.dp),
            )
        }
        Icon(
            if (muted) ElementCallTheme.icons.microphoneOff else ElementCallTheme.icons.microphoneOn,
            contentDescription = if (compact) label else null,
            tint = if (muted) ElementCallTheme.colors.iconCritical else ElementCallTheme.colors.onOverlay,
            modifier = Modifier.size(16.dp),
        )
        if (compact) return@Row
        Text(
            text = label,
            style = ElementCallTheme.typography.bodySmMedium,
            color = ElementCallTheme.colors.onOverlay,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun DockControl(showCaption: Boolean, label: Int, content: @Composable () -> Unit) {
    if (!showCaption) {
        content()
        return
    }
    Column(modifier = Modifier.width(DOCK_CELL), horizontalAlignment = Alignment.CenterHorizontally) {
        content()
        DockCaption(label)
    }
}

@Composable
private fun DockCaption(label: Int) {
    Box(modifier = Modifier.height(CAPTION_HEIGHT), contentAlignment = Alignment.Center) {
        Text(
            text = stringResource(label),
            modifier = Modifier.clearAndSetSemantics {},
            style = ElementCallTheme.typography.bodyXsMedium,
            color = ElementCallTheme.colors.onOverlay,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

internal enum class VideoDockLayout(val labelled: Boolean, val spacing: Dp) {
    Wide(true, 12.dp),
    Labelled(true, 0.dp),
    Compact(false, 6.dp),
    Narrow(false, 8.dp);

    val endWidth: Dp get() = if (labelled) 72.dp else 56.dp
    val margin: Dp get() = 2.dp
    val panelGap: Dp get() = if (this == Wide) 16.dp else 8.dp
    val panelPadding: Dp get() = PILL_PADDING
    val cellWidth: Dp get() = if (labelled) DOCK_CELL else BUTTON_SIZE
}

private val LocalVideoDock = staticCompositionLocalOf { false }

internal fun videoDockLayout(width: Dp, height: Dp, landscape: Boolean, fontScale: Float): VideoDockLayout = when {
    width < 304.dp -> VideoDockLayout.Narrow
    width >= 600.dp && height >= 500.dp && fontScale <= 1.05f -> VideoDockLayout.Wide
    !landscape && width >= 360.dp && height >= 500.dp && fontScale <= 1.05f -> VideoDockLayout.Labelled
    else -> VideoDockLayout.Compact
}

@Composable
private fun CallControlsBar(
    state: ElementCallScreenState,
    onExplainMicrophone: () -> Unit,
    modifier: Modifier = Modifier,
    dock: VideoDockLayout = VideoDockLayout.Compact,
    onPickAudio: () -> Unit = {},
) {
    if (state.isNativePlusEnabled && state.lobby == null) {
        VideoDock(state, dock, onPickAudio, onExplainMicrophone, modifier)
        return
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = PILL_PADDING, vertical = BAR_VERTICAL_PADDING)
            // The bar is the pill alone, so a drag beside it reaches the stage under it.
            .wrapContentWidth(Alignment.CenterHorizontally)
            // A drag that starts on the bar does not scroll the grid it floats over (spec 003 R45):
            // a state that reports every delta consumed leaves nothing for the stage's scrollable.
            .scrollable(rememberScrollableState { it }, Orientation.Vertical)
            .clip(CircleShape)
            .then(
                if (state.isNativePlusEnabled) {
                    Modifier.background(ElementCallTheme.colors.barBackground.copy(alpha = 0.94f))
                        .border(1.dp, ElementCallTheme.colors.borderControl, CircleShape)
                } else {
                    Modifier.background(ElementCallTheme.colors.bgSubtleSecondary)
                }
            )
            .padding(PILL_PADDING),
        horizontalArrangement = Arrangement.spacedBy(BUTTON_GAP),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // While the lobby loads nothing is known to show: settings and Close alone work (045 R59).
        val isLoading = state.lobby is ElementCallLobbyState.Loading
        if (state.isNativePlusEnabled) CameraButton(state, isLoading)
        MicrophoneButton(state, isLoading, onExplainMicrophone)
        if (state.isNativePlusEnabled) return@Row
        CameraButton(state, isLoading)
        // Absent in the lobby, the output included (design, 2026-11-25), grown in place at the tap (045 R24).
        AnimatedVisibility(visible = state.lobby == null, enter = expandHorizontally() + fadeIn(), exit = shrinkHorizontally() + fadeOut()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AudioDeviceButton(state, onPickAudio)
                OptionalCallSlot(state, leadingGap = true, showCaptions = false)
                Spacer(Modifier.width(BUTTON_GAP))
                RoundCallButton(
                    onClick = { state.eventSink(ElementCallScreenEvent.HangUp) },
                    icon = ElementCallTheme.icons.endCall,
                    contentDescription = stringResource(R.string.element_call_a11y_hang_up),
                    isActive = false,
                    background = ElementCallTheme.colors.hangUp,
                    tint = ElementCallTheme.colors.onOverlay,
                )
            }
        }
    }
}

@Composable
private fun VideoDock(
    state: ElementCallScreenState,
    dock: VideoDockLayout,
    onPickAudio: () -> Unit,
    onExplainMicrophone: () -> Unit,
    modifier: Modifier,
) {
    val wide = dock == VideoDockLayout.Wide
    val labelled = dock.labelled
    val shape = RoundedCornerShape(if (labelled) 30.dp else 24.dp)
    val narrow = dock == VideoDockLayout.Narrow
    val panel = Modifier.callSurface(shape).padding(dock.panelPadding)
    val spacing = Arrangement.spacedBy(dock.spacing)
    val audio = @Composable { DockControl(labelled, R.string.element_call_dock_audio_android) { AudioDeviceButton(state, onPickAudio) } }
    val camera = @Composable { DockControl(labelled, R.string.element_call_dock_camera_android) { CameraButton(state, isLoading = false) } }
    val microphone = @Composable { DockControl(labelled, R.string.element_call_dock_mic_android) { MicrophoneButton(state, false, onExplainMicrophone) } }
    val extra = @Composable { OptionalCallSlot(state, leadingGap = false, showCaptions = labelled) }
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = dock.margin, vertical = BAR_VERTICAL_PADDING)
            .wrapContentWidth(Alignment.CenterHorizontally)
            .scrollable(rememberScrollableState { it }, Orientation.Vertical),
        horizontalArrangement = Arrangement.spacedBy(dock.panelGap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompositionLocalProvider(LocalVideoDock provides true) {
            when {
                narrow -> Column(panel, verticalArrangement = Arrangement.spacedBy(BUTTON_GAP)) {
                    Row(horizontalArrangement = spacing) {
                        audio()
                        extra()
                    }
                    Row(horizontalArrangement = spacing) {
                        camera()
                        microphone()
                    }
                }
                wide -> {
                    Row(panel, horizontalArrangement = spacing) {
                        camera()
                        microphone()
                    }
                    Row(panel, horizontalArrangement = spacing) {
                        audio()
                        extra()
                    }
                }
                else -> Row(panel, horizontalArrangement = spacing) {
                    audio()
                    camera()
                    microphone()
                    extra()
                }
            }
        }
        VideoEndButton(state, dock, shape)
    }
}

internal fun hangUpFill(color: Color): Color = lerp(color, Color.Black, 0.18f)

@Composable
private fun VideoEndButton(state: ElementCallScreenState, dock: VideoDockLayout, shape: RoundedCornerShape) {
    val colors = ElementCallTheme.colors
    val fill = remember(colors.hangUp) {
        Brush.verticalGradient(listOf(hangUpFill(colors.hangUp), lerp(colors.hangUp, Color.Black, 0.32f)))
    }
    val description = stringResource(R.string.element_call_a11y_hang_up)
    Column(
        modifier = Modifier
            .size(width = dock.endWidth, height = BUTTON_SIZE + PILL_PADDING * 2 + if (dock.labelled) CAPTION_HEIGHT else 0.dp)
            .shadow(6.dp, shape).background(fill).border(1.dp, colors.onOverlay.copy(alpha = 0.28f), shape)
            .clickable(role = Role.Button) { state.eventSink(ElementCallScreenEvent.HangUp) },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(Modifier.size(BUTTON_SIZE), contentAlignment = Alignment.Center) {
            Icon(ElementCallTheme.icons.endCall, contentDescription = description, modifier = Modifier.size(28.dp), tint = colors.onOverlay)
        }
        if (dock.labelled) DockCaption(R.string.element_call_dock_end_android)
    }
}

@Composable
private fun MicrophoneButton(state: ElementCallScreenState, isLoading: Boolean, onExplainMicrophone: () -> Unit) {
    val view = LocalView.current
    val refused = (state.lobby as? ElementCallLobbyState.Ready)?.joinUnavailableReason == ElementCallLobbyJoinBlock.MICROPHONE_REFUSED
    val meter = if (LocalVideoDock.current && !state.isMicrophoneMuted && !state.microphoneCaptureFailed &&
        state.connection == ElementCallConnection.Connected && !rememberReduceMotion()
    ) {
        state.tiles.firstOrNull { it.isLocal && !it.isScreenShare }?.let { state.audioLevels[it.memberId]?.level?.voiceIntensity() }
    } else {
        null
    }
    RoundCallButton(
        meter = meter,
        enabled = !isLoading && !state.microphoneCaptureFailed,
        looksDisabled = refused,
        onClick = {
            if (state.isNativePlusEnabled) view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (refused) onExplainMicrophone() else state.eventSink(ElementCallScreenEvent.ToggleMicrophoneMuted)
        },
        icon = if (state.isMicrophoneMuted || refused) ElementCallTheme.icons.microphoneOff else ElementCallTheme.icons.microphoneOn,
        contentDescription = stringResource(
            if (state.isMicrophoneMuted) R.string.element_call_a11y_unmute_microphone else R.string.element_call_a11y_mute_microphone
        ),
        isActive = state.isMicrophoneMuted,
        stateDescription = if (refused) stringResource(R.string.element_call_permission_microphone_title) else null,
    )
}

@Composable
private fun CameraButton(state: ElementCallScreenState, isLoading: Boolean) {
    val view = LocalView.current
    // Refused in the lobby, it looks unavailable but still answers a tap, which asks or explains (045 R28, 042 C5).
    val isCameraRefused = (state.lobby as? ElementCallLobbyState.Ready)?.camera == ElementCallLobbyCamera.NOT_ALLOWED
    RoundCallButton(
        enabled = !isLoading,
        looksDisabled = isCameraRefused,
        onClick = {
            if (state.isNativePlusEnabled) view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            state.eventSink(ElementCallScreenEvent.ToggleCamera)
        },
        icon = if (state.isCameraEnabled) ElementCallTheme.icons.cameraOn else ElementCallTheme.icons.cameraOff,
        contentDescription = stringResource(
            if (state.isCameraEnabled) R.string.element_call_a11y_turn_camera_off else R.string.element_call_a11y_turn_camera_on
        ),
        isActive = !state.isCameraEnabled,
        stateDescription = if (isCameraRefused) stringResource(R.string.element_call_a11y_camera_not_allowed) else null,
    )
}

@Composable
private fun OptionalCallSlot(state: ElementCallScreenState, leadingGap: Boolean, showCaptions: Boolean) {
    val slot = state.barSlot.takeIf { !state.isNativePlusEnabled || state.connection == ElementCallConnection.Connected }
    // Kept while it shrinks away, so the exit shows the button that is leaving.
    val shownSlot = remember { SlotHolder() }
    if (slot != null) shownSlot.value = slot
    AnimatedVisibility(visible = slot != null, enter = expandHorizontally() + fadeIn(), exit = shrinkHorizontally() + fadeOut()) {
        Row {
            if (leadingGap) Spacer(Modifier.width(BUTTON_GAP))
            shownSlot.value?.let {
                val caption = when ((it as? ElementCallBarSlot.Action)?.action) {
                    ElementCallBarAction.RAISED_HAND -> R.string.element_call_dock_hand_android
                    ElementCallBarAction.REACTIONS -> R.string.element_call_dock_reactions_android
                    ElementCallBarAction.SCREEN_SHARE -> R.string.element_call_dock_share_android
                    null -> R.string.element_call_dock_more_android
                }
                DockControl(showCaptions, caption) { CallBarSlot(state, it) }
            }
        }
    }
}

/** Not snapshot state: written during composition, read only by the same composition. */
@Suppress("UseDataClass") // A mutable cell remembered by identity, never compared.
private class SlotHolder(var value: ElementCallBarSlot? = null)

@Composable
private fun CallBarSlot(state: ElementCallScreenState, slot: ElementCallBarSlot) {
    when (slot) {
        ElementCallBarSlot.More -> RoundCallButton(
            onClick = { state.eventSink(ElementCallScreenEvent.Present(ElementCallSheet.MORE)) },
            icon = ElementCallTheme.icons.overflow,
            contentDescription = stringResource(R.string.element_call_more_title),
            isActive = false,
            modifier = Modifier.testTag(ElementCallTestTags.CONTROLS_MORE),
        )
        is ElementCallBarSlot.Action -> when (slot.action) {
            ElementCallBarAction.RAISED_HAND -> RaiseHandButton(state)
            ElementCallBarAction.REACTIONS -> RoundCallButton(
                onClick = { state.eventSink(ElementCallScreenEvent.Present(ElementCallSheet.REACTIONS)) },
                icon = ElementCallTheme.icons.reaction,
                contentDescription = stringResource(R.string.element_call_a11y_send_reaction),
                isActive = false,
                enabled = state.isReactionControlEnabled,
                modifier = Modifier.testTag(ElementCallTestTags.REACTIONS),
            )
            ElementCallBarAction.SCREEN_SHARE -> RoundCallButton(
                onClick = { state.eventSink(ElementCallScreenEvent.ToggleScreenShare) },
                icon = if (state.isScreenSharing) ElementCallTheme.icons.shareScreenActive else ElementCallTheme.icons.shareScreen,
                contentDescription = stringResource(
                    if (state.isScreenSharing) R.string.element_call_a11y_stop_screen_share else R.string.element_call_a11y_start_screen_share
                ),
                isActive = state.isScreenSharing,
                enabled = state.isScreenSharing || state.isScreenShareStartEnabled,
                modifier = Modifier.testTag(ElementCallTestTags.SCREEN_SHARE),
            )
        }
    }
}

/** Shows the hand as requested, as our tile does; a second tap takes it back (034 C12). */
@Composable
private fun RaiseHandButton(state: ElementCallScreenState) {
    val raisedState = stringResource(R.string.element_call_a11y_hand_raised_state)
    RoundCallButton(
        onClick = { state.eventSink(ElementCallScreenEvent.ToggleRaisedHand) },
        icon = ElementCallTheme.icons.handRaised,
        contentDescription = stringResource(if (state.isHandRaised) R.string.element_call_a11y_lower_hand else R.string.element_call_a11y_raise_hand),
        isActive = state.isHandRaised,
        enabled = state.isRaiseHandEnabled,
        modifier = Modifier
            .semantics { if (state.isHandRaised) stateDescription = raisedState }
            .testTag(ElementCallTestTags.RAISED_HAND),
    )
}

/** A raise or a lower that did not reach the homeserver (009 R22). The button already shows the hand as it is. */
@Composable
private fun HandRequestFailureDialog(failure: ElementCallHandRequestFailure, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.element_call_ok)) }
        },
        text = {
            Text(
                stringResource(
                    when (failure) {
                        ElementCallHandRequestFailure.RAISE -> R.string.element_call_hand_raise_failed
                        ElementCallHandRequestFailure.LOWER -> R.string.element_call_hand_lower_failed
                    }
                )
            )
        },
        containerColor = ElementCallTheme.colors.bgSubtlePrimary,
        textContentColor = ElementCallTheme.colors.textPrimary,
    )
}

@Composable
private fun AudioDeviceButton(state: ElementCallScreenState, onPickAudio: () -> Unit) {
    val selectedType = state.selectedAudioDevice?.type
    val iconType = selectedType ?: when {
        state.isNativePlusEnabled && state.audioDevices.none { it.type == CallAudioDeviceType.EARPIECE } -> CallAudioDeviceType.SPEAKER
        else -> CallAudioDeviceType.EARPIECE
    }
    RoundCallButton(
        // The icon is whatever audio is currently coming out of, so the route is readable without
        // opening anything - which is the question people actually have mid-call.
        onClick = {
            val other = if (state.isNativePlusEnabled) null else state.audioDevices.builtInToggleTarget(state.selectedAudioDevice)
            if (other != null) state.eventSink(ElementCallScreenEvent.SelectAudioDevice(other)) else onPickAudio()
        },
        icon = iconType.icon(state.isNativePlusEnabled),
        background = if (LocalVideoDock.current && selectedType != null && selectedType != CallAudioDeviceType.EARPIECE) {
            ElementCallTheme.colors.sharingAccent.copy(alpha = 0.32f)
        } else {
            null
        },
        tint = if (LocalVideoDock.current) ElementCallTheme.colors.onOverlay else null,
        stateDescription = if (state.isNativePlusEnabled) state.selectedAudioDevice?.label(nativePlus = true) else null,
        contentDescription = stringResource(R.string.element_call_audio_output_title),
        // Highlighted when audio goes anywhere but the earpiece - loudspeaker, headset, Bluetooth -
        // as the design has it: the earpiece is the quiet, private default.
        isActive = selectedType != null && selectedType != CallAudioDeviceType.EARPIECE,
        enabled = state.audioDevices.isNotEmpty(),
    )
}

@Composable
private fun RoundCallButton(
    onClick: () -> Unit,
    icon: ImageVector,
    contentDescription: String,
    isActive: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    /** Drawn as [enabled] false draws it, while still taking a tap. */
    looksDisabled: Boolean = false,
    background: Color? = null,
    tint: Color? = null,
    stateDescription: String? = null,
    meter: Float? = null,
) {
    val looksEnabled = enabled && !looksDisabled
    val videoDock = LocalVideoDock.current
    val shape = if (videoDock) RoundedCornerShape(17.dp) else CircleShape
    val colors = ElementCallTheme.colors
    val resolvedBackground = background
        ?: when {
            isActive && looksEnabled -> colors.controlActiveBackground
            videoDock -> colors.onOverlay.copy(alpha = 0.13f)
            else -> colors.bgCanvas
        }
    val resolvedTint = when {
        // Resting, with a faint glyph: the theme has no disabled colour, and adding one would change a port every host fills.
        !looksEnabled -> ElementCallTheme.colors.iconSecondary.copy(alpha = DISABLED_ALPHA)
        tint != null -> tint
        isActive -> ElementCallTheme.colors.controlActiveContent
        else -> ElementCallTheme.colors.iconPrimary
    }
    val unavailable = stringResource(R.string.element_call_a11y_unavailable)
    // A dark button over a dark tile would be only its icon; the ring tells it apart from what it
    // floats over, as the design draws it. The light and the coloured ones stand out on their own.
    val hasRing = background == null && !(isActive && looksEnabled)
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            // Said rather than only drawn: a screen reader user needs to know why the tap does nothing (034 R15).
            .semantics {
                if (!enabled) {
                    this.stateDescription = unavailable
                } else if (stateDescription != null) {
                    this.stateDescription = stateDescription
                }
            }
            .size(BUTTON_SIZE)
            .clip(shape)
            .background(resolvedBackground)
            .then(
                when {
                    videoDock -> Modifier.border(1.dp, colors.onOverlay.copy(alpha = 0.16f), shape)
                    hasRing -> Modifier.border(1.dp, colors.borderControl, shape)
                    else -> Modifier
                }
            ),
    ) {
        if (meter != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, contentDescription = contentDescription, tint = resolvedTint, modifier = Modifier.size(22.dp))
                VoiceMeter(meter, Modifier.size(12.dp))
            }
        } else {
            Icon(imageVector = icon, contentDescription = contentDescription, tint = resolvedTint)
        }
    }
}

/**
 * As the design has it. The bar holds at most five - microphone, camera, audio output, the slot, hang up; switching camera
 * is on our own tile - and five 48dp circles make a 288dp pill, inside the narrowest phone either way up (009 R17).
 */
private val BUTTON_SIZE = 48.dp
private val DOCK_CELL = 64.dp
private val CAPTION_HEIGHT = 22.dp

private const val DISABLED_ALPHA = 0.4f

/** Clear of the duration label, which sits 12dp into the stage. */
private val INTERRUPTIONS_BELOW_DURATION = 40.dp

/** Between the buttons in the pill. */
private val BUTTON_GAP = 8.dp

/** Between the pill's edge and the buttons. */
private val PILL_PADDING = 8.dp

/** Above and below the pill. */
private val BAR_VERTICAL_PADDING = 14.dp

/** What the placeholder says about the connection while there is nobody to show. */
@Composable
private fun ElementCallConnection.label(): String = when (this) {
    is ElementCallConnection.Lobby,
    ElementCallConnection.RequestingPermission,
    ElementCallConnection.Joining,
    ElementCallConnection.ConnectingMedia -> stringResource(R.string.element_call_connecting)
    is ElementCallConnection.Calling -> stringResource(R.string.element_call_calling)
    is ElementCallConnection.RingNotSent -> stringResource(R.string.element_call_ring_not_sent)
    ElementCallConnection.Connected -> stringResource(R.string.element_call_call_in_progress)
    is ElementCallConnection.Failed -> failure.title()
    ElementCallConnection.Ended -> stringResource(R.string.element_call_call_ended)
}

/** The controls bar's height: its vertical padding either side of the pill. What the stage keeps its last row clear of. */
private val CONTROLS_HEIGHT = BAR_VERTICAL_PADDING + PILL_PADDING + BUTTON_SIZE + PILL_PADDING + BAR_VERTICAL_PADDING

/** How long the chrome takes to slide away or back (014 R25). */
private const val CHROME_SLIDE_MS = 250

/** How far the landscape top bar's scrim runs past the bar, so it fades out over the picture rather than ending in an edge. */
private val TOP_SCRIM_EXTENT = 24.dp

/** The top bar's height: an icon button and the bar's padding either side of it. */
private val TOP_BAR_HEIGHT = 56.dp

/** The lobby's column of controls beside its preview, held sideways; at most half the screen. */
private val LOBBY_PANEL_WIDTH = 320.dp

/** An icon button's width plus the bar's own padding, kept clear on both sides of the title. */
private val TOP_BAR_BUTTON_ROOM = 52.dp

@PreviewsDayNight
@Composable
internal fun ElementCallScreenPreview(@PreviewParameter(ElementCallScreenStatePreviewParam::class) state: ElementCallScreenState) = ElementCallPreview {
    ElementCallScreen(state = state)
}
