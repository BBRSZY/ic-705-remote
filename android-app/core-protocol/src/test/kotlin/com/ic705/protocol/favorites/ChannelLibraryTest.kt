package com.ic705.protocol.favorites

import com.ic705.protocol.civ.DtcsPolarity
import com.ic705.protocol.civ.DuplexMode
import com.ic705.protocol.civ.FilterSlot
import com.ic705.protocol.civ.Mode
import com.ic705.protocol.civ.ToneMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChannelLibraryTest {

    @Test
    fun groupCrudAndOrderingWorkCleanly() {
        var lib = ChannelLibrary()
            .addGroup("g-uv", "北京U/V中继")
            .addGroup("g-hf", "短波守听")

        assertEquals(listOf("default", "g-uv", "g-hf"), lib.groups.map { it.id })

        lib = lib.moveGroupUp("g-hf")
        assertEquals(listOf("default", "g-hf", "g-uv"), lib.groups.map { it.id })

        lib = lib.moveGroupDown("default")
        assertEquals(listOf("g-hf", "default", "g-uv"), lib.groups.map { it.id })

        lib = lib.renameGroup("g-uv", "北京城区中继")
        assertEquals("北京城区中继", lib.findGroup("g-uv")?.name)

        // Add channel to g-uv, then delete g-uv moving channels to fallback (default)
        val ch = FavoriteChannel("c1", "香山中继", 439_460_000L, Mode.FM, groupId = "g-uv")
        lib = lib.upsertChannel(ch).selectActiveGroup("g-uv")
        lib = lib.deleteGroup("g-uv", moveChannelsToFallback = true)
        assertNull(lib.findGroup("g-uv"))
        assertEquals("default", lib.findChannel("c1")?.groupId)
        assertEquals("default", lib.activeGroupId)

        // Delete remaining non-default group with cascade delete
        val ch2 = FavoriteChannel("c2", "7023 CW", 7_023_000L, Mode.CW, groupId = "g-hf")
        lib = lib.upsertChannel(ch2).deleteGroup("g-hf", moveChannelsToFallback = false)
        assertNull(lib.findChannel("c2"))

        // Cannot delete last remaining group
        val unchanged = lib.deleteGroup("default")
        assertEquals(1, unchanged.groups.size)
    }

    @Test
    fun channelOrderingWithinGroupPreservesOtherGroupsAndStepsCircularly() {
        var lib = ChannelLibrary()
            .addGroup("g1", "一组")
            .addGroup("g2", "二组")
            .upsertChannel(FavoriteChannel("a1", "A1", 145_100_000L, Mode.FM, groupId = "g1"))
            .upsertChannel(FavoriteChannel("b1", "B1", 438_500_000L, Mode.FM, groupId = "g2"))
            .upsertChannel(FavoriteChannel("a2", "A2", 145_200_000L, Mode.FM, groupId = "g1"))
            .upsertChannel(FavoriteChannel("a3", "A3", 145_300_000L, Mode.FM, groupId = "g1", scanEnabled = false))

        lib = lib.moveChannelUpInGroup("a3")
        assertEquals(listOf("a1", "a3", "a2"), lib.channelsInGroup("g1").map { it.id })
        assertEquals(listOf("b1"), lib.channelsInGroup("g2").map { it.id })

        lib = lib.moveChannelDownInGroup("a1")
        assertEquals(listOf("a3", "a1", "a2"), lib.channelsInGroup("g1").map { it.id })

        assertEquals("a1", lib.stepChannelInGroup("g1", "a3", +1)?.id)
        assertEquals("a2", lib.stepChannelInGroup("g1", "a3", -1)?.id)
        assertEquals("a3", lib.stepChannelInGroup("g1", "a2", +1)?.id)

        // Scan target filtering
        assertEquals(listOf("a1", "a2"), lib.scanTargets(ChannelScanScope.CURRENT_GROUP, "g1").map { it.id })
        assertEquals(listOf("a1", "a2", "b1"), lib.scanTargets(ChannelScanScope.ALL_CHANNELS).map { it.id })
    }

    @Test
    fun jsonRoundTripPreservesUtf8AndMigratesLegacyArray() {
        val original = ChannelLibrary(
            groups = listOf(
                ChannelGroup("default", "默认分组"),
                ChannelGroup("rpt", "北京\"中继\"组")
            ),
            channels = listOf(
                FavoriteChannel(
                    id = "ch-1",
                    name = "百望山 439.460 中继",
                    frequencyHz = 439_460_000L,
                    mode = Mode.FM,
                    filter = FilterSlot.FIL1,
                    duplex = DuplexMode.DUP_MINUS,
                    repeaterOffsetHz = 5_000_000L,
                    toneMode = ToneMode.TSQL,
                    toneTenthsHz = 885,
                    scanEnabled = true,
                    groupId = "rpt"
                ),
                FavoriteChannel(
                    id = "ch-2",
                    name = "数字亚音测试",
                    frequencyHz = 145_650_000L,
                    mode = Mode.FM,
                    duplex = DuplexMode.DUP_PLUS,
                    repeaterOffsetHz = 600_000L,
                    toneMode = ToneMode.DTCS,
                    dtcsCode = 23,
                    dtcsPolarity = DtcsPolarity.REVERSE_NORMAL,
                    scanEnabled = false,
                    groupId = "default"
                )
            ),
            activeGroupId = "rpt"
        )

        val encoded = ChannelLibraryJson.encode(original)
        val decoded = ChannelLibraryJson.decode(encoded)
        assertEquals(original, decoded)

        // Legacy pure array JSON auto-migrates into default group
        val legacyJson = FavoriteChannelJson.encodeList(
            listOf(FavoriteChannel("legacy-1", "老收藏", 145_000_000L, Mode.FM))
        )
        val migrated = ChannelLibraryJson.decode(legacyJson)
        assertEquals(ChannelLibrary.CURRENT_SCHEMA_VERSION, migrated.schemaVersion)
        assertEquals(listOf(ChannelGroup.DEFAULT), migrated.groups)
        assertEquals(ChannelGroup.DEFAULT_GROUP_ID, migrated.channels.single().groupId)
        assertEquals("老收藏", migrated.channels.single().name)

        // Malformed JSON safely falls back
        val fallback = ChannelLibraryJson.decode("{broken")
        assertEquals(listOf(ChannelGroup.DEFAULT), fallback.groups)
        assertTrue(fallback.channels.isEmpty())
    }

    @Test
    fun repeaterDuplexMathConvertsBidirectionallyAndValidatesBounds() {
        assertEquals(439_460_000L, RepeaterDuplexMath.txFrequencyFromDuplex(439_460_000L, DuplexMode.SIMPLEX, 5_000_000L))
        assertEquals(434_460_000L, RepeaterDuplexMath.txFrequencyFromDuplex(439_460_000L, DuplexMode.DUP_MINUS, 5_000_000L))
        assertEquals(145_600_000L, RepeaterDuplexMath.txFrequencyFromDuplex(145_000_000L, DuplexMode.DUP_PLUS, 600_000L))

        assertEquals(DuplexMode.SIMPLEX to 0L, RepeaterDuplexMath.duplexFromTxFrequency(438_500_000L, 438_500_000L))
        assertEquals(DuplexMode.DUP_MINUS to 5_000_000L, RepeaterDuplexMath.duplexFromTxFrequency(439_460_000L, 434_460_000L))
        assertEquals(DuplexMode.DUP_PLUS to 600_000L, RepeaterDuplexMath.duplexFromTxFrequency(145_000_000L, 145_600_000L))

        assertTrue(RepeaterDuplexMath.isValidFrequencyHz(145_000_000L))
        assertFalse(RepeaterDuplexMath.isValidFrequencyHz(1_000L))
        assertTrue(RepeaterDuplexMath.isValidOffsetHz(5_000_000L))
        assertFalse(RepeaterDuplexMath.isValidOffsetHz(60_000_000L))
    }

    @Test
    fun decodeStrictRejectsInvalidAndEmptyJson() {
        assertNull(ChannelLibraryJson.decodeStrict(""))
        assertNull(ChannelLibraryJson.decodeStrict("   "))
        assertNull(ChannelLibraryJson.decodeStrict("{broken"))
        assertNull(ChannelLibraryJson.decodeStrict("{}"))
        assertNull(ChannelLibraryJson.decodeStrict("{\"groups\":\"not-a-list\"}"))
        assertNull(ChannelLibraryJson.decodeStrict("123"))

        // Valid empty v2 and legacy empty array succeed
        val emptyV2 = ChannelLibraryJson.decodeStrict("{\"schemaVersion\":2,\"groups\":[],\"channels\":[]}")
        assertEquals(listOf(ChannelGroup.DEFAULT), emptyV2?.groups)
        assertTrue(emptyV2?.channels?.isEmpty() == true)

        val emptyLegacy = ChannelLibraryJson.decodeStrict("[]")
        assertTrue(emptyLegacy?.channels?.isEmpty() == true)
    }

    @Test
    fun mergeFromMergesGroupsSkipsDuplicatesAndResolvesIdCollisions() {
        val base = ChannelLibrary(
            groups = listOf(
                ChannelGroup("default", "默认分组"),
                ChannelGroup("g1", "本地中继")
            ),
            channels = listOf(
                FavoriteChannel("c1", "百望山", 439_460_000L, Mode.FM, duplex = DuplexMode.DUP_MINUS, repeaterOffsetHz = 5_000_000L, groupId = "g1")
            ),
            activeGroupId = "g1"
        )
        val imported = ChannelLibrary(
            groups = listOf(
                ChannelGroup("x1", "本地中继"), // same name -> merges into g1
                ChannelGroup("g1", "郊区中继")  // id collides with g1, diff name -> gets new id
            ),
            channels = listOf(
                // Exact duplicate after group name mapping -> skipped
                FavoriteChannel("c-dup", "百望山", 439_460_000L, Mode.FM, duplex = DuplexMode.DUP_MINUS, repeaterOffsetHz = 5_000_000L, groupId = "x1"),
                // Same id "c1", different frequency -> kept with synthetic id
                FavoriteChannel("c1", "妙峰山", 439_325_000L, Mode.FM, duplex = DuplexMode.DUP_MINUS, repeaterOffsetHz = 5_000_000L, groupId = "x1"),
                // New channel in new group
                FavoriteChannel("c2", "怀柔中继", 145_650_000L, Mode.FM, duplex = DuplexMode.DUP_PLUS, repeaterOffsetHz = 600_000L, groupId = "g1")
            )
        )

        val merged = base.mergeFrom(imported)
        assertEquals(3, merged.groups.size)
        assertEquals(listOf("默认分组", "本地中继", "郊区中继"), merged.groups.map { it.name })
        assertEquals(3, merged.channels.size)
        assertEquals(listOf("百望山", "妙峰山"), merged.channelsInGroup("g1").map { it.name })
        val suburbanGroup = merged.groups.last()
        assertTrue(suburbanGroup.id != "g1")
        assertEquals(listOf("怀柔中继"), merged.channelsInGroup(suburbanGroup.id).map { it.name })
        // Active group stays untouched
        assertEquals("g1", merged.activeGroupId)
        // Re-merging is idempotent
        assertEquals(merged, merged.mergeFrom(imported))
    }
}
