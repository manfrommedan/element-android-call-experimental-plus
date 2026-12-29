/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.impl.audio

import com.google.common.truth.Truth.assertThat
import io.element.android.call.api.rtc.MatrixRtcCallEnd
import io.element.android.call.api.rtc.MatrixRtcCallStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DirectCallFeedbackTest {
    @Test
    fun `an initially degraded connection does not announce a reconnect before the first successful connection`() = runTest {
        val statuses = MutableStateFlow<MatrixRtcCallStatus>(MatrixRtcCallStatus.Connected(0L, degraded = true))
        val cues = mutableListOf<CallSoundEffect>()
        backgroundScope.launch { playDirectCallFeedback(statuses, cues::add) }
        advanceTimeBy(2_000)
        assertThat(cues).isEmpty()
        statuses.value = MatrixRtcCallStatus.Connected(0L, degraded = false)
        runCurrent()
        assertThat(cues).containsExactly(CallSoundEffect.CONNECTED)
    }

    @Test
    fun `a suppressed warning does not produce an audible recovery cue`() = runTest {
        val statuses = MutableStateFlow<MatrixRtcCallStatus>(MatrixRtcCallStatus.Connected(0L, degraded = false))
        val attempts = mutableListOf<CallSoundEffect>()
        backgroundScope.launch {
            playDirectCallFeedback(statuses) {
                attempts += it
                it != CallSoundEffect.RECONNECTING
            }
        }
        runCurrent()
        statuses.value = MatrixRtcCallStatus.Connected(0L, degraded = true)
        advanceTimeBy(2_000)
        statuses.value = MatrixRtcCallStatus.Connected(0L, degraded = false)
        runCurrent()
        assertThat(attempts).containsExactly(CallSoundEffect.CONNECTED, CallSoundEffect.RECONNECTING).inOrder()
    }

    @Test
    fun `a short interruption does not play either a warning or a recovery sound`() = runTest {
        val statuses = MutableStateFlow<MatrixRtcCallStatus>(MatrixRtcCallStatus.Connecting)
        val cues = mutableListOf<CallSoundEffect>()
        backgroundScope.launch { playDirectCallFeedback(statuses, cues::add) }
        runCurrent()

        statuses.value = MatrixRtcCallStatus.Connected(0L, degraded = false)
        runCurrent()
        statuses.value = MatrixRtcCallStatus.Connected(0L, degraded = true)
        advanceTimeBy(1_499)
        statuses.value = MatrixRtcCallStatus.Connected(0L, degraded = false)
        advanceTimeBy(2_000)

        assertThat(cues).containsExactly(CallSoundEffect.CONNECTED)
    }

    @Test
    fun `a long interruption warns once and plays the recovery cue once`() = runTest {
        val statuses = MutableStateFlow<MatrixRtcCallStatus>(MatrixRtcCallStatus.Connected(0L, degraded = false))
        val cues = mutableListOf<CallSoundEffect>()
        backgroundScope.launch { playDirectCallFeedback(statuses, cues::add) }
        runCurrent()

        statuses.value = MatrixRtcCallStatus.Connected(0L, degraded = true)
        advanceTimeBy(1_500)
        runCurrent()
        assertThat(cues).containsExactly(CallSoundEffect.CONNECTED, CallSoundEffect.RECONNECTING).inOrder()

        statuses.value = MatrixRtcCallStatus.Connected(1L, degraded = true)
        advanceTimeBy(2_000)
        statuses.value = MatrixRtcCallStatus.Connected(1L, degraded = false)
        runCurrent()

        assertThat(cues).containsExactly(CallSoundEffect.CONNECTED, CallSoundEffect.RECONNECTING, CallSoundEffect.CONNECTED).inOrder()
    }

    @Test
    fun `ending the call cancels an impending reconnect cue`() = runTest {
        val statuses = MutableStateFlow<MatrixRtcCallStatus>(MatrixRtcCallStatus.Connected(0L, degraded = false))
        val cues = mutableListOf<CallSoundEffect>()
        backgroundScope.launch { playDirectCallFeedback(statuses, cues::add) }
        runCurrent()

        statuses.value = MatrixRtcCallStatus.Connected(0L, degraded = true)
        advanceTimeBy(1_000)
        statuses.value = MatrixRtcCallStatus.Ended(MatrixRtcCallEnd.Left)
        advanceTimeBy(2_000)

        assertThat(cues).containsExactly(CallSoundEffect.CONNECTED)
    }
}
