/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.impl.rtc.media

import android.content.Context
import org.tensorflow.lite.InterpreterApi
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * Runs the bundled selfie model in the app's LiteRT runtime. Its metadata specifies RGB / 255
 * and its final logistic operator emits one foreground confidence per pixel.
 */
internal class CameraSelfieSegmenter(context: Context, modelPath: String) : AutoCloseable {
    private val input = floatBuffer(SIZE * SIZE * 3)
    private val output = floatBuffer(SIZE * SIZE)

    // Keep the model buffer alive and unmodified for the interpreter's lifetime.
    private val model = DataInputStream(context.assets.open(modelPath)).use { stream ->
        val bytes = ByteArray(MODEL_LENGTH)
        stream.readFully(bytes)
        check(stream.read() == -1) { "Unsupported selfie model size" }
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        check(hash == MODEL_SHA256) { "Unsupported selfie model" }
        ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).put(bytes).apply { rewind() }
    }
    private val interpreter = InterpreterApi.create(
        model,
        InterpreterApi.Options()
            .setRuntime(InterpreterApi.Options.TfLiteRuntime.FROM_APPLICATION_ONLY)
            .setNumThreads(2),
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
        private const val MODEL_LENGTH = 249537

        // A web bundle update can change the input or the meaning of the output even without changing the tensor sizes.
        private const val MODEL_SHA256 = "191ac9529ae506ee0beefa6b2c945a172dab9d07d1e802a290a4e4038226658b"

        private fun floatBuffer(size: Int): ByteBuffer =
            ByteBuffer.allocateDirect(size * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
    }
}
