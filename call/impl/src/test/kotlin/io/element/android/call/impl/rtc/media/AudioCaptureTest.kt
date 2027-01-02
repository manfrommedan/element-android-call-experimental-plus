/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.impl.rtc.media

import android.media.AudioRecord
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class AudioCaptureTest {
    @Test
    fun `a silent recorder gets one replacement and only healthy frames rearm recovery`() {
        val recovery = MicrophoneRecovery()
        var retries = 0
        fun read(bytes: Int) = recovery.afterRead(bytes, 960) {
            retries++
            true
        }
        repeat(99) { read(0) }
        assertThat(retries).isEqualTo(0)
        assertThat(read(0)).isEqualTo(0)
        assertThat(retries).isEqualTo(1)
        repeat(99) { read(960) }
        assertThat(read(AudioRecord.ERROR_DEAD_OBJECT)).isEqualTo(AudioRecord.ERROR)
        assertThat(retries).isEqualTo(1)
        repeat(100) { read(960) }
        assertThat(read(AudioRecord.ERROR_INVALID_OPERATION)).isEqualTo(0)
        assertThat(retries).isEqualTo(2)
    }

    @Test
    fun `a failed replacement ends capture instead of retrying forever`() {
        assertThat(MicrophoneRecovery().afterRead(AudioRecord.ERROR, 960) { false }).isEqualTo(AudioRecord.ERROR)
    }

    @Test
    fun `short reads complete a single frame without restarting capture`() {
        val requests = mutableListOf<Pair<Int, Int>>()
        val read = readPcmFrame(960, { offset, size ->
            requests += offset to size
            minOf(size, 384)
        }, { error("unexpected recovery") })
        assertThat(read).isEqualTo(960)
        assertThat(requests).containsExactly(0 to 960, 384 to 576, 768 to 192).inOrder()
    }

    @Test
    fun `dead recorder after a partial read restarts the frame on the replacement`() {
        val requests = mutableListOf<Pair<Int, Int>>()
        val results = listOf(128, AudioRecord.ERROR_DEAD_OBJECT, 960).iterator()
        var replacements = 0
        val read = readPcmFrame(960, { offset, size ->
            requests += offset to size
            results.next()
        }, { ++replacements == 1 })
        assertThat(read).isEqualTo(960)
        assertThat(replacements).isEqualTo(1)
        assertThat(requests).containsExactly(0 to 960, 128 to 832, 0 to 960).inOrder()
    }

    @Test
    fun `capture never loops on a dead replacement or reopens for a different error`() {
        for (replacement in listOf(true, false)) {
            var attempts = 0
            val read = readPcmFrame(960, { _, _ -> AudioRecord.ERROR_DEAD_OBJECT }, {
                check(++attempts == 1)
                replacement
            })
            assertThat(read).isEqualTo(AudioRecord.ERROR_DEAD_OBJECT)
            assertThat(attempts).isEqualTo(1)
        }
        for (result in listOf(0, AudioRecord.ERROR_INVALID_OPERATION, AudioRecord.ERROR_BAD_VALUE)) {
            assertThat(readPcmFrame(960, { _, _ -> result }, { error("unexpected recovery") })).isEqualTo(result)
        }
    }
}
