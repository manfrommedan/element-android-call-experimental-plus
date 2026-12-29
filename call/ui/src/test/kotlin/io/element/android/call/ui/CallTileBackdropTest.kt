/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.ui

import com.google.common.truth.Truth.assertThat
import io.element.android.call.api.rtc.MatrixRtcStreamKind
import io.element.android.call.api.rtc.id.UserId
import org.junit.Test

class CallTileBackdropTest {
    private val tile = CallTileData(
        memberId = "remote",
        userId = UserId("@bob:example.org"),
        roomMember = null,
        isLocal = false,
        isMuted = false,
        isActiveSpeaker = false,
        hasVideo = false,
        isVideoMirrored = false,
    )

    @Test
    fun `it keeps the original tile when disabled even while ringing`() {
        assertThat(tile.backdropLevel(false, 1f)).isNull()
        assertThat(tile.copy(ring = CallRing.CALLING).backdropLevel(false, 1f)).isNull()
    }

    @Test
    fun `it leaves shares and failed calls undecorated`() {
        assertThat(tile.copy(streamKind = MatrixRtcStreamKind.SCREEN_SHARE).backdropLevel(true, 1f)).isNull()
        assertThat(tile.copy(ring = CallRing.NOT_SENT).backdropLevel(true, 1f)).isNull()
    }

    @Test
    fun `it limits live speech to the drawable range`() {
        assertThat(tile.backdropLevel(true, -1f)).isEqualTo(0f)
        assertThat(tile.backdropLevel(true, 0.7f)).isEqualTo(0.7f)
        assertThat(tile.backdropLevel(true, 2f)).isEqualTo(1f)
    }

    @Test
    fun `it treats missing and non-finite measurements as silence`() {
        listOf(null, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY).forEach { level ->
            assertThat(tile.backdropLevel(true, level)).isEqualTo(0f)
        }
    }

    @Test
    fun `it ignores stale speech when muted interrupted or missing detail`() {
        assertThat(tile.copy(isMuted = true).backdropLevel(true, 1f)).isEqualTo(0f)
        assertThat(tile.copy(mediaState = CallTileMediaState.RECONNECTING).backdropLevel(true, 1f)).isEqualTo(0f)
        assertThat(tile.copy(hasDetail = false).backdropLevel(true, 1f)).isEqualTo(0f)
    }

    @Test
    fun `it keeps the tint without speech in the lobby and while ringing`() {
        assertThat(tile.copy(lobbyCamera = ElementCallLobbyCamera.OFF).backdropLevel(true, 1f)).isEqualTo(0f)
        assertThat(tile.copy(ring = CallRing.CALLING).backdropLevel(true, 1f)).isEqualTo(0f)
    }
}
