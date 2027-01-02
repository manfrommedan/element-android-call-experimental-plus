/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.impl.rtc.media

import com.google.common.truth.Truth.assertThat
import io.element.android.call.impl.rtc.awaitCameraFrame
import io.element.android.call.impl.rtc.checkCameraProgress
import io.element.android.call.impl.util.runCatchingExceptions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ScreenShareLifecycleTest {
    @Test
    fun `switch needs a frame after the callback even if the previous lens delivered frames`() = runTest {
        var frames = 32L
        assertThat(awaitCameraFrame(32) { frames }).isFalse()
        launch { frames++ }
        assertThat(awaitCameraFrame(32) { frames }).isTrue()
    }

    @Test
    fun `screen pacing limits bursts without delaying an idle display or catching up after stalls`() {
        val pacer = ScreenFramePacer()
        assertThat(pacer.delayMs(0)).isEqualTo(0)
        pacer.submitted(0)
        assertThat(pacer.delayMs(8)).isEqualTo(25)
        assertThat(pacer.delayMs(400)).isEqualTo(0)
        pacer.submitted(400)
        assertThat(pacer.delayMs(401)).isEqualTo(32)
    }

    @Test
    fun `a projection change only recovers stalled capture`() = runTest {
        var frames = 42L
        val stalls = mutableListOf<Long>()
        val healthy = launch { checkCameraProgress({ frames }, stalls::add) }
        runCurrent()
        frames++
        healthy.join()
        assertThat(stalls).isEmpty()
        checkCameraProgress({ frames }, stalls::add)
        assertThat(stalls).containsExactly(43L)
    }

    @Test
    fun `a superseded projection check cannot reopen the camera`() = runTest {
        val check = launch { checkCameraProgress({ 0L }) { error("late recovery") } }
        runCurrent()
        check.cancelAndJoin()
    }

    @Test
    fun `system stop and a simultaneous stop tap retract a publication once`() = runTest {
        var stops = 0
        var retractions = 0
        lateinit var revoke: () -> Unit
        val lifecycle = ScreenShareLifecycle(this, { stops++ }, { retractions++ })
        lifecycle.start(
            publish = { Unit },
            capture = { _, callback ->
                revoke = callback
                true
            },
            unmute = {},
        )
        revoke()
        runCurrent()
        lifecycle.stop()
        assertThat(stops).isEqualTo(1)
        assertThat(retractions).isEqualTo(1)
    }

    @Test
    fun `revocation during unmute rolls back and a late stop cannot end the next share`() = runTest {
        val events = mutableListOf<String>()
        val lifecycle = ScreenShareLifecycle(this, { events += "stop" }, { events += "unpublish" })
        lateinit var revoke: () -> Unit
        val failure = runCatchingExceptions {
            lifecycle.start(
                publish = { events += "publish" },
                capture = { _, callback ->
                    revoke = callback
                    true
                },
                unmute = { revoke() },
            )
        }
        assertThat(failure.isFailure).isTrue()
        lifecycle.start({ events += "retry" }, { _, _ -> true }, { events += "unmute" })
        revoke()
        runCurrent()
        assertThat(events).containsExactly("publish", "stop", "unpublish", "retry", "unmute").inOrder()
        lifecycle.stop()
        lifecycle.stop()
        assertThat(events.takeLast(2)).containsExactly("stop", "unpublish").inOrder()
        assertThat(events).hasSize(7)
    }

    @Test
    fun `refused capture and failed unmute leave no published track`() = runTest {
        val events = mutableListOf<String>()
        val lifecycle = ScreenShareLifecycle(this, { events += "stop" }, { events += "unpublish" })
        for (started in listOf(false, true)) {
            val failure = runCatchingExceptions {
                lifecycle.start({ Unit }, { _, _ -> started }, { error("unmute failed") })
            }
            assertThat(failure.isFailure).isTrue()
        }
        assertThat(events).containsExactly("stop", "unpublish", "stop", "unpublish").inOrder()
    }

    @Test
    fun `cancelling startup stops capture and finishes the suspending cleanup`() = runTest {
        val released = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val lifecycle = ScreenShareLifecycle(this, { events += "stop" }, {
            released.await()
            events += "unpublish"
        })
        val job = launch { lifecycle.start({ Unit }, { _, _ -> true }, { awaitCancellation() }) }
        runCurrent()
        job.cancel()
        runCurrent()
        assertThat(events).containsExactly("stop")
        released.complete(Unit)
        job.cancelAndJoin()
        assertThat(events).containsExactly("stop", "unpublish").inOrder()
    }

    @Test
    fun `session close during publication prevents a capture after teardown`() = runTest {
        val gate = CompletableDeferred<Unit>()
        var captured = false
        val lifecycle = ScreenShareLifecycle(this, {}, {})
        val job = launch {
            val result = runCatchingExceptions {
                lifecycle.start({ gate.await() }, { _, _ ->
                    captured = true
                    true
                }, {})
            }
            assertThat(result.isFailure).isTrue()
        }
        runCurrent()
        lifecycle.close()
        gate.complete(Unit)
        job.join()
        assertThat(captured).isFalse()
        var publishedAgain = false
        val retry = runCatchingExceptions { lifecycle.start({ publishedAgain = true }, { _, _ -> true }, {}) }
        assertThat(retry.isFailure).isTrue()
        assertThat(publishedAgain).isFalse()
    }
}
