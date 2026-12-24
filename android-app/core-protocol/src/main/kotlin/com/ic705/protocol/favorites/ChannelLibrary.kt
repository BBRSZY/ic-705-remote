package com.ic705.protocol.favorites

import com.ic705.protocol.civ.DuplexMode
import com.ic705.protocol.favorites.FavoriteChannelJson.appendKeyRaw
import com.ic705.protocol.favorites.FavoriteChannelJson.appendKeyValue
import com.ic705.protocol.favorites.FavoriteChannelJson.appendObject

/**
 * App 内置信道库分组模型（原生 UTF-8 中文名称）。
 */
data class ChannelGroup(
    val id: String,
    val name: String
) {
    init {
        require(id.isNotBlank()) { "ChannelGroup id must not be blank" }
        require(name.isNotBlank()) { "ChannelGroup name must not be blank" }
    }

    companion object {
        const val DEFAULT_GROUP_ID = "default"
        const val DEFAULT_GROUP_NAME = "默认分组"
        val DEFAULT = ChannelGroup(id = DEFAULT_GROUP_ID, name = DEFAULT_GROUP_NAME)
    }
}

/**
 * 扫频目标范围枚举。
 */
enum class ChannelScanScope(val id: String, val label: String) {
    CURRENT_GROUP("current_group", "当前分组"),
    ALL_CHANNELS("all_channels", "全部信道");

    companion object {
        fun fromId(id: String?): ChannelScanScope =
            entries.firstOrNull { it.id == id } ?: CURRENT_GROUP
    }
}

/**
 * 接收频率、发射频率与中继频差双向联动换算纯函数工具（纯 JVM 可单测）。
 */
object RepeaterDuplexMath {
    const val MIN_FREQ_HZ: Long = 30_000L
    const val MAX_FREQ_HZ: Long = 470_000_000L
    const val MAX_OFFSET_HZ: Long = 50_000_000L

    fun txFrequencyFromDuplex(rxHz: Long, duplex: DuplexMode, offsetHz: Long): Long {
        val safeOffset = offsetHz.coerceAtLeast(0L)
        return when (duplex) {
            DuplexMode.SIMPLEX -> rxHz
            DuplexMode.DUP_MINUS -> (rxHz - safeOffset).coerceAtLeast(0L)
            DuplexMode.DUP_PLUS -> rxHz + safeOffset
        }
    }

    fun duplexFromTxFrequency(rxHz: Long, txHz: Long): Pair<DuplexMode, Long> {
        val delta = txHz - rxHz
        return when {
            delta == 0L -> DuplexMode.SIMPLEX to 0L
            delta < 0L -> DuplexMode.DUP_MINUS to (-delta)
            else -> DuplexMode.DUP_PLUS to delta
        }
    }

    fun isValidOffsetHz(offsetHz: Long): Boolean = offsetHz in 0L..MAX_OFFSET_HZ

    fun isValidFrequencyHz(freqHz: Long): Boolean = freqHz in MIN_FREQ_HZ..MAX_FREQ_HZ
}

/**
 * App 内置中继/信道库聚合根（不可变数据模型 + 纯函数 CRUD 与排序）。
 *
 * - 分组顺序由 [groups] 列表顺序决定；
 * - 组内信道顺序由 [channels] 中同一 `groupId` 条目的相对顺序决定。
 */
