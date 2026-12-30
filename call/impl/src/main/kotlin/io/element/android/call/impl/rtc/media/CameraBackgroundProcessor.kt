/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.impl.rtc.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import io.element.android.call.api.rtc.MatrixRtcCameraEffect
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max

/** Owns its segmenter and bitmaps on the camera-effects worker, never on a capture or UI thread. */
internal class CameraBackgroundProcessor(
    private val context: Context,
    private val assets: CameraEffectAssets,
) : AutoCloseable {
    private val segmenter = CameraSelfieSegmenter(context)
    private var cachedBackground: Background? = null

    fun apply(frame: PackedVideoFrame, effect: MatrixRtcCameraEffect, photo: Uri?): Boolean {
        val turns = frame.rotation == 90 || frame.rotation == 270
        val uprightWidth = if (turns) frame.height else frame.width
        val uprightHeight = if (turns) frame.width else frame.height
        val mask = segmenter.segment(cameraPixels(frame, ANALYSIS_SIZE, ANALYSIS_SIZE)) ?: return false
        if (effect == MatrixRtcCameraEffect.BLUR) {
            val longest = max(uprightWidth, uprightHeight)
            val width = (ANALYSIS_SIZE * uprightWidth / longest).coerceAtLeast(1)
            val height = (ANALYSIS_SIZE * uprightHeight / longest).coerceAtLeast(1)
            val blurred = blurredBackground(cameraPixels(frame, width, height), width, height)
            return composite(frame, mask, blurred, width, height)
        }
        // Scale the photo once per selection and orientation, independently of the segmentation grid.
        val background = backgroundImage(effect, photo, uprightWidth, uprightHeight)
        return composite(frame, mask, background, uprightWidth, uprightHeight)
    }

    private fun cameraPixels(frame: PackedVideoFrame, width: Int, height: Int): IntArray {
        val inverseRotation = (360 - frame.rotation) % 360
        val chromaWidth = I420Buffers.chromaWidth(frame.width)
        return IntArray(width * height) { index ->
            val source = rotatedIndex(index % width, index / width, width, height, frame.width, frame.height, inverseRotation)
            val chroma = (source / frame.width / 2) * chromaWidth + (source % frame.width / 2)
            val y = ((frame.y[source].toInt() and 255) - 16).coerceAtLeast(0)
            val u = (frame.u[chroma].toInt() and 255) - 128
            val v = (frame.v[chroma].toInt() and 255) - 128
            val r = ((298 * y + 409 * v + 128) shr 8).coerceIn(0, 255)
            val g = ((298 * y - 100 * u - 208 * v + 128) shr 8).coerceIn(0, 255)
            val b = ((298 * y + 516 * u + 128) shr 8).coerceIn(0, 255)
            (255 shl 24) or (r shl 16) or (g shl 8) or b
        }
    }

    private fun blurredBackground(input: IntArray, width: Int, height: Int): IntArray {
        val smallWidth = minOf(width, 20)
        val smallHeight = minOf(height, 20)
        // Average each cell before interpolation, so fine detail cannot alias into the background.
        val cells = IntArray(smallWidth * smallHeight) { cell ->
            val x = cell % smallWidth
            val y = cell / smallWidth
            val left = x * width / smallWidth
            val right = (x + 1) * width / smallWidth
            val top = y * height / smallHeight
            val bottom = (y + 1) * height / smallHeight
            var r = 0
            var g = 0
            var b = 0
            for (row in top until bottom) {
                for (column in left until right) {
                    val pixel = input[row * width + column]
                    r += pixel shr 16 and 255
                    g += pixel shr 8 and 255
                    b += pixel and 255
                }
            }
            val count = (right - left) * (bottom - top)
            (255 shl 24) or ((r / count) shl 16) or ((g / count) shl 8) or (b / count)
        }
        val small = Bitmap.createBitmap(cells, smallWidth, smallHeight, Bitmap.Config.ARGB_8888)
        val soft = Bitmap.createScaledBitmap(small, width, height, true)
        return try {
            IntArray(width * height).also { soft.getPixels(it, 0, width, 0, 0, width, height) }
        } finally {
            if (soft !== small) soft.recycle()
            small.recycle()
        }
    }

    private fun backgroundImage(effect: MatrixRtcCameraEffect, photo: Uri?, width: Int, height: Int): IntArray {
        cachedBackground?.let { if (it.effect == effect && it.photo == photo && it.width == width && it.height == height) return it.pixels }
        cachedBackground = null
        val source = if (effect == MatrixRtcCameraEffect.PHOTO) {
            decodeCameraBackground(context, checkNotNull(photo))
        } else {
            val path = checkNotNull(assets.backgrounds[effect])
            checkNotNull(context.assets.open(path).use { BitmapFactory.decodeStream(it) })
        }
        val target = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val scale = max(width.toFloat() / source.width, height.toFloat() / source.height)
            val scaledWidth = source.width * scale
            val scaledHeight = source.height * scale
            val left = (width - scaledWidth) / 2
            val top = (height - scaledHeight) / 2
            Canvas(target).drawBitmap(source, null, RectF(left, top, left + scaledWidth, top + scaledHeight), Paint(Paint.FILTER_BITMAP_FLAG))
            val pixels = IntArray(width * height)
            target.getPixels(pixels, 0, width, 0, 0, width, height)
            cachedBackground = Background(effect, photo, width, height, pixels)
            return pixels
        } finally {
            source.recycle()
            target.recycle()
        }
    }

    override fun close() = segmenter.close()

    private data class Background(val effect: MatrixRtcCameraEffect, val photo: Uri?, val width: Int, val height: Int, val pixels: IntArray)

    private companion object {
        const val ANALYSIS_SIZE = CameraSelfieSegmenter.SIZE
    }
}

