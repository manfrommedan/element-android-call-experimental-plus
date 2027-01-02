/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.ui

import com.google.common.truth.Truth.assertThat
import io.element.android.call.api.ElementCallConnection
import io.element.android.call.api.rtc.MatrixRtcStreamKind
import io.element.android.call.api.rtc.MatrixRtcStreamRef
import io.element.android.call.api.rtc.id.UserId
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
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
    fun `direct dialling survives empty stage and self view but yields to remote media`() {
        val initial = anElementCallScreenState(isDm = true, memberCount = 1).copy(
            connection = ElementCallConnection.RequestingPermission,
            tiles = persistentListOf(),
            isNativePlusEnabled = true,
        )
        val preview = initial.copy(connection = ElementCallConnection.Joining, tiles = persistentListOf(tile.copy(isLocal = true)))
        val calling = preview.copy(connection = ElementCallConnection.Calling(null, false))
        val ringing = calling.copy(connection = ElementCallConnection.Calling(tile.userId, true), tiles = persistentListOf(tile.copy(ring = CallRing.CALLING)))
        val connecting = preview.copy(connection = ElementCallConnection.ConnectingMedia)
        listOf(initial, preview, calling, ringing, connecting).forEach { assertThat(it.canShowDialling).isTrue() }
        listOf(
            initial.copy(isNativePlusEnabled = false),
            initial.copy(isDm = false),
            ringing.copy(isLeavingForPictureInPicture = true),
            ringing.copy(isScreenSharing = true),
            connecting.copy(tiles = persistentListOf(tile)),
            connecting.copy(connection = ElementCallConnection.Connected),
            connecting.copy(connection = ElementCallConnection.Ended),
        ).forEach { assertThat(it.canShowDialling).isFalse() }
    }

    @Test
    fun `only incoming audio packets or decoded remote video establish reception`() {
        val mic = MatrixRtcStreamRef(tile.memberId, MatrixRtcStreamKind.MICROPHONE)
        val camera = MatrixRtcStreamRef(tile.memberId, MatrixRtcStreamKind.CAMERA)
        val state = anElementCallScreenState(isDm = true).copy(tiles = persistentListOf(tile.copy(hasVideo = true)))
        assertThat(state.incomingMedia()).isEqualTo(IncomingMedia.Waiting)
        assertThat(state.copy(receiveStats = persistentMapOf(mic.copy(memberId = "self") to aReceiveStats())).incomingMedia())
            .isEqualTo(IncomingMedia.Waiting)
        assertThat(state.copy(receiveStats = persistentMapOf(camera to aReceiveStats())).incomingMedia()).isEqualTo(IncomingMedia.Waiting)
        val video = state.copy(receiveStats = persistentMapOf(camera to aReceiveStats().copy(framesDecoded = 1)))
        assertThat(video.incomingMedia()).isEqualTo(IncomingMedia.WaitingAudio)
        assertThat(video.copy(tiles = persistentListOf(tile.copy(hasVideo = true, isMuted = true))).incomingMedia()).isEqualTo(IncomingMedia.Received)
        val audio = state.copy(receiveStats = persistentMapOf(mic to aReceiveStats()))
        assertThat(audio.incomingMedia()).isEqualTo(IncomingMedia.WaitingVideo)
        assertThat(audio.copy(tiles = persistentListOf(tile)).incomingMedia()).isEqualTo(IncomingMedia.Received)
        val stale = audio.copy(receiveStats = persistentMapOf(mic to aReceiveStats().copy(isStalled = true)))
        assertThat(stale.incomingMedia()).isEqualTo(IncomingMedia.Interrupted)
        val picture = aReceiveStats().copy(framesDecoded = 12)
        assertThat(stale.copy(receiveStats = persistentMapOf(mic to aReceiveStats().copy(isStalled = true), camera to picture)).incomingMedia())
            .isEqualTo(IncomingMedia.AudioStalled)
        assertThat(audio.copy(receiveStats = persistentMapOf(mic to aReceiveStats(), camera to picture.copy(isStalled = true))).incomingMedia())
            .isEqualTo(IncomingMedia.VideoStalled)
        assertThat(audio.copy(tiles = persistentListOf(tile.copy(isMuted = true))).incomingMedia()).isEqualTo(IncomingMedia.BothOff)
        assertThat(audio.copy(tiles = persistentListOf(tile.copy(mediaState = CallTileMediaState.RECONNECTING))).incomingMedia())
            .isEqualTo(IncomingMedia.Interrupted)
    }

    @Test
    fun `only a connected Native Plus group moves the count into visible chrome`() {
        val state = anElementCallScreenState(memberCount = 3).copy(isNativePlusEnabled = true, isStageChromeVisible = true)
        assertThat(state.showsGroupCountInTitle).isTrue()
        assertThat(state.copy(isDm = true).showsGroupCountInTitle).isFalse()
        assertThat(state.copy(isNativePlusEnabled = false).showsGroupCountInTitle).isFalse()
        assertThat(state.copy(connection = ElementCallConnection.Joining).showsGroupCountInTitle).isFalse()
        assertThat(state.copy(isLeavingForPictureInPicture = true).showsGroupCountInTitle).isFalse()
        assertThat(state.copy(isStageChromeVisible = false).showsGroupCountInTitle).isFalse()
    }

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
    fun `small fluctuations do not restart the voice animation`() {
        assertThat((0..50).map { (it / 1000f).voiceIntensity() }.distinct()).containsExactly(0f)
        assertThat(0.51f.voiceIntensity()).isEqualTo(0.54f.voiceIntensity())
        assertThat(1f.voiceIntensity()).isEqualTo(1f)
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
