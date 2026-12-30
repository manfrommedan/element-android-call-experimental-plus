/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.impl.rtc.media

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import io.element.android.call.api.rtc.MatrixRtcCameraEffect
import io.element.android.call.api.rtc.MatrixRtcCameraEffectState
import io.element.android.call.api.rtc.MatrixRtcCameraEffectStatus
import io.element.android.call.api.rtc.MatrixRtcCameraEffects
import io.element.android.call.impl.util.runCatchingExceptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import livekit.org.webrtc.VideoFrame
import org.matrix.rtc.FfiLocalTrack
import timber.log.Timber
import java.io.File
import java.util.concurrent.Executors

internal data class PackedVideoFrame(
    val width: Int,
    val height: Int,
    val rotation: Int,
    val timestampUs: Long,
    val y: ByteArray,
    val u: ByteArray,
    val v: ByteArray,
)

internal data class CameraEffectAssets(
    val backgrounds: Map<MatrixRtcCameraEffect, String>,
) {
    companion object {
        fun find(context: Context): CameraEffectAssets? {
            val directory = "element-call-plus/assets"
            val files = runCatchingExceptions { context.assets.list(directory).orEmpty() }.getOrNull() ?: return null
            val backgrounds = mapOf(MatrixRtcCameraEffect.ARC to "background-arc-", MatrixRtcCameraEffect.GLOW to "background-glow-")
                .mapNotNull { (effect, prefix) ->
                    files.singleOrNull { it.startsWith(prefix) && it.endsWith(".jpg") }?.let { effect to "$directory/$it" }
                }.toMap()
            return CameraEffectAssets(backgrounds)
        }
    }
}

/** Checked on frames and retries, so a missing WebRTC callback never needs a timer thread. */
internal class CameraSwitchGate(private val nowMs: () -> Long = SystemClock::elapsedRealtime) {
    private var pending: Any? = null
    private var deadlineMs = 0L
    private var frontFacing = true

    fun start(isFrontCamera: Boolean) {
        reset()
        frontFacing = isFrontCamera
    }

    fun effectiveEffect(selected: MatrixRtcCameraEffect): MatrixRtcCameraEffect =
        if (frontFacing) selected else MatrixRtcCameraEffect.NONE

    // A timeout permits a retry, but cannot confirm which lens is producing frames.
    fun blocksFrames(selected: MatrixRtcCameraEffect): Boolean =
        isPending() || (pending != null && selected != MatrixRtcCameraEffect.NONE)

    fun begin(): Any? {
        if (isPending()) return null
        deadlineMs = nowMs() + SWITCH_TIMEOUT_MS
        return Any().also { pending = it }
    }

    // A late success still describes the physical camera until another request supersedes it.
    fun isPending(): Boolean = pending != null && nowMs() < deadlineMs

    fun finish(token: Any, isFrontCamera: Boolean? = null): Boolean {
        if (pending !== token) return false
        if (isFrontCamera != null) frontFacing = isFrontCamera
        pending = null
        return true
    }

    fun reset() {
        pending = null
    }

    private companion object {
        const val SWITCH_TIMEOUT_MS = 5_000L
    }
}

