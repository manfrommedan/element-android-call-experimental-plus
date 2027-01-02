/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.call.impl

import android.content.Intent
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import io.element.android.call.api.ElementCallConnection
import io.element.android.call.api.ElementCallData
import io.element.android.call.api.ElementCallEndReason
import io.element.android.call.api.ElementCallFailure
import io.element.android.call.api.ElementCallHandRequestFailure
import io.element.android.call.api.ElementCallInterruption
import io.element.android.call.api.ElementCallOptions
import io.element.android.call.api.ElementCallPreferences
import io.element.android.call.api.ElementCallRoomContext
import io.element.android.call.api.ElementCallWindowRect
import io.element.android.call.api.analytics.NoOpElementCallAnalytics
import io.element.android.call.api.audio.CallAudioDeviceType
import io.element.android.call.api.rtc.MatrixRtcAudioLevel
import io.element.android.call.api.rtc.MatrixRtcCallEnd
import io.element.android.call.api.rtc.MatrixRtcCallEvent
import io.element.android.call.api.rtc.MatrixRtcCallIntent
import io.element.android.call.api.rtc.MatrixRtcCallKind
import io.element.android.call.api.rtc.MatrixRtcCallStatus
import io.element.android.call.api.rtc.MatrixRtcConnectionLossReason
import io.element.android.call.api.rtc.MatrixRtcConnectionState
import io.element.android.call.api.rtc.MatrixRtcDetailWindow
import io.element.android.call.api.rtc.MatrixRtcFrameEncryptionDiagnostic
import io.element.android.call.api.rtc.MatrixRtcFrameEncryptionState
import io.element.android.call.api.rtc.MatrixRtcGroupNotify
import io.element.android.call.api.rtc.MatrixRtcInterruptions
import io.element.android.call.api.rtc.MatrixRtcJoinException
import io.element.android.call.api.rtc.MatrixRtcLocalState
import io.element.android.call.api.rtc.MatrixRtcMediaPhase
import io.element.android.call.api.rtc.MatrixRtcMembershipFormat
import io.element.android.call.api.rtc.MatrixRtcReactionKind
import io.element.android.call.api.rtc.MatrixRtcReceiveStats
import io.element.android.call.api.rtc.MatrixRtcRing
import io.element.android.call.api.rtc.MatrixRtcRingPhase
import io.element.android.call.api.rtc.MatrixRtcScreenCaptureToken
import io.element.android.call.api.rtc.MatrixRtcSignallingHealth
import io.element.android.call.api.rtc.MatrixRtcStreamKind
import io.element.android.call.api.rtc.MatrixRtcStreamRef
import io.element.android.call.api.rtc.MatrixRtcTileId
import io.element.android.call.api.rtc.MatrixRtcTileKind
import io.element.android.call.api.rtc.MatrixRtcUnableToDecrypt
import io.element.android.call.api.rtc.MatrixRtcVideoCodec
import io.element.android.call.api.rtc.id.UserId
import io.element.android.call.impl.audio.CallSoundEffect
import io.element.android.call.impl.rtc.ReceiveProgress
import io.element.android.call.test.A_ROOM_ID
import io.element.android.call.test.A_USER_ID
import io.element.android.call.test.FakeElementCallLifecycleListener
import io.element.android.call.test.FakeElementCallPreferencesStore
import io.element.android.call.test.FakeElementCallRoomContextProvider
import io.element.android.call.test.FakeMatrixRtcCall
import io.element.android.call.test.FakeMatrixRtcClient
import io.element.android.call.test.FakeMatrixRtcMediaSession
import io.element.android.call.test.aRoster
import io.element.android.call.test.aTile
import io.element.android.call.test.aWindowedRoster
import io.element.android.call.test.audio.FakeAudioFocus
import io.element.android.call.test.audio.FakeCallAudioDeviceController
import io.element.android.call.test.audio.aBluetoothHeadset
import io.element.android.call.test.audio.aSpeaker
import io.element.android.call.test.audio.anEarpiece
import io.element.android.call.tests.testutils.WarmUpRule
import io.element.android.call.tests.testutils.consumeItemsUntilPredicate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val A_LOCAL_MEMBER_ID = "6ffd927ac275815176463d6fee57ed62"
private const val A_REMOTE_MEMBER_ID = "2921a8e353fbc938be76f5b2f4946178"
private const val ANOTHER_REMOTE_MEMBER_ID = "3d7f0c7c6f2a4d0b9e8a1c5b7d6e4f21"
private val A_REACTING_USER_ID = UserId("@carol:example.org")
private val A_RECEIVE_STATS = MatrixRtcReceiveStats(
    packetsReceived = 1_200,
    packetsLost = 0,
    bytesReceived = 144_000,
    jitter = 0.004,
    framesDecoded = 0,
    framesDropped = 0,
    totalSamplesReceived = 48_000,
    concealedSamples = 24_000,
    silentConcealedSamples = 24_000,
    concealmentEvents = 1,
    codec = "audio/opus",
)

/**
 * The call itself, over fakes of everything it talks to: the RTC service, the audio route, the
 * platform seam and the host's ports. What the screen makes of the snapshot is tested in
 * `ElementCallScreenStateTest`, in the ui module, against a fake of this.
 */
@Suppress("LargeClass")
@OptIn(ExperimentalCoroutinesApi::class)
class DefaultElementCallControllerTest {
    @get:Rule val warmUpRule = WarmUpRule()

    @Test
    fun `receive progress expires frozen counters independently and resets on replacement`() {
        val progress = ReceiveProgress()
        val mic = MatrixRtcStreamRef(A_REMOTE_MEMBER_ID, MatrixRtcStreamKind.MICROPHONE)
        val camera = mic.copy(kind = MatrixRtcStreamKind.CAMERA)
        fun report(index: Long) = progress.update(
            mapOf(mic to A_RECEIVE_STATS, camera to A_RECEIVE_STATS.copy(framesDecoded = index))
        )
        repeat(4) { assertThat(report(it.toLong()).getValue(mic).isStalled).isFalse() }
        val stalled = report(4)
        assertThat(stalled.getValue(mic).isStalled).isTrue()
        assertThat(stalled.getValue(camera).isStalled).isFalse()
        progress.update(emptyMap(), setOf(mic))
        assertThat(report(5).getValue(mic).isStalled).isTrue()
        val resumed = progress.update(mapOf(mic to A_RECEIVE_STATS.copy(packetsReceived = 1_201)))
        assertThat(resumed.getValue(mic).isStalled).isFalse()
        val loss = progress.update(mapOf(mic to A_RECEIVE_STATS.copy(packetsReceived = 1_299, packetsLost = 2)))
        assertThat(loss.getValue(mic).intervalLossPercent).isEqualTo(2.0)
        progress.update(emptyMap())
        assertThat(report(1).getValue(mic).isStalled).isFalse()
    }

    @Test
    fun `a requested call waits for the microphone permission and tells the host it started`() = runTest {
        val lifecycleListener = FakeElementCallLifecycleListener()
        val controller = createController(lifecycleListener = lifecycleListener)

        val initialState = controller.state.value!!
        assertThat(initialState.connection).isEqualTo(ElementCallConnection.RequestingPermission)
        assertThat(initialState.isMicrophonePermissionGranted).isFalse()
        assertThat(initialState.memberCount).isEqualTo(0)
        assertThat(lifecycleListener.startedCalls.map { it.roomId }).containsExactly(A_ROOM_ID)
    }

