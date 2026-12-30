/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.impl.audio

import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Looper
import androidx.core.content.getSystemService
import com.google.common.truth.Truth.assertThat
import io.element.android.call.api.audio.CallAudioDeviceType
import io.element.android.call.tests.testutils.robolectric.RobolectricTest
import org.junit.After
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.util.ReflectionHelpers

@Config(sdk = [31, 36])
class CommunicationDeviceTest : RobolectricTest() {
    private val context = RuntimeEnvironment.getApplication()
    private val audio = requireNotNull(context.getSystemService<AudioManager>())
    private val platform = shadowOf(audio)
    private val controller = DefaultCallAudioDeviceController(context)
    private val headset = device(1, AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
    private val speaker = device(2, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)

    // Robolectric's builder leaves every port with ID zero and a null name, which Android cannot read.
    private fun device(id: Int, type: Int): AudioDeviceInfo = AudioDeviceInfoBuilder.newBuilder().setType(type).build().also {
        val port = ReflectionHelpers.getField<Any>(it, "mPort")
        ReflectionHelpers.setField(port, "mName", "Device $id")
        ReflectionHelpers.setField(ReflectionHelpers.getField<Any>(port, "mHandle"), "mId", id)
    }

    @After
    fun tearDown() {
        platform.lockCommunicationDevice(false)
        controller.stop()
    }

    @Test
    fun `only Native Plus routes to a BLE headset and stopping restores the prior audio mode`() {
        val ble = device(3, AudioDeviceInfo.TYPE_BLE_HEADSET)
        val previousMode = audio.mode
        platform.setAvailableCommunicationDevices(listOf(speaker, ble))
        controller.start(preferLoudspeaker = true, nativePlus = true)
        assertThat(controller.selectedDevice.value?.id).isEqualTo(ble.id)
        assertThat(audio.communicationDevice).isEqualTo(ble)
        controller.stop()
        assertThat(audio.mode).isEqualTo(previousMode)

        controller.start(preferLoudspeaker = true, nativePlus = false)
        assertThat(controller.devices.value.single().type).isEqualTo(CallAudioDeviceType.SPEAKER)
        assertThat(audio.communicationDevice).isEqualTo(speaker)
    }

    @Test
    fun `when Android refuses Bluetooth the UI follows the actual route`() {
        platform.setAvailableCommunicationDevices(listOf(headset, speaker))
        assertThat(audio.setCommunicationDevice(speaker)).isTrue()
        platform.lockCommunicationDevice(true)
        controller.start(preferLoudspeaker = false, nativePlus = true)
        assertThat(controller.devices.value.first().type).isEqualTo(CallAudioDeviceType.BLUETOOTH)
        assertThat(controller.selectedDevice.value?.type).isEqualTo(CallAudioDeviceType.SPEAKER)
        assertThat(audio.communicationDevice).isEqualTo(speaker)
    }

    @Test
    fun `a queued route from the previous call cannot overwrite a new call`() {
        platform.setAvailableCommunicationDevices(listOf(headset, speaker))
        controller.start(preferLoudspeaker = false, nativePlus = true)
        platform.callOnCommunicationDeviceChangedListeners(speaker)
        controller.stop()
        controller.start(preferLoudspeaker = false, nativePlus = true)
        shadowOf(Looper.getMainLooper()).idle()

        assertThat(audio.communicationDevice).isEqualTo(headset)
        assertThat(controller.selectedDevice.value?.id).isEqualTo(headset.id)
    }

    @Test
    fun `a headset reconnect restores Bluetooth but unrelated additions preserve a manual speaker choice`() {
        platform.setAvailableCommunicationDevices(listOf(headset, speaker))
        controller.start(preferLoudspeaker = false, nativePlus = true)
        platform.removeAvailableCommunicationDevice(headset, true)
        shadowOf(Looper.getMainLooper()).idle()
        assertThat(audio.communicationDevice).isEqualTo(speaker)

        platform.addAvailableCommunicationDevice(headset, true)
        shadowOf(Looper.getMainLooper()).idle()
        assertThat(audio.communicationDevice).isEqualTo(headset)

        controller.select(controller.devices.value.single { it.id == speaker.id })
        platform.addAvailableCommunicationDevice(device(3, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE), true)
        shadowOf(Looper.getMainLooper()).idle()
        assertThat(audio.communicationDevice).isEqualTo(speaker)
    }

    @Test
    fun `platform changes update the route but queued events cannot revive a stopped call`() {
        platform.setAvailableCommunicationDevices(listOf(headset, speaker))
        controller.start(preferLoudspeaker = false, nativePlus = true)
        assertThat(controller.selectedDevice.value?.type).isEqualTo(CallAudioDeviceType.BLUETOOTH)
        platform.callOnCommunicationDeviceChangedListeners(speaker)
        shadowOf(Looper.getMainLooper()).idle()
        assertThat(controller.selectedDevice.value?.type).isEqualTo(CallAudioDeviceType.SPEAKER)
        platform.callOnCommunicationDeviceChangedListeners(headset)
        controller.stop()
        shadowOf(Looper.getMainLooper()).idle()
        assertThat(controller.selectedDevice.value).isNull()
        assertThat(controller.devices.value).isEmpty()
        assertThat(audio.communicationDevice).isNull()
    }
}
