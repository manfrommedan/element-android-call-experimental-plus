/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.impl.rtc.media

import android.content.Context
import io.element.android.call.impl.R
import org.tensorflow.lite.Interpreter
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * MediaPipe Selfie Segmenter (256x256 RGB / 255). The final Convolution2DTransposeBias
 * is encoded as builtin TRANSPOSE_CONV with bias so the CPU kernel works without XNNPACK.
 */
internal class CameraSelfieSegmenter(context: Context) : AutoCloseable {
    private val input = floatBuffer(SIZE * SIZE * 3)
    private val output = floatBuffer(SIZE * SIZE)

    // Keep the model buffer alive and unmodified for the interpreter's lifetime.
    private val model = DataInputStream(context.resources.openRawResource(R.raw.element_call_selfie)).use { stream ->
        val bytes = ByteArray(MODEL_LENGTH)
        stream.readFully(bytes)
        check(stream.read() == -1) { "Unsupported selfie model size" }
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        check(hash == MODEL_SHA256) { "Unsupported selfie model" }
        ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).put(bytes).apply { rewind() }
    }
    private val interpreter = Interpreter(
        model,
        Interpreter.Options().setNumThreads(2),
    )

    fun segment(pixels: IntArray): CameraMask? {
        check(pixels.size == SIZE * SIZE)
        input.clear()
        for (pixel in pixels) {
            input.putFloat((pixel shr 16 and 255) / 255f)
            input.putFloat((pixel shr 8 and 255) / 255f)
            input.putFloat((pixel and 255) / 255f)
        }
        input.rewind()
        output.clear()
        interpreter.run(input, output)
        output.rewind()
        return CameraMask.fromConfidence(SIZE, SIZE, output)
    }

    override fun close() = interpreter.close()

    companion object {
        const val SIZE = 256
        private const val MODEL_LENGTH = 249472

        private const val MODEL_SHA256 = "ce1004b4a329e0cc2dd3d7087c79548193af87812aac16edf0d58f8e1b8058b2"

        private fun floatBuffer(size: Int): ByteBuffer =
            ByteBuffer.allocateDirect(size * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
    }
}
