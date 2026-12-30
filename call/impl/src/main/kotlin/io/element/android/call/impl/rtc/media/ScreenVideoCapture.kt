/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.impl.rtc.media

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.os.Build
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import io.element.android.call.impl.util.runCatchingExceptions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import livekit.org.webrtc.CapturerObserver
import livekit.org.webrtc.EglBase
import livekit.org.webrtc.ScreenCapturerAndroid
import livekit.org.webrtc.SurfaceTextureHelper
import livekit.org.webrtc.VideoFrame
import org.matrix.rtc.FfiLocalTrack
import timber.log.Timber

/**
 * Captures the screen and feeds it to a published RTC track, mirroring [CameraVideoCapture].
 *
 * The capturer is libwebrtc's `ScreenCapturerAndroid` out of the bundled jar, which wraps
 * `MediaProjection` in the same [livekit.org.webrtc.VideoCapturer] interface the camera uses - so
 * from `onFrameCaptured` onwards this is the camera path exactly, via [VideoFramePublisher].
 *
 * Three things make it different from the camera, and all three are platform rules rather than
 * choices:
 *
 * - **It needs a token from an Activity.** `MediaProjectionManager.createScreenCaptureIntent()` has
 *   to be launched for a result, and the `Intent` that comes back is what [start] takes. It is
 *   single-use: once spent it cannot be replayed, so stopping and sharing again means asking again.
 * - **The foreground service has to be up first.** From Android 14 a `mediaProjection` foreground
 *   service must already be running when the projection is claimed, which happens inside
 *   [ScreenCapturerAndroid.initialize]. The caller is responsible for that ordering.
 * - **The user can stop it from outside the app**, from the cast notification, and nothing in the
 *   capturer interface reports that. [MediaProjection.Callback] does, which is why [start] takes
 *   [onStopped] - without it the UI would go on claiming to share a screen that is no longer being
 *   captured.
 *
 * There is no local preview: [onFrame] is not plumbed, because the person sharing their screen is
 * looking at it.
 */
internal class ScreenVideoCapture(private val context: Context) {
    private var eglBase: EglBase? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var capturer: ScreenCapturerAndroid? = null
    @Volatile
    private var track: FfiLocalTrack? = null
    private var firstFrame = CompletableDeferred<Boolean>()

    suspend fun awaitFirstFrame(): Boolean = withTimeoutOrNull(5_000) { firstFrame.await() } == true

    private val publisher = VideoFramePublisher(label = "screen", framesPerLog = FRAMES_PER_LOG)

    /**
     * Claim the projection and start publishing to [track].
     *
     * @param track the published screen-share track the captured frames go to.
     * @param permissionData the `Intent` an Activity got back from
     * `MediaProjectionManager.createScreenCaptureIntent()`.
     * @param onStopped called if the projection ends without us asking - the user stopping it from
     * the system UI, or the platform revoking it. Called on a binder thread.
     * @return whether capture started. False means nothing was claimed and nothing needs stopping.
     */
    fun start(track: FfiLocalTrack, permissionData: Intent, size: Pair<Int, Int>, onStopped: () -> Unit): Boolean {
        if (capturer != null) return true

        val egl = EglBase.create()
        // The helper needs a GL context because toI420() on a texture frame is a GPU operation -
        // the projection hands us an OpenGL texture, and this is what reads it back as pixels.
        val helper = SurfaceTextureHelper.create("MatrixRtcScreenCapture", egl.eglBaseContext)
        if (helper == null) {
            Timber.w("MatrixRTC: could not create a surface texture helper, not capturing the screen")
            egl.release()
            return false
        }

        val ready = CompletableDeferred<Boolean>()
        firstFrame = ready
        val projectionCallback = object : MediaProjection.Callback() {
            override fun onStop() {
                ready.complete(false)
                Timber.i("MatrixRTC: screen capture stopped from outside the app")
                onStopped()
            }
        }
        val screenCapturer = ScreenCapturerAndroid(permissionData, projectionCallback)
        val (width, height) = size

        // Claiming the projection happens inside initialize(), so this is where a missing
        // mediaProjection foreground service surfaces - as a SecurityException on Android 14+,
        // which would otherwise take the process down.
        // A static display may produce just one frame, even before startCapture returns.
        publisher.reset()
        this.track = track
        val started = runCatchingExceptions {
            screenCapturer.initialize(helper, context, capturerObserver(helper, track, ready))
            screenCapturer.startCapture(width, height, VideoFormat.SCREEN_FPS)
        }.onFailure {
            Timber.w(it, "MatrixRTC: could not start screen capture")
        }.isSuccess

        if (!started) {
            this.track = null
            // startCapture may have obtained the projection before a later setup step failed.
            runCatchingExceptions { screenCapturer.stopCapture() }
            runCatchingExceptions { screenCapturer.dispose() }
            helper.dispose()
            egl.release()
            return false
        }

        eglBase = egl
        surfaceTextureHelper = helper
        capturer = screenCapturer
        Timber.i("MatrixRTC: capturing the screen at ${width}x$height@${VideoFormat.SCREEN_FPS}")
        return true
    }

