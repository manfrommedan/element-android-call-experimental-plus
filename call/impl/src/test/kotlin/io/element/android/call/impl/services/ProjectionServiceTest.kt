/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.impl.services

import android.Manifest
import com.google.common.truth.Truth.assertThat
import io.element.android.call.tests.testutils.robolectric.RobolectricTest
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@Config(sdk = [28, 36])
class ProjectionServiceTest : RobolectricTest() {
    @Test
    fun `dispatching the intent does not grant projection and a missing stack refuses the upgrade`() = runTest {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val pending = async(start = CoroutineStart.UNDISPATCHED) { ElementCallForegroundService.awaitProjection(app, "attempt") }
        val intent = requireNotNull(shadowOf(app).nextStartedService)
        assertThat(pending.isCompleted).isFalse()

        val service = Robolectric.buildService(ElementCallForegroundService::class.java).create()
        try {
            service.get().onStartCommand(intent, 0, 1)
            assertThat(pending.await()).isFalse()
        } finally {
            service.destroy()
        }
    }

    @Test
    fun `a missing microphone permission refuses the upgrade without starting a service`() = runTest {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        assertThat(ElementCallForegroundService.awaitProjection(app, "attempt")).isFalse()
        assertThat(shadowOf(app).nextStartedService).isNull()
    }
}
