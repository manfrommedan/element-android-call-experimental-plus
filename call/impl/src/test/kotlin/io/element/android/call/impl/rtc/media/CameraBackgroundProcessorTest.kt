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
    fun `sampling rotates both luma and chroma on odd frames and reuses the worker buffer`() {
        val sampler = CameraPixelSampler()
        val frame = frame(5, 3).also {
            it.y.indices.forEach { index -> it.y[index] = (60 + index * 6).toByte() }
            it.u.indices.forEach { index -> it.u[index] = (80 + index * 12).toByte() }
            it.v.indices.forEach { index -> it.v[index] = (150 - index * 8).toByte() }
        }
        val buffer = sampler.sample(frame, 5, 3)
        val original = buffer.copyOf(15)
        for (rotation in listOf(90, 180, 270, 0)) {
            val sideways = rotation == 90 || rotation == 270
            val width = if (sideways) 3 else 5
            val height = if (sideways) 5 else 3
            val pixels = sampler.sample(frame.copy(rotation = rotation), width, height)
            assertThat(pixels).isSameInstanceAs(buffer)
            for (y in 0 until 3) {
                for (x in 0 until 5) {
                    val target = when (rotation) {
                        90 -> x * 3 + 2 - y
                        180 -> (2 - y) * 5 + 4 - x
                        270 -> (4 - x) * 3 + y
                        else -> y * 5 + x
                    }
                    assertThat(pixels[target]).isEqualTo(original[y * 5 + x])
                }
            }
        }
    }

    @Test
    fun `a diagonal silhouette has no one pixel jumps after scaling or rotating`() {
        val values = FloatArray(64 * 64) { if (it % 64 > 16f + it / 64 * 0.37f) 1f else 0f }
        for (rotation in listOf(0, 90, 180, 270)) {
            val mask = checkNotNull(CameraMask.fromConfidence(64, 64, confidence(*values)))
            val frame = frame(320, 180, rotation)
            val filtered = CameraMaskFilter().refine(mask, rotation, 1L)
            assertThat(composite(frame, filtered, intArrayOf(0), 1, 1)).isTrue()
            assertThat(frame.y.any { it.toInt() == 100 }).isTrue()
            var jump = 0
            for (i in frame.width until frame.y.size) {
                if (i % frame.width == 0) continue
                val value = frame.y[i].toInt()
                jump = maxOf(jump, kotlin.math.abs(value - frame.y[i - 1]), kotlin.math.abs(value - frame.y[i - frame.width]))
            }
            assertThat(jump).isAtMost(42)
        }
    }

    @Test
    fun `neighbours cannot fill a gap classified as background`() {
        val mask = checkNotNull(CameraMask.fromConfidence(5, 1, confidence(1f, 1f, 0f, 1f, 1f)))
        val frame = frame(5, 1)
        assertThat(composite(frame, CameraMaskFilter().refine(mask, 0, 1L), intArrayOf(0), 1, 1)).isTrue()
        assertThat(frame.y[2].toInt()).isEqualTo(16)
    }

    @Test
    fun `mask history stabilizes a stationary edge but does not trail motion or rotation`() {
        val filter = CameraMaskFilter()
        fun sample(value: Float, rotation: Int, time: Long): Int {
            val mask = checkNotNull(CameraMask.fromConfidence(4, 1, confidence(0f, value, value, value)))
            val frame = frame(4, 1, rotation)
            composite(frame, filter.refine(mask, rotation, time), intArrayOf(0), 1, 1)
            return frame.y[if (rotation == 0) 3 else 0].toInt() and 255
        }
        val first = sample(0.7f, 0, 0)
        val stable = sample(0.72f, 0, 70_000)
        val rotated = sample(0.72f, 180, 140_000)
        assertThat(stable).isGreaterThan(first)
        assertThat(stable).isLessThan(rotated)
        assertThat(sample(0.1f, 180, 210_000)).isEqualTo(16)
    }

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
    fun `enlarged mask fades inside the silhouette at every rotation`() {
        val mask = checkNotNull(CameraMask.fromConfidence(2, 1, confidence(0f, 1f)))
        for (rotation in listOf(0, 90, 180, 270)) {
            val frame = if (rotation % 180 == 0) frame(8, 1, rotation) else frame(1, 8, rotation)
            assertThat(composite(frame, mask, intArrayOf(0), 1, 1)).isTrue()
            val expected = byteArrayOf(16, 16, 16, 16, 34, 99, 100, 100)
            assertThat(frame.y).isEqualTo(if (rotation == 90 || rotation == 180) expected.reversedArray() else expected)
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
    fun `soft edges blend chroma over the actual block including an odd last column`() {
        val mask = checkNotNull(CameraMask.fromConfidence(3, 3, confidence(1f, 1f, 1f, 1f, 0.7f, 0.7f, 0f, 1f, 0.7f)))
        val frame = frame(3, 3)
        assertThat(composite(frame, mask, intArrayOf(0), 1, 1)).isTrue()
        assertThat(frame.v.map { it.toInt() and 255 }).containsExactly(86, 92, 128, 104).inOrder()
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