internal class CameraEffectPipeline(
    private val context: Context,
    private val assets: CameraEffectAssets,
    private val publisher: VideoFramePublisher,
) : MatrixRtcCameraEffects {
    override val choices = listOf(MatrixRtcCameraEffect.NONE, MatrixRtcCameraEffect.BLUR) + assets.backgrounds.keys
    override val savedPhotoLimit = CameraBackgroundGallery.MAX_PHOTOS
    private val mutableState = MutableStateFlow(MatrixRtcCameraEffectState(MatrixRtcCameraEffect.NONE, MatrixRtcCameraEffectStatus.OFF, null))
    override val state = mutableState.asStateFlow()
    private val lock = Any()
    private var running = false
    private var generation = 0L
    private var track: FfiLocalTrack? = null
    private val cameraSwitch = CameraSwitchGate()
    private var worker: Worker? = null
    private var processingFailed = false
    private var lastTimestampUs: Long? = null
    private var photo: Uri? = null
    private var selectedEffect = MatrixRtcCameraEffect.NONE
    private var selectedPhotoId: String? = null
    private val gallery by lazy { CameraBackgroundGallery(File(context.noBackupFilesDir, "element-call-backgrounds")) }

    override fun previewAssetPath(effect: MatrixRtcCameraEffect): String? = assets.backgrounds[effect]

    override fun select(effect: MatrixRtcCameraEffect) = synchronized(lock) {
        if (effect !in choices) return@synchronized
        updateSelection(effect)
    }

    override fun selectPhoto(uri: String) = synchronized(lock) {
        val selected = Uri.parse(uri)
        if (selected.scheme != "content") return@synchronized
        updateSelection(MatrixRtcCameraEffect.PHOTO, selected)
    }

    override suspend fun savedPhotos() = withContext(Dispatchers.IO) {
        runCatchingExceptions { gallery.photos() }.getOrDefault(emptyList())
    }

    override suspend fun savePhoto(uri: String): Boolean = withContext(Dispatchers.IO) {
        val selected = Uri.parse(uri)
        if (selected.scheme != "content") return@withContext false
        runCatchingExceptions {
            val bitmap = decodeCameraBackground(context, selected)
            try {
                val saved = gallery.save { output -> bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output) }
                if (saved != null) {
                    synchronized(lock) { updateSelection(MatrixRtcCameraEffect.PHOTO, Uri.fromFile(saved), saved.nameWithoutExtension) }
                }
                saved != null
            } finally {
                bitmap.recycle()
            }
        }.getOrDefault(false)
    }

    override suspend fun selectSavedPhoto(id: String): Boolean = withContext(Dispatchers.IO) {
        val saved = gallery.find(id) ?: return@withContext false
        synchronized(lock) { updateSelection(MatrixRtcCameraEffect.PHOTO, Uri.fromFile(saved), savedPhotoId = id) }
        true
    }

    override suspend fun removeSavedPhoto(id: String): Boolean = withContext(Dispatchers.IO) {
        val removed = runCatchingExceptions { gallery.remove(id) }.getOrNull() ?: return@withContext false
        synchronized(lock) {
            if (photo == Uri.fromFile(removed)) {
                updateSelection(MatrixRtcCameraEffect.BLUR)
            }
        }
        true
    }

    private fun updateSelection(effect: MatrixRtcCameraEffect, uri: Uri? = null, savedPhotoId: String? = null) {
        photo = uri
        selectedEffect = effect
        selectedPhotoId = savedPhotoId
        applySelection()
    }

    private fun applySelection() {
        val effect = cameraSwitch.effectiveEffect(selectedEffect)
        generation++
        lastTimestampUs = null
        processingFailed = false
        val status = if (effect == MatrixRtcCameraEffect.NONE) MatrixRtcCameraEffectStatus.OFF else MatrixRtcCameraEffectStatus.APPLYING
        mutableState.value = MatrixRtcCameraEffectState(effect, status, selectedPhotoId.takeIf { effect == MatrixRtcCameraEffect.PHOTO })
        if (effect == MatrixRtcCameraEffect.NONE) releaseWorker()
    }

    fun start(isFrontCamera: Boolean) = synchronized(lock) {
        running = true
        cameraSwitch.start(isFrontCamera)
        applySelection()
    }

    fun stop() = synchronized(lock) {
        running = false
        track = null
        cameraSwitch.reset()
        invalidateFrames()
        releaseWorker()
    }

    fun setTrack(track: FfiLocalTrack?) = synchronized(lock) {
        this.track = track
        invalidateFrames()
    }

    fun beginCameraSwitch(): Any? = synchronized(lock) {
        if (!running) return@synchronized null
        cameraSwitch.begin()?.also { invalidateFrames() }
    }

    fun endCameraSwitch(token: Any, isFrontCamera: Boolean? = null) = synchronized(lock) {
        if (!cameraSwitch.finish(token, isFrontCamera)) return@synchronized false
        if (isFrontCamera != null) applySelection()
        true
    }

    private fun invalidateFrames() {
        generation++
        lastTimestampUs = null
        if (mutableState.value.status == MatrixRtcCameraEffectStatus.ACTIVE) {
            mutableState.value = mutableState.value.copy(status = MatrixRtcCameraEffectStatus.APPLYING)
        }
    }

    fun publish(frame: VideoFrame) {
        val timestampUs = frame.timestampNs / 1_000L
        val frameGeneration = synchronized(lock) {
            if (!running || cameraSwitch.blocksFrames(selectedEffect) || processingFailed) return
            if (mutableState.value.effect != MatrixRtcCameraEffect.NONE) {
                if (worker?.busy == true || worker?.closing == true) return
                if (lastTimestampUs?.let { timestampUs - it in 0L until 66_000L } == true) return
            }
            generation
        }
        // Conversion can wait on GL. A track, camera or effect change during that wait invalidates even a raw frame.
        val packed = publisher.pack(frame) ?: return
        synchronized(lock) {
            if (!running || generation != frameGeneration || processingFailed) return
            val effect = mutableState.value.effect
            if (effect == MatrixRtcCameraEffect.NONE) {
                publisher.publish(track, packed)
            } else {
                process(packed, effect, frameGeneration)
            }
        }
    }

    private fun process(packed: PackedVideoFrame, effect: MatrixRtcCameraEffect, frameGeneration: Long) {
        val current = worker ?: Worker().also { worker = it }
        // Never queue camera buffers. The worker only owns copied planes, not a held camera texture.
        if (current.busy || current.closing) return
        lastTimestampUs = packed.timestampUs
        val frameTrack = track
        val framePhoto = photo
        current.busy = true
        current.executor.execute {
            var ready = false
            var failed = false
            try {
                val processor = current.processor ?: CameraBackgroundProcessor(context, assets).also { current.processor = it }
                ready = processor.apply(packed, effect, framePhoto)
            } catch (failure: Exception) {
                // Drop the frame, never substitute camera pixels for a selected background.
                Timber.w("MatrixRTC: background processing failed (%s)", failure.javaClass.simpleName)
                failed = true
            } catch (failure: LinkageError) {
                // The native runtime is not necessarily loadable on the host's ABI.
                Timber.w("MatrixRTC: background runtime unavailable (%s)", failure.javaClass.simpleName)
                failed = true
            } finally {
                synchronized(lock) {
                    current.busy = false
                    if (running && frameGeneration == generation) {
                        if (ready) publisher.publish(frameTrack, packed)
                        processingFailed = failed
                        mutableState.value = mutableState.value.copy(
                            status = if (ready) MatrixRtcCameraEffectStatus.ACTIVE else MatrixRtcCameraEffectStatus.UNAVAILABLE,
                        )
                        if (failed) releaseWorker()
                    }
                }
            }
        }
    }

    private fun releaseWorker() {
        val current = worker ?: return
        if (current.closing) return
        current.closing = true
        current.executor.execute {
            try {
                current.processor?.close()
            } catch (_: Exception) {
                Timber.w("MatrixRTC: camera effects processor did not close cleanly")
            } catch (_: LinkageError) {
                Timber.w("MatrixRTC: camera effects processor could not be closed")
            } finally {
                synchronized(lock) { worker = null }
            }
        }
        current.executor.shutdown()
    }

    private class Worker {
        val executor = Executors.newSingleThreadExecutor()
        var busy = false
        var closing = false
        var processor: CameraBackgroundProcessor? = null
    }
}