    @Test
    fun `a second start while a call is running is ignored`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)

        controller.startCall(ElementCallData(roomId = A_ROOM_ID, intent = MatrixRtcCallIntent.VIDEO, isStartingCall = true, isDm = false, skipsLobby = true))
        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        assertThat(controller.state.value?.callData?.intent).isEqualTo(MatrixRtcCallIntent.AUDIO)
        assertThat(rtcClient.roomCount).isEqualTo(1)
    }

    @Test
    fun `denying the microphone fails the call before anything reaches the room or the ring`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val platform = FakeElementCallPlatform()
        var audioFocusRequests = 0
        val controller = createController(
            rtcClient = rtcClient,
            platform = platform,
            audioFocus = FakeAudioFocus(requestAudioFocusResult = { audioFocusRequests++ }, releaseAudioFocusResult = {}),
            roomIsDm = true,
        )
        assertThat(controller.state.value?.connection).isEqualTo(ElementCallConnection.RequestingPermission)
        assertThat(rtcClient.roomCount).isEqualTo(0)

        controller.setMicrophonePermissionGranted(false)
        runCurrent()

        assertThat(controller.state.value?.connection).isEqualTo(ElementCallConnection.Failed(ElementCallFailure.MicrophoneRefused))
        assertThat(rtcClient.roomCount).isEqualTo(0)
        assertThat(platform.startForegroundServiceCount).isEqualTo(0)
        assertThat(audioFocusRequests).isEqualTo(0)
    }

    @Test
    fun `a camera refused before media turns the camera off and the call carries on without it`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient, isAudioCall = false)

        controller.setMicrophonePermissionGranted(true)
        controller.setCameraPermissionGranted(false)
        runCurrent()

        assertThat(controller.state.value?.connection).isEqualTo(ElementCallConnection.Connected)
        assertThat(controller.state.value?.isCameraEnabled).isFalse()
        assertThat(rtcClient.lastCall?.lastMediaSession?.cameraEnabledCalls).isEmpty()
    }

    /** The voice-call tap made while joining: recorded as an intent, then granted once media is up. */
    @Test
    fun `a camera tapped on while a voice call joins and granted after it connects turns on`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient, isAudioCall = true)
        controller.setMicrophonePermissionGranted(true)
        controller.setCameraEnabled(true)
        runCurrent()

        controller.setCameraPermissionGranted(true)
        runCurrent()

        assertThat(rtcClient.lastCall?.lastMediaSession?.cameraEnabledCalls).contains(true)
    }

    @Test
    fun `granting the microphone joins and connects media`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)

        controller.state.filterNotNull().test {
            awaitItem()
            controller.setMicrophonePermissionGranted(true)

            val states = consumeItemsUntilPredicate { it.connection == ElementCallConnection.Connected }
            assertThat(states.last().isMicrophonePermissionGranted).isTrue()
            assertThat(rtcClient.roomCount).isEqualTo(1)
            assertThat(rtcClient.lastCall?.connectMediaCount).isEqualTo(1)
            assertThat(rtcClient.lastCall?.lastMediaSession?.publishMicrophoneCount).isEqualTo(1)
            cancelAndIgnoreRemainingEvents()
        }
    }

    /**
     * Spec rule R8: the call works with no UI attached at all. Nothing collects the state here - the
     * call is driven exactly as the host's Activity would drive it and then left alone - and it still
     * joins, holds the foreground service and the audio route, and publishes.
     */
    @Test
    fun `an audio call joins, publishes the microphone and survives with no screen collecting its state`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val audioDevices = FakeCallAudioDeviceController()
        val platform = FakeElementCallPlatform()
        var startedServiceBeforeCapture: Boolean? = null
        val audioFocus = FakeAudioFocus(
            // Audio focus is taken right before capture, so this is the moment to look.
            requestAudioFocusResult = { startedServiceBeforeCapture = platform.startForegroundServiceCount == 1 },
            releaseAudioFocusResult = {},
        )
        val controller = createController(
            rtcClient = rtcClient,
            audioDeviceController = audioDevices,
            platform = platform,
            audioFocus = audioFocus,
        )

        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        assertThat(controller.state.value?.connection).isEqualTo(ElementCallConnection.Connected)
        assertThat(startedServiceBeforeCapture).isTrue()
        assertThat(rtcClient.lastCall?.lastMediaSession?.publishMicrophoneCount).isEqualTo(1)
        assertThat(audioDevices.startCount).isEqualTo(1)
        assertThat(audioDevices.stopCount).isEqualTo(0)
        assertThat(platform.stopForegroundServiceCount).isEqualTo(0)
        assertThat(rtcClient.lastCall?.leaveCount).isEqualTo(0)
    }

    /** In every format: a branch that skipped the count would report an empty call while media worked. */
    @Test
    fun `a call reports the core's member count`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)

        controller.state.filterNotNull().test {
            awaitItem()
            controller.setMicrophonePermissionGranted(true)
            consumeItemsUntilPredicate { it.connection == ElementCallConnection.Connected }

            // memberCount, not members.size. Both say who is in the slot, but the core answers them
            // differently: memberCount is a question we ask and it counts on the spot, while members
            // arrives on a subscription the core has to wake - and it does not wake it for the
            // Element Call compat path, so members can sit empty for an entire working call.
            // Pushed rather than read at zero, which is the initial value and would pass unsubscribed.
            rtcClient.lastCall?.memberCount?.value = 1

            val states = consumeItemsUntilPredicate { it.memberCount == 1 }
            assertThat(states.last().memberCount).isEqualTo(1)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a call opens its room in the membership format the store holds`() = runTest {
        MatrixRtcMembershipFormat.entries.forEach { preferred ->
            val rtcClient = FakeMatrixRtcClient()
            val controller = createController(rtcClient = rtcClient, membershipFormat = preferred)

            controller.state.filterNotNull().test {
                awaitItem()
                controller.setMicrophonePermissionGranted(true)

                consumeItemsUntilPredicate { it.connection == ElementCallConnection.Connected }
                // Passed to the room rather than merely stored: the format also fixes the member id, the SFU
                // identity and the token endpoint, so a call joined with the wrong one connects and
                // stays silent rather than failing.
                assertThat(rtcClient.lastMembershipFormat).isEqualTo(preferred)
                cancelAndIgnoreRemainingEvents()
            }
        }
    }

    @Test
    fun `a failed join fails the call, and dismissing it shuts the room down`() = runTest {
        val rtcClient = FakeMatrixRtcClient(joinResult = { Result.failure(IllegalStateException("Homeserver offers no LiveKit transport")) })
        val controller = createController(rtcClient = rtcClient)

        controller.state.filterNotNull().test {
            awaitItem()
            controller.setMicrophonePermissionGranted(true)

            val states = consumeItemsUntilPredicate { it.connection is ElementCallConnection.Failed }
            val failure = (states.last().connection as ElementCallConnection.Failed).failure as ElementCallFailure.Other
            assertThat(failure.message).contains("LiveKit")
            assertThat(rtcClient.lastRoom?.shutdownCount).isEqualTo(0)
            cancelAndIgnoreRemainingEvents()
        }
        controller.hangUp()
        runCurrent()

        assertThat(rtcClient.lastRoom?.shutdownCount).isEqualTo(1)
    }

    @Test
    fun `hanging up disconnects the media, leaves the session and clears the call`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val lifecycleListener = FakeElementCallLifecycleListener()
        val controller = createController(rtcClient = rtcClient, lifecycleListener = lifecycleListener)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        controller.hangUp()
        runCurrent()

        assertThat(rtcClient.lastCall?.lastMediaSession?.disconnectCount).isEqualTo(1)
        assertThat(rtcClient.lastCall?.leaveCount).isEqualTo(1)
        assertThat(rtcClient.lastRoom?.shutdownCount).isEqualTo(1)
        // Null rather than Ended: the screen closes on the call going away, and the bar with it.
        assertThat(controller.state.value).isNull()
        assertThat(lifecycleListener.endedCalls.map { it?.roomId }).containsExactly(A_ROOM_ID)
    }

    @Test
    fun `a call ended by the far end is torn down without leaving`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        rtcClient.lastCall!!.status.value = MatrixRtcCallStatus.Ended(MatrixRtcCallEnd.SlotClosed)
        runCurrent()

        assertThat(controller.state.value).isNull()
        assertThat(rtcClient.lastCall?.lastMediaSession?.disconnectCount).isEqualTo(1)
        assertThat(rtcClient.lastCall?.leaveCount).isEqualTo(0)
    }

    /** 034 R27: the reason stays until the user closes it, and the core has already left. */
    @Test
    fun `a lost connection is shown until dismissed, and is not left again`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val lifecycleListener = FakeElementCallLifecycleListener()
        val controller = createController(rtcClient = rtcClient, lifecycleListener = lifecycleListener)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        rtcClient.lastCall!!.status.value =
            MatrixRtcCallStatus.Ended(MatrixRtcCallEnd.ConnectionClosed(MatrixRtcConnectionLossReason.NEVER_CONNECTED, "SFU went away"))
        runCurrent()
        assertThat(controller.state.value?.connection)
            .isEqualTo(ElementCallConnection.Failed(ElementCallFailure.ConnectionLost(MatrixRtcConnectionLossReason.NEVER_CONNECTED)))

        controller.hangUp()
        runCurrent()
        assertThat(controller.state.value).isNull()
        assertThat(rtcClient.lastCall?.leaveCount).isEqualTo(0)
        assertThat(lifecycleListener.endReasons).containsExactly(ElementCallEndReason.CONNECTION_CLOSED)
    }

    @Test
    fun `a join the homeserver refused says so`() = runTest {
        val rtcClient = FakeMatrixRtcClient(joinResult = { Result.failure(MatrixRtcJoinException.Refused(errcode = "M_FORBIDDEN", reason = "not allowed")) })
        val controller = createController(rtcClient = rtcClient)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        assertThat(controller.state.value?.connection).isEqualTo(ElementCallConnection.Failed(ElementCallFailure.JoinRefused(errcode = "M_FORBIDDEN")))
    }

    @Test
    fun `a join that timed out says so`() = runTest {
        val rtcClient = FakeMatrixRtcClient(joinResult = { Result.failure(MatrixRtcJoinException.TimedOut()) })
        val controller = createController(rtcClient = rtcClient)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        assertThat(controller.state.value?.connection).isEqualTo(ElementCallConnection.Failed(ElementCallFailure.JoinTimedOut))
    }

    /** Every end but our own is one the core already left on (030 C3): leaving again would be a second leave. */
    @Test
    fun `a DM call the callee declined is torn down without leaving`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val lifecycleListener = FakeElementCallLifecycleListener()
        val controller = createController(rtcClient = rtcClient, roomIsDm = true, lifecycleListener = lifecycleListener)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        rtcClient.lastCall!!.status.value = MatrixRtcCallStatus.Ended(MatrixRtcCallEnd.Declined)
        runCurrent()

        assertThat(controller.state.value).isNull()
        assertThat(rtcClient.lastCall?.leaveCount).isEqualTo(0)
        assertThat(lifecycleListener.endedCalls.map { it?.roomId }).containsExactly(A_ROOM_ID)
    }

    /** The status is followed from the join: a ring that ends the call before media is up still ends it. */
    @Test
    fun `a call that ends before its media connects is torn down`() = runTest {
        val call = FakeMatrixRtcCall(A_ROOM_ID, "m.call#room")
        call.status.value = MatrixRtcCallStatus.Ended(MatrixRtcCallEnd.Declined)
        val rtcClient = FakeMatrixRtcClient(joinResult = { Result.success(call) })
        val controller = createController(rtcClient = rtcClient, roomIsDm = true)

        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        assertThat(controller.state.value).isNull()
        assertThat(call.leaveCount).isEqualTo(0)
    }

    /** A ringing DM is not connected, however far our own media has got (030 R20): only the core's pickup is. */
    @Test
    fun `a ringing call is not connected until the core says so`() = runTest {
        val call = FakeMatrixRtcCall(A_ROOM_ID, "m.call#room")
        val calling = MatrixRtcCallStatus.Calling(
            callee = UserId("@callee:example.org"),
            ring = MatrixRtcRingPhase.Ringing(sentAtMs = 0L, lifetimeMs = 90_000L),
            media = MatrixRtcMediaPhase.Connected(degraded = false),
        )
        call.status.value = calling
        val platform = FakeElementCallPlatform(elapsedRealtimeMs = 10_000L, currentTimeMs = 1_000_000L)
        val rtcClient = FakeMatrixRtcClient(joinResult = { Result.success(call) })
        val controller = createController(rtcClient = rtcClient, roomIsDm = true, platform = platform)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        assertThat(controller.state.value?.connection).isEqualTo(ElementCallConnection.Calling(calling.callee, isRinging = true))
        assertThat(controller.state.value?.connectedAtElapsedMs).isNull()

        // Picked up three seconds ago, on the core's wall clock.
        call.status.value = MatrixRtcCallStatus.Connected(sinceMs = 997_000L, degraded = false)
        runCurrent()

        assertThat(controller.state.value?.connection).isEqualTo(ElementCallConnection.Connected)
        assertThat(controller.state.value?.connectedAtElapsedMs).isEqualTo(7_000L)
    }

    @Test
    fun `a DM call we start shows that it is calling, then rings, then connects at pickup`() = runTest {
        val call = FakeMatrixRtcCall(A_ROOM_ID, "m.call#room")
        val callee = UserId("@callee:example.org")
        val controller = createController(rtcClient = FakeMatrixRtcClient(joinResult = { Result.success(call) }), roomIsDm = true)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        call.status.value = MatrixRtcCallStatus.Calling(callee, MatrixRtcRingPhase.Sending, MatrixRtcMediaPhase.Connecting)
        runCurrent()
        assertThat(controller.state.value?.connection).isEqualTo(ElementCallConnection.Calling(callee, isRinging = false))

        call.status.value = MatrixRtcCallStatus.Calling(callee, MatrixRtcRingPhase.Ringing(0L, 90_000L), MatrixRtcMediaPhase.Connecting)
        runCurrent()
        assertThat(controller.state.value?.connection).isEqualTo(ElementCallConnection.Calling(callee, isRinging = true))

        call.status.value = MatrixRtcCallStatus.Connected(sinceMs = 0L, degraded = false)
        runCurrent()
        assertThat(controller.state.value?.connection).isEqualTo(ElementCallConnection.Connected)
    }

    @Test
    fun `a DM call shows that it is calling while the join is in flight`() = runTest {
        val joinGate = CompletableDeferred<Unit>()
        val rtcClient = FakeMatrixRtcClient(joinGate = joinGate)
        val controller = createController(rtcClient = rtcClient, roomIsDm = true)

        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        assertThat(controller.state.value?.connection).isEqualTo(ElementCallConnection.Calling(callee = null, isRinging = false))
        joinGate.complete(Unit)
    }

    /** 030 R4: the caller is told, and the call has already been left by the core. */
    @Test
    fun `a ring that could not be sent is shown until dismissed, and is not left again`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val lifecycleListener = FakeElementCallLifecycleListener()
        val controller = createController(rtcClient = rtcClient, roomIsDm = true, lifecycleListener = lifecycleListener)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        rtcClient.lastCall!!.status.value = MatrixRtcCallStatus.Ended(MatrixRtcCallEnd.RingNotSent)
        runCurrent()
        assertThat(controller.state.value?.connection).isEqualTo(ElementCallConnection.RingNotSent(callee = null))

        controller.hangUp()
        runCurrent()
        assertThat(controller.state.value).isNull()
        assertThat(rtcClient.lastCall?.leaveCount).isEqualTo(0)
        assertThat(lifecycleListener.endReasons).containsExactly(ElementCallEndReason.RING_NOT_SENT)
    }

    @Test
    fun `the host is told why the call ended`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val lifecycleListener = FakeElementCallLifecycleListener()
        val controller = createController(rtcClient = rtcClient, roomIsDm = true, lifecycleListener = lifecycleListener)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        rtcClient.lastCall!!.status.value = MatrixRtcCallStatus.Ended(MatrixRtcCallEnd.OthersLeft)
        runCurrent()

        assertThat(lifecycleListener.endReasons).containsExactly(ElementCallEndReason.OTHERS_LEFT)
    }

    @Test
    fun `a hang-up is reported as ours`() = runTest {
        val lifecycleListener = FakeElementCallLifecycleListener()
        val controller = createController(lifecycleListener = lifecycleListener)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        controller.hangUp()
        runCurrent()

        assertThat(lifecycleListener.endReasons).containsExactly(ElementCallEndReason.LEFT)
    }

    /** 030 R23, R24: the ringback plays through the call's audio before media, so the route is up from the join. */
    @Test
    fun `the route and the sounds are up from the join, before media`() = runTest {
        val joinedCall = FakeMatrixRtcCall(A_ROOM_ID, "m.call#room")
        val audioDeviceController = FakeCallAudioDeviceController()
        val platform = FakeElementCallPlatform()
        var routedBeforeMedia: Boolean? = null
        val rtcClient = FakeMatrixRtcClient(joinResult = { Result.success(joinedCall) })
        val controller = createController(rtcClient = rtcClient, audioDeviceController = audioDeviceController, platform = platform, roomIsDm = true)
        joinedCall.onConnectMedia = { routedBeforeMedia = audioDeviceController.startCount == 1 && platform.soundEffectRenderers.size == 1 }

        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        assertThat(routedBeforeMedia).isTrue()
    }

    @Test
    fun `standard calls keep ringback without opting into extra sounds or camera effects`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val platform = FakeElementCallPlatform()
        val controller = createController(rtcClient = rtcClient, platform = platform, roomIsDm = true)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val call = rtcClient.lastCall!!
        val renderer = platform.soundEffectRenderers.single()
        val callee = UserId("@callee:example.org")

        call.status.value = MatrixRtcCallStatus.Calling(callee, MatrixRtcRingPhase.Sending, MatrixRtcMediaPhase.Connecting)
        runCurrent()
        assertThat(rtcClient.cameraEffectsRequests).containsExactly(false)
        // Not before the ring has gone out (030 R4).
        assertThat(renderer.looping).isNull()

        call.status.value = MatrixRtcCallStatus.Calling(callee, MatrixRtcRingPhase.Ringing(0L, 90_000L), MatrixRtcMediaPhase.Connecting)
        runCurrent()
        assertThat(renderer.looping).isEqualTo(CallSoundEffect.RINGBACK)

        call.status.value = MatrixRtcCallStatus.Connected(sinceMs = 0L, degraded = false)
        runCurrent()
        assertThat(renderer.looping).isNull()
        assertThat(renderer.played).doesNotContain(CallSoundEffect.CONNECTED)
        assertThat(controller.state.value).isNotNull()
        controller.hangUp()
        runCurrent()
        assertThat(renderer.playedToEnd).doesNotContain(CallSoundEffect.DIRECT_CALL_ENDED)
    }

    @Test
    fun `cancelling Native Plus while ringing stops ringback without a connected or end cue`() = runTest {
        val call = FakeMatrixRtcCall(A_ROOM_ID, "m.call#room")
        call.status.value = MatrixRtcCallStatus.Calling(
            UserId("@callee:example.org"),
            MatrixRtcRingPhase.Ringing(0L, 90_000L),
            MatrixRtcMediaPhase.Connecting,
        )
        val rtcClient = FakeMatrixRtcClient(joinResult = { Result.success(call) })
        val platform = FakeElementCallPlatform()
        val controller = createController(rtcClient = rtcClient, platform = platform, roomIsDm = true, nativePlus = true)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val renderer = platform.soundEffectRenderers.single()
        assertThat(controller.state.value?.connectedAtElapsedMs).isNull()
        assertThat(renderer.looping).isEqualTo(CallSoundEffect.DIRECT_RINGBACK)
        controller.hangUp()
        runCurrent()
        assertThat(renderer.looping).isNull()
        assertThat(renderer.played).doesNotContain(CallSoundEffect.CONNECTED)
        assertThat(renderer.playedToEnd).isEmpty()
        assertThat(renderer.releaseCount).isEqualTo(1)
    }

    @Test
    fun `Native Plus ringback follows the confirmed output until answer`() = runTest {
        val headset = aBluetoothHeadset()
        for (voice in listOf(true, false)) {
            for (bluetooth in listOf(true, false)) {
                val devices = FakeCallAudioDeviceController(listOfNotNull(headset.takeIf { bluetooth }, anEarpiece(), aSpeaker()))
                val call = FakeMatrixRtcCall(A_ROOM_ID, "m.call#room")
                call.status.value = MatrixRtcCallStatus.Calling(
                    UserId("@callee:example.org"),
                    MatrixRtcRingPhase.Ringing(0L, 90_000L),
                    MatrixRtcMediaPhase.Connecting,
                )
                val platform = FakeElementCallPlatform()
                val controller = createController(
                    rtcClient = FakeMatrixRtcClient(joinResult = { Result.success(call) }),
                    audioDeviceController = devices,
                    platform = platform,
                    isAudioCall = voice,
                    roomIsDm = true,
                    nativePlus = true,
                )
                controller.setMicrophonePermissionGranted(true)
                runCurrent()
                val renderer = platform.soundEffectRenderers.single()
                val expected = when {
                    bluetooth -> headset
                    voice -> anEarpiece()
                    else -> aSpeaker()
                }
                assertThat(renderer.ringbackOutput).isEqualTo(expected)
                assertThat(controller.state.value?.selectedAudioDevice).isEqualTo(expected)
                devices.selectedDevice.value = null
                runCurrent()
                assertThat(renderer.ringbackOutput).isNull()
                assertThat(controller.state.value?.selectedAudioDevice).isEqualTo(expected)
                controller.selectAudioDevice(if (voice) aSpeaker() else anEarpiece())
                runCurrent()
                assertThat(renderer.ringbackOutput).isEqualTo(if (voice) aSpeaker() else anEarpiece())
                assertThat(controller.state.value?.selectedAudioDevice).isEqualTo(renderer.ringbackOutput)
                advanceTimeBy(1_000)
                assertThat(controller.state.value?.selectedAudioDevice).isEqualTo(renderer.ringbackOutput)
                call.status.value = MatrixRtcCallStatus.Connected(0L, degraded = false)
                runCurrent()
                assertThat(renderer.ringbackOutput).isNull()
                controller.hangUp()
                runCurrent()
            }
        }
    }

    @Test
    fun `native plus starts ringback only after sending and replaces it with one cue on answer`() = runTest {
        val callee = UserId("@callee:example.org")
        val call = FakeMatrixRtcCall(A_ROOM_ID, "m.call#room")
        call.status.value = MatrixRtcCallStatus.Calling(callee, MatrixRtcRingPhase.Sending, MatrixRtcMediaPhase.Connecting)
        val platform = FakeElementCallPlatform()
        val controller = createController(
            rtcClient = FakeMatrixRtcClient(joinResult = { Result.success(call) }),
            platform = platform,
            roomIsDm = true,
            nativePlus = true,
        )
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val renderer = platform.soundEffectRenderers.single()
        assertThat(renderer.looping).isNull()
        call.status.value = MatrixRtcCallStatus.Calling(callee, MatrixRtcRingPhase.Ringing(0L, 90_000L), MatrixRtcMediaPhase.Connecting)
        runCurrent()
        assertThat(renderer.looping).isEqualTo(CallSoundEffect.DIRECT_RINGBACK)
        assertThat(renderer.played).isEmpty()
        val media = checkNotNull(call.lastMediaSession)
        media.emit(MatrixRtcCallEvent.ParticipantJoined(A_REMOTE_MEMBER_ID, callee, participantCount = 2))
        runCurrent()
        assertThat(renderer.played).isEmpty()
        call.status.value = MatrixRtcCallStatus.Connected(0L, degraded = false)
        runCurrent()
        assertThat(renderer.looping).isNull()
        media.emit(MatrixRtcCallEvent.ParticipantJoined(A_REMOTE_MEMBER_ID, callee, participantCount = 2))
        call.status.value = MatrixRtcCallStatus.Connected(1L, degraded = false)
        runCurrent()
        assertThat(renderer.played).containsExactly(CallSoundEffect.CONNECTED)
        controller.hangUp()
        runCurrent()
        assertThat(renderer.playedToEnd).containsExactly(CallSoundEffect.DIRECT_CALL_ENDED)
    }

    @Test
    fun `Native Plus never announces a connected call when microphone publication fails`() = runTest {
        val platform = FakeElementCallPlatform()
        val call = FakeMatrixRtcCall(A_ROOM_ID, "m.call#room").apply {
            status.value = MatrixRtcCallStatus.Connected(0L, degraded = false)
            newMediaSession = {
                FakeMatrixRtcMediaSession().apply {
                    publishMicrophoneResult = { Result.failure(IllegalStateException("microphone unavailable")) }
                }
            }
        }
        val controller = createController(
            rtcClient = FakeMatrixRtcClient(joinResult = { Result.success(call) }),
            platform = platform,
            roomIsDm = true,
            nativePlus = true,
        )
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        assertThat(controller.state.value?.connectedAtElapsedMs).isNull()
        assertThat(controller.state.value?.connection).isNotEqualTo(ElementCallConnection.Connected)
        advanceTimeBy(2_000)
        assertThat(platform.soundEffectRenderers.single().played).doesNotContain(CallSoundEffect.CONNECTED)
        controller.hangUp()
        runCurrent()
    }

    @Test
    fun `native plus plays connection and end sounds for an established direct call`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val platform = FakeElementCallPlatform()
        val controller = createController(rtcClient = rtcClient, platform = platform, roomIsDm = true, nativePlus = true)
        assertThat(rtcClient.cameraEffectsRequests).containsExactly(true)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        rtcClient.lastCall!!.status.value = MatrixRtcCallStatus.Connected(sinceMs = 0L, degraded = false)
        runCurrent()

        controller.hangUp()
        runCurrent()

        val renderer = platform.soundEffectRenderers.single()
        assertThat(renderer.played).containsExactly(CallSoundEffect.CONNECTED)
        assertThat(renderer.playedToEnd).containsExactly(CallSoundEffect.DIRECT_CALL_ENDED)
    }

    /** 030 R25: the screen closes at once, and the call's audio goes only once the sound has played. */
    @Test
    fun `cancellation during the end sound still releases audio and reports the end exactly once`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val platform = FakeElementCallPlatform()
        val devices = FakeCallAudioDeviceController()
        val listener = FakeElementCallLifecycleListener()
        var focusReleases = 0
        val controller = createController(
            rtcClient = rtcClient,
            platform = platform,
            audioDeviceController = devices,
            audioFocus = FakeAudioFocus(requestAudioFocusResult = {}, releaseAudioFocusResult = { focusReleases++ }),
            lifecycleListener = listener,
            roomIsDm = true,
            nativePlus = true,
        )
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val renderer = platform.soundEffectRenderers.single()
        val gate = CompletableDeferred<Unit>()
        renderer.endSoundGate = gate
        rtcClient.lastCall!!.status.value = MatrixRtcCallStatus.Ended(MatrixRtcCallEnd.Declined)
        runCurrent()
        assertThat(renderer.playedToEnd).containsExactly(CallSoundEffect.DECLINED)
        gate.cancel()
        runCurrent()
        assertThat(renderer.releaseCount).isEqualTo(1)
        assertThat(devices.stopCount).isEqualTo(1)
        assertThat(focusReleases).isEqualTo(1)
        assertThat(platform.stopForegroundServiceCount).isEqualTo(1)
        assertThat(listener.endReasons).containsExactly(ElementCallEndReason.DECLINED)
    }

    @Test
    fun `a decline closes the screen, then plays its sound to the end before the audio is released`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val platform = FakeElementCallPlatform()
        val audioDeviceController = FakeCallAudioDeviceController()
        val lifecycleListener = FakeElementCallLifecycleListener()
        val controller = createController(
            rtcClient = rtcClient,
            platform = platform,
            audioDeviceController = audioDeviceController,
            lifecycleListener = lifecycleListener,
            roomIsDm = true,
        )
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val renderer = platform.soundEffectRenderers.single()
        renderer.endSoundGate = CompletableDeferred()

        rtcClient.lastCall!!.status.value = MatrixRtcCallStatus.Ended(MatrixRtcCallEnd.Declined)
        runCurrent()

        assertThat(controller.state.value).isNull()
        assertThat(renderer.playedToEnd).containsExactly(CallSoundEffect.DECLINED)
        assertThat(renderer.releaseCount).isEqualTo(0)
        assertThat(audioDeviceController.stopCount).isEqualTo(0)
        assertThat(platform.stopForegroundServiceCount).isEqualTo(0)

        renderer.endSoundGate!!.complete(Unit)
        runCurrent()

        assertThat(renderer.releaseCount).isEqualTo(1)
        assertThat(audioDeviceController.stopCount).isEqualTo(1)
        assertThat(platform.stopForegroundServiceCount).isEqualTo(1)
        assertThat(lifecycleListener.endReasons).containsExactly(ElementCallEndReason.DECLINED)
    }

    @Test
    fun `a ring that runs out plays the timeout sound, a hang-up plays none`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val platform = FakeElementCallPlatform()
        val controller = createController(rtcClient = rtcClient, platform = platform, roomIsDm = true)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        rtcClient.lastCall!!.status.value = MatrixRtcCallStatus.Ended(MatrixRtcCallEnd.Unanswered)
        runCurrent()
        assertThat(platform.soundEffectRenderers.single().playedToEnd).containsExactly(CallSoundEffect.TIMEOUT)

        controller.startCall(ElementCallData(roomId = A_ROOM_ID, intent = MatrixRtcCallIntent.AUDIO, isStartingCall = true, isDm = false, skipsLobby = true))
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        controller.hangUp()
        runCurrent()
        assertThat(platform.soundEffectRenderers.last().playedToEnd).isEmpty()
    }

    /** The end sound must not hand back the route, the focus and the service a new call has just taken. */
    @Test
    fun `a call started while the end sound plays keeps its audio`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val platform = FakeElementCallPlatform()
        val audioDeviceController = FakeCallAudioDeviceController()
        val controller = createController(rtcClient = rtcClient, platform = platform, audioDeviceController = audioDeviceController, roomIsDm = true)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val renderer = platform.soundEffectRenderers.single()
        renderer.endSoundGate = CompletableDeferred()
        rtcClient.lastCall!!.status.value = MatrixRtcCallStatus.Ended(MatrixRtcCallEnd.Declined)
        runCurrent()

        controller.startCall(ElementCallData(roomId = A_ROOM_ID, intent = MatrixRtcCallIntent.AUDIO, isStartingCall = true, isDm = false, skipsLobby = true))
        runCurrent()
        renderer.endSoundGate!!.complete(Unit)
        runCurrent()

        assertThat(renderer.releaseCount).isEqualTo(1)
        assertThat(audioDeviceController.stopCount).isEqualTo(0)
        assertThat(platform.stopForegroundServiceCount).isEqualTo(0)
        assertThat(controller.state.value).isNotNull()
    }

    @Test
    fun `cancelling a redial before permission releases inherited audio and service exactly once`() = runTest {
        val platform = FakeElementCallPlatform()
        val devices = FakeCallAudioDeviceController()
        val rtc = FakeMatrixRtcClient()
        var releases = 0
        val controller = createController(
            rtcClient = rtc,
            platform = platform,
            audioDeviceController = devices,
            audioFocus = FakeAudioFocus(requestAudioFocusResult = {}, releaseAudioFocusResult = { releases++ }),
            roomIsDm = true,
            nativePlus = true,
        )
        val request = requireNotNull(controller.state.value).callData
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        rtc.lastCall!!.status.value = MatrixRtcCallStatus.Connected(sinceMs = 0L, degraded = false)
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        platform.soundEffectRenderers.single().endSoundGate = gate
        controller.hangUp()
        runCurrent()
        controller.startCall(request)
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertThat(controller.state.value?.connection).isEqualTo(ElementCallConnection.RequestingPermission)
        controller.hangUp()
        runCurrent()
        assertThat(controller.state.value).isNull()
        assertThat(devices.stopCount).isEqualTo(1)
        assertThat(releases).isEqualTo(1)
        assertThat(platform.stopForegroundServiceCount).isEqualTo(1)
    }

    @Test
    fun `the first end sound cannot release audio while the second end sound is playing`() = runTest {
        val platform = FakeElementCallPlatform()
        val rtc = FakeMatrixRtcClient()
        val devices = FakeCallAudioDeviceController()
        val controller = createController(rtcClient = rtc, platform = platform, audioDeviceController = devices, roomIsDm = true)
        val request = requireNotNull(controller.state.value).callData
        val gates = List(2) { CompletableDeferred<Unit>() }
        gates.forEachIndexed { index, gate ->
            if (index > 0) {
                controller.startCall(request)
                runCurrent()
            }
            controller.setMicrophonePermissionGranted(true)
            runCurrent()
            val renderer = platform.soundEffectRenderers[index]
            renderer.endSoundGate = gate
            rtc.lastCall!!.status.value = MatrixRtcCallStatus.Ended(MatrixRtcCallEnd.Declined)
            runCurrent()
            assertThat(renderer.playedToEnd).containsExactly(CallSoundEffect.DECLINED)
        }
        gates.first().complete(Unit)
        runCurrent()
        assertThat(devices.stopCount).isEqualTo(0)
        assertThat(platform.stopForegroundServiceCount).isEqualTo(0)
        gates.last().complete(Unit)
        runCurrent()
        assertThat(devices.stopCount).isEqualTo(1)
        assertThat(platform.stopForegroundServiceCount).isEqualTo(1)
    }

    @Test
    fun `the host receives the first end before redial and no late end during the next call`() = runTest {
        val listener = FakeElementCallLifecycleListener()
        val platform = FakeElementCallPlatform()
        val rtc = FakeMatrixRtcClient()
        val devices = FakeCallAudioDeviceController()
        var requests = 0
        var releases = 0
        val controller = createController(
            rtcClient = rtc,
            platform = platform,
            audioDeviceController = devices,
            audioFocus = FakeAudioFocus(requestAudioFocusResult = { requests++ }, releaseAudioFocusResult = { releases++ }),
            lifecycleListener = listener,
            roomIsDm = true,
            nativePlus = true,
        )
        val request = requireNotNull(controller.state.value).callData
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        platform.soundEffectRenderers.single().endSoundGate = gate
        rtc.lastCall!!.status.value = MatrixRtcCallStatus.Ended(MatrixRtcCallEnd.Declined)
        runCurrent()
        assertThat(listener.endReasons).containsExactly(ElementCallEndReason.DECLINED)
        controller.startCall(request)
        runCurrent()
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        rtc.lastCall!!.status.value = MatrixRtcCallStatus.Connected(sinceMs = 0L, degraded = false)
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertThat(listener.startedCalls).hasSize(2)
        assertThat(listener.endReasons).containsExactly(ElementCallEndReason.DECLINED)
        assertThat(controller.state.value?.connection).isEqualTo(ElementCallConnection.Connected)
        assertThat(devices.stopCount).isEqualTo(0)
        assertThat(platform.stopForegroundServiceCount).isEqualTo(0)
        assertThat(requests).isEqualTo(1)
        assertThat(releases).isEqualTo(0)
        controller.hangUp()
        runCurrent()
        assertThat(listener.endReasons).containsExactly(ElementCallEndReason.DECLINED, ElementCallEndReason.LEFT).inOrder()
        assertThat(devices.stopCount).isEqualTo(1)
        assertThat(platform.stopForegroundServiceCount).isEqualTo(1)
        assertThat(releases).isEqualTo(1)
    }

    @Test
    fun `a join and a leave play their sounds, a screen share plays nothing`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val platform = FakeElementCallPlatform()
        val controller = createController(rtcClient = rtcClient, platform = platform)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val session = rtcClient.lastCall?.lastMediaSession!!

        session.emit(MatrixRtcCallEvent.ParticipantJoined(A_REMOTE_MEMBER_ID, UserId("@bob:example.org"), participantCount = 2))
        session.emit(MatrixRtcCallEvent.StreamStarted(A_REMOTE_MEMBER_ID, MatrixRtcStreamKind.SCREEN_SHARE))
        session.emit(MatrixRtcCallEvent.StreamStopped(A_REMOTE_MEMBER_ID, MatrixRtcStreamKind.SCREEN_SHARE))
        platform.elapsedRealtimeMs = 200
        session.emit(MatrixRtcCallEvent.ParticipantLeft(A_REMOTE_MEMBER_ID, participantCount = 1))
        runCurrent()

        assertThat(platform.soundEffectRenderers.single().played).containsExactly(CallSoundEffect.JOIN, CallSoundEffect.LEAVE).inOrder()
    }

    @Test
    fun `the host's cap silences joins above it`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val platform = FakeElementCallPlatform()
        val controller = createController(rtcClient = rtcClient, platform = platform, participantCapForJoinLeaveSounds = 2)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        rtcClient.lastCall?.lastMediaSession!!.emit(
            MatrixRtcCallEvent.ParticipantJoined(ANOTHER_REMOTE_MEMBER_ID, UserId("@carol:example.org"), participantCount = 3),
        )
        runCurrent()

        assertThat(platform.soundEffectRenderers.single().played).isEmpty()
    }

    @Test
    fun `hanging up releases the sounds`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val platform = FakeElementCallPlatform()
        val controller = createController(rtcClient = rtcClient, platform = platform)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        controller.hangUp()
        runCurrent()

        assertThat(platform.soundEffectRenderers.single().releaseCount).isEqualTo(1)
    }

    @Test
    fun `nothing plays once the far end ended the call`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val platform = FakeElementCallPlatform()
        val controller = createController(rtcClient = rtcClient, platform = platform)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val session = rtcClient.lastCall?.lastMediaSession!!

        rtcClient.lastCall!!.status.value = MatrixRtcCallStatus.Ended(MatrixRtcCallEnd.SlotClosed)
        session.emit(MatrixRtcCallEvent.ParticipantLeft(A_REMOTE_MEMBER_ID, participantCount = 1))
        runCurrent()

        val renderer = platform.soundEffectRenderers.single()
        assertThat(renderer.played).isEmpty()
        assertThat(renderer.releaseCount).isEqualTo(1)
    }

    @Test
    fun `muting is forwarded to the call and read back from it`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)

        controller.state.filterNotNull().test {
            awaitItem()
            controller.setMicrophonePermissionGranted(true)
            consumeItemsUntilPredicate { it.connection == ElementCallConnection.Connected }

            controller.setMicrophoneMuted(true)

            val muted = consumeItemsUntilPredicate { it.isMicrophoneMuted }.last()
            assertThat(muted.isMicrophoneMuted).isTrue()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `audio levels reach the state`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)

        controller.state.filterNotNull().test {
            awaitItem()
            controller.setMicrophonePermissionGranted(true)
            consumeItemsUntilPredicate { it.connection == ElementCallConnection.Connected }

            val call = rtcClient.lastCall?.lastMediaSession!!
            call.audioLevels.value = mapOf("aRemoteMemberId" to MatrixRtcAudioLevel(level = 0.5f, frameCount = 42))

            val state = consumeItemsUntilPredicate { it.audioLevels.isNotEmpty() }.last()
            assertThat(state.audioLevels["aRemoteMemberId"]).isEqualTo(MatrixRtcAudioLevel(level = 0.5f, frameCount = 42))
            cancelAndIgnoreRemainingEvents()
        }
    }

    /**
     * The meter publishes ten times a second per member, and in a large call that was over a
     * hundred states a second from levels alone. Sampled, a burst of readings inside one window
     * reaches the state once, as the latest value.
     */
    @Test
    fun `audio levels are sampled rather than forwarded one by one`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)

        controller.state.filterNotNull().test {
            awaitItem()
            controller.setMicrophonePermissionGranted(true)
            consumeItemsUntilPredicate { it.connection == ElementCallConnection.Connected }
            val call = rtcClient.lastCall?.lastMediaSession!!

            // Two readings with no time passing between them: a window's worth of a meter.
            call.audioLevels.value = mapOf("aRemoteMemberId" to MatrixRtcAudioLevel(level = 0.1f, frameCount = 1))
            call.audioLevels.value = mapOf("aRemoteMemberId" to MatrixRtcAudioLevel(level = 0.9f, frameCount = 2))
            advanceTimeBy(DefaultElementCallController.AUDIO_LEVEL_SAMPLE_MS + 1)
            runCurrent()

            val states = consumeItemsUntilPredicate { it.audioLevels.isNotEmpty() }
            val levels = states.mapNotNull { it.audioLevels["aRemoteMemberId"] }.distinct()
            // The first reading never made it to the state; only the latest did.
            assertThat(levels).containsExactly(MatrixRtcAudioLevel(level = 0.9f, frameCount = 2))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `receive stats and a frame encryption failure reach the state`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)

        controller.state.filterNotNull().test {
            awaitItem()
            controller.setMicrophonePermissionGranted(true)
            consumeItemsUntilPredicate { it.connection == ElementCallConnection.Connected }

            val call = rtcClient.lastCall?.lastMediaSession!!
            call.receiveStats.value = mapOf(MatrixRtcStreamRef("aRemoteMemberId", MatrixRtcStreamKind.MICROPHONE) to A_RECEIVE_STATS)
            call.emit(
                MatrixRtcCallEvent.FrameEncryption(
                    memberId = "aRemoteMemberId",
                    state = MatrixRtcFrameEncryptionState.MISSING_KEY,
                    diagnostic = MatrixRtcFrameEncryptionDiagnostic.NoKeyInstalled,
                )
            )

            val state = consumeItemsUntilPredicate { it.frameEncryption.isNotEmpty() }.last()
            assertThat(state.receiveStats[MatrixRtcStreamRef("aRemoteMemberId", MatrixRtcStreamKind.MICROPHONE)]).isEqualTo(A_RECEIVE_STATS)
            assertThat(state.frameEncryption["aRemoteMemberId"]).isEqualTo(MatrixRtcFrameEncryptionState.MISSING_KEY)
            cancelAndIgnoreRemainingEvents()
        }
    }

    /** 034 R35: a blip shorter than the hold never shows; once up, the list follows the causes at once. */
    @Test
    fun `interruptions show once a cause has lasted the hold, then follow the causes`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val session = rtcClient.lastCall!!.lastMediaSession!!

        session.interruptions.value = MatrixRtcInterruptions.NONE.copy(ownMedia = MatrixRtcConnectionState.RECONNECTING)
        advanceTimeBy(DefaultElementCallController.INTERRUPTION_HOLD - 1.milliseconds)
        session.interruptions.value = MatrixRtcInterruptions.NONE
        runCurrent()
        advanceTimeBy(DefaultElementCallController.INTERRUPTION_HOLD)
        assertThat(controller.state.value?.interruptions).isEmpty()

        session.interruptions.value = MatrixRtcInterruptions.NONE.copy(ownMedia = MatrixRtcConnectionState.RECONNECTING)
        advanceTimeBy(DefaultElementCallController.INTERRUPTION_HOLD + 1.milliseconds)
        assertThat(controller.state.value?.interruptions).containsExactly(ElementCallInterruption.OwnMedia)

        session.interruptions.value = MatrixRtcInterruptions.NONE.copy(
            ownMedia = MatrixRtcConnectionState.RECONNECTING,
            membersUnreachable = listOf(A_REMOTE_MEMBER_ID),
        )
        runCurrent()
        assertThat(controller.state.value?.interruptions).containsExactly(ElementCallInterruption.OwnMedia, ElementCallInterruption.OthersMedia).inOrder()

        session.interruptions.value = MatrixRtcInterruptions.NONE
        runCurrent()
        assertThat(controller.state.value?.interruptions).isEmpty()
    }

    /** 034 C11: a host opt-in, off unless asked for. */
    @Test
    fun `the media server fallback is off unless the host turns it on`() = runTest {
        val off = FakeMatrixRtcClient()
        createController(rtcClient = off).setMicrophonePermissionGranted(true)
        runCurrent()
        assertThat(off.lastCall?.lastIsSfuFallbackEnabled).isFalse()

        val on = FakeMatrixRtcClient()
        createController(rtcClient = on, isSfuFallbackEnabled = true).setMicrophonePermissionGranted(true)
        runCurrent()
        assertThat(on.lastCall?.lastIsSfuFallbackEnabled).isTrue()
    }

    /** 034 Q8: counted from the core's report, per spell; a spell that ends clears it. */
    @Test
    fun `a member unable to decrypt for long enough is reported missing keys, until they decrypt again`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val session = rtcClient.lastCall!!.lastMediaSession!!

        session.tiles.value = aRoster(aTile(A_REMOTE_MEMBER_ID, unableToDecrypt = MatrixRtcUnableToDecrypt.MISSING_KEY))
        advanceTimeBy(DefaultElementCallController.KEYS_MISSING_AFTER - 1.milliseconds)
        assertThat(controller.state.value?.membersMissingKeys).isEmpty()
        advanceTimeBy(2.milliseconds)
        assertThat(controller.state.value?.membersMissingKeys).containsExactly(A_REMOTE_MEMBER_ID)

        session.tiles.value = aRoster(aTile(A_REMOTE_MEMBER_ID))
        runCurrent()
        assertThat(controller.state.value?.membersMissingKeys).isEmpty()
    }

    /** 034 C4: the worse of the client's health and the record's copy, so a hop between the two never reads reachable. */
    @Test
    fun `an unreachable homeserver is the server entry, from either source`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val session = rtcClient.lastCall!!.lastMediaSession!!

        session.interruptions.value = MatrixRtcInterruptions.NONE.copy(signalling = MatrixRtcSignallingHealth.Unreachable(sinceMs = 3))
        advanceTimeBy(DefaultElementCallController.INTERRUPTION_HOLD + 1.milliseconds)

        assertThat(controller.state.value?.signalling).isEqualTo(MatrixRtcSignallingHealth.Unreachable(sinceMs = 3))
        assertThat(controller.state.value?.interruptions).containsExactly(ElementCallInterruption.OwnServer(isMembershipLapsed = false))
    }

    @Test
    fun `the test tone is forwarded to the call`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)

        controller.state.filterNotNull().test {
            awaitItem()
            controller.setMicrophonePermissionGranted(true)
            consumeItemsUntilPredicate { it.connection == ElementCallConnection.Connected }

            controller.setAudioTestToneEnabled(true)

            val toneOn = consumeItemsUntilPredicate { it.isAudioTestToneEnabled }.last()
            assertThat(toneOn.isAudioTestToneEnabled).isTrue()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `connecting takes the audio route and offers every device`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val audioDevices = FakeCallAudioDeviceController(initialDevices = listOf(anEarpiece(), aSpeaker()))
        val controller = createController(rtcClient = rtcClient, audioDeviceController = audioDevices)

        controller.state.filterNotNull().test {
            awaitItem()
            controller.setMicrophonePermissionGranted(true)
            val connected = consumeItemsUntilPredicate { it.connection == ElementCallConnection.Connected }.last()

            // The route is taken, and it is chosen rather than left to whatever the platform had:
            // a voice call that starts on the loudspeaker is startling in a way the reverse is not.
            assertThat(audioDevices.startCount).isEqualTo(1)
            assertThat(audioDevices.lastPreferLoudspeaker).isFalse()
            assertThat(connected.selectedAudioDevice).isEqualTo(anEarpiece())
            assertThat(connected.audioDevices).containsExactly(anEarpiece(), aSpeaker()).inOrder()

            controller.selectAudioDevice(aSpeaker())

            val onSpeaker = consumeItemsUntilPredicate { it.selectedAudioDevice == aSpeaker() }.last()
            assertThat(onSpeaker.selectedAudioDevice).isEqualTo(aSpeaker())
            assertThat(audioDevices.selections.last()).isEqualTo(aSpeaker())
            cancelAndIgnoreRemainingEvents()
        }
    }

    /**
     * A video call is looked at rather than held to an ear, so the earpiece is the wrong default for
     * it: the first thing everyone did on a video call was hunt for the speaker button.
     */
    @Test
    fun `Native Plus repairs the video route when microphone startup resets it to earpiece`() = runTest {
        val joined = FakeMatrixRtcCall(A_ROOM_ID, "m.call#room")
        val devices = FakeCallAudioDeviceController()
        joined.onConnectMedia = { devices.selectedDevice.value = anEarpiece() }
        val controller = createController(
            rtcClient = FakeMatrixRtcClient(joinResult = { Result.success(joined) }),
            audioDeviceController = devices,
            isAudioCall = false,
            nativePlus = true,
            roomIsDm = true,
        )
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        assertThat(devices.selectedDevice.value).isEqualTo(aSpeaker())
        assertThat(devices.startCount).isEqualTo(1)
    }

    @Test
    fun `Native Plus restores the voice output after microphone startup switches to speaker`() = runTest {
        for (headset in listOf(null, aBluetoothHeadset())) {
            val joined = FakeMatrixRtcCall(A_ROOM_ID, "m.call#room")
            val devices = FakeCallAudioDeviceController(listOfNotNull(headset, anEarpiece(), aSpeaker()))
            joined.onConnectMedia = { devices.selectedDevice.value = aSpeaker() }
            val controller = createController(
                rtcClient = FakeMatrixRtcClient(joinResult = { Result.success(joined) }),
                audioDeviceController = devices,
                isAudioCall = true,
                nativePlus = true,
                roomIsDm = true,
            )
            controller.setMicrophonePermissionGranted(true)
            runCurrent()
            assertThat(devices.selectedDevice.value).isEqualTo(headset ?: anEarpiece())
            controller.hangUp()
            runCurrent()
        }
    }

    @Test
    fun `Native Plus restores a connected headset before considering the speaker`() = runTest {
        val joined = FakeMatrixRtcCall(A_ROOM_ID, "m.call#room")
        val devices = FakeCallAudioDeviceController(listOf(aBluetoothHeadset(), anEarpiece(), aSpeaker()))
        joined.onConnectMedia = { devices.selectedDevice.value = anEarpiece() }
        val controller = createController(
            rtcClient = FakeMatrixRtcClient(joinResult = { Result.success(joined) }),
            audioDeviceController = devices,
            isAudioCall = false,
            nativePlus = true,
            roomIsDm = true,
        )
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        assertThat(devices.selectedDevice.value).isEqualTo(aBluetoothHeadset())
        assertThat(devices.selections).doesNotContain(aSpeaker())
    }

    @Test
    fun `changing output never changes the published microphone mute state`() = runTest {
        val joined = FakeMatrixRtcCall(A_ROOM_ID, "m.call#room")
        val controller = createController(
            rtcClient = FakeMatrixRtcClient(joinResult = { Result.success(joined) }),
            audioDeviceController = FakeCallAudioDeviceController(listOf(aBluetoothHeadset(), anEarpiece(), aSpeaker())),
            nativePlus = true,
            roomIsDm = true,
        )
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val media = checkNotNull(joined.lastMediaSession)
        for (muted in listOf(false, true)) {
            controller.setMicrophoneMuted(muted)
            runCurrent()
            for (output in listOf(aSpeaker(), anEarpiece(), aBluetoothHeadset())) {
                controller.selectAudioDevice(output)
                runCurrent()
                assertThat(controller.state.value?.selectedAudioDevice).isEqualTo(output)
                assertThat(media.isMicrophoneMuted.value).isEqualTo(muted)
            }
        }
    }

    @Test
    fun `a speaker-only tablet keeps its microphone and output through a voice video round trip`() = runTest {
        val devices = FakeCallAudioDeviceController(listOf(aSpeaker()))
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient, audioDeviceController = devices, roomIsDm = true, nativePlus = true)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val call = checkNotNull(rtcClient.lastCall)
        val media = checkNotNull(call.lastMediaSession)
        for (muted in listOf(false, true)) {
            controller.setMicrophoneMuted(muted)
            runCurrent()
            controller.enableCameraWithPermission()
            runCurrent()
            assertThat(media.isCameraEnabled.value).isTrue()
            assertThat(media.isMicrophoneMuted.value).isEqualTo(muted)
            assertThat(controller.state.value?.selectedAudioDevice).isEqualTo(aSpeaker())
            controller.returnToVoice()
            runCurrent()
            assertThat(media.isMicrophoneMuted.value).isEqualTo(muted)
        }
        assertThat(media.publishMicrophoneCalls).containsExactly(false)
        assertThat(devices.selections).containsExactly(aSpeaker())
        assertThat(call.connectMediaCount).isEqualTo(1)
        controller.hangUp()
        runCurrent()
    }

    @Test
    fun `Native Plus switches the handset to speaker before camera startup even after a manual handset choice`() = runTest {
        for (manual in listOf(false, true)) {
            val devices = FakeCallAudioDeviceController()
            val rtc = FakeMatrixRtcClient()
            val controller = createController(rtcClient = rtc, audioDeviceController = devices, roomIsDm = true, nativePlus = true)
            controller.setMicrophonePermissionGranted(true)
            runCurrent()
            if (manual) controller.selectAudioDevice(anEarpiece())
            rtc.cameras.single().startResult = {
                assertThat(devices.selectedDevice.value).isEqualTo(aSpeaker())
                Result.success(Unit)
            }
            controller.enableCameraWithPermission()
            runCurrent()
            assertThat(devices.selectedDevice.value).isEqualTo(aSpeaker())
            assertThat(devices.selections.count { it == aSpeaker() }).isEqualTo(1)
            controller.returnToVoice()
            runCurrent()
            assertThat(devices.selectedDevice.value).isEqualTo(anEarpiece())
            controller.hangUp()
            runCurrent()
        }
    }

    @Test
    fun `a failed Native Plus camera start restores voice routing and can be retried`() = runTest {
        val devices = FakeCallAudioDeviceController()
        val rtc = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtc, audioDeviceController = devices, roomIsDm = true, nativePlus = true)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        controller.setCameraPermissionGranted(false)
        runCurrent()
        assertThat(devices.selections).containsExactly(anEarpiece())
        rtc.cameras.single().startResult = { Result.failure(IllegalStateException("camera busy")) }
        controller.enableCameraWithPermission()
        runCurrent()
        assertThat(devices.selections).containsExactly(anEarpiece(), aSpeaker(), anEarpiece()).inOrder()
        rtc.cameras.single().startResult = { Result.success(Unit) }
        controller.setCameraEnabled(true)
        runCurrent()
        assertThat(devices.selectedDevice.value).isEqualTo(aSpeaker())
        controller.hangUp()
        runCurrent()
    }

    @Test
    fun `switching to video keeps wired USB and Bluetooth audio on the active headset`() = runTest {
        for (type in listOf(CallAudioDeviceType.WIRED_HEADSET, CallAudioDeviceType.USB_HEADSET, CallAudioDeviceType.BLUETOOTH)) {
            val headset = aBluetoothHeadset().copy(type = type)
            val devices = FakeCallAudioDeviceController(listOf(headset, anEarpiece(), aSpeaker()))
            val controller = createController(audioDeviceController = devices, roomIsDm = true, nativePlus = true)
            controller.setMicrophonePermissionGranted(true)
            runCurrent()
            controller.enableCameraWithPermission()
            runCurrent()
            assertThat(devices.selections).containsExactly(headset)
            controller.hangUp()
            runCurrent()
        }
    }

    @Test
    fun `a video call starts on the loudspeaker`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val audioDevices = FakeCallAudioDeviceController(initialDevices = listOf(anEarpiece(), aSpeaker()))
        val controller = createController(rtcClient = rtcClient, audioDeviceController = audioDevices, isAudioCall = false)

        controller.state.filterNotNull().test {
            awaitItem()
            controller.setMicrophonePermissionGranted(true)
            val connected = consumeItemsUntilPredicate { it.connection == ElementCallConnection.Connected }.last()

            assertThat(audioDevices.lastPreferLoudspeaker).isTrue()
            assertThat(connected.selectedAudioDevice).isEqualTo(aSpeaker())
            cancelAndIgnoreRemainingEvents()
        }
    }

    /** The route follows the call as the core settled it: joining a voice call without choosing stays on the earpiece. */
    @Test
    fun `joining a voice call starts on the earpiece`() = runTest {
        val rtcClient = FakeMatrixRtcClient(membersIntent = MatrixRtcCallIntent.AUDIO)
        val audioDevices = FakeCallAudioDeviceController(initialDevices = listOf(anEarpiece(), aSpeaker()))
        val controller = createController(
            rtcClient = rtcClient,
            audioDeviceController = audioDevices,
            isAudioCall = null,
            isStartingCall = false,
        )

        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        assertThat(audioDevices.lastPreferLoudspeaker).isFalse()
    }

    @Test
    fun `a video call still prefers a headset over the loudspeaker`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val audioDevices = FakeCallAudioDeviceController(initialDevices = listOf(aBluetoothHeadset(), anEarpiece(), aSpeaker()))
        val controller = createController(rtcClient = rtcClient, audioDeviceController = audioDevices, isAudioCall = false)

        controller.state.filterNotNull().test {
            awaitItem()
            controller.setMicrophonePermissionGranted(true)
            val connected = consumeItemsUntilPredicate { it.connection == ElementCallConnection.Connected }.last()

            // Pairing a headset is itself the instruction, whatever kind of call it is.
            assertThat(connected.selectedAudioDevice).isEqualTo(aBluetoothHeadset())
            cancelAndIgnoreRemainingEvents()
        }
    }

    /**
     * A headset paired mid-call has to show up without anything being asked, because that is the
     * whole case the picker exists for - and the one the WebView path handles worst, since there the
     * list has to survive a round trip through a web app that owns the selection.
     */
    @Test
    fun `a device connected mid-call appears in the list`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val audioDevices = FakeCallAudioDeviceController(initialDevices = listOf(anEarpiece(), aSpeaker()))
        val controller = createController(rtcClient = rtcClient, audioDeviceController = audioDevices)

        controller.state.filterNotNull().test {
            awaitItem()
            controller.setMicrophonePermissionGranted(true)
            consumeItemsUntilPredicate { it.connection == ElementCallConnection.Connected }

            audioDevices.devices.value = listOf(aBluetoothHeadset(), anEarpiece(), aSpeaker())

            val state = consumeItemsUntilPredicate { it.audioDevices.size == 3 }.last()
            assertThat(state.audioDevices).contains(aBluetoothHeadset())
            cancelAndIgnoreRemainingEvents()
        }
    }

    /**
     * Hanging up releases the route, and *only* hanging up does.
     *
     * The call outlives every screen that draws it, so nothing about a screen going away may hand
     * the route back - that would cut the audio of a call the user had merely minimized.
     * Communication mode is device-wide state, so the other half matters just as much: releasing has
     * to actually happen on hangup, or every other app on the device keeps routing to the earpiece.
     */
    @Test
    fun `hanging up hands the audio route and the foreground service back`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val audioDevices = FakeCallAudioDeviceController()
        val platform = FakeElementCallPlatform()
        var releaseCount = 0
        val controller = createController(
            rtcClient = rtcClient,
            audioDeviceController = audioDevices,
            platform = platform,
            audioFocus = FakeAudioFocus(requestAudioFocusResult = {}, releaseAudioFocusResult = { releaseCount++ }),
        )
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        assertThat(audioDevices.stopCount).isEqualTo(0)

        controller.hangUp()
        runCurrent()

        assertThat(audioDevices.stopCount).isEqualTo(1)
        assertThat(releaseCount).isEqualTo(1)
        assertThat(platform.stopForegroundServiceCount).isEqualTo(1)
    }

    /**
     * Minimizing is a change of view, not a change to the call.
     *
     * The distinction is the entire point of hosting the call outside a screen: everything a user
     * would notice going wrong here - audio stopping, the session being left, the route handed back -
     * is what happens if minimizing is confused with leaving.
     */
    @Test
    fun `minimizing keeps the call running and can be undone`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val audioDevices = FakeCallAudioDeviceController()
        val platform = FakeElementCallPlatform()
        val controller = createController(rtcClient = rtcClient, audioDeviceController = audioDevices, platform = platform)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        assertThat(controller.state.value?.isMaximized).isTrue()

        controller.setMaximized(false)
        runCurrent()

        assertThat(controller.state.value?.isMaximized).isFalse()
        // Still connected, still holding the route, still a member of the session.
        assertThat(controller.state.value?.connection).isEqualTo(ElementCallConnection.Connected)
        assertThat(audioDevices.stopCount).isEqualTo(0)
        assertThat(platform.stopForegroundServiceCount).isEqualTo(0)
        assertThat(rtcClient.lastCall?.leaveCount).isEqualTo(0)

        // What tapping the minimized bar does.
        controller.setMaximized(true)
        assertThat(controller.state.value?.isMaximized).isTrue()
    }

    /**
     * A video call starts with the camera on.
     *
     * `ElementCallData.isAudioCall` is carried all the way from the caller's `m.call.intent`, through the
     * push, the ringing notification and the answer - and was then dropped on the floor here, so
     * every call started audio-only however it was placed or answered.
     */
    @Test
    fun `a video call turns the camera on once connected`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient, isAudioCall = false)

        // The host asks for the camera up front on a video call, so it is granted before media
        // connects. This is the ordering where the controller has to act on it itself.
        controller.setCameraPermissionGranted(true)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        assertThat(controller.state.value?.connection).isEqualTo(ElementCallConnection.Connected)
        assertThat(rtcClient.lastCall?.lastMediaSession?.cameraEnabledCalls).contains(true)
    }

    @Test
    fun `redialling with Native Plus off then on resets camera effects and sharing per attempt`() = runTest {
        val rtc = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtc, nativePlus = true, enableScreenSharing = true)
        val first = requireNotNull(controller.state.value)
        for (enabled in listOf(false, true)) {
            controller.hangUp()
            runCurrent()
            controller.startCall(first.callData.copy(isNativePlusEnabled = enabled))
            runCurrent()
            val next = requireNotNull(controller.state.value)
            assertThat(next.attemptId).isNotEqualTo(first.attemptId)
            assertThat(next.isScreenShareAvailable).isEqualTo(enabled)
        }
        assertThat(rtc.cameraEffectsRequests).containsExactly(true, false, true).inOrder()
    }

    @Test
    fun `failed input stays muted and is not inherited by a new call`() = runTest {
        val rtc = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtc, isAudioCall = true, roomIsDm = true, nativePlus = true)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val media = requireNotNull(rtc.lastCall?.lastMediaSession)
        media.setMicrophoneMuted(true)
        media.microphoneCaptureFailed.value = true
        runCurrent()
        controller.setMicrophoneMuted(false)
        runCurrent()
        assertThat(controller.state.value?.microphoneCaptureFailed).isTrue()
        assertThat(media.isMicrophoneMuted.value).isTrue()
        val request = requireNotNull(controller.state.value).callData
        controller.hangUp()
        runCurrent()
        controller.startCall(request)
        runCurrent()
        assertThat(controller.state.value?.microphoneCaptureFailed).isFalse()
        controller.hangUp()
        runCurrent()
    }

    @Test
    fun `Native Plus switches cameras before and after the system ends projection on the same publication`() = runTest {
        val rtc = FakeMatrixRtcClient()
        val controller = createController(
            rtcClient = rtc,
            isAudioCall = false,
            roomIsDm = true,
            nativePlus = true,
            enableScreenSharing = true,
        )
        controller.setCameraPermissionGranted(true)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val media = requireNotNull(rtc.lastCall?.lastMediaSession)
        controller.switchCamera()
        runCurrent()
        assertThat(controller.state.value?.isFrontCamera).isFalse()
        controller.setScreenShareEnabled(MatrixRtcScreenCaptureToken(Intent()))
        runCurrent()
        assertThat(media.isScreenSharing.value).isTrue()
        media.stopScreenShareExternally()
        runCurrent()
        controller.switchCamera()
        runCurrent()
        assertThat(controller.state.value?.isFrontCamera).isTrue()
        assertThat(media.switchCameraCount).isEqualTo(2)
        media.switchCameraFailure = IllegalStateException()
        controller.switchCamera()
        assertThat(controller.state.value?.isSwitchingCamera).isTrue()
        controller.switchCamera()
        runCurrent()
        assertThat(media.switchCameraCount).isEqualTo(3)
        assertThat(controller.state.value?.isSwitchingCamera).isFalse()
        assertThat(controller.state.value?.cameraSwitchFailed).isTrue()
        assertThat(media.cameraEnabledCalls).containsExactly(true)
        controller.hangUp()
        runCurrent()
    }

    @Test
    fun `a private video answer uses handset or headset until the user enables video`() = runTest {
        for (headset in listOf(null, aBluetoothHeadset())) {
            val rtc = FakeMatrixRtcClient()
            val devices = FakeCallAudioDeviceController(listOfNotNull(headset, anEarpiece(), aSpeaker()))
            val controller = createController(
                rtcClient = rtc,
                audioDeviceController = devices,
                roomIsDm = true,
                isAudioCall = false,
                isStartingCall = false,
                nativePlus = true,
                startVideoMuted = true,
            )
            controller.setMicrophonePermissionGranted(true)
            runCurrent()
            val media = requireNotNull(rtc.lastCall?.lastMediaSession)
            media.tiles.value = aRoster(aTile(A_REMOTE_MEMBER_ID, hasVideo = true))
            runCurrent()
            assertThat(devices.proximityBlankingAllowed).isTrue()
            assertThat(devices.selectedDevice.value).isEqualTo(headset ?: anEarpiece())
            assertThat(devices.selections).doesNotContain(aSpeaker())
            controller.enableCameraWithPermission()
            runCurrent()
            assertThat(devices.proximityBlankingAllowed).isFalse()
            assertThat(devices.selectedDevice.value).isEqualTo(headset ?: aSpeaker())
            controller.hangUp()
            runCurrent()
        }
    }

    @Test
    fun `a camera-off video answer stays video but never publishes on an early or late permission grant`() = runTest {
        for (early in listOf(true, false)) {
            val rtc = FakeMatrixRtcClient()
            val controller = createController(
                rtcClient = rtc,
                isAudioCall = false,
                isStartingCall = false,
                roomIsDm = true,
                nativePlus = true,
                startVideoMuted = true,
            )
            if (early) controller.setCameraPermissionGranted(true)
            controller.setMicrophonePermissionGranted(true)
            runCurrent()
            if (!early) controller.setCameraPermissionGranted(true)
            runCurrent()

            val session = requireNotNull(rtc.lastCall?.lastMediaSession)
            assertThat(controller.state.value?.settledIntent).isEqualTo(MatrixRtcCallIntent.VIDEO)
            assertThat(controller.state.value?.isCameraEnabled).isFalse()
            assertThat(session.cameraEnabledCalls).doesNotContain(true)

            controller.setCameraEnabled(true)
            runCurrent()
            assertThat(session.cameraEnabledCalls).doesNotContain(true)
            controller.setMaximized(false)
            controller.enableCameraWithPermission()
            runCurrent()
            controller.setMaximized(true)
            controller.setInPictureInPicture(true)
            controller.enableCameraWithPermission()
            runCurrent()
            assertThat(session.cameraEnabledCalls).doesNotContain(true)
            controller.setInPictureInPicture(false)
            controller.enableCameraWithPermission()
            runCurrent()
            assertThat(session.cameraEnabledCalls).contains(true)
            controller.hangUp()
            runCurrent()
        }
    }

    /**
     * The button says what the call will join with, from the first frame.
     *
     * It used to say what was capturing, which before the media connects is nothing at all: a video
     * call showed the camera off for the whole join and then flipped it on under the user's finger,
     * announcing the wrong call and changing its mind.
     */
    @Test
    fun `a video call shows the camera on before it connects, once the core has settled the intent`() = runTest {
        val joinGate = CompletableDeferred<Unit>()
        val videoCall = createController(rtcClient = FakeMatrixRtcClient(joinGate = joinGate), isAudioCall = false)
        // Never the host's guess before the core has answered (045 C24).
        assertThat(videoCall.state.value?.connection).isEqualTo(ElementCallConnection.RequestingPermission)
        assertThat(videoCall.state.value?.isCameraEnabled).isFalse()

        videoCall.setMicrophonePermissionGranted(true)
        runCurrent()
        assertThat(videoCall.state.value?.connection).isEqualTo(ElementCallConnection.Joining)
        assertThat(videoCall.state.value?.settledIntent).isEqualTo(MatrixRtcCallIntent.VIDEO)
        assertThat(videoCall.state.value?.isCameraEnabled).isTrue()
        joinGate.complete(Unit)

        val audioCall = createController(isAudioCall = true)
        audioCall.setMicrophonePermissionGranted(true)
        runCurrent()
        assertThat(audioCall.state.value?.isCameraEnabled).isFalse()
    }

    /**
     * The control bar is on screen from the first frame, so both buttons can be pressed while the
     * call is still connecting - there is no separate lobby screen for them to live on. What they
     * record is what the call joins with.
     *
     * For the microphone that is the state the publication itself is made in, not a mute applied
     * after it: a track published unmuted and muted a moment later shows every peer an unmuted
     * member for exactly as long as the roster takes to draw for the first time.
     */
    @Test
    fun `muting while the call connects publishes the microphone already muted`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)

        // Nothing to mute yet: the permission has not been answered, so there is no session, let
        // alone a call. The tap has nowhere to go but the snapshot.
        controller.setMicrophoneMuted(true)
        runCurrent()
        assertThat(controller.state.value?.isMicrophoneMuted).isTrue()

        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        assertThat(controller.state.value?.connection).isEqualTo(ElementCallConnection.Connected)
        assertThat(rtcClient.lastCall?.lastMediaSession?.publishMicrophoneCalls).containsExactly(true)
        // And it is still muted once connected: the observers start after the publication, so what
        // they report back is the state it was published in rather than a default that undoes it.
        assertThat(controller.state.value?.isMicrophoneMuted).isTrue()
    }

    @Test
    fun `a microphone nobody touched is published unmuted`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)

        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        assertThat(rtcClient.lastCall?.lastMediaSession?.publishMicrophoneCalls).containsExactly(false)
        assertThat(controller.state.value?.isMicrophoneMuted).isFalse()
    }

    @Test
    fun `a mute taken back while the call connects publishes the microphone unmuted`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)

        controller.setMicrophoneMuted(true)
        controller.setMicrophoneMuted(false)
        runCurrent()

        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        assertThat(rtcClient.lastCall?.lastMediaSession?.publishMicrophoneCalls).containsExactly(false)
        assertThat(controller.state.value?.isMicrophoneMuted).isFalse()
    }

    @Test
    fun `turning the camera on while the call connects starts it once connected`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient, isAudioCall = true)

        // The permission answered first, which is what makes the button live: without it the tap
        // asks for the permission instead, and that answer is not an ask for the camera.
        controller.setCameraPermissionGranted(true)
        controller.setCameraEnabled(true)
        runCurrent()
        assertThat(controller.state.value?.isCameraEnabled).isTrue()

        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        assertThat(rtcClient.lastCall?.lastMediaSession?.cameraEnabledCalls).containsExactly(true)
        assertThat(controller.state.value?.isCameraEnabled).isTrue()
    }

    /**
     * The mirror image, and the reason the ask is kept beside the snapshot rather than read off it:
     * a video call starts the camera by default, so "off" has to be distinguishable from "untouched".
     */
    @Test
    fun `turning the camera off while a video call connects leaves it off`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient, isAudioCall = false)

        controller.setCameraPermissionGranted(true)
        controller.setCameraEnabled(false)
        runCurrent()

        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        assertThat(controller.state.value?.connection).isEqualTo(ElementCallConnection.Connected)
        assertThat(rtcClient.lastCall?.lastMediaSession?.cameraEnabledCalls).isEmpty()
        assertThat(controller.state.value?.isCameraEnabled).isFalse()
    }

    /** Joining without choosing takes the members' intent (045 R18): a voice call joins with the camera off. */
    @Test
    fun `joining a voice call leaves the camera off`() = runTest {
        val rtcClient = FakeMatrixRtcClient(membersIntent = MatrixRtcCallIntent.AUDIO)
        val controller = createController(rtcClient = rtcClient, isAudioCall = null, isStartingCall = false)

        controller.setCameraPermissionGranted(true)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        assertThat(controller.state.value?.connection).isEqualTo(ElementCallConnection.Connected)
        assertThat(rtcClient.lastCall?.lastMediaSession?.cameraEnabledCalls).isEmpty()
        assertThat(controller.state.value?.isCameraEnabled).isFalse()
    }

    /** The user's choice while joining wins over the settled intent (045 C24). */
    @Test
    fun `turning the camera on while a voice call connects starts it`() = runTest {
        val rtcClient = FakeMatrixRtcClient(membersIntent = MatrixRtcCallIntent.AUDIO)
        val controller = createController(rtcClient = rtcClient, isAudioCall = null, isStartingCall = false)

        controller.setCameraPermissionGranted(true)
        controller.setCameraEnabled(true)
        runCurrent()
        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        assertThat(rtcClient.lastCall?.lastMediaSession?.cameraEnabledCalls).containsExactly(true)
    }

    @Test
    fun `an audio call leaves the camera off`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient, isAudioCall = true)

        controller.setCameraPermissionGranted(true)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        // Granting the camera is not the same as wanting it on: an audio call that answered the
        // permission dialog must still start with the camera off.
        assertThat(controller.state.value?.connection).isEqualTo(ElementCallConnection.Connected)
        assertThat(rtcClient.lastCall?.lastMediaSession?.isCameraEnabled?.value).isFalse()
    }

    /**
     * Answering has to tell the host it was answered.
     *
     * Nothing about the call itself depends on this, which is exactly why it is easy to leave out
     * and hard to spot in code review - the failure is entirely in the surrounding experience: the
     * ringtone keeps playing over the connected call, the full-screen incoming UI stays up, and 90
     * seconds later a missed-call notification arrives for a call that was answered.
     */
    @Test
    fun `connecting reports the join, and ending reports the end`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val lifecycleListener = FakeElementCallLifecycleListener()
        val controller = createController(rtcClient = rtcClient, lifecycleListener = lifecycleListener)

        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        assertThat(lifecycleListener.joinedCalls.map { it.roomId }).containsExactly(A_ROOM_ID)
        assertThat(lifecycleListener.endedCalls).isEmpty()

        controller.hangUp()
        runCurrent()

        assertThat(lifecycleListener.endedCalls.map { it?.roomId }).containsExactly(A_ROOM_ID)
    }

    /**
     * Two tiles on one member must open one stream, not two.
     *
     * `MatrixRtcMediaSession.videoFrames` is cold and documents "collect it once per member; two collectors
     * means two streams". The call UI legitimately draws a member twice - spotlight and strip - so
     * the controller shares the flow. Getting this wrong is not a rendering glitch: two handles on
     * one track, with the second closing under the first, crashed the core inside
     * `VideoSinkWrapper::on_frame` a few seconds after video started.
     */
    @Test
    fun `two collectors on one member open a single video stream`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val call = rtcClient.lastCall?.lastMediaSession!!

        val first = backgroundScope.launch { controller.videoFrames(A_REMOTE_MEMBER_ID).collect { } }
        val second = backgroundScope.launch { controller.videoFrames(A_REMOTE_MEMBER_ID).collect { } }
        runCurrent()

        assertThat(call.openVideoStreamsFor(A_REMOTE_MEMBER_ID)).isEqualTo(1)

        // And the stream closes once the last tile stops drawing, which is what keeps a
        // minimized call from decoding video nobody is looking at - after the linger, which is
        // what stops a tile *moving* from being read as a tile leaving.
        first.cancel()
        second.cancel()
        advanceTimeBy(DefaultElementCallController.VIDEO_STREAM_LINGER_MS + 1)
        runCurrent()
        assertThat(call.openVideoStreamsFor(A_REMOTE_MEMBER_ID)).isEqualTo(0)
    }

    /**
     * A member moving between the spotlight and the strip must not close their video stream.
     *
     * Compose disposes the old tile before composing the new one, so the subscriber count touches
     * zero in between. Reading that as "nobody is watching" closed the stream and immediately
     * reopened it - and the close raced a frame already in flight, releasing the decoder underneath
     * libwebrtc's output thread and aborting the process inside `VideoSinkWrapper::on_frame`. It
     * reproduced whenever a third participant joined and the spotlight moved.
     */
    @Test
    fun `a member moving between tiles keeps one stream open throughout`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val call = rtcClient.lastCall?.lastMediaSession!!

        val spotlightTile = backgroundScope.launch { controller.videoFrames(A_REMOTE_MEMBER_ID).collect { } }
        runCurrent()
        assertThat(call.openVideoStreamsFor(A_REMOTE_MEMBER_ID)).isEqualTo(1)

        // The spotlight moves to someone else, so this member's tile is disposed and rebuilt in
        // the strip. Disposal first, exactly as Compose does it.
        spotlightTile.cancel()
        runCurrent()
        val stripTile = backgroundScope.launch { controller.videoFrames(A_REMOTE_MEMBER_ID).collect { } }
        runCurrent()

        // Still the same stream. The open *count* is what proves it: a stream that closed and
        // reopened would leave the currently-open number back at one and look identical.
        assertThat(call.openVideoStreamsFor(A_REMOTE_MEMBER_ID)).isEqualTo(1)
        assertThat(call.videoStreamOpenCountFor(A_REMOTE_MEMBER_ID)).isEqualTo(1)

        stripTile.cancel()
    }

    /** With no call running there is nothing to stream, and asking must not blow up a tile that is on its way out. */
    @Test
    fun `video frames with no call running are an empty flow`() = runTest {
        val controller = createController()

        var frameCount = 0
        controller.videoFrames(A_REMOTE_MEMBER_ID).collect { frameCount++ }

        assertThat(frameCount).isEqualTo(0)
    }

    /**
     * The screen declares what it composes before media is up, so the set has to survive until the
     * call exists - and reach every call the controller starts after it.
     */
    @Test
    fun `the composed tiles reach the call, including one that connects later`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)
        val composed = setOf(MatrixRtcTileId(A_REMOTE_MEMBER_ID, MatrixRtcTileKind.PERSON))
        controller.setComposedTiles(composed)

        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val call = rtcClient.lastCall?.lastMediaSession!!
        assertThat(call.composedTiles).containsExactly(composed)

        val more = composed + MatrixRtcTileId(ANOTHER_REMOTE_MEMBER_ID, MatrixRtcTileKind.SCREEN_SHARE)
        controller.setComposedTiles(more)
        assertThat(call.composedTiles).containsExactly(composed, more).inOrder()
    }

    /**
     * The roster reaches the snapshot whole: the order with every reference, and the records the
     * window let through. A tile outside the window is a reference the screen can still place, not
     * a tile that vanished.
     */
    @Test
    fun `the roster reaches the snapshot whole, references included`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val call = rtcClient.lastCall?.lastMediaSession!!

        call.tiles.value = aWindowedRoster(
            aTile(A_REMOTE_MEMBER_ID, MatrixRtcTileKind.SCREEN_SHARE),
            aTile(A_REMOTE_MEMBER_ID),
            aTile(ANOTHER_REMOTE_MEMBER_ID),
            detailFor = setOf(
                MatrixRtcTileId(A_REMOTE_MEMBER_ID, MatrixRtcTileKind.SCREEN_SHARE),
                MatrixRtcTileId(A_REMOTE_MEMBER_ID, MatrixRtcTileKind.PERSON),
            ),
        )
        runCurrent()

        val roster = controller.state.value?.roster!!
        assertThat(roster.order.map { it.id.kind })
            .containsExactly(MatrixRtcTileKind.SCREEN_SHARE, MatrixRtcTileKind.PERSON, MatrixRtcTileKind.PERSON)
            .inOrder()
        assertThat(roster.order.map { it.isHero }).containsExactly(true, false, false).inOrder()
        assertThat(roster.detail.keys.map { it.memberId }).containsExactly(A_REMOTE_MEMBER_ID, A_REMOTE_MEMBER_ID)
        assertThat(roster.ranked.map { it.id.kind }).containsExactly(MatrixRtcTileKind.SCREEN_SHARE, MatrixRtcTileKind.PERSON).inOrder()
    }

    /** Never ourselves: the core never ranks our own tile, so alone the order is empty. */
    @Test
    fun `the order never holds us, and is empty when we are alone`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val call = rtcClient.lastCall?.lastMediaSession!!

        call.localState.value = MatrixRtcLocalState(tile = aTile(A_LOCAL_MEMBER_ID, hasVideo = true), isScreenSharing = false)
        runCurrent()
        assertThat(controller.state.value?.roster?.order).isEmpty()
        assertThat(controller.state.value?.ownTile?.id?.memberId).isEqualTo(A_LOCAL_MEMBER_ID)
    }

    /**
     * The layout declares its window before media is up, exactly as it declares the composed set,
     * so the window has to survive until the call exists and reach it - and not outlive the call.
     */
    @Test
    fun `the detail window reaches the call, including one that connects later, and not the next call`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)
        val window = MatrixRtcDetailWindow(ranks = 0 until 6, also = setOf(MatrixRtcTileId(A_REMOTE_MEMBER_ID, MatrixRtcTileKind.SCREEN_SHARE)))
        controller.setDetailWindow(window)

        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val call = rtcClient.lastCall?.lastMediaSession!!
        assertThat(call.detailWindows).containsExactly(window)

        val scrolled = MatrixRtcDetailWindow(ranks = 4 until 12)
        controller.setDetailWindow(scrolled)
        assertThat(call.detailWindows).containsExactly(window, scrolled).inOrder()

        controller.hangUp()
        runCurrent()
        controller.startCall(ElementCallData(roomId = A_ROOM_ID, intent = MatrixRtcCallIntent.AUDIO, isStartingCall = true, isDm = false, skipsLobby = true))
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val nextCall = rtcClient.lastCall?.lastMediaSession!!
        assertThat(nextCall).isNotSameInstanceAs(call)
        assertThat(nextCall.detailWindows).isEmpty()
        // The composed set is replayed whatever it holds; what matters is that the last call's is not.
        assertThat(nextCall.composedTiles).containsExactly(emptySet<MatrixRtcTileId>())
    }

    /** The layout sets it once, above every call: it reaches a call that connects later, and the next one. */
    @Test
    fun `the ranking threshold reaches the call, including one that connects later, and the next call`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)
        controller.setRankingThreshold(4)

        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val call = rtcClient.lastCall?.lastMediaSession!!
        assertThat(call.rankingThresholds).containsExactly(4)

        controller.hangUp()
        runCurrent()
        controller.startCall(ElementCallData(roomId = A_ROOM_ID, intent = MatrixRtcCallIntent.AUDIO, isStartingCall = true, isDm = false, skipsLobby = true))
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val nextCall = rtcClient.lastCall?.lastMediaSession!!
        assertThat(nextCall).isNotSameInstanceAs(call)
        assertThat(nextCall.rankingThresholds).containsExactly(4)
    }

    /** A device with one camera says so from the start, so our tile never offers a switch (019 R24). */
    @Test
    fun `the snapshot says whether there is a camera to switch to`() = runTest {
        val single = createController(platform = FakeElementCallPlatform(isCameraSwitchAvailable = false))
        assertThat(single.state.value?.isCameraSwitchAvailable).isFalse()

        val both = createController(platform = FakeElementCallPlatform(isCameraSwitchAvailable = true))
        assertThat(both.state.value?.isCameraSwitchAvailable).isTrue()
    }

    /** At or below the threshold the order is join order, heroes first, whoever speaks (019 R7). */
    @Test
    fun `at or below the ranking threshold the order is join order`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)
        controller.setRankingThreshold(2)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val call = rtcClient.lastCall?.lastMediaSession!!

        call.pushRoster(aRoster(aTile(A_REMOTE_MEMBER_ID)))
        call.pushRoster(aRoster(aTile(ANOTHER_REMOTE_MEMBER_ID, isSpeaking = true), aTile(A_REMOTE_MEMBER_ID)))
        runCurrent()
        assertThat(controller.state.value?.roster?.order?.map { it.id.memberId })
            .containsExactly(A_REMOTE_MEMBER_ID, ANOTHER_REMOTE_MEMBER_ID)
            .inOrder()

        call.pushRoster(
            aRoster(
                aTile(ANOTHER_REMOTE_MEMBER_ID, isSpeaking = true),
                aTile(A_REMOTE_MEMBER_ID),
                aTile(ANOTHER_REMOTE_MEMBER_ID, MatrixRtcTileKind.SCREEN_SHARE),
            )
        )
        runCurrent()
        // Three tiles is above the threshold: the core's ranking, as given.
        assertThat(controller.state.value?.roster?.order?.map { it.id.memberId })
            .containsExactly(ANOTHER_REMOTE_MEMBER_ID, A_REMOTE_MEMBER_ID, ANOTHER_REMOTE_MEMBER_ID)
            .inOrder()
    }

    /**
     * The only way to reach this is having just tapped the camera button, so making the user tap it
     * again after saying yes would be a strange reward for granting it.
     */
    @Test
    fun `native plus keeps the headset and media session through camera refusal and a voice to video round trip`() = runTest {
        val headset = aBluetoothHeadset()
        val devices = FakeCallAudioDeviceController(initialDevices = listOf(headset, anEarpiece(), aSpeaker()))
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient, audioDeviceController = devices, roomIsDm = true, nativePlus = true)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val call = requireNotNull(rtcClient.lastCall)
        val session = requireNotNull(call.lastMediaSession)
        val routes = devices.selections.toList()
        assertThat(controller.state.value?.selectedAudioDevice).isEqualTo(headset)

        controller.setCameraPermissionGranted(false)
        runCurrent()
        assertThat(controller.state.value?.isCameraPermissionRefused).isTrue()
        assertThat(controller.state.value?.isCameraEnabled).isFalse()
        assertThat(session.cameraEnabledCalls).isEmpty()
        controller.enableCameraWithPermission()
        runCurrent()
        assertThat(controller.state.value?.isCameraEnabled).isTrue()
        assertThat(controller.state.value?.selectedAudioDevice).isEqualTo(headset)
        controller.returnToVoice()
        runCurrent()
        assertThat(controller.state.value?.isCameraEnabled).isFalse()
        assertThat(controller.state.value?.prefersVoiceLayout).isTrue()
        assertThat(controller.state.value?.selectedAudioDevice).isEqualTo(headset)
        assertThat(devices.selections).containsExactlyElementsIn(routes).inOrder()
        assertThat(devices.startCount).isEqualTo(1)
        assertThat(call.connectMediaCount).isEqualTo(1)
        assertThat(session.cameraEnabledCalls).containsExactly(true, false).inOrder()
        controller.enableCameraWithPermission()
        runCurrent()
        assertThat(controller.state.value?.prefersVoiceLayout).isFalse()
        assertThat(controller.state.value?.isCameraEnabled).isTrue()
        controller.hangUp()
        runCurrent()
        assertThat(devices.stopCount).isEqualTo(1)
    }

    @Test
    fun `neither microphone answer nor the camera tap can follow a queued redial`() = runTest {
        for (granted in listOf(false, true)) {
            val platform = FakeElementCallPlatform()
            val controller = createController(platform = platform)
            val previous = requireNotNull(controller.state.value)
            controller.hangUp()
            controller.startCall(previous.callData)
            controller.setMicrophonePermissionGranted(granted)
            controller.setCameraPermissionGranted(true)
            controller.setCameraEnabled(true)
            runCurrent()
            val next = requireNotNull(controller.state.value)
            assertThat(next.attemptId).isNotEqualTo(previous.attemptId)
            assertThat(next.connection).isEqualTo(ElementCallConnection.RequestingPermission)
            assertThat(next.isMicrophonePermissionGranted).isFalse()
            assertThat(next.isCameraEnabled).isFalse()
            assertThat(platform.startForegroundServiceCount).isEqualTo(0)
        }
    }

    @Test
    fun `cancelling a queued start does not publish it or consume a retry grant`() = runTest {
        val controller = createController()
        val request = requireNotNull(controller.state.value).callData
        controller.hangUp()
        runCurrent()
        controller.startCall(request)
        controller.setMicrophonePermissionGranted(false)
        controller.cancelStart(request)
        val retry = request.copy()
        controller.startCall(retry)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val active = requireNotNull(controller.state.value)
        assertThat(active.callData).isSameInstanceAs(retry)
        assertThat(active.isMicrophonePermissionGranted).isTrue()
        controller.cancelStart(request)
        runCurrent()
        assertThat(controller.state.value?.attemptId).isEqualTo(active.attemptId)
    }

    @Test
    fun `connected duration excludes ringing and is reported once`() = runTest {
        val platform = FakeElementCallPlatform()
        val listener = FakeElementCallLifecycleListener()
        val call = FakeMatrixRtcCall(A_ROOM_ID, "m.call#room")
        call.status.value = MatrixRtcCallStatus.Calling(
            callee = UserId("@callee:example.org"),
            ring = MatrixRtcRingPhase.Ringing(sentAtMs = 0L, lifetimeMs = 90_000L),
            media = MatrixRtcMediaPhase.Connected(degraded = false),
        )
        val rtc = FakeMatrixRtcClient(joinResult = { Result.success(call) })
        val controller = createController(platform = platform, lifecycleListener = listener, rtcClient = rtc, roomIsDm = true)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        platform.elapsedRealtimeMs = 8_000L
        assertThat(controller.state.value?.connectedAtElapsedMs).isNull()
        call.status.value = MatrixRtcCallStatus.Connected(sinceMs = platform.currentTimeMs(), degraded = false)
        runCurrent()
        platform.elapsedRealtimeMs = 12_500L
        controller.hangUp()
        controller.hangUp()
        runCurrent()
        assertThat(listener.connectedDurationsMs).containsExactly(4_500L)
    }

    @Test
    fun `rolling back a published snapshot is distinct from user hangup`() = runTest {
        val listener = FakeElementCallLifecycleListener()
        val controller = createController(lifecycleListener = listener)
        controller.cancelStart(requireNotNull(controller.state.value).callData)
        runCurrent()
        assertThat(controller.state.value).isNull()
        assertThat(listener.endReasons).containsExactly(ElementCallEndReason.START_CANCELLED)
        assertThat(listener.connectedDurationsMs).isEmpty()
    }

    @Test
    fun `a queued camera grant cannot start the service or follow a redial`() = runTest {
        val platform = FakeElementCallPlatform()
        val controller = createController(platform = platform)
        val request = requireNotNull(controller.state.value).callData
        controller.hangUp()
        controller.startCall(request)
        controller.setCameraPermissionGranted(true)
        runCurrent()
        assertThat(requireNotNull(controller.state.value).isCameraPermissionGranted).isFalse()
        assertThat(platform.startForegroundServiceCount).isEqualTo(0)
    }

    @Test
    fun `granting the camera permission turns the camera on`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        controller.setCameraPermissionGranted(true)
        runCurrent()

        assertThat(controller.state.value?.isCameraPermissionGranted).isTrue()
        assertThat(controller.state.value?.isCameraEnabled).isTrue()
        assertThat(rtcClient.lastCall?.lastMediaSession?.cameraEnabledCalls).containsExactly(true)
    }

    @Test
    fun `turning the camera off once it is on stops it`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        controller.setCameraPermissionGranted(true)
        runCurrent()

        controller.setCameraEnabled(false)
        runCurrent()

        assertThat(controller.state.value?.isCameraEnabled).isFalse()
        assertThat(rtcClient.lastCall?.lastMediaSession?.cameraEnabledCalls).containsExactly(true, false).inOrder()
    }

    /**
     * The camera side is asynchronous - it has to close one device and open another - so the state
     * has to come back from the call rather than being assumed at the tap.
     */
    @Test
    fun `switching the camera follows what the call reports rather than the request`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient, isAudioCall = false)
        controller.setCameraPermissionGranted(true)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        // Front facing, which is the side it starts on.
        assertThat(controller.state.value?.isFrontCamera).isTrue()

        controller.switchCamera()
        runCurrent()

        assertThat(controller.state.value?.isFrontCamera).isFalse()
        assertThat(rtcClient.lastCall?.lastMediaSession?.switchCameraCount).isEqualTo(1)
    }

    /**
     * The proximity sensor blanks the screen only when the phone might really be at an ear.
     *
     * Held indiscriminately - which is what it used to be, on the earpiece alone - the lock turns the
     * display off whenever a hand goes near the top of the screen, because that is where the sensor
     * is. Minimized that becomes a trap rather than a nuisance: reaching for the notification shade
     * is reaching for the top of the screen, so the one gesture that could get back to the call is
     * the gesture that blanks it.
     *
     * Worth a test precisely because it cannot fail anywhere but on a device with a phone in hand.
     */
    @Test
    fun `the proximity sensor is only allowed to blank a maximized audio call in the foreground`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val audioDeviceController = FakeCallAudioDeviceController()
        val lifecycleListener = FakeElementCallLifecycleListener()
        val controller = createController(
            rtcClient = rtcClient,
            audioDeviceController = audioDeviceController,
            lifecycleListener = lifecycleListener,
        )
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val call = rtcClient.lastCall?.lastMediaSession!!
        call.tiles.value = aRoster(aTile(A_REMOTE_MEMBER_ID, hasVideo = false))
        runCurrent()

        // Maximized, audio only, foreground: the one case it is for.
        assertThat(audioDeviceController.proximityBlankingAllowed).isTrue()

        // Someone turns a camera on - now there is something to look at.
        call.tiles.value = aRoster(aTile(A_REMOTE_MEMBER_ID, hasVideo = true))
        runCurrent()
        assertThat(audioDeviceController.proximityBlankingAllowed).isFalse()

        call.tiles.value = aRoster(aTile(A_REMOTE_MEMBER_ID, hasVideo = false))
        runCurrent()
        assertThat(audioDeviceController.proximityBlankingAllowed).isTrue()

        // Minimized: the user is reading something else, and needs the top of their screen.
        controller.setMaximized(false)
        runCurrent()
        assertThat(audioDeviceController.proximityBlankingAllowed).isFalse()

        controller.setMaximized(true)
        runCurrent()
        assertThat(audioDeviceController.proximityBlankingAllowed).isTrue()

        // Backgrounded: blanking another app's screen is never ours to do.
        lifecycleListener.isAppInForeground.value = false
        runCurrent()
        assertThat(audioDeviceController.proximityBlankingAllowed).isFalse()
    }

    /**
     * A minimized call docks as a bar or floats as a tile depending on whether it has a picture.
     *
     * Driven by what is actually being published rather than by how the call was placed, so an audio
     * call that turns into a video one changes shape with it, and a video call whose cameras have all
     * gone off falls back to the bar rather than floating an avatar over the app for no reason.
     */
    @Test
    fun `only a call with video floats as a tile when minimized`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val call = rtcClient.lastCall?.lastMediaSession!!

        // Audio only: the bar.
        call.tiles.value = aRoster(aTile(A_REMOTE_MEMBER_ID, hasVideo = false))
        runCurrent()
        assertThat(controller.state.value?.hasVideo).isFalse()

        // Someone turns a camera on: the tile.
        call.tiles.value = aRoster(aTile(A_REMOTE_MEMBER_ID, hasVideo = true))
        runCurrent()
        assertThat(controller.state.value?.hasVideo).isTrue()

        // A screen share counts too, even with every camera off.
        call.tiles.value = aRoster(aTile(A_REMOTE_MEMBER_ID, MatrixRtcTileKind.SCREEN_SHARE), aTile(A_REMOTE_MEMBER_ID, hasVideo = true))
        runCurrent()
        assertThat(controller.state.value?.hasVideo).isTrue()

        // And back off again.
        call.tiles.value = aRoster(aTile(A_REMOTE_MEMBER_ID, hasVideo = false))
        runCurrent()
        assertThat(controller.state.value?.hasVideo).isFalse()
    }

    /**
     * Only a maximized call follows the user out of the app as a floating window.
     *
     * The negative half matters most: with no call, or with one docked in the bar, backgrounding the
     * app has to behave exactly as it did before picture-in-picture existed. A floating window over
     * the launcher because someone was reading a room with a call minimized would be a regression for
     * every user of the app, not a feature.
     */
    @Test
    fun `only a maximized call asks to enter picture-in-picture`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)

        // A call was started by createController, and it starts maximized.
        assertThat(controller.shouldEnterPictureInPicture.value).isTrue()

        controller.setMaximized(false)
        runCurrent()
        assertThat(controller.shouldEnterPictureInPicture.value).isFalse()

        controller.setMaximized(true)
        runCurrent()
        assertThat(controller.shouldEnterPictureInPicture.value).isTrue()

        controller.hangUp()
        runCurrent()
        assertThat(controller.shouldEnterPictureInPicture.value).isFalse()
    }

    /**
     * Leaving picture-in-picture puts the call back full screen.
     *
     * PiP was entered *from* the full-screen call, so tapping the floating window has to return the
     * screen the user left. Dropping them into a minimized bar over whatever room they had been
     * reading would be a different screen than the one they shrank.
     */
    @Test
    fun `coming back from picture-in-picture restores the full screen call`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)
        controller.setInPictureInPicture(true)
        controller.setMaximized(false)
        runCurrent()

        controller.setInPictureInPicture(false)
        runCurrent()

        assertThat(controller.isInPictureInPicture.value).isFalse()
        assertThat(controller.state.value?.isMaximized).isTrue()
    }

    /**
     * The window keeps the shape it was entered with: in it nothing draws the tile, and the screen
     * going away reports null, which would let the next params update reset the window's shape.
     */
    @Test
    fun `the picture-in-picture source is frozen while in picture-in-picture`() = runTest {
        val controller = createController(rtcClient = FakeMatrixRtcClient())
        val tile = ElementCallWindowRect(left = 0, top = 100, right = 400, bottom = 400)
        controller.setPictureInPictureSource(tile)

        controller.setInPictureInPicture(true)
        controller.setPictureInPictureSource(null)

        assertThat(controller.pictureInPictureSource.value).isEqualTo(tile)
    }

    /**
     * The ordering Android 14 enforces: the `mediaProjection` foreground service type has to be
     * claimed *before* the projection is, and claiming happens inside `setScreenShareEnabled`.
     *
     * Getting this backwards is a `SecurityException` from the platform rather than a warning, and it
     * would only ever show up on a device running 14 or later - which is exactly the kind of thing
     * worth pinning down here, where the order is visible.
     */
    @Test
    fun `sharing the screen upgrades the foreground service before claiming the projection`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        // What the call had been asked to do at the moment the service was upgraded. The ordering is
        // only visible from inside that moment: two counters read afterwards would both be non-zero
        // whichever way round it happened.
        var shareCallsWhenProjectingClaimed: Int? = null
        val platform = FakeElementCallPlatform(
            onStartForegroundService = { isProjecting ->
                if (isProjecting) {
                    shareCallsWhenProjectingClaimed = rtcClient.lastCall?.lastMediaSession?.screenShareCalls?.size
                }
            },
        )
        val controller = createController(rtcClient = rtcClient, platform = platform, isScreenSharingEnabled = true)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val call = rtcClient.lastCall?.lastMediaSession!!
        assertThat(controller.state.value?.isScreenShareAvailable).isTrue()
        // Everything the connection itself started, so what is left is what sharing did.
        platform.startForegroundServiceProjecting.clear()

        controller.setScreenShareEnabled(MatrixRtcScreenCaptureToken(Intent()))
        runCurrent()

        assertThat(platform.startForegroundServiceProjecting).containsExactly(true)
        // The projection had not been claimed yet when the service took the type. This is the
        // assertion that fails if the two lines are ever swapped.
        assertThat(shareCallsWhenProjectingClaimed).isEqualTo(0)
        assertThat(call.screenShareCalls).containsExactly(true to true)
        assertThat(call.isScreenSharing.value).isTrue()
        assertThat(controller.state.value?.isScreenSharing).isTrue()
    }

    @Test
    fun `projection waits for service confirmation and duplicate taps cannot reuse the grant`() = runTest {
        val ready = CompletableDeferred<Boolean>()
        val platform = FakeElementCallPlatform()
        val rtc = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtc, platform = platform, nativePlus = true, enableScreenSharing = true)
        val attempt = requireNotNull(controller.state.value?.attemptId)
        platform.confirmProjection = {
            assertThat(it).isEqualTo(attempt)
            ready.await()
        }
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val media = requireNotNull(rtc.lastCall?.lastMediaSession)
        platform.startForegroundServiceProjecting.clear()
        repeat(2) { controller.setScreenShareEnabled(MatrixRtcScreenCaptureToken(Intent())) }
        runCurrent()
        assertThat(media.screenShareCalls).isEmpty()
        assertThat(platform.startForegroundServiceProjecting).containsExactly(true)
        ready.complete(true)
        runCurrent()
        assertThat(media.screenShareCalls).containsExactly(true to true)
    }

    @Test
    fun `projection rejection timeout and stop before confirmation release the service and allow retry`() = runTest {
        val platform = FakeElementCallPlatform()
        val rtc = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtc, platform = platform, nativePlus = true, enableScreenSharing = true)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val media = requireNotNull(rtc.lastCall?.lastMediaSession)
        platform.startForegroundServiceProjecting.clear()
        platform.confirmProjection = { false }
        controller.setScreenShareEnabled(MatrixRtcScreenCaptureToken(Intent()))
        runCurrent()
        assertThat(controller.state.value?.screenShareStartFailed).isTrue()
        platform.confirmProjection = { throw SecurityException() }
        controller.setScreenShareEnabled(MatrixRtcScreenCaptureToken(Intent()))
        runCurrent()
        val late = CompletableDeferred<Boolean>()
        platform.confirmProjection = { late.await() }
        controller.setScreenShareEnabled(MatrixRtcScreenCaptureToken(Intent()))
        advanceTimeBy(DefaultElementCallController.PROJECTION_SERVICE_TIMEOUT)
        runCurrent()
        controller.setScreenShareEnabled(MatrixRtcScreenCaptureToken(Intent()))
        runCurrent()
        controller.setScreenShareEnabled(null)
        runCurrent()
        late.complete(true)
        runCurrent()
        assertThat(media.screenShareCalls).doesNotContain(true to true)
        assertThat(platform.startForegroundServiceProjecting).containsExactly(true, false, true, false, true, false, true, false).inOrder()
        platform.confirmProjection = { true }
        controller.setScreenShareEnabled(MatrixRtcScreenCaptureToken(Intent()))
        runCurrent()
        assertThat(media.isScreenSharing.value).isTrue()
        assertThat(controller.state.value?.screenShareStartFailed).isFalse()
    }

    @Test
    fun `an immediate retry waits for the cancelled upgrade before claiming the next grant`() = runTest {
        val first = CompletableDeferred<Boolean>()
        val platform = FakeElementCallPlatform().apply { confirmProjection = { first.await() } }
        val rtc = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtc, platform = platform, nativePlus = true, enableScreenSharing = true)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val media = requireNotNull(rtc.lastCall?.lastMediaSession)
        platform.startForegroundServiceProjecting.clear()
        controller.setScreenShareEnabled(MatrixRtcScreenCaptureToken(Intent()))
        runCurrent()
        platform.confirmProjection = { true }
        controller.setScreenShareEnabled(null)
        controller.setScreenShareEnabled(MatrixRtcScreenCaptureToken(Intent()))
        runCurrent()
        first.complete(true)
        runCurrent()
        assertThat(platform.startForegroundServiceProjecting).containsExactly(true, false, true).inOrder()
        assertThat(media.screenShareCalls).containsExactly(false to false, true to true).inOrder()
        assertThat(controller.state.value?.isScreenSharing).isTrue()
    }

    @Test
    fun `a redial in the same room never inherits an outstanding projection grant`() = runTest {
        val gate = CompletableDeferred<Boolean>()
        val platform = FakeElementCallPlatform().apply { confirmProjection = { gate.await() } }
        val rtc = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtc, platform = platform, nativePlus = true, enableScreenSharing = true)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val first = requireNotNull(controller.state.value)
        val media = requireNotNull(rtc.lastCall?.lastMediaSession)
        controller.setScreenShareEnabled(MatrixRtcScreenCaptureToken(Intent()))
        runCurrent()
        controller.hangUp()
        runCurrent()
        controller.startCall(first.callData)
        runCurrent()
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val second = requireNotNull(controller.state.value)
        assertThat(second.attemptId).isNotEqualTo(first.attemptId)
        gate.complete(true)
        runCurrent()
        assertThat(media.screenShareCalls).isEmpty()
        assertThat(requireNotNull(rtc.lastCall?.lastMediaSession).screenShareCalls).isEmpty()
    }

    @Test
    fun `per-call projection requires both Native Plus and the host opt-in and stops with the service type`() = runTest {
        for ((plus, optIn) in listOf(false to true, true to false, true to true)) {
            val rtc = FakeMatrixRtcClient()
            val platform = FakeElementCallPlatform()
            val controller = createController(rtcClient = rtc, platform = platform, nativePlus = plus, enableScreenSharing = optIn)
            controller.setMicrophonePermissionGranted(true)
            runCurrent()
            val session = requireNotNull(rtc.lastCall?.lastMediaSession)
            platform.startForegroundServiceProjecting.clear()
            assertThat(controller.state.value?.isScreenShareAvailable).isEqualTo(plus && optIn)
            controller.setScreenShareEnabled(MatrixRtcScreenCaptureToken(Intent()))
            runCurrent()
            if (plus && optIn) {
                assertThat(session.isScreenSharing.value).isTrue()
                controller.setScreenShareEnabled(null)
                runCurrent()
                assertThat(session.isScreenSharing.value).isFalse()
                assertThat(platform.startForegroundServiceProjecting).containsExactly(true, false).inOrder()
            } else {
                assertThat(session.screenShareCalls).isEmpty()
                assertThat(platform.startForegroundServiceProjecting).isEmpty()
            }
            controller.hangUp()
            runCurrent()
        }
    }

    /**
     * Screen sharing is opt-in, and the reason is the manifest: a host that has not declared the
     * `mediaProjection` service type would get a `SecurityException` from the very first line of a
     * share. So with the default options nothing is started - not the service upgrade, not the share -
     * and the snapshot says the control is unavailable, which is what keeps the button off the bar.
     */
    @Test
    fun `sharing the screen is refused unless the host enabled it`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val platform = FakeElementCallPlatform()
        val controller = createController(rtcClient = rtcClient, platform = platform)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val call = rtcClient.lastCall?.lastMediaSession!!
        assertThat(controller.state.value?.isScreenShareAvailable).isFalse()
        platform.startForegroundServiceProjecting.clear()

        controller.setScreenShareEnabled(MatrixRtcScreenCaptureToken(Intent()))
        runCurrent()

        assertThat(platform.startForegroundServiceProjecting).isEmpty()
        assertThat(call.screenShareCalls).isEmpty()
        assertThat(controller.state.value?.isScreenSharing).isFalse()
    }

    /** And the type is given back afterwards, so the screen-recording indicator does not linger. */
    @Test
    fun `stopping the share drops the media projection service type`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val platform = FakeElementCallPlatform()
        val controller = createController(rtcClient = rtcClient, platform = platform, isScreenSharingEnabled = true)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val call = rtcClient.lastCall?.lastMediaSession!!
        controller.setScreenShareEnabled(MatrixRtcScreenCaptureToken(Intent()))
        runCurrent()
        platform.startForegroundServiceProjecting.clear()

        controller.setScreenShareEnabled(token = null)
        runCurrent()

        assertThat(call.isScreenSharing.value).isFalse()
        assertThat(platform.startForegroundServiceProjecting).containsExactly(false)
    }

    /**
     * The user can end a share from the system's cast notification, with the app never asked. The
     * state has to follow that, or the button goes on offering to stop a share that has already
     * stopped.
     */
    @Test
    fun `a share ended from outside the app turns the state off`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val platform = FakeElementCallPlatform()
        val controller = createController(rtcClient = rtcClient, platform = platform, isScreenSharingEnabled = true)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val call = rtcClient.lastCall?.lastMediaSession!!
        platform.startForegroundServiceProjecting.clear()
        controller.setScreenShareEnabled(MatrixRtcScreenCaptureToken(Intent()))
        runCurrent()
        controller.setCameraPermissionGranted(true)
        runCurrent()
        assertThat(controller.state.value?.isScreenSharing).isTrue()

        call.stopScreenShareExternally()
        runCurrent()

        assertThat(controller.state.value?.isScreenSharing).isFalse()
        assertThat(platform.startForegroundServiceProjecting).containsExactly(true, true, false).inOrder()
    }

    /**
     * A DM is one other person being called, so their phone rings. Pinned because the alternative is
     * silent in the worst way: a callee who is never told, on the one call shape where being told is
     * the entire point.
     */
    @Test
    fun `starting a call in a DM rings the far end`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient, roomIsDm = true, isAudioCall = false)

        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        // The intent rides along, so the callee is told what they are being invited to.
        assertThat(rtcClient.lastRoom?.lastKind).isEqualTo(MatrixRtcCallKind.Direct(MatrixRtcRing(MatrixRtcCallIntent.VIDEO)))
    }

    /** Answering never rings back (030 R33): a caller who just gave up would otherwise be called. */
    @Test
    fun `answering in a DM joins without a ring`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient, roomIsDm = true, isStartingCall = false)

        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        assertThat(rtcClient.lastRoom?.lastKind).isEqualTo(MatrixRtcCallKind.Direct(ring = null))
    }

    @Test
    fun `the ring lasts the host's lifetime`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient, roomIsDm = true, ringLifetime = 45.seconds)

        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        assertThat((rtcClient.lastRoom?.lastKind as MatrixRtcCallKind.Direct).ring?.lifetimeMs).isEqualTo(45_000uL)
    }

    /**
     * The other half of the rule, and the one with a cost attached: ringing a group room summons
     * everyone in it, so anything that is not a DM only gets a silent notification.
     */
    @Test
    fun `starting a call in a room notifies without ringing`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient, roomIsDm = false, isAudioCall = true)

        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        assertThat(rtcClient.lastRoom?.lastKind).isEqualTo(MatrixRtcCallKind.Group(MatrixRtcGroupNotify(MatrixRtcCallIntent.AUDIO)))
    }

    @Test
    fun `joining a call in a room notifies nobody`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient, roomIsDm = false, isStartingCall = false)

        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        assertThat(rtcClient.lastRoom?.lastKind).isEqualTo(MatrixRtcCallKind.Group(notify = null))
    }

    /** The room's name, direct flag and members reach the snapshot, which is what the bar and the tiles draw. */
    @Test
    fun `the room context is joined onto the call`() = runTest {
        val roomContextProvider = FakeElementCallRoomContextProvider(
            roomContext = ElementCallRoomContext(displayName = "Paulina", isDm = true, members = emptyMap()),
        )
        val controller = createController(roomContextProvider = roomContextProvider)

        assertThat(controller.state.value?.roomName).isEqualTo("Paulina")
        // The host's flag when it opened the call, never the provider's (045 R40).
        assertThat(controller.state.value?.isDm).isFalse()

        roomContextProvider.roomContext.value = ElementCallRoomContext(displayName = "Renamed", isDm = true, members = emptyMap())
        runCurrent()

        assertThat(controller.state.value?.roomName).isEqualTo("Renamed")
    }

    /**
     * A real controller over fakes, with a call already started the way the host would.
     *
     * [runCurrent] is what makes that deterministic: `startCall` hands its work to [backgroundScope],
     * so without draining the scheduler here the first thing a test does could arrive before the
     * call exists and be dropped.
     *
     * [roomIsDm] is what the host says about the room, or null for a host that never answers - which
     * is what the notification timeout is for.
     */
    @Test
    fun `a hand going up plays its sound, coming down plays nothing, and one to one stays silent`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val platform = FakeElementCallPlatform()
        val controller = createController(rtcClient = rtcClient, platform = platform)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val session = rtcClient.lastCall?.lastMediaSession!!
        session.localState.value = MatrixRtcLocalState(tile = aTile(A_LOCAL_MEMBER_ID), isScreenSharing = false)
        session.tiles.value = aRoster(aTile(A_REMOTE_MEMBER_ID), aTile(ANOTHER_REMOTE_MEMBER_ID))
        runCurrent()

        session.emit(MatrixRtcCallEvent.HandRaised(A_REMOTE_MEMBER_ID))
        session.emit(MatrixRtcCallEvent.HandLowered(A_REMOTE_MEMBER_ID))
        runCurrent()
        session.tiles.value = aRoster(aTile(A_REMOTE_MEMBER_ID))
        platform.elapsedRealtimeMs = 10_000
        session.emit(MatrixRtcCallEvent.HandRaised(A_REMOTE_MEMBER_ID))
        runCurrent()

        assertThat(platform.soundEffectRenderers.single().played).containsExactly(CallSoundEffect.RAISE_HAND)
    }

    /** 034 C4: followed from the start of a call, before the join returns. */
    @Test
    fun `signalling health is followed from the start of the call`() = runTest {
        val joinGate = CompletableDeferred<Unit>()
        val rtcClient = FakeMatrixRtcClient(joinGate = joinGate)
        val controller = createController(rtcClient = rtcClient)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        rtcClient.signalling.value = MatrixRtcSignallingHealth.Unreachable(sinceMs = 7)
        runCurrent()
        assertThat(controller.state.value?.signalling).isEqualTo(MatrixRtcSignallingHealth.Unreachable(sinceMs = 7))

        joinGate.complete(Unit)
        rtcClient.signalling.value = MatrixRtcSignallingHealth.Reachable
        runCurrent()
        assertThat(controller.state.value?.signalling).isEqualTo(MatrixRtcSignallingHealth.Reachable)
    }

    @Test
    fun `the host's connectivity report reaches the core`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)

        controller.reportConnectivity(isOnline = false)
        controller.reportConnectivity(isOnline = true)

        assertThat(rtcClient.connectivityReports).containsExactly(false, true).inOrder()
    }

    @Test
    fun `a reaction reaches the core with its name and emoji, and the catalogue is the platform's`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val party = MatrixRtcReactionKind(name = "party", emoji = "🎉")
        val controller = createController(rtcClient = rtcClient, platform = FakeElementCallPlatform(reactionCatalogue = listOf(party)))
        controller.setMicrophonePermissionGranted(true)
        runCurrent()

        controller.sendReaction(controller.reactionCatalogue.single())
        runCurrent()

        assertThat(rtcClient.lastCall!!.sentReactions).containsExactly(party)
    }

    /** 009 R12, R23: inside the cooldown or not landed in time, nothing to tell anyone. */
    @Test
    fun `a refused reaction shows nothing`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val rtcCall = rtcClient.lastCall!!
        rtcCall.sendReactionResult = { Result.failure(IllegalStateException("not sent")) }
        val before = controller.state.value

        controller.reactions.test {
            controller.sendReaction(MatrixRtcReactionKind(name = "party", emoji = "🎉"))
            runCurrent()

            expectNoEvents()
        }
        assertThat(rtcCall.sentReactions).hasSize(1)
        assertThat(controller.state.value).isEqualTo(before)
    }

    @Test
    fun `a reaction before the join goes nowhere`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)

        controller.sendReaction(MatrixRtcReactionKind(name = "party", emoji = "🎉"))
        runCurrent()

        assertThat(rtcClient.lastCall).isNull()
    }

    /** 034 C12: the core shows the hand at once and retries it, so a second tap is the reversal, sent at once. */
    @Test
    fun `a second tap while a raise is out lowers the hand, and the raise resolves quietly`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val rtcCall = rtcClient.lastCall!!
        rtcCall.lastMediaSession!!.localState.value = MatrixRtcLocalState(tile = aTile(A_LOCAL_MEMBER_ID), isScreenSharing = false)
        val homeserver = CompletableDeferred<Result<Unit>>()
        rtcCall.raiseHandResult = { homeserver.await() }

        controller.setHandRaised(true)
        runCurrent()
        controller.setHandRaised(false)
        runCurrent()

        assertThat(rtcCall.raiseHandCount).isEqualTo(1)
        assertThat(rtcCall.lowerHandCount).isEqualTo(1)

        // Superseded by the lower, as the core resolves it.
        homeserver.complete(Result.success(Unit))
        runCurrent()

        assertThat(controller.state.value?.handRequestFailure).isNull()
    }

    @Test
    fun `a refused request is reported until the user has seen it`() = runTest {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val rtcCall = rtcClient.lastCall!!
        rtcCall.lastMediaSession!!.localState.value = MatrixRtcLocalState(tile = aTile(A_LOCAL_MEMBER_ID, handPosition = 1), isScreenSharing = false)
        rtcCall.lowerHandResult = { Result.failure(IllegalStateException("refused")) }

        controller.setHandRaised(false)
        runCurrent()

        assertThat(controller.state.value?.handRequestFailure).isEqualTo(ElementCallHandRequestFailure.LOWER)

        controller.clearHandRequestFailure()
        runCurrent()

        assertThat(controller.state.value?.handRequestFailure).isNull()
    }

    @Test
    fun `no call joined yet sends nothing`() = runTest {
        val controller = createController(rtcClient = FakeMatrixRtcClient())

        controller.setHandRaised(true)
        runCurrent()

        assertThat(controller.state.value?.handRequestFailure).isNull()
    }

    private suspend fun TestScope.aCallWithReactions(
        platform: FakeElementCallPlatform = FakeElementCallPlatform(),
        preferencesStore: FakeElementCallPreferencesStore = FakeElementCallPreferencesStore(),
    ): Triple<DefaultElementCallController, FakeMatrixRtcMediaSession, FakeElementCallPlatform> {
        val rtcClient = FakeMatrixRtcClient()
        val controller = createController(rtcClient = rtcClient, platform = platform, preferencesStore = preferencesStore)
        controller.setMicrophonePermissionGranted(true)
        runCurrent()
        val session = rtcClient.lastCall?.lastMediaSession!!
        session.localState.value = MatrixRtcLocalState(tile = aTile(session.localMemberId, userId = A_USER_ID), isScreenSharing = false)
        session.tiles.value = aRoster(aTile(A_REMOTE_MEMBER_ID, userId = A_REACTING_USER_ID))
        runCurrent()
        return Triple(controller, session, platform)
    }

    @Test
    fun `a reaction appears after its spread, with its sound`() = runTest {
        val (controller, session, platform) = aCallWithReactions(platform = FakeElementCallPlatform(reactionSpread = 300.milliseconds))
        controller.reactions.test {
            session.emit(MatrixRtcCallEvent.Reaction(A_REMOTE_MEMBER_ID, emoji = "👍", name = "thumbsup", sound = "generic"))
            runCurrent()
            advanceTimeBy(299.milliseconds)
            expectNoEvents()
            assertThat(platform.soundEffectRenderers.single().reactions).isEmpty()

            advanceTimeBy(1.milliseconds)
            val reaction = awaitItem()
            assertThat(reaction.memberId).isEqualTo(A_REMOTE_MEMBER_ID)
            assertThat(reaction.userId).isEqualTo(A_REACTING_USER_ID)
            assertThat(reaction.emoji).isEqualTo("👍")
            assertThat(reaction.spread).isEqualTo(300.milliseconds)
            assertThat(platform.soundEffectRenderers.single().reactions).containsExactly("generic")
        }
    }

    @Test
    fun `the spread never exceeds half a second`() = runTest {
        val (controller, session, _) = aCallWithReactions(platform = FakeElementCallPlatform(reactionSpread = 2.seconds))
        controller.reactions.test {
            session.emit(MatrixRtcCallEvent.Reaction(A_REMOTE_MEMBER_ID, emoji = "🎉", name = "party", sound = "party"))
            runCurrent()
            advanceTimeBy(501.milliseconds)
            assertThat(awaitItem().spread).isEqualTo(500.milliseconds)
        }
    }

    @Test
    fun `sounds off shows without a sound, hidden shows and plays nothing, and each applies from the next reaction`() = runTest {
        val (controller, session, platform) = aCallWithReactions(platform = FakeElementCallPlatform(reactionSpread = 100.milliseconds))
        val renderer = platform.soundEffectRenderers.single()
        controller.reactions.test {
            session.emit(MatrixRtcCallEvent.Reaction(A_REMOTE_MEMBER_ID, emoji = "🎉", name = "party", sound = "party"))
            runCurrent()
            // Changed while the first is still waiting out its spread: it keeps the preference it arrived under (037 R15).
            controller.setPlaysReactionSounds(false)
            advanceTimeBy(101.milliseconds)
            awaitItem()
            assertThat(renderer.reactions).containsExactly("party")

            session.emit(MatrixRtcCallEvent.Reaction(A_REMOTE_MEMBER_ID, emoji = "👏", name = "clapping", sound = "clap"))
            advanceTimeBy(101.milliseconds)
            awaitItem()
            assertThat(renderer.reactions).containsExactly("party")

            // Hidden plays nothing, whatever the sound switch holds (043 R7).
            controller.setPlaysReactionSounds(true)
            controller.setShowsReactions(false)
            session.emit(MatrixRtcCallEvent.Reaction(A_REMOTE_MEMBER_ID, emoji = "👏", name = "clapping", sound = "clap"))
            advanceTimeBy(1.seconds)
            expectNoEvents()
            assertThat(renderer.reactions).containsExactly("party")
        }
    }

    @Test
    fun `a reaction with no voice free still appears`() = runTest {
        val (controller, session, platform) = aCallWithReactions()
        platform.soundEffectRenderers.single().isReactionVoiceFree = false
        controller.reactions.test {
            session.emit(MatrixRtcCallEvent.Reaction(A_REMOTE_MEMBER_ID, emoji = "🎉", name = "party", sound = "party"))
            runCurrent()
            assertThat(awaitItem().emoji).isEqualTo("🎉")
        }
    }

    @Test
    fun `our own reaction carries our user id, and one from a member off the roster is dropped`() = runTest {
        val (controller, session, _) = aCallWithReactions()
        controller.reactions.test {
            session.emit(MatrixRtcCallEvent.Reaction(session.localMemberId, emoji = "🎉", name = "party", sound = "party"))
            session.emit(MatrixRtcCallEvent.Reaction("aStranger", emoji = "🎉", name = "party", sound = "party"))
            runCurrent()
            assertThat(awaitItem().userId).isEqualTo(A_USER_ID)
            expectNoEvents()
        }
    }

    @Test
    fun `a reaction nobody collected is not replayed`() = runTest {
        val (controller, session, _) = aCallWithReactions()
        session.emit(MatrixRtcCallEvent.Reaction(A_REMOTE_MEMBER_ID, emoji = "🎉", name = "party", sound = "party"))
        runCurrent()
        controller.reactions.test {
            runCurrent()
            expectNoEvents()
        }
    }

    @Test
    fun `the preferences come from the store and go back to it`() = runTest {
        val store = FakeElementCallPreferencesStore(
            showsReactions = true,
            playsReactionSounds = false,
            soundEffectsVolume = 0.2f,
            membershipFormat = MatrixRtcMembershipFormat.MSC,
            videoCodec = MatrixRtcVideoCodec.VP9,
            allowsLivekitGetToken = true,
        )
        val (controller, _, platform) = aCallWithReactions(preferencesStore = store)
        assertThat(controller.preferences.value).isEqualTo(
            ElementCallPreferences(
                showsReactions = true,
                playsReactionSounds = false,
                soundEffectsVolume = 0.2f,
                membershipFormat = MatrixRtcMembershipFormat.MSC,
                videoCodec = MatrixRtcVideoCodec.VP9,
                allowsLivekitGetToken = true,
            )
        )
        assertThat(platform.soundEffectRenderers.single().volume).isEqualTo(0.2f)

        controller.setShowsReactions(false)
        controller.setPlaysReactionSounds(true)
        controller.setSoundEffectsVolume(1.5f)
        controller.setMembershipFormat(MatrixRtcMembershipFormat.ROOM_STATE)
        controller.setVideoCodec(MatrixRtcVideoCodec.H264)
        controller.setAllowsLivekitGetToken(false)

        assertThat(store.showsReactions).isFalse()
        assertThat(store.playsReactionSounds).isTrue()
        assertThat(store.soundEffectsVolume).isEqualTo(1f)
        assertThat(store.membershipFormat).isEqualTo(MatrixRtcMembershipFormat.ROOM_STATE)
        assertThat(store.videoCodec).isEqualTo(MatrixRtcVideoCodec.H264)
        assertThat(store.allowsLivekitGetToken).isFalse()
        assertThat(controller.preferences.value).isEqualTo(
            ElementCallPreferences(
                showsReactions = false,
                playsReactionSounds = true,
                soundEffectsVolume = 1f,
                membershipFormat = MatrixRtcMembershipFormat.ROOM_STATE,
                videoCodec = MatrixRtcVideoCodec.H264,
                allowsLivekitGetToken = false,
            )
        )
        // Applied to the running call's sounds at once, those playing included (037 R22).
        assertThat(platform.soundEffectRenderers.single().volume).isEqualTo(1f)
    }

    @Test
    fun `letting go of the slider plays the generic sound once`() = runTest {
        val (controller, _, platform) = aCallWithReactions()
        controller.playSoundEffectsVolumeSample()
        assertThat(platform.soundEffectRenderers.single().reactions).containsExactly("generic")
    }

    @Test
    fun `tile stats are only for developers`() = runTest {
        val developer = createController(isDeveloperModeEnabled = true)
        val user = createController(isDeveloperModeEnabled = false)

        developer.toggleTileStats()
        user.toggleTileStats()

        assertThat(developer.state.value?.isTileStatsVisible).isTrue()
        assertThat(user.state.value?.isTileStatsVisible).isFalse()
    }

    private fun TestScope.createController(
        rtcClient: FakeMatrixRtcClient = FakeMatrixRtcClient(),
        audioDeviceController: FakeCallAudioDeviceController = FakeCallAudioDeviceController(),
        membershipFormat: MatrixRtcMembershipFormat = MatrixRtcMembershipFormat.MSC,
        platform: FakeElementCallPlatform = FakeElementCallPlatform(),
        audioFocus: FakeAudioFocus = FakeAudioFocus(requestAudioFocusResult = {}, releaseAudioFocusResult = {}),
        lifecycleListener: FakeElementCallLifecycleListener = FakeElementCallLifecycleListener(),
        /** Null joins without choosing, and the members' intent applies. */
        isAudioCall: Boolean? = true,
        isStartingCall: Boolean = true,
        ringLifetime: Duration? = null,
        roomIsDm: Boolean? = false,
        nativePlus: Boolean = false,
        startVideoMuted: Boolean = false,
        enableScreenSharing: Boolean = false,
        roomContextProvider: FakeElementCallRoomContextProvider = FakeElementCallRoomContextProvider(
            roomContext = roomIsDm?.let { ElementCallRoomContext(displayName = "A room", isDm = it, members = emptyMap()) },
        ),
        isScreenSharingEnabled: Boolean = false,
        participantCapForJoinLeaveSounds: Int = ElementCallOptions.DEFAULT_PARTICIPANT_CAP_FOR_JOIN_LEAVE_SOUNDS,
        isSfuFallbackEnabled: Boolean = false,
        isDeveloperModeEnabled: Boolean = true,
        preferencesStore: FakeElementCallPreferencesStore = FakeElementCallPreferencesStore(membershipFormat = membershipFormat),
    ): DefaultElementCallController {
        val controller = DefaultElementCallController(
            scope = backgroundScope,
            platform = platform,
            rtcClient = rtcClient,
            audioDeviceController = audioDeviceController,
            audioFocus = audioFocus,
            lifecycleListener = lifecycleListener,
            roomContextProvider = roomContextProvider,
            options = ElementCallOptions(
                isScreenSharingEnabled = isScreenSharingEnabled,
                participantCapForJoinLeaveSounds = participantCapForJoinLeaveSounds,
                ringLifetime = ringLifetime,
                isSfuFallbackEnabled = isSfuFallbackEnabled,
                isDeveloperModeEnabled = isDeveloperModeEnabled,
            ),
            preferencesStore = preferencesStore,
            analytics = NoOpElementCallAnalytics,
            ownUserId = A_USER_ID,
        )
        controller.startCall(
            ElementCallData(
                roomId = A_ROOM_ID,
                intent = isAudioCall?.let { if (it) MatrixRtcCallIntent.AUDIO else MatrixRtcCallIntent.VIDEO },
                isStartingCall = isStartingCall,
                isDm = roomIsDm == true,
                isNativePlusEnabled = nativePlus,
                startVideoMuted = startVideoMuted,
                enableScreenSharing = enableScreenSharing,
                skipsLobby = true,
            )
        )
        runCurrent()
        return controller
    }
}
