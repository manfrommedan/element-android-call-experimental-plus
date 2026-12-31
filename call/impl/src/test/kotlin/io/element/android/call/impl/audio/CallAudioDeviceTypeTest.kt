/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.impl.audio

import android.media.AudioDeviceInfo
import android.os.Build
import com.google.common.truth.Truth.assertThat
import io.element.android.call.api.audio.CallAudioDeviceType
import org.junit.Test

class CallAudioDeviceTypeTest {
    @Test
    fun `only loudspeaker ringback is louder than the near-ear level`() {
        for (type in CallAudioDeviceType.entries) {
            val gain = routedRingbackGain(type)
            if (type == CallAudioDeviceType.SPEAKER) {
                assertThat(gain).isWithin(0.001f).of(0.7071f)
            } else {
                assertThat(gain).isEqualTo(0.5f)
            }
        }
    }

    @Test
    fun `only Native Plus on the communication device API offers LE headsets and hearing aids`() {
        for (type in listOf(AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_HEARING_AID)) {
            assertThat(type.toCallAudioDeviceType(nativePlus = true, sdk = Build.VERSION_CODES.S)).isEqualTo(CallAudioDeviceType.BLUETOOTH)
            assertThat(type.toCallAudioDeviceType(nativePlus = true, sdk = Build.VERSION_CODES.R)).isNull()
            assertThat(type.toCallAudioDeviceType(nativePlus = false, sdk = Build.VERSION_CODES.S)).isNull()
        }
    }

    @Test
    fun `classic call audio remains available and media-only A2DP is not a call route`() {
        for (plus in listOf(false, true)) {
            assertThat(AudioDeviceInfo.TYPE_BLUETOOTH_SCO.toCallAudioDeviceType(plus, Build.VERSION_CODES.R)).isEqualTo(CallAudioDeviceType.BLUETOOTH)
            assertThat(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP.toCallAudioDeviceType(plus, Build.VERSION_CODES.S)).isNull()
        }
    }
}
