/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.impl.rtc.media

/** What we ask the screen capture for. The camera's format is [CameraCaptureFormat]'s. */
internal object VideoFormat {
    /**
     * The longest edge of a screen share, which is scaled to fit inside it.
     *
     * Well below a phone's real 1080x2400. Text has to stay readable, so this cannot go as low as
     * the camera, but every pixel is repacked in Kotlin on the way out (`FEEDBACK.md` item 14) and
     * native resolution would be five times the camera's load.
     */
    const val SCREEN_MAX_EDGE = 1280

    /** Ceiling during motion. A static screen does not need a periodic redraw. */
    const val SCREEN_FPS = 30
}

/** Space conversions on the capture thread. WebRTC's screen capturer ignores its fps argument. */
internal class ScreenFramePacer {
    private var nextMs = 0L

    fun delayMs(nowMs: Long): Long = (nextMs - nowMs).coerceAtLeast(0L)

    fun submitted(nowMs: Long) {
        nextMs = nowMs + 1_000L / VideoFormat.SCREEN_FPS
    }
}
