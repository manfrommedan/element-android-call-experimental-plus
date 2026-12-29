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
    val model: String,
    val backgrounds: Map<MatrixRtcCameraEffect, String>,
) {
    companion object {
        fun find(context: Context): CameraEffectAssets? {
            val directory = "element-call-plus/assets"
            val files = runCatchingExceptions { context.assets.list(directory).orEmpty() }.getOrNull() ?: return null
            val model = files.singleOrNull { it.startsWith("selfie_segmenter-") && it.endsWith(".tflite") } ?: return null
            val backgrounds = mapOf(MatrixRtcCameraEffect.ARC to "background-arc-", MatrixRtcCameraEffect.GLOW to "background-glow-")
                .mapNotNull { (effect, prefix) ->
                    files.singleOrNull { it.startsWith(prefix) && it.endsWith(".jpg") }?.let { effect to "$directory/$it" }
                }.toMap()
            return CameraEffectAssets("$directory/$model", backgrounds)
        }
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
    private var cameraSwitch: Any? = null
    private var worker: Worker? = null
    private var processingFailed = false
    private var lastTimestampUs: Long? = null
    private var photo: Uri? = null
    private val gallery by lazy { CameraBackgroundGallery(File(context.noBackupFilesDir, "element-call-backgrounds")) }

    override fun previewAssetPath(effect: MatrixRtcCameraEffect): String? = assets.backgrounds[effect]

    override fun select(effect: MatrixRtcCameraEffect) = synchronized(lock) {
        if (effect !in choices) return@synchronized
        photo = null
        updateSelection(effect)
    }

    override fun selectPhoto(uri: String) = synchronized(lock) {
        val selected = Uri.parse(uri)
        if (selected.scheme != "content") return@synchronized
        selectPhoto(selected)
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
                gallery.save { output -> bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output) } != null
            } finally {
                bitmap.recycle()
            }
        }.getOrDefault(false)
    }

    override suspend fun selectSavedPhoto(id: String): Boolean = withContext(Dispatchers.IO) {
        val saved = gallery.find(id) ?: return@withContext false
        synchronized(lock) { selectPhoto(Uri.fromFile(saved)) }
        true
    }

    override suspend fun removeSavedPhoto(id: String): Boolean = withContext(Dispatchers.IO) {
        val removed = runCatchingExceptions { gallery.remove(id) }.getOrNull() ?: return@withContext false
        synchronized(lock) {
            if (photo == Uri.fromFile(removed)) {
                photo = null
                updateSelection(MatrixRtcCameraEffect.BLUR)
            }
        }
        true
    }

    private fun selectPhoto(uri: Uri) {
        photo = uri
        updateSelection(MatrixRtcCameraEffect.PHOTO)
    }

    private fun updateSelection(effect: MatrixRtcCameraEffect) {
        generation++
        lastTimestampUs = null
        processingFailed = false
        val status = if (effect == MatrixRtcCameraEffect.NONE) MatrixRtcCameraEffectStatus.OFF else MatrixRtcCameraEffectStatus.APPLYING
        val savedPhotoId = photo?.takeIf { it.scheme == "file" }?.lastPathSegment?.removeSuffix(".jpg")
        mutableState.value = MatrixRtcCameraEffectState(effect, status, savedPhotoId)
        if (effect == MatrixRtcCameraEffect.NONE) releaseWorker()
    }

    fun start() = synchronized(lock) {
        running = true
        if (mutableState.value.status == MatrixRtcCameraEffectStatus.UNAVAILABLE) updateSelection(mutableState.value.effect)
    }

    fun stop() = synchronized(lock) {
        running = false
        track = null
        cameraSwitch = null
        invalidateFrames()
        releaseWorker()
    }

    fun setTrack(track: FfiLocalTrack?) = synchronized(lock) {
        this.track = track
        invalidateFrames()
    }

    fun beginCameraSwitch(): Any? = synchronized(lock) {
        if (!running || cameraSwitch != null) return@synchronized null
        invalidateFrames()
        Any().also { cameraSwitch = it }
    }

    fun endCameraSwitch(token: Any) = synchronized(lock) {
        if (cameraSwitch === token) cameraSwitch = null
    }

    private fun invalidateFrames() {
        generation++
        lastTimestampUs = null
        if (mutableState.value.status == MatrixRtcCameraEffectStatus.ACTIVE) {
            mutableState.value = mutableState.value.copy(status = MatrixRtcCameraEffectStatus.APPLYING)
        }
    }

    fun publish(frame: VideoFrame) = synchronized(lock) {
        if (!running || cameraSwitch != null) return@synchronized
        val effect = mutableState.value.effect
        val frameTrack = track
        if (effect == MatrixRtcCameraEffect.NONE) {
            publisher.publish(frameTrack, frame)
            return@synchronized
        }
        if (processingFailed) return@synchronized
        val current = worker ?: Worker().also { worker = it }
        // Never queue camera buffers. The worker only owns copied planes, not a held camera texture.
        if (current.busy || current.closing) return@synchronized
        val timestampUs = frame.timestampNs / 1_000L
        if (lastTimestampUs?.let { timestampUs - it in 0L until 66_000L } == true) return@synchronized
        val packed = publisher.pack(frame) ?: return@synchronized
        lastTimestampUs = timestampUs
        val frameGeneration = generation
        val framePhoto = photo
        current.busy = true
        current.executor.execute {
            var ready = false
            var failed = false
            try {
                val processor = current.processor ?: CameraBackgroundProcessor(context, assets).also { current.processor = it }
                ready = processor.apply(packed, effect, framePhoto)
            } catch (_: Exception) {
                // Drop the frame, never substitute camera pixels for a selected background.
                failed = true
            } catch (_: LinkageError) {
                // The native runtime is not necessarily loadable on the host's ABI.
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
