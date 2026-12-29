/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.impl.audio

import io.element.android.call.api.rtc.MatrixRtcCallStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Brief interruptions should not produce a warning followed immediately by a recovery sound. */
internal suspend fun playDirectCallFeedback(
    statuses: Flow<MatrixRtcCallStatus>,
    play: suspend (CallSoundEffect) -> Boolean,
) {
    var hasConnected = false
    var warnedAboutReconnect = false
    statuses
        .map { status ->
            when {
                status !is MatrixRtcCallStatus.Connected -> FeedbackPhase.SILENT
                status.degraded -> FeedbackPhase.RECONNECTING
                else -> FeedbackPhase.CONNECTED
            }
        }
        .distinctUntilChanged()
        .collectLatest { phase ->
            when (phase) {
                FeedbackPhase.CONNECTED -> {
                    val shouldPlay = !hasConnected || warnedAboutReconnect
                    hasConnected = true
                    warnedAboutReconnect = false
                    if (shouldPlay) play(CallSoundEffect.CONNECTED)
                }
                FeedbackPhase.RECONNECTING -> if (hasConnected && !warnedAboutReconnect) {
                    delay(RECONNECT_WARNING_DELAY_MS)
                    warnedAboutReconnect = play(CallSoundEffect.RECONNECTING)
                }
                FeedbackPhase.SILENT -> Unit
            }
        }
}

private enum class FeedbackPhase {
    SILENT,
    CONNECTED,
    RECONNECTING,
}

private const val RECONNECT_WARNING_DELAY_MS = 1_500L
