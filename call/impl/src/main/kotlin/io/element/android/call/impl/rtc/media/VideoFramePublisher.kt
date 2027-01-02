/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.impl.rtc.media

import io.element.android.call.api.rtc.MatrixRtcVideoFrame
import io.element.android.call.impl.util.runCatchingExceptions
import livekit.org.webrtc.VideoFrame
import org.matrix.rtc.FfiLocalTrack
import org.matrix.rtc.FfiVideoFrameData
import org.matrix.rtc.FfiVideoRotation
import timber.log.Timber

/**
 * Turns a captured frame into a published one: repack the planes, hand them to the FFI, and pass a
 * copy back for a local preview.
 *
 * Shared by the camera and the screen because the two differ only in where the frames come from -
 * everything from `toI420()` onwards is identical, down to the reasons for it, and the one thing
 * worse than this indirection would be two copies of it drifting apart. Each capturer owns its own
 * instance, so the frame counter and the warned-once flags are per capture rather than per process.
 *
 * Not thread-safe, and does not need to be: a capturer delivers frames on one thread and this is only
 * ever called from there.
 *
 * @param label what this is capturing, for the log line. "camera" or "screen".
 * @param framesPerLog how many frames between log lines, so a 30fps camera and a 5fps screen share
 * both report about as often.
 * @param onFrame receives a copy of every published frame, for a self view. Called on the capture thread.
 */
internal class VideoFramePublisher(
    private val label: String,
    private val framesPerLog: Long,
    private val onFrame: ((MatrixRtcVideoFrame) -> Unit)? = null,
) {
    private var frameCount = 0L

    // Monotonic across camera reopens. A self-view frame is not a successful RTC submission.
    @Volatile
    var submittedFrames = 0L
        private set

    private var hasWarnedAboutConversion = false
    private var hasWarnedAboutPublishing = false

    fun reset() {
        frameCount = 0L
        hasWarnedAboutConversion = false
        hasWarnedAboutPublishing = false
    }

    /** Frames delivered since the last [reset], for a "did anything happen" check. */
    val publishedFrameCount: Long get() = frameCount

    /**
     * Convert [frame] and publish it to [track], or with no track only hand the copy to the self view.
     *
     * The frame is not ours to release - the capturer's session releases it once the callback
     * returns, and a consumer that wants to keep it must retain it. We copy instead, so we never do.
     */
    fun publish(track: FfiLocalTrack?, frame: VideoFrame): Boolean = pack(frame)?.let { publish(track, it) } ?: false

    fun pack(frame: VideoFrame): PackedVideoFrame? {
        val i420 = frame.buffer.toI420()
        if (i420 == null) {
            // Once. A conversion that fails once fails every frame, and at capture rate this would
            // otherwise be the only thing in the log.
            if (!hasWarnedAboutConversion) {
                hasWarnedAboutConversion = true
                Timber.w("MatrixRTC: cannot convert a captured $label frame to I420, no video will be published")
            }
            return null
        }
        return try {
            val width = i420.width
            val height = i420.height
            val chromaWidth = I420Buffers.chromaWidth(width)
            val chromaHeight = I420Buffers.chromaHeight(height)
            PackedVideoFrame(
                width,
                height,
                frame.rotation,
                frame.timestampNs / NANOS_PER_MICRO,
                I420Buffers.packPlane(i420.dataY, i420.strideY, width, height),
                I420Buffers.packPlane(i420.dataU, i420.strideU, chromaWidth, chromaHeight),
                I420Buffers.packPlane(i420.dataV, i420.strideV, chromaWidth, chromaHeight),
            )
        } finally {
            i420.release()
        }
    }

    fun publish(track: FfiLocalTrack?, frame: PackedVideoFrame): Boolean {
        val (width, height, rotationDegrees, timestampUs, packedY, packedU, packedV) = frame
        val chromaWidth = I420Buffers.chromaWidth(width)
        val chromaHeight = I420Buffers.chromaHeight(height)

        // Avoid queuing media frames behind membership and stats on the session's FFI dispatcher.
        val submitted = track != null &&
            runCatchingExceptions {
                track.captureVideo(
                    FfiVideoFrameData(
                        width = width.toUInt(),
                        height = height.toUInt(),
                        // Keep the frame geometry stable across rotation; the receiver turns it upright.
                        rotation = rotationDegrees.toFfiRotation(),
                        timestampUs = timestampUs,
                        dataY = packedY,
                        strideY = width.toUInt(),
                        dataU = packedU,
                        strideU = chromaWidth.toUInt(),
                        dataV = packedV,
                        strideV = chromaWidth.toUInt(),
                    )
                )
            }.onFailure {
                if (!hasWarnedAboutPublishing) {
                    hasWarnedAboutPublishing = true
                    Timber.w(it, "MatrixRTC: cannot publish a captured $label frame, no video will reach the call")
                }
            }.isSuccess

        if (submitted) submittedFrames++

        // After publishing, and outside the failure branch above: a preview that keeps working while
        // nothing reaches the call is what separates "the capture is broken" from "the transport is".
        onFrame?.invoke(
            MatrixRtcVideoFrame(
                width = width,
                height = height,
                rotationDegrees = rotationDegrees,
                timestampUs = timestampUs,
                dataY = I420Buffers.toDirectBuffer(packedY),
                strideY = width,
                dataU = I420Buffers.toDirectBuffer(packedU),
                strideU = chromaWidth,
                dataV = I420Buffers.toDirectBuffer(packedV),
                strideV = chromaWidth,
            )
        )

        frameCount++
        // The dimensions and rotation are here because the capturer picks the format, not us: what it
        // settled on is only visible from a frame.
        if (frameCount == 1L || frameCount % framesPerLog == 0L) {
            Timber.i("MatrixRTC: captured $frameCount $label frame(s), ${width}x$height rotated $rotationDegrees")
        }
        return submitted
    }

    private companion object {
        const val NANOS_PER_MICRO = 1_000L
    }
}

/**
 * Anything other than the four right angles is not representable, and a capturer only ever reports
 * those - so an unexpected value is a bug rather than a frame to drop, and treating it as upright
 * keeps the picture flowing while the log says what happened.
 */
private fun Int.toFfiRotation(): FfiVideoRotation = when (this) {
    0 -> FfiVideoRotation.DEG0
    90 -> FfiVideoRotation.DEG90
    180 -> FfiVideoRotation.DEG180
    270 -> FfiVideoRotation.DEG270
    else -> {
        Timber.w("MatrixRTC: unexpected frame rotation $this, sending it as upright")
        FfiVideoRotation.DEG0
    }
}
