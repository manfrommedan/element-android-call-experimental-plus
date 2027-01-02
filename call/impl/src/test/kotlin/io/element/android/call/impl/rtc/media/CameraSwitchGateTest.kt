/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.impl.rtc.media

import com.google.common.truth.Truth.assertThat
import io.element.android.call.api.rtc.MatrixRtcCameraEffect
import org.junit.Test

class CameraSwitchGateTest {
    @Test
    fun `switch skips rear sensors without a usable capture format`() {
        val format = CameraCaptureFormat.choose(listOf(CameraCaptureFormat.Candidate(1280, 720, 30)), 16f / 9f)
        val next = oppositeCamera(
            names = arrayOf("front", "other front", "depth", "rear"),
            current = "front",
            isOpposite = { !it.contains("front") },
            formatFor = { if (it == "depth") null else format },
        )
        assertThat(next?.deviceName).isEqualTo("rear")
    }

    @Test
    fun `rear camera bypasses every effect and front camera resumes the selection`() {
        val gate = CameraSwitchGate { 0L }
        gate.start(isFrontCamera = false)
        for (effect in MatrixRtcCameraEffect.entries) {
            assertThat(gate.effectiveEffect(effect)).isEqualTo(MatrixRtcCameraEffect.NONE)
            assertThat(gate.finish(requireNotNull(gate.begin()), isFrontCamera = true)).isTrue()
            assertThat(gate.effectiveEffect(effect)).isEqualTo(effect)
            assertThat(gate.finish(requireNotNull(gate.begin()), isFrontCamera = false)).isTrue()
        }
    }

    @Test
    fun `an unconfirmed lens cannot expose an unmasked front frame after timeout`() {
        var now = 0L
        val gate = CameraSwitchGate { now }
        gate.start(isFrontCamera = false)
        val first = requireNotNull(gate.begin())
        now = 5_001L
        assertThat(gate.blocksFrames(MatrixRtcCameraEffect.PHOTO)).isTrue()
        assertThat(gate.blocksFrames(MatrixRtcCameraEffect.NONE)).isFalse()
        val retry = requireNotNull(gate.begin())
        assertThat(gate.finish(first, isFrontCamera = false)).isFalse()
        assertThat(gate.finish(retry, isFrontCamera = true)).isTrue()
        assertThat(gate.blocksFrames(MatrixRtcCameraEffect.PHOTO)).isFalse()
        assertThat(gate.effectiveEffect(MatrixRtcCameraEffect.PHOTO)).isEqualTo(MatrixRtcCameraEffect.PHOTO)
    }

    @Test
    fun `failed switch preserves the lens and reopening reads the new camera`() {
        val gate = CameraSwitchGate { 0L }
        gate.start(isFrontCamera = true)
        gate.finish(requireNotNull(gate.begin()))
        assertThat(gate.effectiveEffect(MatrixRtcCameraEffect.BLUR)).isEqualTo(MatrixRtcCameraEffect.BLUR)
        val stale = requireNotNull(gate.begin())
        gate.start(isFrontCamera = false)
        assertThat(gate.finish(stale, isFrontCamera = true)).isFalse()
        assertThat(gate.effectiveEffect(MatrixRtcCameraEffect.BLUR)).isEqualTo(MatrixRtcCameraEffect.NONE)
    }

    @Test
    fun `missing callback unblocks frames and a late callback cannot complete a retry`() {
        var now = 0L
        val gate = CameraSwitchGate { now }
        val first = requireNotNull(gate.begin())
        now = 4_999L
        assertThat(gate.begin()).isNull()
        now = 5_000L
        assertThat(gate.isPending()).isFalse()
        val next = requireNotNull(gate.begin())
        assertThat(gate.finish(first)).isFalse()
        assertThat(gate.isPending()).isTrue()
        assertThat(gate.finish(next)).isTrue()
        assertThat(gate.isPending()).isFalse()
    }

    @Test
    fun `stopping capture invalidates outstanding callbacks`() {
        val gate = CameraSwitchGate { 0L }
        val first = requireNotNull(gate.begin())
        gate.reset()
        assertThat(gate.finish(first)).isFalse()
        assertThat(gate.begin()).isNotNull()
    }
}
