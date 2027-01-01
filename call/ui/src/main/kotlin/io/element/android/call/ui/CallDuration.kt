/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.ui

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.seconds

/**
 * How long the call has been connected, as `mm:ss`, ticking only while visible.
 *
 * Driven from the elapsed-realtime stamp the controller took at connect rather than by counting its
 * own ticks, so a label that was off screen for a minute comes back showing the right time rather
 * than one minute behind. Shared by the minimized bar and the one-to-one call screen, so the two
 * can never disagree about the same call.
 */
@Composable
internal fun rememberCallDuration(connectedAtElapsedMs: Long?): String {
    if (connectedAtElapsedMs == null) return ""
    // Previews and screenshot tests have no clock worth reading, and a ticking value would make
    // every screenshot differ from the last.
    if (LocalInspectionMode.current) return "00:00"
    fun elapsed() = (SystemClock.elapsedRealtime() - connectedAtElapsedMs).coerceAtLeast(0L) / 1000
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var elapsedSeconds by remember(connectedAtElapsedMs) { mutableLongStateOf(elapsed()) }
    LaunchedEffect(connectedAtElapsedMs, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                elapsedSeconds = elapsed()
                delay(1.seconds)
            }
        }
    }
    return remember(elapsedSeconds) { "%02d:%02d".format(elapsedSeconds / 60, elapsedSeconds % 60) }
}
