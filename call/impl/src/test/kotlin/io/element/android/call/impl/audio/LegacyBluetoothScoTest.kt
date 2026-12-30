/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.impl.audio

import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Looper
import androidx.core.content.getSystemService
import com.google.common.truth.Truth.assertThat
import io.element.android.call.api.audio.CallAudioDevice
import io.element.android.call.api.audio.CallAudioDeviceType
import io.element.android.call.tests.testutils.robolectric.RobolectricTest
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@Suppress("DEPRECATION")
@Config(sdk = [28, 29, 30])
class LegacyBluetoothScoTest : RobolectricTest() {
    private val context = RuntimeEnvironment.getApplication()
    private val audio = requireNotNull(context.getSystemService<AudioManager>())
    private var connections = 0
    private var failures = 0
    private val request = LegacyBluetoothSco(
        context = context,
        audio = audio,
        device = CallAudioDevice(7, CallAudioDeviceType.BLUETOOTH, null),
        onConnected = { connections++ },
        onUnavailable = { failures++ },
    )

    @Test
    fun `plugging in wired headphones replaces the earpiece until unplugged`() {
        val platform = shadowOf(audio)
        val controller = DefaultCallAudioDeviceController(context)
        val ear = device(1, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
        val speaker = device(2, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        val wired = device(3, AudioDeviceInfo.TYPE_WIRED_HEADSET)
        platform.setOutputDevices(listOf(ear, speaker))
        try {
            controller.start(preferLoudspeaker = false, nativePlus = true)
            platform.addOutputDevice(wired, true)
            shadowOf(Looper.getMainLooper()).idle()
            assertThat(controller.selectedDevice.value?.id).isEqualTo(wired.id)
            assertThat(controller.devices.value.map { it.id }).containsExactly(wired.id, speaker.id)
            platform.removeOutputDevice(wired, true)
            shadowOf(Looper.getMainLooper()).idle()
            assertThat(controller.selectedDevice.value?.id).isEqualTo(ear.id)
        } finally {
            controller.stop()
        }
    }

    @Test
    fun `headset hot plug waits for SCO and disconnect restores the current mode`() {
        val platform = shadowOf(audio)
        val controller = DefaultCallAudioDeviceController(context)
        val ear = device(1, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
        val speaker = device(2, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        val headset = device(3, AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        platform.setOutputDevices(listOf(ear, speaker))
        try {
            controller.start(preferLoudspeaker = false, nativePlus = true)
            assertThat(controller.selectedDevice.value?.id).isEqualTo(ear.id)
            for (video in listOf(true, false)) {
                platform.addOutputDevice(headset, true)
                shadowOf(Looper.getMainLooper()).idle()
                assertThat(controller.selectedDevice.value).isNull()
                broadcast(AudioManager.SCO_AUDIO_STATE_CONNECTED)
                controller.preferSpeakerForVideo(video)
                assertThat(controller.selectedDevice.value?.id).isEqualTo(headset.id)
                assertThat(audio.isBluetoothScoOn).isTrue()
                platform.removeOutputDevice(headset, true)
                shadowOf(Looper.getMainLooper()).idle()
                assertThat(audio.isBluetoothScoOn).isFalse()
                assertThat(audio.isSpeakerphoneOn).isEqualTo(video)
                assertThat(controller.selectedDevice.value?.id).isEqualTo(if (video) speaker.id else ear.id)
            }
        } finally {
            controller.stop()
        }
    }

    @Test
    fun `waits for confirmation and falls back once on disconnect`() {
        request.start()
        broadcast(AudioManager.SCO_AUDIO_STATE_CONNECTING)
        assertThat(connections).isEqualTo(0)
        broadcast(AudioManager.SCO_AUDIO_STATE_CONNECTED)
        broadcast(AudioManager.SCO_AUDIO_STATE_CONNECTED)
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        assertThat(connections).isEqualTo(1)
        assertThat(failures).isEqualTo(0)
        broadcast(AudioManager.SCO_AUDIO_STATE_DISCONNECTED)
        assertThat(failures).isEqualTo(1)
        assertThat(audio.isBluetoothScoOn).isFalse()
    }

    @Test
    fun `a negotiation error triggers one fallback and cancels the timeout`() {
        request.start()
        broadcast(AudioManager.SCO_AUDIO_STATE_ERROR)
        assertThat(failures).isEqualTo(1)
        broadcast(AudioManager.SCO_AUDIO_STATE_CONNECTED)
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        assertThat(connections).isEqualTo(0)
        assertThat(failures).isEqualTo(1)
        assertThat(audio.isBluetoothScoOn).isFalse()
    }

    @Test
    fun `an unanswered SCO request times out and ignores late connection`() {
        request.start()
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        broadcast(AudioManager.SCO_AUDIO_STATE_CONNECTED)
        assertThat(failures).isEqualTo(1)
        assertThat(connections).isEqualTo(0)
    }

    @Test
    fun `switching away during negotiation cancels both confirmation and fallback`() {
        request.start()
        request.stop()
        request.stop()
        broadcast(AudioManager.SCO_AUDIO_STATE_CONNECTED)
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        assertThat(connections).isEqualTo(0)
        assertThat(failures).isEqualTo(0)
    }

    private fun broadcast(state: Int) {
        context.sendBroadcast(Intent(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED).putExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, state))
        shadowOf(Looper.getMainLooper()).idle()
    }
}
