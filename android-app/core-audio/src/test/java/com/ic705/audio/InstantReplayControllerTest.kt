package com.ic705.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InstantReplayControllerTest {

    @Test
    fun `ptt interrupts active replay immediately and blocks new replay until released`() {
        var interruptCount = 0
        val controller = InstantReplayController(
            onInterruptPlayback = { interruptCount++ }
        )

        val token = controller.tryBeginReplay(48_000)
        assertNotNull(token)
        assertEquals(ReplayState.PLAYING, controller.state.value)
        assertTrue(controller.isPlaying(token))

        // PTT 按下必须绝对优先打断回放
        controller.onPttPressed()
        assertEquals(1, interruptCount)
        assertEquals(ReplayState.ABORTED_BY_PTT, controller.state.value)
        assertFalse(controller.isPlaying(token))

        // PTT 期间禁止启动回放
        assertNull(controller.tryBeginReplay(48_000))
        assertEquals(ReplayState.ABORTED_BY_PTT, controller.state.value)

        // PTT 松开后恢复 IDLE 并允许重新回放
        controller.onPttReleased()
        assertEquals(ReplayState.IDLE, controller.state.value)

        val nextToken = controller.tryBeginReplay(24_000)
        assertNotNull(nextToken)
        assertEquals(ReplayState.PLAYING, controller.state.value)
        controller.finishReplay(nextToken)
        assertEquals(ReplayState.IDLE, controller.state.value)
        assertEquals(2, interruptCount)
    }
}