internal fun decodeCameraBackground(context: Context, uri: Uri): Bitmap {
    val resolver = context.contentResolver
    val maxSide = 1024
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        val source = if (uri.scheme == "file") {
            ImageDecoder.createSource(File(checkNotNull(uri.path)))
        } else {
            ImageDecoder.createSource(resolver, uri)
        }
        return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val side = max(info.size.width, info.size.height)
            decoder.setTargetSampleSize(((side.toLong() + maxSide - 1) / maxSide).toInt().coerceAtLeast(1))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    }
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
    val side = max(options.outWidth, options.outHeight)
    check(side > 0)
    options.inJustDecodeBounds = false
    options.inSampleSize = 1
    while (side / options.inSampleSize > maxSide) options.inSampleSize *= 2
    return checkNotNull(resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) })
}

internal class CameraMask private constructor(val width: Int, val height: Int, val alpha: ByteArray) {
    companion object {
        fun fromConfidence(width: Int, height: Int, buffer: ByteBuffer): CameraMask? {
            if (width <= 0 || height <= 0) return null
            val size = width.toLong() * height
            if (buffer.remaining() % Float.SIZE_BYTES != 0 || size != (buffer.remaining() / Float.SIZE_BYTES).toLong()) return null
            val confidence = buffer.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
            var hasBackground = false
            val alpha = ByteArray(size.toInt()) {
                val value = confidence.get()
                if (value !in 0f..1f) return null
                if (value <= 0.5f) hasBackground = true
                // Feather inward only: low-confidence pixels must not reveal the original room.
                val t = ((value - 0.5f) * 2.5f).coerceIn(0f, 1f)
                (255f * t * t * (3f - 2f * t) + 0.5f).toInt().toByte()
            }
            if (!hasBackground) return null
            return CameraMask(width, height, alpha)
        }
    }
}

/** All coordinates in the output stay in capture orientation; the encoder carries rotation separately. */
private fun rotatedIndex(x: Int, y: Int, width: Int, height: Int, targetWidth: Int, targetHeight: Int, rotation: Int): Int =
    when (rotation) {
        90 -> (x * targetHeight / width) * targetWidth + ((height - 1 - y) * targetWidth / height)
        180 -> ((height - 1 - y) * targetHeight / height) * targetWidth + ((width - 1 - x) * targetWidth / width)
        270 -> ((width - 1 - x) * targetHeight / width) * targetWidth + (y * targetWidth / height)
        else -> (y * targetHeight / height) * targetWidth + (x * targetWidth / width)
    }

internal fun composite(frame: PackedVideoFrame, mask: CameraMask, background: IntArray, backgroundWidth: Int, backgroundHeight: Int): Boolean {
    val width = frame.width
    val height = frame.height
    // Each rotation maps x and y independently. Split the lookup so scaling divisions
    // are paid once per row and column rather than for every Y, U and V sample.
    val maskX = IntArray(width) { rotatedIndex(it, 0, width, height, mask.width, mask.height, frame.rotation) }
    val bgX = IntArray(width) { rotatedIndex(it, 0, width, height, backgroundWidth, backgroundHeight, frame.rotation) }
    val chromaWidth = I420Buffers.chromaWidth(width)
    val coverage = IntArray(chromaWidth)

    var replacedBackground = false
    for (y in 0 until height) {
        val maskRow = rotatedIndex(0, y, width, height, mask.width, mask.height, frame.rotation) - maskX[0]
        val bgRow = rotatedIndex(0, y, width, height, backgroundWidth, backgroundHeight, frame.rotation) - bgX[0]
        if (y % 2 == 0) coverage.fill(255)
        for (x in 0 until width) {
            val alpha = mask.alpha[maskRow + maskX[x]].toInt() and 255
            if (alpha == 255) continue
            if (alpha == 0) replacedBackground = true
            coverage[x / 2] = minOf(coverage[x / 2], alpha)
            val rgb = background[bgRow + bgX[x]]
            val r = rgb shr 16 and 255
            val g = rgb shr 8 and 255
            val b = rgb and 255
            val index = y * width + x
            frame.y[index] = blend(frame.y[index], ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16, alpha)
        }
        if (y % 2 == 0 && y + 1 < height) continue
        val chromaRow = rotatedIndex(0, y and -2, width, height, backgroundWidth, backgroundHeight, frame.rotation) - bgX[0]
        for (x in coverage.indices) {
            val alpha = coverage[x]
            if (alpha == 255) continue
            val rgb = background[chromaRow + bgX[x * 2]]
            val r = rgb shr 16 and 255
            val g = rgb shr 8 and 255
            val b = rgb and 255
            val index = y / 2 * chromaWidth + x
            frame.u[index] = blend(frame.u[index], ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128, alpha)
            frame.v[index] = blend(frame.v[index], ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128, alpha)
        }
    }
    return replacedBackground
}

private fun blend(camera: Byte, background: Int, alpha: Int): Byte =
    if (alpha == 0) background.toByte() else (((camera.toInt() and 255) * alpha + background * (255 - alpha) + 127) / 255).toByte()