data class ChannelLibrary(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val groups: List<ChannelGroup> = listOf(ChannelGroup.DEFAULT),
    val channels: List<FavoriteChannel> = emptyList(),
    val activeGroupId: String = ChannelGroup.DEFAULT_GROUP_ID
) {
    fun normalized(): ChannelLibrary {
        val safeGroups = groups.distinctBy { it.id }.ifEmpty { listOf(ChannelGroup.DEFAULT) }
        val groupIds = safeGroups.map { it.id }.toSet()
        val fallbackGroupId = safeGroups.first().id
        val safeActiveGroupId = if (activeGroupId in groupIds) activeGroupId else fallbackGroupId
        val safeChannels = channels.map { ch ->
            if (ch.groupId in groupIds) ch else ch.copy(groupId = fallbackGroupId)
        }
        return copy(
            schemaVersion = CURRENT_SCHEMA_VERSION,
            groups = safeGroups,
            channels = safeChannels,
            activeGroupId = safeActiveGroupId
        )
    }

    fun findGroup(groupId: String): ChannelGroup? = groups.firstOrNull { it.id == groupId }

    fun findChannel(channelId: String): FavoriteChannel? = channels.firstOrNull { it.id == channelId }

    fun channelsInGroup(groupId: String): List<FavoriteChannel> =
        channels.filter { it.groupId == groupId }

    fun activeGroup(): ChannelGroup = findGroup(activeGroupId) ?: groups.firstOrNull() ?: ChannelGroup.DEFAULT

    fun scanTargets(scope: ChannelScanScope, groupId: String = activeGroupId): List<FavoriteChannel> =
        when (scope) {
            ChannelScanScope.CURRENT_GROUP -> channelsInGroup(groupId).filter { it.scanEnabled }
            ChannelScanScope.ALL_CHANNELS -> {
                val groupOrder = groups.map { it.id }
                val ordered = ArrayList<FavoriteChannel>(channels.size)
                for (gid in groupOrder) {
                    ordered.addAll(channels.filter { it.groupId == gid && it.scanEnabled })
                }
                val known = groupOrder.toSet()
                ordered.addAll(channels.filter { it.groupId !in known && it.scanEnabled })
                ordered
            }
        }

    fun selectActiveGroup(groupId: String): ChannelLibrary {
        if (groups.none { it.id == groupId }) return this
        return copy(activeGroupId = groupId)
    }

    fun addGroup(id: String, rawName: String): ChannelLibrary {
        val name = rawName.trim()
        if (id.isBlank() || name.isEmpty()) return this
        if (groups.any { it.id == id }) return this
        return copy(groups = groups + ChannelGroup(id = id, name = name))
    }

    fun renameGroup(groupId: String, rawName: String): ChannelLibrary {
        val name = rawName.trim()
        if (name.isEmpty()) return this
        if (groups.none { it.id == groupId }) return this
        return copy(groups = groups.map { if (it.id == groupId) it.copy(name = name) else it })
    }

    fun deleteGroup(groupId: String, moveChannelsToFallback: Boolean = true): ChannelLibrary {
        if (groups.size <= 1) return this
        if (groups.none { it.id == groupId }) return this
        val remainingGroups = groups.filterNot { it.id == groupId }
        val fallbackId = remainingGroups.firstOrNull { it.id == ChannelGroup.DEFAULT_GROUP_ID }?.id
            ?: remainingGroups.first().id
        val updatedChannels = if (moveChannelsToFallback) {
            channels.map { if (it.groupId == groupId) it.copy(groupId = fallbackId) else it }
        } else {
            channels.filterNot { it.groupId == groupId }
        }
        val nextActive = if (activeGroupId == groupId) fallbackId else activeGroupId
        return copy(
            groups = remainingGroups,
            channels = updatedChannels,
            activeGroupId = nextActive
        )
    }

    fun moveGroupUp(groupId: String): ChannelLibrary {
        val idx = groups.indexOfFirst { it.id == groupId }
        if (idx <= 0) return this
        val mutable = groups.toMutableList()
        val tmp = mutable[idx - 1]
        mutable[idx - 1] = mutable[idx]
        mutable[idx] = tmp
        return copy(groups = mutable)
    }

    fun moveGroupDown(groupId: String): ChannelLibrary {
        val idx = groups.indexOfFirst { it.id == groupId }
        if (idx < 0 || idx >= groups.lastIndex) return this
        val mutable = groups.toMutableList()
        val tmp = mutable[idx + 1]
        mutable[idx + 1] = mutable[idx]
        mutable[idx] = tmp
        return copy(groups = mutable)
    }

    fun upsertChannel(channel: FavoriteChannel): ChannelLibrary {
        val targetGroupId = if (groups.any { it.id == channel.groupId }) {
            channel.groupId
        } else {
            groups.firstOrNull()?.id ?: ChannelGroup.DEFAULT_GROUP_ID
        }
        val normalizedChannel = channel.copy(groupId = targetGroupId)
        val existingIdx = channels.indexOfFirst { it.id == normalizedChannel.id }
        val updated = if (existingIdx >= 0) {
            val mutable = channels.toMutableList()
            mutable[existingIdx] = normalizedChannel
            mutable
        } else {
            channels + normalizedChannel
        }
        return copy(channels = updated)
    }

    fun deleteChannel(channelId: String): ChannelLibrary {
        val updated = channels.filterNot { it.id == channelId }
        return if (updated.size == channels.size) this else copy(channels = updated)
    }

    fun toggleChannelScanEnabled(channelId: String, enabled: Boolean): ChannelLibrary =
        copy(channels = channels.map { if (it.id == channelId) it.copy(scanEnabled = enabled) else it })

    fun moveChannelUpInGroup(channelId: String): ChannelLibrary {
        val currentIdx = channels.indexOfFirst { it.id == channelId }
        if (currentIdx < 0) return this
        val groupId = channels[currentIdx].groupId
        val prevSameGroupIdx = (currentIdx - 1 downTo 0).firstOrNull { channels[it].groupId == groupId }
            ?: return this
        val mutable = channels.toMutableList()
        val tmp = mutable[prevSameGroupIdx]
        mutable[prevSameGroupIdx] = mutable[currentIdx]
        mutable[currentIdx] = tmp
        return copy(channels = mutable)
    }

    fun moveChannelDownInGroup(channelId: String): ChannelLibrary {
        val currentIdx = channels.indexOfFirst { it.id == channelId }
        if (currentIdx < 0) return this
        val groupId = channels[currentIdx].groupId
        val nextSameGroupIdx = (currentIdx + 1..channels.lastIndex).firstOrNull { channels[it].groupId == groupId }
            ?: return this
        val mutable = channels.toMutableList()
        val tmp = mutable[nextSameGroupIdx]
        mutable[nextSameGroupIdx] = mutable[currentIdx]
        mutable[currentIdx] = tmp
        return copy(channels = mutable)
    }

    fun stepChannelInGroup(groupId: String, currentChannelId: String?, delta: Int): FavoriteChannel? {
        val list = channelsInGroup(groupId)
        if (list.isEmpty()) return null
        val curIdx = if (currentChannelId != null) list.indexOfFirst { it.id == currentChannelId } else -1
        val nextIdx = if (curIdx < 0) {
            if (delta >= 0) 0 else list.lastIndex
        } else {
            (((curIdx + delta) % list.size) + list.size) % list.size
        }
        return list[nextIdx]
    }

    /**
     * 非破坏性合并导入的信道库备份：
     * - 同名或同 ID 分组复用现有分组；新分组顺延追加；
     * - 完全相同参数的信道跳过（支持幂等重复导入）；ID 冲突但内容不同的信道自动分配新 ID。
     */
    fun mergeFrom(imported: ChannelLibrary): ChannelLibrary {
        val base = normalized()
        val src = imported.normalized()
        val mergedGroups = base.groups.toMutableList()
        val groupIdSet = mergedGroups.map { it.id }.toMutableSet()
        val groupNameToId = mergedGroups.associate { it.name.trim() to it.id }.toMutableMap()
        val srcGroupIdMap = mutableMapOf<String, String>()

        var syntheticGroupSeq = 1
        for (grp in src.groups) {
            val trimmedName = grp.name.trim()
            val byId = mergedGroups.firstOrNull { it.id == grp.id }
            val byNameId = groupNameToId[trimmedName]
            when {
                byId != null && byId.name.trim() == trimmedName -> {
                    srcGroupIdMap[grp.id] = byId.id
                }
                byNameId != null -> {
                    srcGroupIdMap[grp.id] = byNameId
                }
                else -> {
                    var targetId = grp.id
                    while (targetId in groupIdSet) {
                        targetId = "imp-grp-${syntheticGroupSeq++}"
                    }
                    groupIdSet.add(targetId)
                    groupNameToId[trimmedName] = targetId
                    mergedGroups.add(ChannelGroup(id = targetId, name = trimmedName))
                    srcGroupIdMap[grp.id] = targetId
                }
            }
        }

        val fallbackGroupId = mergedGroups.first().id
        val mergedChannels = base.channels.toMutableList()
        val channelIdSet = mergedChannels.map { it.id }.toMutableSet()
        fun signature(ch: FavoriteChannel): String = listOf(
            ch.groupId,
            ch.name.trim(),
            ch.frequencyHz,
            ch.mode.name,
            ch.filter.name,
            ch.dataMode,
            ch.duplex.name,
            ch.repeaterOffsetHz ?: 0L,
            ch.toneMode.name,
            ch.toneTenthsHz ?: -1,
            ch.dtcsCode ?: -1,
            ch.dtcsPolarity?.name ?: ""
        ).joinToString("|")
        val existingSignatures = mergedChannels.map { signature(it) }.toMutableSet()

        var syntheticChSeq = 1
        for (ch in src.channels) {
            val mappedGroupId = srcGroupIdMap[ch.groupId] ?: fallbackGroupId
            val remapped = ch.copy(groupId = mappedGroupId)
            val sig = signature(remapped)
            if (sig in existingSignatures) continue
            var targetId = remapped.id
            while (targetId in channelIdSet) {
                targetId = "imp-ch-${syntheticChSeq++}"
            }
            channelIdSet.add(targetId)
            existingSignatures.add(sig)
            mergedChannels.add(remapped.copy(id = targetId))
        }

        return copy(
            schemaVersion = CURRENT_SCHEMA_VERSION,
            groups = mergedGroups,
            channels = mergedChannels
        ).normalized()
    }

    companion object {
        const val CURRENT_SCHEMA_VERSION = 2

        fun fromLegacyChannels(channels: List<FavoriteChannel>): ChannelLibrary =
            ChannelLibrary(
                schemaVersion = CURRENT_SCHEMA_VERSION,
                groups = listOf(ChannelGroup.DEFAULT),
                channels = channels.map { it.copy(groupId = ChannelGroup.DEFAULT_GROUP_ID) },
                activeGroupId = ChannelGroup.DEFAULT_GROUP_ID
            )
    }
}

