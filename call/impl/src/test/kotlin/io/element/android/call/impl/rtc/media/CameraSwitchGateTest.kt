/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.impl.rtc.media

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class CameraSwitchGateTest {
    @Test
    fun `missing callback unblocks frames and a late callback cannot complete a retry`() {
        var now = 0L
        val gate = CameraSwitchGate { now }
        val first = requireNotNull(gate.begin())
        now = 4_999L
        assertThat(gate.begin()).isNull()
        now = 5_000L
        assertThat(gate.isPending()).isFalse()
        val next = requireNotNull(gate.begin())
        assertThat(gate.finish(first)).isFalse()
        assertThat(gate.isPending()).isTrue()
        assertThat(gate.finish(next)).isTrue()
        assertThat(gate.isPending()).isFalse()
    }

    @Test
    fun `stopping capture invalidates outstanding callbacks`() {
        val gate = CameraSwitchGate { 0L }
        val first = requireNotNull(gate.begin())
        gate.reset()
        assertThat(gate.finish(first)).isFalse()
        assertThat(gate.begin()).isNotNull()
    }
}
