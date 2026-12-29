/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.impl.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import io.element.android.call.api.audio.CallAudioDevice
import io.element.android.call.impl.util.runCatchingExceptions
import timber.log.Timber

/** One SCO request on pre-S Android. A request is not a route until the headset acknowledges it. */
@Suppress("DEPRECATION")
internal class LegacyBluetoothSco(
    private val context: Context,
    private val audio: AudioManager,
    val device: CallAudioDevice,
    private val onConnected: () -> Unit,
    private val onUnavailable: () -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val timeout = Runnable { unavailable() }
    private var registered = false
    private var requested = false
    private var connected = false
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!requested || intent.action != AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED) return
            when (intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, AudioManager.SCO_AUDIO_STATE_ERROR)) {
                AudioManager.SCO_AUDIO_STATE_CONNECTED -> confirm()
                // Registration replays the *previous* state, commonly DISCONNECTED.
                AudioManager.SCO_AUDIO_STATE_DISCONNECTED, AudioManager.SCO_AUDIO_STATE_ERROR -> if (!isInitialStickyBroadcast) unavailable()
            }
        }
    }

    fun start() {
        if (registered) return
        runCatchingExceptions {
            context.registerReceiver(receiver, IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED))
            registered = true
            audio.isSpeakerphoneOn = false
            audio.startBluetoothSco()
            requested = true
            handler.postDelayed(timeout, CONNECT_TIMEOUT_MS)
        }.onFailure { unavailable() }
    }

    private fun confirm() {
        if (connected) return
        handler.removeCallbacks(timeout)
        runCatchingExceptions { audio.isBluetoothScoOn = true }
            .onFailure { return unavailable() }
        connected = true
        onConnected()
    }

    private fun unavailable() {
        stop()
        onUnavailable()
    }

    fun stop() {
        handler.removeCallbacks(timeout)
        if (registered) {
            registered = false
            context.unregisterReceiver(receiver)
        }
        if (requested) {
            requested = false
            if (connected) runCatchingExceptions { audio.isBluetoothScoOn = false }
            connected = false
            // Balance even a pending start. isBluetoothScoOn is still false during negotiation.
            runCatchingExceptions { audio.stopBluetoothSco() }
                .onFailure { Timber.w("CallAudio: could not stop Bluetooth SCO") }
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 5_000L
    }
}
