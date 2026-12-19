package com.ic705.protocol.civ

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CivReassemblerTest {

    private fun bytes(vararg v: Int) = v.map { it.toByte() }.toByteArray()

    @Test
    fun `parses one frame from a stream`() {
        val r = CivReassembler()
        val frames = r.feed(bytes(0xFE, 0xFE, 0xA4, 0xE0, 0x03, 0xFD))
        assertEquals(1, frames.size)
        assertEquals(CivFrame(0xA4, 0xE0, 0x03), frames[0])
    }

    @Test
    fun `byte by byte feeding works`() {
        val r = CivReassembler()
        val packet = bytes(0xFE, 0xFE, 0xE0, 0xA4, 0xFB, 0xFD)
        val frames = ArrayList<CivFrame>()
        for (b in packet) frames.addAll(r.feed(byteArrayOf(b)))
        assertEquals(1, frames.size)
        assertEquals(0xFB, frames[0].command)
    }

    @Test
    fun `parses two frames in one chunk`() {
        val r = CivReassembler()
        val frames = r.feed(
            bytes(
                0xFE, 0xFE, 0xA4, 0xE0, 0x03, 0xFD,
                0xFE, 0xFE, 0xA4, 0xE0, 0x04, 0xFD
            )
        )
        assertEquals(listOf(0x03, 0x04), frames.map { it.command })
    }

    @Test
    fun `single preamble is not a frame start`() {
        val r = CivReassembler()
        // 单个 FE 后跟垃圾：必须不同步，直到出现真正的 FE FE
        val frames = r.feed(bytes(0xFE, 0x11, 0x22, 0x00, 0xFE, 0xFE, 0xA4, 0xE0, 0x03, 0xFD))
        assertEquals(1, frames.size)
        assertEquals(0x03, frames[0].command)
    }

    @Test
    fun `accepts fc as terminator too`() {
        val r = CivReassembler()
        val frames = r.feed(bytes(0xFE, 0xFE, 0xA4, 0xE0, 0xFB, 0xFC))
        assertEquals(1, frames.size)
        assertEquals(0xFB, frames[0].command)
    }

    @Test
    fun `subcommand command splits sub and data`() {
        val frame = CivReassembler.parse(
            bytes(0xFE, 0xFE, 0xA4, 0xE0, 0x14, 0x0A, 0x01, 0x00, 0xFD)
        )
        assertEquals(0x14, frame!!.command)
        assertEquals(0x0A, frame.subCommand)
        assertEquals(2, frame.data.size)
    }

    @Test
    fun `command without subcommand keeps first data byte`() {
        val frame = CivReassembler.parse(
            bytes(0xFE, 0xFE, 0xA4, 0xE0, 0x05, 0x00, 0x40, 0x07, 0x14, 0x00, 0xFD)
        )
        assertEquals(0x05, frame!!.command)
        assertNull(frame.subCommand)
        assertEquals(5, frame.data.size)
    }

    @Test
    fun `oversized frame is discarded and parser resyncs`() {
        val r = CivReassembler(maxFrameBytes = 32)
        val longGarbage = ByteArray(64) { 0x41 }
        r.feed(byteArrayOf(0xFE.toByte(), 0xFE.toByte()) + longGarbage)
        assertEquals(1, r.discardedFragments)
        val frames = r.feed(bytes(0xFE, 0xFE, 0xA4, 0xE0, 0x03, 0xFD))
        assertEquals(1, frames.size)
    }

    @Test
    fun `reset drops partial frame`() {
        val r = CivReassembler()
        r.feed(bytes(0xFE, 0xFE, 0xA4, 0xE0, 0x03))
        r.reset()
        val frames = r.feed(bytes(0xFE, 0xFE, 0xA4, 0xE0, 0x04, 0xFD))
        assertEquals(1, frames.size)
        assertEquals(0x04, frames[0].command)
    }

    @Test
    fun `rejects truncated frame`() {
        assertNull(CivReassembler.parse(bytes(0xFE, 0xFE, 0xA4, 0xE0, 0xFD)))
        assertNull(CivReassembler.parse(bytes(0x00, 0xFE, 0xA4, 0xE0, 0x03, 0xFD)))
    }
}