/**
 * 纯 Kotlin JSON 编解码器：
 * - 新版格式为 `{ "schemaVersion": 2, "activeGroupId": "...", "groups": [...], "channels": [...] }`；
 * - 读取时自动兼容旧版纯数组 `[...]`，平滑迁入默认分组。
 */
object ChannelLibraryJson {

    fun encode(library: ChannelLibrary): String {
        val safe = library.normalized()
        return buildString {
            append('{')
            appendKeyRaw("schemaVersion", safe.schemaVersion.toString()); append(',')
            appendKeyValue("activeGroupId", safe.activeGroupId); append(',')
            append("\"groups\":[")
            safe.groups.forEachIndexed { idx, group ->
                if (idx > 0) append(',')
                append('{')
                appendKeyValue("id", group.id); append(',')
                appendKeyValue("name", group.name)
                append('}')
            }
            append("],\"channels\":[")
            safe.channels.forEachIndexed { idx, ch ->
                if (idx > 0) append(',')
                appendObject(ch)
            }
            append("]}")
        }
    }

    fun decode(json: String): ChannelLibrary = decodeStrict(json) ?: ChannelLibrary()

    /**
     * 严格解析信道库 JSON（供导入校验使用）：
     * - 合法 v2 对象须至少包含 `groups` 或 `channels` 数组；
     * - 兼容旧版纯数组 `[...]`；
     * - 空文本、损坏 JSON 或结构不符返回 `null`。
     */
    fun decodeStrict(json: String): ChannelLibrary? {
        val trimmed = json.trim()
        if (trimmed.isEmpty()) return null
        val parsed = FavoriteChannelJson.MiniJsonParser(trimmed).parseValueOrNull() ?: return null
        return when (parsed) {
            is List<*> -> {
                val legacy = parsed.mapNotNull { item ->
                    (item as? Map<*, *>)?.let { FavoriteChannelJson.mapToChannel(it) }
                }
                ChannelLibrary.fromLegacyChannels(legacy)
            }
            is Map<*, *> -> {
                val hasGroups = parsed.containsKey("groups")
                val hasChannels = parsed.containsKey("channels")
                if (!hasGroups && !hasChannels) return null
                if (hasGroups && parsed["groups"] !is List<*>) return null
                if (hasChannels && parsed["channels"] !is List<*>) return null
                val rawGroups = (parsed["groups"] as? List<*>)?.mapNotNull { item ->
                    val map = item as? Map<*, *> ?: return@mapNotNull null
                    val id = (map["id"] as? String)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val name = (map["name"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    ChannelGroup(id = id, name = name)
                }.orEmpty()
                val rawChannels = (parsed["channels"] as? List<*>)?.mapNotNull { item ->
                    (item as? Map<*, *>)?.let { FavoriteChannelJson.mapToChannel(it) }
                }.orEmpty()
                val activeGroupId = (parsed["activeGroupId"] as? String)
                    ?.takeIf { it.isNotBlank() }
                    ?: rawGroups.firstOrNull()?.id
                    ?: ChannelGroup.DEFAULT_GROUP_ID
                ChannelLibrary(
                    schemaVersion = ChannelLibrary.CURRENT_SCHEMA_VERSION,
                    groups = rawGroups.ifEmpty { listOf(ChannelGroup.DEFAULT) },
                    channels = rawChannels,
                    activeGroupId = activeGroupId
                ).normalized()
            }
            else -> null
        }
    }
}
