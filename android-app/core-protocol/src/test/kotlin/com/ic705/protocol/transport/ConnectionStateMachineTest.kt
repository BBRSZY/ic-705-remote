package com.ic705.protocol.transport

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ConnectionStateMachineTest {

    @Test
    fun `normal connect path reaches ready`() {
        val sm = ConnectionStateMachine()
        assertEquals(LinkState.DISCONNECTED, sm.state)
        sm.onConnectRequested()
        assertEquals(LinkState.DISCOVERING, sm.state)
        sm.onPeerFound()
        assertEquals(LinkState.AUTHENTICATING, sm.state)
        sm.onReady()
        assertEquals(LinkState.READY, sm.state)
        assertTrue(sm.isReady)
        assertEquals(0, sm.consecutiveFailures)
    }

    @Test
    fun `link lost goes to reconnecting then retry`() {
        val sm = readyMachine()
        sm.onLinkLost()
        assertEquals(LinkState.RECONNECTING, sm.state)
        sm.onRetry()
        assertEquals(LinkState.DISCOVERING, sm.state)
    }

    @Test
    fun `fatal failure stops at failed and can be retried manually`() {
        val sm = ConnectionStateMachine()
        sm.onConnectRequested()
        sm.onAttemptFailed("密码错误", fatal = true)
        assertEquals(LinkState.FAILED, sm.state)
        assertEquals("密码错误", sm.lastFailure)
        sm.onRetry()
        assertEquals(LinkState.DISCOVERING, sm.state)
    }

    @Test
    fun `backoff doubles up to ten seconds`() {
        val sm = ConnectionStateMachine()
        sm.onConnectRequested()
        assertEquals(1_000, sm.nextRetryDelayMs())
        sm.onAttemptFailed("timeout")
        assertEquals(1_000, sm.nextRetryDelayMs())
        sm.onAttemptFailed("timeout")
        assertEquals(2_000, sm.nextRetryDelayMs())
        sm.onAttemptFailed("timeout")
        assertEquals(4_000, sm.nextRetryDelayMs())
        sm.onAttemptFailed("timeout")
        assertEquals(8_000, sm.nextRetryDelayMs())
        sm.onAttemptFailed("timeout")
        assertEquals(10_000, sm.nextRetryDelayMs())
        sm.onAttemptFailed("timeout")
        assertEquals(10_000, sm.nextRetryDelayMs())
    }

    @Test
    fun `illegal transition is rejected loudly`() {
        val sm = ConnectionStateMachine()
        assertFailsWith<IllegalStateException> { sm.onReady() }
        assertFailsWith<IllegalStateException> { sm.onPeerFound() }
    }

    @Test
    fun `disconnect from any state returns to disconnected`() {
        val sm = readyMachine()
        sm.onDisconnected()
        assertEquals(LinkState.DISCONNECTED, sm.state)
        assertEquals(0, sm.consecutiveFailures)
    }

    private fun readyMachine(): ConnectionStateMachine {
        val sm = ConnectionStateMachine()
        sm.onConnectRequested()
        sm.onPeerFound()
        sm.onReady()
        return sm
    }
}
