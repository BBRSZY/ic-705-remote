package com.ic705.protocol.civ

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class BcdFrequencyTest {

    @Test
    fun `level encodes four digit big endian bcd`() {
        assertEquals(listOf(0x02, 0x55), Bcd.encodeLevel(255).map { it.toInt() and 0xFF })
        assertEquals(listOf(0x01, 0x00), Bcd.encodeLevel(100).map { it.toInt() and 0xFF })
        assertEquals(listOf(0x00, 0x00), Bcd.encodeLevel(0).map { it.toInt() and 0xFF })
        assertEquals(listOf(0x00, 0x07), Bcd.encodeLevel(7).map { it.toInt() and 0xFF })
    }

    @Test
    fun `level decode rejects invalid nibbles`() {
        assertEquals(255, Bcd.decodeLevel(byteArrayOf(0x02, 0x55)))
        assertNull(Bcd.decodeLevel(byteArrayOf(0x0A, 0x00)))
        assertNull(Bcd.decodeLevel(byteArrayOf(0x02)))
    }

    @Test
    fun `level encode rejects out of range`() {
        assertFailsWith<IllegalArgumentException> { Bcd.encodeLevel(256) }
        assertFailsWith<IllegalArgumentException> { Bcd.encodeByte(100) }
    }

    @Test
    fun `frequency is little endian bcd`() {
        val bytes = Frequency.encode(14_074_000)
        assertEquals(listOf(0x00, 0x40, 0x07, 0x14, 0x00), bytes.map { it.toInt() and 0xFF })
        assertEquals(14_074_000, Frequency.decode(bytes))
    }

    @Test
    fun `frequency round trips a 1 hz value`() {
        assertEquals(1L, Frequency.decode(Frequency.encode(1)))
        assertEquals(99_999_999L, Frequency.decode(Frequency.encode(99_999_999)))
    }

    @Test
    fun `frequency decode rejects bad bcd`() {
        assertNull(Frequency.decode(byteArrayOf(0x00, 0x4F, 0x07, 0x14, 0x00)))
        assertNull(Frequency.decode(byteArrayOf(0x00, 0x40)))
    }

    @Test
    fun `signed frequency treats top nibble f as negative`() {
        val positive = Frequency.encode(1_000_000)
        assertEquals(1_000_000L, Frequency.decodeSigned(positive))

        val negative = positive.copyOf()
        negative[4] = ((negative[4].toInt() and 0x0F) or 0xF0).toByte()
        assertEquals(-1_000_000L, Frequency.decodeSigned(negative))
    }

    @Test
    fun `frequency encode refuses overflow`() {
        assertFailsWith<IllegalArgumentException> { Frequency.encode(100_000_000_000) }
        assertFailsWith<IllegalArgumentException> { Frequency.encode(-1) }
    }
}
