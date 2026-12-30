/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.impl.rtc.media

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/** Serialises publication with both the app's stop and MediaProjection's asynchronous onStop. */
internal class ScreenShareLifecycle(
    private val scope: CoroutineScope,
    private val stopCapture: () -> Unit,
    private val unpublish: suspend () -> Unit,
) {
    private val mutex = Mutex()
    private var active: AtomicBoolean? = null
    private var closed = false

    suspend fun <T> start(
        publish: suspend () -> T,
        capture: (track: T, onStopped: () -> Unit) -> Boolean,
        unmute: suspend () -> Unit,
    ) = mutex.withLock {
        synchronized(this) { check(!closed) }
        if (active != null) return@withLock
        val revoked = AtomicBoolean()
        var started = false
        try {
            val track = publish()
            // close() cannot suspend. No FFI suspension or wait for a callback under this monitor.
            synchronized(this) {
                check(!closed)
                check(capture(track) {
                    revoked.set(true)
                    scope.launch { mutex.withLock { if (active === revoked) release() } }
                }) { "Screen capture did not start" }
            }
            check(!revoked.get())
            unmute()
            synchronized(this) {
                check(!closed && !revoked.get())
                active = revoked
                started = true
            }
        } finally {
            if (!started) release()
        }
    }

    suspend fun stop() = mutex.withLock {
        if (active != null) release()
    }

    private suspend fun release() {
        active = null
        try {
            synchronized(this) { if (!closed) stopCapture() }
        } finally {
            withContext(NonCancellable) { unpublish() }
        }
    }

    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        stopCapture()
    }
}
