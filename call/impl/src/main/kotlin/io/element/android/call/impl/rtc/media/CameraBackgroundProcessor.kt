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
import kotlin.math.abs
import kotlin.math.max

/** Owns its segmenter and bitmaps on the camera-effects worker, never on a capture or UI thread. */
internal class CameraBackgroundProcessor(
    private val context: Context,
    private val assets: CameraEffectAssets,
) : AutoCloseable {
    private val segmenter = CameraSelfieSegmenter(context)
    private val sampler = CameraPixelSampler()
    private val edges = CameraMaskFilter()
    private var cachedBackground: Background? = null

    fun apply(frame: PackedVideoFrame, effect: MatrixRtcCameraEffect, photo: Uri?): Boolean {
        val turns = frame.rotation == 90 || frame.rotation == 270
        val uprightWidth = if (turns) frame.height else frame.width
        val uprightHeight = if (turns) frame.width else frame.height
        val raw = segmenter.segment(sampler.sample(frame, ANALYSIS_SIZE, ANALYSIS_SIZE)) ?: return false
        val mask = edges.refine(raw, frame.rotation, frame.timestampUs)
        if (effect == MatrixRtcCameraEffect.BLUR) {
            val longest = max(uprightWidth, uprightHeight)
            val width = (ANALYSIS_SIZE * uprightWidth / longest).coerceAtLeast(1)
            val height = (ANALYSIS_SIZE * uprightHeight / longest).coerceAtLeast(1)
            val blurred = blurredBackground(sampler.sample(frame, width, height), width, height)
            return composite(frame, mask, blurred, width, height)
        }
        // Scale the photo once per selection and orientation, independently of the segmentation grid.
        val background = backgroundImage(effect, photo, uprightWidth, uprightHeight)
        return composite(frame, mask, background, uprightWidth, uprightHeight)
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
            input.also { soft.getPixels(it, 0, width, 0, 0, width, height) }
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

internal class CameraMask private constructor(val width: Int, val height: Int, val confidence: ByteArray) {
    companion object {
        fun fromConfidence(width: Int, height: Int, buffer: ByteBuffer): CameraMask? {
            if (width <= 0 || height <= 0) return null
            val size = width.toLong() * height
            if (buffer.remaining() % Float.SIZE_BYTES != 0 || size != (buffer.remaining() / Float.SIZE_BYTES).toLong()) return null
            val confidence = buffer.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
            var hasBackground = false
            val samples = ByteArray(size.toInt()) {
                val value = confidence.get()
                if (value !in 0f..1f) return null
                if (value <= 0.5f) hasBackground = true
                (value * 255f + 0.5f).toInt().toByte()
            }
            if (!hasBackground) return null
            return CameraMask(width, height, samples)
        }
    }
}

/** Smooth confidence before scaling. Thresholding on the model grid would bake stair steps into the silhouette. */
internal class CameraMaskFilter {
    private var scratch = ByteArray(0)
    private var last = ByteArray(0)
    private var lastWidth = 0
    private var lastRotation = 0
    private var lastTimestampUs = 0L

    fun refine(mask: CameraMask, rotation: Int, timestampUs: Long): CameraMask {
        val width = mask.width
        val source = mask.confidence
        val hasHistory = last.size == source.size && width == lastWidth && rotation == lastRotation && timestampUs - lastTimestampUs in 1L..200_000L
        if (scratch.size != source.size) {
            scratch = ByteArray(source.size)
            last = ByteArray(source.size)
        }
        for (y in 0 until mask.height) {
            val row = y * width
            for (x in 0 until width) {
                scratch[row + x] = source.smooth(row + x, 1, row, row + width - 1).toByte()
            }
        }
        for (y in 0 until mask.height) {
            val row = y * width
            val above = maxOf(0, y - 2) * width
            val below = minOf(mask.height - 1, y + 2) * width
            for (x in 0 until width) {
                val i = row + x
                val spatial = scratch.smooth(i, width, above + x, below + x)
                val previous = last[i].toInt() and 255
                val stable = if (hasHistory && abs(previous - spatial) < 32) (previous + spatial * 2 + 1) / 3 else spatial
                // Neighbours and history cannot turn a background prediction into foreground.
                val result = if ((source[i].toInt() and 255) <= 128) minOf(stable, 128) else stable
                source[i] = result.toByte()
                last[i] = source[i]
            }
        }
        lastWidth = width
        lastRotation = rotation
        lastTimestampUs = timestampUs
        return mask
    }

    // Separable binomial kernel [1, 4, 6, 4, 1] with replicated edges.
    private fun ByteArray.smooth(i: Int, step: Int, first: Int, last: Int): Int {
        val outer = (this[maxOf(first, i - 2 * step)].toInt() and 255) + (this[minOf(last, i + 2 * step)].toInt() and 255)
        val inner = (this[maxOf(first, i - step)].toInt() and 255) + (this[minOf(last, i + step)].toInt() and 255)
        return (outer + 4 * inner + 6 * (this[i].toInt() and 255) + 8) shr 4
    }
}

/** Pixel-centred interpolation towards the adjacent mask cell, in eight-bit fixed point. */
private class MaskAxis(size: Int, cells: Int, stride: Int, reversed: Boolean) {
    val base = IntArray(size)
    val delta = IntArray(size)
    val weight = IntArray(size)

    init {
        for (i in 0 until size) {
            val position = if (reversed) size - 1 - i else i
            val cell = position * cells / size
            base[i] = cell * stride
            if (size <= cells) continue
            val offset = ((position * cells % size) * 2 + cells - size) * 128 / size
            val neighbor = if (offset < 0) cell - 1 else cell + 1
            if (neighbor in 0 until cells) {
                delta[i] = (neighbor - cell) * stride
                weight[i] = abs(offset)
            }
        }
    }
}

// Apply smoothstep only after bilinear reconstruction at the output pixel centre.
private val opacity = IntArray(256) { value ->
    val t = ((value - 128) / 102f).coerceIn(0f, 1f)
    (255f * t * t * (3f - 2f * t) + 0.5f).toInt()
}

private fun ByteArray.interpolate(index: Int, dx: Int, dy: Int, wx: Int, wy: Int): Int {
    val center = this[index].toInt() and 255
    val right = this[index + dx].toInt() and 255
    val below = this[index + dy].toInt() and 255
    val diagonal = this[index + dx + dy].toInt() and 255
    val top = center * 256 + (right - center) * wx
    val bottom = below * 256 + (diagonal - below) * wx
    return opacity[(top * 256 + (bottom - top) * wy + 32768) shr 16]
}

/** Worker-local scratch. Both segmentation and blur finish reading before the next sample. */
internal class CameraPixelSampler {
    private val pixels = IntArray(CameraSelfieSegmenter.SIZE * CameraSelfieSegmenter.SIZE)
    private val lumaX = IntArray(CameraSelfieSegmenter.SIZE)
    private val chromaX = IntArray(CameraSelfieSegmenter.SIZE)

    /** Only the first [width] × [height] pixels are valid, until the next call. */
    fun sample(frame: PackedVideoFrame, width: Int, height: Int): IntArray {
        require(width in 1..CameraSelfieSegmenter.SIZE && height in 1..CameraSelfieSegmenter.SIZE)
        val inverse = (360 - frame.rotation) % 360
        val stride = I420Buffers.chromaWidth(frame.width)
        fun source(x: Int, y: Int) = rotatedIndex(x, y, width, height, frame.width, frame.height, inverse)
        fun chroma(i: Int) = (i / frame.width / 2) * stride + i % frame.width / 2

        // A quarter turn still maps each axis independently, even on odd-sized I420 planes.
        val origin = source(0, 0)
        val chromaOrigin = chroma(origin)
        for (x in 0 until width) {
            val i = source(x, 0)
            lumaX[x] = i - origin
            chromaX[x] = chroma(i) - chromaOrigin
        }
        var out = 0
        for (row in 0 until height) {
            val base = source(0, row)
            val uv = chroma(base)
            for (x in 0 until width) {
                val index = uv + chromaX[x]
                val y = ((frame.y[base + lumaX[x]].toInt() and 255) - 16).coerceAtLeast(0)
                val u = (frame.u[index].toInt() and 255) - 128
                val v = (frame.v[index].toInt() and 255) - 128
                val r = ((298 * y + 409 * v + 128) shr 8).coerceIn(0, 255)
                val g = ((298 * y - 100 * u - 208 * v + 128) shr 8).coerceIn(0, 255)
                val b = ((298 * y + 516 * u + 128) shr 8).coerceIn(0, 255)
                pixels[out++] = (255 shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return pixels
    }
}

/** Sample at pixel centres in both directions so the model and the full-size image stay aligned. */
private fun rotatedIndex(x: Int, y: Int, width: Int, height: Int, targetWidth: Int, targetHeight: Int, rotation: Int): Int {
    val col = if (rotation == 180 || rotation == 270) width - 1 - x else x
    val row = if (rotation == 90 || rotation == 180) height - 1 - y else y
    return if (rotation == 90 || rotation == 270) {
        ((col * targetHeight + targetHeight / 2) / width) * targetWidth + (row * targetWidth + targetWidth / 2) / height
    } else {
        ((row * targetHeight + targetHeight / 2) / height) * targetWidth + (col * targetWidth + targetWidth / 2) / width
    }
}

internal fun composite(frame: PackedVideoFrame, mask: CameraMask, background: IntArray, backgroundWidth: Int, backgroundHeight: Int): Boolean {
    val width = frame.width
    val height = frame.height
    // Each rotation maps x and y independently. Split the lookup so scaling divisions
    // are paid once per row and column rather than for every Y, U and V sample.
    val sideways = frame.rotation == 90 || frame.rotation == 270
    val maskX = MaskAxis(width, if (sideways) mask.height else mask.width, if (sideways) mask.width else 1, frame.rotation == 180 || frame.rotation == 270)
    val maskY = MaskAxis(height, if (sideways) mask.width else mask.height, if (sideways) 1 else mask.width, frame.rotation == 90 || frame.rotation == 180)
    val bgX = IntArray(width) { rotatedIndex(it, 0, width, height, backgroundWidth, backgroundHeight, frame.rotation) }
    val chromaWidth = I420Buffers.chromaWidth(width)
    val coverage = IntArray(chromaWidth)

    var replacedBackground = false
    for (y in 0 until height) {
        val maskRow = maskY.base[y]
        val bgRow = rotatedIndex(0, y, width, height, backgroundWidth, backgroundHeight, frame.rotation) - bgX[0]
        if (y % 2 == 0) coverage.fill(0)
        for (x in 0 until width) {
            val alpha = mask.confidence.interpolate(maskRow + maskX.base[x], maskX.delta[x], maskY.delta[y], maskX.weight[x], maskY.weight[y])
            if (alpha == 255) continue
            if (alpha == 0) replacedBackground = true
            // Chroma covers up to four luma samples. Integrate their opacity instead of
            // expanding the background colour by a whole block at every soft edge.
            val block = x / 2
            if (alpha == 0) {
                coverage[block] = -1
            } else if (coverage[block] >= 0) {
                coverage[block] += 255 - alpha
            }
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
            val missing = coverage[x]
            if (missing == 0) continue
            val samples = minOf(2, width - x * 2) * (1 + y % 2)
            val alpha = if (missing < 0) 0 else 255 - (missing + samples / 2) / samples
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
