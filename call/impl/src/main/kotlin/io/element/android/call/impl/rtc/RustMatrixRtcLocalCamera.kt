/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.impl.rtc

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import io.element.android.call.api.ElementCallDispatchers
import io.element.android.call.api.rtc.MatrixRtcLocalCamera
import io.element.android.call.api.rtc.MatrixRtcVideoFrame
import io.element.android.call.impl.rtc.media.CameraVideoCapture
import io.element.android.call.impl.rtc.media.PreparedCamera
import io.element.android.call.impl.util.runCatchingExceptions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.matrix.rtc.FfiLocalTrack
import timber.log.Timber

/** Our camera over libwebrtc's capturer, from the lobby into the call (feature-hq 045 R49). */
internal class RustMatrixRtcLocalCamera(
    private val context: Context,
    private val dispatchers: ElementCallDispatchers,
    val enableEffects: Boolean = false,
) : MatrixRtcLocalCamera {
    /**
     * One frame of slack and drop the oldest, because the camera must never wait for a renderer. A dropped frame costs a
     * stale self view for a thirtieth of a second; blocking would stall the camera thread and, with it, publishing.
     */
    private val _frames = MutableSharedFlow<MatrixRtcVideoFrame>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val frames: Flow<MatrixRtcVideoFrame> = _frames

    private val _isCapturing = MutableStateFlow(false)
    override val isCapturing: StateFlow<Boolean> = _isCapturing.asStateFlow()

    private val _isFrontFacing = MutableStateFlow(true)
    override val isFrontFacing: StateFlow<Boolean> = _isFrontFacing.asStateFlow()

    private val capture = CameraVideoCapture(context, enableEffects = enableEffects, onFrame = { _frames.tryEmit(it) })
    override val effects get() = capture.effects

    /** Start, stop and attach never interleave: a stop racing a start would leave the camera open with nothing to close it. */
    private val lock = Any()
    private var attachedTrack: FfiLocalTrack? = null

    /** The camera open and its format, or null while stopped: what the session publishes a track with. */
    val prepared: PreparedCamera? get() = capture.camera

    override suspend fun start(): Result<Unit> = withContext(dispatchers.io) {
        synchronized(lock) {
            runCatchingExceptions {
                if (capture.isCapturing) return@runCatchingExceptions
                // The capturer's classes come from the RTC AAR's native library.
                MatrixRtcFfi.ensureInitialized()
                val camera = checkNotNull(capture.prepare()) { "no camera to open" }
                check(capture.start(camera)) { "the camera did not open" }
                // Read back rather than assumed: a device with no front camera starts on the back one.
                _isFrontFacing.value = capture.isFrontFacing
                _isCapturing.value = true
            }.onFailure { Timber.w(it, "MatrixRTC: could not start the camera") }
        }
    }

    private val switching = Mutex()

    override suspend fun switchCamera(): Result<Unit> = withContext(dispatchers.io) {
        // The controller coalesces taps. Queue behind a projection recovery rather than
        // reporting a successful switch without ever asking Camera2 to change lenses.
        switching.withLock {
            runCatchingExceptions {
                val result = CompletableDeferred<Long?>()
                val (initial, target, progress) = synchronized(lock) {
                    val previous = checkNotNull(capture.camera)
                    // A lobby has only a preview. In a call, conversion and the RTC hand-off must work too.
                    val count = if (attachedTrack == null) capture::capturedFrames else capture::submittedFrames
                    val next = capture.switchCamera(onFailure = { result.complete(null) }) { isFrontFacing ->
                        _isFrontFacing.value = isFrontFacing
                        result.complete(count())
                    }
                    Triple(previous, next, count)
                }
                // Never stop a Camera2 capturer on its own callback thread. Reopen once on an
                // error or lost callback, and only while this publication still owns the camera.
                if (!enableEffects) return@runCatchingExceptions
                val baseline = withTimeoutOrNull(5_000) { result.await() }
                if (baseline != null && awaitCameraFrame(baseline, progress)) return@runCatchingExceptions
                val reopenedAt = synchronized(lock) {
                    val track = attachedTrack ?: error("No active camera publication")
                    if (capture.camera !== initial && capture.camera !== target) return@runCatchingExceptions
                    if (baseline != null && progress() != baseline) return@runCatchingExceptions
                    runCatchingExceptions { reopen(target, track) }.onFailure { stop() }.getOrThrow()
                }
                if (!awaitCameraFrame(reopenedAt) { capture.submittedFrames }) {
                    synchronized(lock) {
                        if (attachedTrack != null && capture.camera === target && capture.submittedFrames == reopenedAt) {
                            stop()
                            error("Camera did not deliver a frame")
                        }
                    }
                }
            }.onFailure { Timber.w(it, "MatrixRTC: failed to switch camera") }
        }
    }

    private fun reopen(target: PreparedCamera, track: FfiLocalTrack): Long {
        capture.stop()
        check(context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
        check(capture.start(target))
        val baseline = capture.submittedFrames
        capture.attach(track)
        _isFrontFacing.value = capture.isFrontFacing
        return baseline
    }

    /** Publish the running capture to [track]: nothing reopens (R49). */
    fun attach(track: FfiLocalTrack) = synchronized(lock) {
        capture.attach(track)
        attachedTrack = track
    }

    fun detach() = synchronized(lock) {
        attachedTrack = null
        capture.detach()
    }

    /** A Camera2 capturer can stay allocated after losing its device during a projection change. */
    suspend fun checkAfterProjectionChange(onFailure: suspend () -> Unit) {
        val initial = switching.withLock { synchronized(lock) { capture.camera?.takeIf { attachedTrack != null } } } ?: return
        checkCameraProgress({ capture.capturedFrames }) { previous ->
            val failed = switching.withLock {
                val (track, submitted) = synchronized(lock) {
                    val active = attachedTrack ?: return@withLock false
                    if (capture.camera !== initial || capture.capturedFrames != previous) return@withLock false
                    val before = runCatchingExceptions { reopen(initial, active) }.getOrElse {
                        stop()
                        return@withLock true
                    }
                    active to before
                }
                if (awaitCameraFrame(submitted) { capture.submittedFrames }) return@withLock false
                synchronized(lock) {
                    if (attachedTrack !== track || capture.camera !== initial || capture.submittedFrames != submitted) return@withLock false
                    stop()
                    true
                }
            }
            // Never call back into the session while holding either camera lock.
            if (failed) onFailure()
        }
    }

    override fun stop() = synchronized(lock) {
        attachedTrack = null
        if (capture.isCapturing) Timber.i("MatrixRTC: stopping the camera")
        capture.stop()
        _isCapturing.value = false
    }
}

internal suspend fun checkCameraProgress(frameCount: () -> Long, onStall: suspend (Long) -> Unit) {
    val initial = frameCount()
    delay(2_000)
    if (frameCount() == initial) onStall(initial)
}

internal suspend fun awaitCameraFrame(initial: Long, frameCount: () -> Long): Boolean =
    withTimeoutOrNull(2_000) {
        while (frameCount() == initial) delay(50)
        true
    } == true
