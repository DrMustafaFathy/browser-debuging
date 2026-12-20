package com.jhaiian.clint.downloads.torrent

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

sealed interface BencodeValue

data class BencodeInt(val value: Long) : BencodeValue

class BencodeBytes(val value: ByteArray) : BencodeValue {
    fun asUtf8(): String = String(value, StandardCharsets.UTF_8)

    override fun equals(other: Any?): Boolean =
        this === other || (other is BencodeBytes && value.contentEquals(other.value))

    override fun hashCode(): Int = value.contentHashCode()

    override fun toString(): String = "BencodeBytes(${value.size})"
}

data class BencodeList(val items: List<BencodeValue>) : BencodeValue

data class BencodeDict(
    val entries: Map<String, BencodeValue>,
    val rawRange: IntRange = IntRange.EMPTY
) : BencodeValue {
    fun getBytes(key: String): ByteArray? = (entries[key] as? BencodeBytes)?.value
    fun getString(key: String): String? = (entries[key] as? BencodeBytes)?.asUtf8()
    fun getInt(key: String): Long? = (entries[key] as? BencodeInt)?.value
    fun getList(key: String): List<BencodeValue>? = (entries[key] as? BencodeList)?.items
    fun getDict(key: String): BencodeDict? = entries[key] as? BencodeDict
}

class BencodeDecodeException(message: String) : IllegalArgumentException(message)

/**
 * Minimal, bounds-checked pure-Kotlin bencode decoder.
 * Records [BencodeDict.rawRange] so the exact raw bytes of a torrent's `info` dictionary
 * can be hashed with SHA-1 without re-encoding.
 */
object Bencode {

    private const val MAX_DEPTH = 64
    private const val MAX_INT_DIGITS = 24

    fun decode(data: ByteArray): BencodeValue {
        if (data.isEmpty()) throw BencodeDecodeException("Empty bencode input")
        val cursor = Cursor(data)
        return parseValue(cursor, 0)
    }

    fun decodeDict(data: ByteArray): BencodeDict {
        val value = decode(data)
        return value as? BencodeDict ?: throw BencodeDecodeException("Root bencode value is not a dictionary")
    }

    fun encode(value: BencodeValue): ByteArray {
        val out = ByteArrayOutputStream()
        writeValue(value, out)
        return out.toByteArray()
    }

    private fun writeValue(value: BencodeValue, out: ByteArrayOutputStream) {
        when (value) {
            is BencodeInt -> {
                out.write('i'.code)
                out.write(value.value.toString().toByteArray(StandardCharsets.US_ASCII))
                out.write('e'.code)
            }
            is BencodeBytes -> {
                out.write(value.value.size.toString().toByteArray(StandardCharsets.US_ASCII))
                out.write(':'.code)
                out.write(value.value)
            }
            is BencodeList -> {
                out.write('l'.code)
                value.items.forEach { writeValue(it, out) }
                out.write('e'.code)
            }
            is BencodeDict -> {
                out.write('d'.code)
                value.entries.toSortedMap(compareBy { it }).forEach { (k, v) ->
                    val kb = k.toByteArray(StandardCharsets.UTF_8)
                    out.write(kb.size.toString().toByteArray(StandardCharsets.US_ASCII))
                    out.write(':'.code)
                    out.write(kb)
                    writeValue(v, out)
                }
                out.write('e'.code)
            }
        }
    }

    private class Cursor(val data: ByteArray, var pos: Int = 0) {
        fun hasRemaining(): Boolean = pos < data.size
        fun peek(): Int {
            if (pos >= data.size) throw BencodeDecodeException("Unexpected end of input at $pos")
            return data[pos].toInt() and 0xFF
        }
        fun next(): Int {
            val b = peek()
            pos++
            return b
        }
    }

    private fun parseValue(c: Cursor, depth: Int): BencodeValue {
        if (depth > MAX_DEPTH) throw BencodeDecodeException("Bencode nesting depth exceeded")
        return when (val ch = c.peek()) {
            'i'.code -> parseInt(c)
            'l'.code -> parseList(c, depth + 1)
            'd'.code -> parseDict(c, depth + 1)
            in '0'.code..'9'.code -> parseBytes(c)
            else -> throw BencodeDecodeException("Invalid bencode token 0x${ch.toString(16)} at ${c.pos}")
        }
    }

    private fun parseInt(c: Cursor): BencodeInt {
        c.next() // 'i'
        val start = c.pos
        while (c.hasRemaining() && c.peek() != 'e'.code) {
            c.next()
            if (c.pos - start > MAX_INT_DIGITS) throw BencodeDecodeException("Integer literal too long")
        }
        if (!c.hasRemaining()) throw BencodeDecodeException("Unterminated integer at $start")
        val text = String(c.data, start, c.pos - start, StandardCharsets.US_ASCII)
        c.next() // 'e'
        if (text.isEmpty() || text == "-0" || (text.length > 1 && text.startsWith("0")) ||
            (text.length > 2 && text.startsWith("-0"))
        ) {
            throw BencodeDecodeException("Invalid bencode integer '$text'")
        }
        val parsed = text.toLongOrNull() ?: throw BencodeDecodeException("Out-of-range integer '$text'")
        return BencodeInt(parsed)
    }

    private fun parseBytes(c: Cursor): BencodeBytes {
        val start = c.pos
        while (c.hasRemaining() && c.peek() != ':'.code) {
            val b = c.next()
            if (b !in '0'.code..'9'.code) throw BencodeDecodeException("Non-digit in byte-string length at ${c.pos - 1}")
            if (c.pos - start > 10) throw BencodeDecodeException("Byte-string length too large")
        }
        if (!c.hasRemaining()) throw BencodeDecodeException("Unterminated byte-string length at $start")
        val lenText = String(c.data, start, c.pos - start, StandardCharsets.US_ASCII)
        val length = lenText.toIntOrNull() ?: throw BencodeDecodeException("Invalid byte-string length '$lenText'")
        c.next() // ':'
        if (length < 0 || length > c.data.size - c.pos) {
            throw BencodeDecodeException("Byte-string length $length exceeds remaining ${c.data.size - c.pos} bytes")
        }
        val slice = c.data.copyOfRange(c.pos, c.pos + length)
        c.pos += length
        return BencodeBytes(slice)
    }

    private fun parseList(c: Cursor, depth: Int): BencodeList {
        c.next() // 'l'
        val items = mutableListOf<BencodeValue>()
        while (c.hasRemaining() && c.peek() != 'e'.code) {
            items.add(parseValue(c, depth))
        }
        if (!c.hasRemaining()) throw BencodeDecodeException("Unterminated list")
        c.next() // 'e'
        return BencodeList(items)
    }

    private fun parseDict(c: Cursor, depth: Int): BencodeDict {
        val start = c.pos
        c.next() // 'd'
        val map = LinkedHashMap<String, BencodeValue>()
        while (c.hasRemaining() && c.peek() != 'e'.code) {
            val key = parseBytes(c).asUtf8()
            val value = parseValue(c, depth)
            map[key] = value
        }
        if (!c.hasRemaining()) throw BencodeDecodeException("Unterminated dictionary")
        val end = c.pos // inclusive of closing 'e'
        c.next() // 'e'
        return BencodeDict(map, start..end)
    }
}
