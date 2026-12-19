package com.ic705.protocol.favorites

import com.ic705.protocol.civ.DtcsPolarity
import com.ic705.protocol.civ.DuplexMode
import com.ic705.protocol.civ.FilterSlot
import com.ic705.protocol.civ.Mode
import com.ic705.protocol.civ.ToneMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FavoriteChannelJsonTest {

    @Test
    fun `round-trip preserves all fields including repeater and special characters`() {
        val list = listOf(
            FavoriteChannel(
                id = "fav-1",
                name = "BJ \"438.500\"\\Repeater\nLine2",
                frequencyHz = 438_500_000L,
                mode = Mode.FM,
                filter = FilterSlot.FIL1,
                dataMode = false,
                duplex = DuplexMode.DUP_MINUS,
                repeaterOffsetHz = 5_000_000L,
                toneMode = ToneMode.TSQL,
                toneTenthsHz = 885,
                scanEnabled = true
            ),
            FavoriteChannel(
                id = "fav-2",
                name = "FT8 14.074",
                frequencyHz = 14_074_000L,
                mode = Mode.USB,
                filter = FilterSlot.FIL2,
                dataMode = true,
                duplex = DuplexMode.SIMPLEX,
                toneMode = ToneMode.DTCS,
                dtcsCode = 23,
                dtcsPolarity = DtcsPolarity.NORMAL_REVERSE,
                scanEnabled = false
            )
        )

        val json = FavoriteChannelJson.encodeList(list)
        val decoded = FavoriteChannelJson.decodeList(json)
        assertEquals(list, decoded)
    }

    @Test
    fun `single encode and decode handles empty or malformed json safely`() {
        val ch = FavoriteChannel(
            id = "cw-7023",
            name = "7023 CW",
            frequencyHz = 7_023_000L,
            mode = Mode.CW
        )
        assertEquals(ch, FavoriteChannelJson.decode(FavoriteChannelJson.encode(ch)))
        assertNull(FavoriteChannelJson.decode("{broken"))
        assertNull(FavoriteChannelJson.decode("""{"id":"1","name":"x"}"""))
        assertTrue(FavoriteChannelJson.decodeList("").isEmpty())
        assertTrue(FavoriteChannelJson.decodeList("[]").isEmpty())
        assertTrue(FavoriteChannelJson.decodeList("not-json").isEmpty())
    }
}
