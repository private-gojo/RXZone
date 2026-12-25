package dev.rxzone.one.ui.mobile.main

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ConnectionStateTransitionTest {
    @Test
    fun startRequestMovesDisconnectedToConnecting() {
        assertEquals(
            MainStatus.Connecting,
            transitionConnectionStatus(MainStatus.Disconnected, ConnectionTransitionEvent.START_REQUESTED)
        )
    }

    @Test
    fun repeatedStartRequestDoesNotChangeConnectingState() {
        assertEquals(
            MainStatus.Connecting,
            transitionConnectionStatus(MainStatus.Connecting, ConnectionTransitionEvent.START_REQUESTED)
        )
    }

    @Test
    fun stopRequestMovesConnectedToDisconnecting() {
        assertEquals(
            MainStatus.Disconnecting,
            transitionConnectionStatus(MainStatus.Connected, ConnectionTransitionEvent.STOP_REQUESTED)
        )
    }

    @Test
    fun stopRequestDuringTestMovesToDisconnecting() {
        assertEquals(
            MainStatus.Disconnecting,
            transitionConnectionStatus(
                MainStatus.TestProgress("2/5"),
                ConnectionTransitionEvent.STOP_REQUESTED
            )
        )
    }

    @Test
    fun repeatedStopRequestDoesNotChangeDisconnectingState() {
        assertEquals(
            MainStatus.Disconnecting,
            transitionConnectionStatus(MainStatus.Disconnecting, ConnectionTransitionEvent.STOP_REQUESTED)
        )
    }

    @Test
    fun serviceMessagesAreAuthoritativeFinalStates() {
        assertEquals(
            MainStatus.Connected,
            transitionConnectionStatus(MainStatus.Connecting, ConnectionTransitionEvent.SERVICE_RUNNING)
        )
        assertEquals(
            MainStatus.Disconnected,
            transitionConnectionStatus(MainStatus.Disconnecting, ConnectionTransitionEvent.SERVICE_NOT_RUNNING)
        )
    }

    @Test
    fun earlyStartDenialReturnsToDisconnected() {
        assertEquals(
            MainStatus.Disconnected,
            transitionConnectionStatus(MainStatus.Connecting, ConnectionTransitionEvent.SERVICE_NOT_RUNNING)
        )
    }
}
