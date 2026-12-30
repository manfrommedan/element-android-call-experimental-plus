/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.impl.rtc.media

import android.media.AudioTrack
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class AudioPlaybackTest {
    @Test
    fun `a short write followed by a route loss resumes at the first missing byte`() {
        val calls = mutableListOf<Pair<Int, Int>>()
        val results = listOf(128, AudioTrack.ERROR_DEAD_OBJECT, 832).iterator()
        var retries = 0
        val playing = writePcmFrame(
            size = 960,
            write = { offset, count ->
                calls += offset to count
                results.next()
            },
            recover = { ++retries == 1 },
        )
        assertThat(playing).isTrue()
        assertThat(retries).isEqualTo(1)
        assertThat(calls).containsExactly(0 to 960, 128 to 832, 128 to 832).inOrder()
    }

    @Test
    fun `a failed replacement cannot loop`() {
        var retries = 0
        val playing = writePcmFrame(960, { _, _ -> AudioTrack.ERROR_DEAD_OBJECT }, { ++retries == 1 })
        assertThat(playing).isFalse()
        assertThat(retries).isEqualTo(1)
    }

    @Test
    fun `a stalled write yields to the next frame`() {
        var writes = 0
        assertThat(writePcmFrame(960, { _, _ ->
            check(++writes == 1)
            0
        }, { error("unexpected recovery") })).isTrue()
    }
}
