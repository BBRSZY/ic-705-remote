package com.ic705.protocol.favorites

import com.ic705.protocol.civ.DtcsPolarity
import com.ic705.protocol.civ.DuplexMode
import com.ic705.protocol.civ.FilterSlot
import com.ic705.protocol.civ.Mode
import com.ic705.protocol.civ.ToneMode

/**
 * 本地收藏夹信道模型。
 *
 * 包含基础调谐参数（id、名称、频率 Hz、模式、滤波）、可选中继参数（频差/差频方向/亚音）
 * 以及是否参与自动扫描标记。
 */
data class FavoriteChannel(
    val id: String,
    val name: String,
    val frequencyHz: Long,
    val mode: Mode,
    val filter: FilterSlot = FilterSlot.FIL1,
    val dataMode: Boolean = false,
    val duplex: DuplexMode = DuplexMode.SIMPLEX,
    val repeaterOffsetHz: Long? = null,
    val toneMode: ToneMode = ToneMode.OFF,
    val toneTenthsHz: Int? = null,
    val dtcsCode: Int? = null,
    val dtcsPolarity: DtcsPolarity? = null,
    val scanEnabled: Boolean = true,
    val groupId: String = ChannelGroup.DEFAULT_GROUP_ID
) {
    init {
        require(id.isNotBlank()) { "FavoriteChannel id must not be blank" }
        require(frequencyHz > 0L) { "FavoriteChannel frequencyHz must be positive: $frequencyHz" }
        if (repeaterOffsetHz != null) {
            require(repeaterOffsetHz >= 0L) { "repeaterOffsetHz must be non-negative: $repeaterOffsetHz" }
        }
        require(groupId.isNotBlank()) { "FavoriteChannel groupId must not be blank" }
    }
}

/**
 * 轻量级纯 Kotlin JSON 序列化/反序列化器（零第三方依赖，适配纯 JVM :core-protocol）。
 */
object FavoriteChannelJson {

    fun encode(channel: FavoriteChannel): String = buildString {
        appendObject(channel)
    }

    fun encodeList(channels: List<FavoriteChannel>): String = buildString {
        append('[')
        channels.forEachIndexed { index, channel ->
            if (index > 0) append(',')
            appendObject(channel)
        }
        append(']')
    }

    fun decode(json: String): FavoriteChannel? {
        val parsed = MiniJsonParser(json).parseValueOrNull() as? Map<*, *> ?: return null
        return mapToChannel(parsed)
    }

    fun decodeList(json: String): List<FavoriteChannel> {
        if (json.isBlank()) return emptyList()
        val parsed = MiniJsonParser(json).parseValueOrNull() as? List<*> ?: return emptyList()
        return parsed.mapNotNull { item ->
            (item as? Map<*, *>)?.let(::mapToChannel)
        }
    }

    internal fun StringBuilder.appendObject(ch: FavoriteChannel) {
        append('{')
        appendKeyValue("id", ch.id); append(',')
        appendKeyValue("name", ch.name); append(',')
        appendKeyRaw("frequencyHz", ch.frequencyHz.toString()); append(',')
        appendKeyValue("mode", ch.mode.name); append(',')
        appendKeyValue("filter", ch.filter.name); append(',')
        appendKeyRaw("dataMode", ch.dataMode.toString()); append(',')
        appendKeyValue("duplex", ch.duplex.name); append(',')
        appendKeyRaw("repeaterOffsetHz", ch.repeaterOffsetHz?.toString() ?: "null"); append(',')
        appendKeyValue("toneMode", ch.toneMode.name); append(',')
        appendKeyRaw("toneTenthsHz", ch.toneTenthsHz?.toString() ?: "null"); append(',')
        appendKeyRaw("dtcsCode", ch.dtcsCode?.toString() ?: "null"); append(',')
        if (ch.dtcsPolarity != null) {
            appendKeyValue("dtcsPolarity", ch.dtcsPolarity.name)
        } else {
            appendKeyRaw("dtcsPolarity", "null")
        }
        append(',')
        appendKeyRaw("scanEnabled", ch.scanEnabled.toString()); append(',')
        appendKeyValue("groupId", ch.groupId)
        append('}')
    }

    internal fun StringBuilder.appendKeyValue(key: String, value: String) {
        appendEscapedString(key)
        append(':')
        appendEscapedString(value)
    }

    internal fun StringBuilder.appendKeyRaw(key: String, rawValue: String) {
        appendEscapedString(key)
        append(':')
        append(rawValue)
    }

