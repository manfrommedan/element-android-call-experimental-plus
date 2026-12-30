/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.impl.rtc.media

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CameraBackgroundProcessorTest {
    @Test
    fun `a low resolution mask preserves single pixel details and background orientation`() {
        val mask = checkNotNull(CameraMask.fromConfidence(1, 1, confidence(0f)))
        for ((rotation, first) in mapOf(0 to 0, 90 to 359 * 640, 180 to 640 * 360 - 1, 270 to 639)) {
            val frame = frame(640, 360, rotation)
            val (width, height) = if (rotation % 180 == 0) 640 to 360 else 360 to 640
            val background = IntArray(width * height)
            background[0] = 0xffffff
            assertThat(composite(frame, mask, background, width, height)).isTrue()
            assertThat(frame.y[first].toInt() and 255).isEqualTo(235)
            assertThat(frame.y.count { it.toInt() != 16 }).isEqualTo(1)
        }
    }

    @Test
    fun `uncertain edges blend while low confidence pixels are fully replaced`() {
        val frame = frame(4, 1)
        val mask = checkNotNull(CameraMask.fromConfidence(4, 1, confidence(0.1f, 0.5f, 0.7f, 1f)))
        assertThat(composite(frame, mask, intArrayOf(0), 1, 1)).isTrue()
        assertThat(frame.y).isEqualTo(byteArrayOf(16, 16, 58, 100))
    }

    @Test
    fun `foreground stays aligned on a rectangular frame at each rotation`() {
        for ((rotation, foregroundIndex) in mapOf(0 to 0, 90 to 3, 180 to 5, 270 to 2)) {
            val frame = frame(width = 3, height = 2, rotation = rotation)
            val (width, height) = if (rotation % 180 == 0) 3 to 2 else 2 to 3
            val mask = checkNotNull(CameraMask.fromConfidence(width, height, confidence(0.9f, 0.1f, 0f, 0f, 0f, 0f)))
            assertThat(composite(frame, mask, intArrayOf(0), 1, 1)).isTrue()

            assertThat(frame.y).isEqualTo(ByteArray(6) { if (it == foregroundIndex) 100 else 16 })
            assertThat(frame.u).isEqualTo(ByteArray(2) { 128.toByte() })
            assertThat(frame.v).isEqualTo(ByteArray(2) { 128.toByte() })
        }
    }

    @Test
    fun `a mask that would forward the entire camera image is rejected`() {
        assertThat(CameraMask.fromConfidence(2, 1, confidence(0.6f, 1f))).isNull()
    }

    @Test
    fun `resampling must not forward a frame when it skips every background pixel`() {
        val mask = checkNotNull(CameraMask.fromConfidence(2, 1, confidence(0.9f, 0.5f)))
        assertThat(composite(frame(1, 1), mask, intArrayOf(0), 1, 1)).isFalse()
    }

    @Test
    fun `invalid confidence masks are rejected`() {
        assertThat(CameraMask.fromConfidence(0, 0, confidence())).isNull()
        assertThat(CameraMask.fromConfidence(1, 1, ByteBuffer.allocate(3))).isNull()
        assertThat(CameraMask.fromConfidence(2, 1, confidence(0f))).isNull()
        assertThat(CameraMask.fromConfidence(1, 1, confidence(0f, 1f))).isNull()
        for (invalid in listOf(Float.NaN, Float.POSITIVE_INFINITY, -0.01f, 1.01f)) {
            assertThat(CameraMask.fromConfidence(2, 1, confidence(0f, invalid))).isNull()
        }
    }

    @Test
    fun `odd sizes replace the last chroma sample without leaking the original`() {
        val frame = frame(width = 3, height = 3)

        composite(frame, checkNotNull(CameraMask.fromConfidence(1, 1, confidence(0f))), intArrayOf(0), 1, 1)

        assertThat(frame.y).isEqualTo(ByteArray(9) { 16 })
        assertThat(frame.u).isEqualTo(ByteArray(4) { 128.toByte() })
        assertThat(frame.v).isEqualTo(ByteArray(4) { 128.toByte() })
    }

    private fun confidence(vararg values: Float): ByteBuffer =
        ByteBuffer.allocate(values.size * Float.SIZE_BYTES).order(ByteOrder.nativeOrder()).apply {
            values.forEach { putFloat(it) }
            flip()
        }

    private fun frame(width: Int, height: Int, rotation: Int = 0): PackedVideoFrame {
        val chromaSize = I420Buffers.chromaWidth(width) * I420Buffers.chromaHeight(height)
        return PackedVideoFrame(width, height, rotation, 1L, ByteArray(width * height) { 100 }, ByteArray(chromaSize) { 90 }, ByteArray(chromaSize) { 80 })
    }
}