    /**
     * Release the projection. Safe to call when nothing is running, and safe to call twice.
     *
     * `stopCapture` blocks until the capture thread has actually stopped, which is what makes it
     * safe to dispose the helper afterwards - the alternative is a frame arriving on a released GL
     * context.
     */
    fun stop() {
        track = null
        firstFrame.complete(false)
        capturer?.let { screenCapturer ->
            runCatchingExceptions { screenCapturer.stopCapture() }
                .onFailure { Timber.w(it, "MatrixRTC: screen capture did not stop cleanly") }
            runCatchingExceptions { screenCapturer.dispose() }
        }
        capturer = null
        surfaceTextureHelper?.dispose()
        surfaceTextureHelper = null
        eglBase?.release()
        eglBase = null
    }

    private fun capturerObserver(helper: SurfaceTextureHelper, owner: FfiLocalTrack, ready: CompletableDeferred<Boolean>) = object : CapturerObserver {
        private val pacer = ScreenFramePacer()

        override fun onCapturerStarted(success: Boolean) {
            if (success) {
                Timber.i("MatrixRTC: screen capture started")
            } else {
                Timber.w("MatrixRTC: screen capture failed to start")
            }
        }

        override fun onCapturerStopped() {
            Timber.i("MatrixRTC: screen capture stopped after ${publisher.publishedFrameCount} frame(s)")
        }

        override fun onFrameCaptured(frame: VideoFrame) {
            if (track !== owner) return
            val delay = pacer.delayMs(SystemClock.uptimeMillis())
            if (delay == 0L) {
                submit(frame)
                return
            }
            // SurfaceTextureHelper owns just one outstanding texture. While it is retained,
            // updates coalesce in WebRTC, and a final static frame is never discarded.
            frame.retain()
            val posted = helper.handler.postDelayed({
                try {
                    if (track === owner) submit(frame)
                } finally {
                    frame.release()
                }
            }, delay)
            if (!posted) frame.release()
        }

        private fun submit(frame: VideoFrame) {
            pacer.submitted(SystemClock.uptimeMillis())
            if (publisher.publish(owner, frame) && !ready.isCompleted) ready.complete(true)
        }
    }

    /**
     * The size of the virtual display, which decides what everyone else sees.
     *
     * Scaled down from the real screen rather than captured at native resolution: a modern phone is
     * around 1080x2400, and `FEEDBACK.md` item 14 records that our per-frame repacking already
     * dominates CPU at VGA. Capturing five times the pixels of a camera frame would make the phone
     * the bottleneck long before the network was.
     *
     * The aspect ratio is kept, because a stretched screen share is worse than a small one, and both
     * dimensions are forced even - I420 has half-resolution chroma planes, so an odd dimension has no
     * exact representation.
     */
    fun captureSize(): Pair<Int, Int> {
        val (screenWidth, screenHeight) = screenSize()
        val longest = maxOf(screenWidth, screenHeight)
        if (longest <= 0) return VideoFormat.SCREEN_MAX_EDGE to VideoFormat.SCREEN_MAX_EDGE
        val scale = minOf(1f, VideoFormat.SCREEN_MAX_EDGE.toFloat() / longest)
        return makeEven((screenWidth * scale).toInt()) to makeEven((screenHeight * scale).toInt())
    }

    private fun screenSize(): Pair<Int, Int> {
        // The RTC stack owns an application context. Window metrics require a visual context.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val display = context.getSystemService(android.hardware.display.DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
            if (display != null) {
                val window = context.createDisplayContext(display).createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION, null)
                val bounds = window.getSystemService(WindowManager::class.java)?.maximumWindowMetrics?.bounds
                if (bounds != null && !bounds.isEmpty) return bounds.width() to bounds.height()
            }
        }
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        context.getSystemService(WindowManager::class.java)?.defaultDisplay?.getRealMetrics(metrics)
        return metrics.widthPixels to metrics.heightPixels
    }

    private fun makeEven(value: Int) = value / 2 * 2

    private companion object {
        /** Five seconds at the requested frame rate. */
        const val FRAMES_PER_LOG = VideoFormat.SCREEN_FPS * 5L
    }
}