    internal fun StringBuilder.appendEscapedString(value: String) {
        append('"')
        for (c in value) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c.code < 0x20) {
                    append("\\u")
                    append(c.code.toString(16).padStart(4, '0'))
                } else {
                    append(c)
                }
            }
        }
        append('"')
    }

    internal fun mapToChannel(map: Map<*, *>): FavoriteChannel? {
        val id = (map["id"] as? String)?.takeIf { it.isNotBlank() } ?: return null
        val name = map["name"] as? String ?: return null
        val frequencyHz = (map["frequencyHz"] as? Number)?.toLong()?.takeIf { it > 0L } ?: return null
        val modeName = map["mode"] as? String ?: return null
        val mode = Mode.entries.firstOrNull { it.name == modeName } ?: return null

        val filter = (map["filter"] as? String)
            ?.let { f -> FilterSlot.entries.firstOrNull { it.name == f } }
            ?: FilterSlot.FIL1
        val dataMode = (map["dataMode"] as? Boolean) ?: false
        val duplex = (map["duplex"] as? String)
            ?.let { d -> DuplexMode.entries.firstOrNull { it.name == d } }
            ?: DuplexMode.SIMPLEX
        val repeaterOffsetHz = (map["repeaterOffsetHz"] as? Number)?.toLong()?.takeIf { it >= 0L }
        val toneMode = (map["toneMode"] as? String)
            ?.let { t -> ToneMode.entries.firstOrNull { it.name == t } }
            ?: ToneMode.OFF
        val toneTenthsHz = (map["toneTenthsHz"] as? Number)?.toInt()
        val dtcsCode = (map["dtcsCode"] as? Number)?.toInt()
        val dtcsPolarity = (map["dtcsPolarity"] as? String)
            ?.let { p -> DtcsPolarity.entries.firstOrNull { it.name == p } }
        val scanEnabled = (map["scanEnabled"] as? Boolean) ?: true
        val groupId = (map["groupId"] as? String)?.takeIf { it.isNotBlank() } ?: ChannelGroup.DEFAULT_GROUP_ID

        return FavoriteChannel(
            id = id,
            name = name,
            frequencyHz = frequencyHz,
            mode = mode,
            filter = filter,
            dataMode = dataMode,
            duplex = duplex,
            repeaterOffsetHz = repeaterOffsetHz,
            toneMode = toneMode,
            toneTenthsHz = toneTenthsHz,
            dtcsCode = dtcsCode,
            dtcsPolarity = dtcsPolarity,
            scanEnabled = scanEnabled,
            groupId = groupId
        )
    }

    internal class MiniJsonParser(private val input: String) {
        private var pos = 0

        fun parseValueOrNull(): Any? {
            return try {
                skipWhitespace()
                if (pos >= input.length) return null
                val value = parseValue()
                skipWhitespace()
                if (pos != input.length) null else value
            } catch (_: IllegalStateException) {
                null
            }
        }

        private fun parseValue(): Any? {
            skipWhitespace()
            if (pos >= input.length) fail("unexpected EOF")
            return when (val ch = input[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't', 'f' -> parseBoolean()
                'n' -> parseNull()
                '-', in '0'..'9' -> parseNumber()
                else -> fail("unexpected char: $ch")
            }
        }

        private fun parseObject(): Map<String, Any?> {
            expect('{')
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (peek() == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                val key = parseString()
                skipWhitespace()
                expect(':')
                val value = parseValue()
                map[key] = value
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> fail("expected ',' or '}'")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            expect('[')
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (peek() == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(parseValue())
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> fail("expected ',' or ']'")
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < input.length) {
                val ch = input[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= input.length) fail("unterminated escape")
                        when (val esc = input[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > input.length) fail("short unicode escape")
                                val hex = input.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16) ?: fail("invalid unicode escape: $hex")
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> fail("invalid escape: \\$esc")
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            fail("unterminated string")
        }

        private fun parseBoolean(): Boolean {
            return if (input.startsWith("true", pos)) {
                pos += 4
                true
            } else if (input.startsWith("false", pos)) {
                pos += 5
                false
            } else {
                fail("invalid boolean")
            }
        }

        private fun parseNull(): Any? {
            if (input.startsWith("null", pos)) {
                pos += 4
                return null
            }
            fail("invalid null")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (peek() == '-') pos++
            var hasDigits = false
            while (pos < input.length && input[pos] in '0'..'9') {
                hasDigits = true
                pos++
            }
            if (!hasDigits) fail("invalid number")
            var isFloat = false
            if (pos < input.length && input[pos] == '.') {
                isFloat = true
                pos++
                while (pos < input.length && input[pos] in '0'..'9') pos++
            }
            if (pos < input.length && (input[pos] == 'e' || input[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < input.length && (input[pos] == '+' || input[pos] == '-')) pos++
                while (pos < input.length && input[pos] in '0'..'9') pos++
            }
            val raw = input.substring(start, pos)
            return if (isFloat) {
                raw.toDoubleOrNull() ?: fail("invalid double: $raw")
            } else {
                raw.toLongOrNull() ?: fail("invalid long: $raw")
            }
        }

        private fun skipWhitespace() {
            while (pos < input.length && input[pos].isWhitespace()) pos++
        }

        private fun peek(): Char = if (pos < input.length) input[pos] else '\u0000'

        private fun expect(expected: Char) {
            if (pos >= input.length || input[pos] != expected) {
                fail("expected '$expected'")
            }
            pos++
        }

        private fun fail(msg: String): Nothing = throw IllegalStateException(msg)
    }
}
