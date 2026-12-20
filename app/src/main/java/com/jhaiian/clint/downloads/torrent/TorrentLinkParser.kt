package com.jhaiian.clint.downloads.torrent

import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Pure-Kotlin parser for `magnet:` URIs and bencoded `.torrent` files.
 * Preserves tracker order, deduplicates trackers, and never mutates private torrents.
 */
object TorrentLinkParser {

    private const val BTIH_PREFIX = "urn:btih:"
    private const val BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    private val HEX_40_REGEX = Regex("^[0-9a-fA-F]{40}$")
    private val BASE32_32_REGEX = Regex("^[a-zA-Z2-7]{32}$")
    private val MAGNET_EXTRACT_REGEX = Regex("magnet:\\?[^\\s<>\"']+", RegexOption.IGNORE_CASE)

    fun isMagnetUri(input: String?): Boolean {
        val trimmed = input?.trim() ?: return false
        return trimmed.startsWith("magnet:?", ignoreCase = true)
    }

    fun extractMagnetUri(text: String?): String? {
        if (text.isNullOrBlank()) return null
        return MAGNET_EXTRACT_REGEX.find(text.trim())?.value
    }

    fun isTorrentUrl(input: String?): Boolean {
        val trimmed = input?.trim() ?: return false
        val path = trimmed.substringBefore('?').substringBefore('#').lowercase()
        return (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) &&
            path.endsWith(".torrent")
    }

    fun normalizeInfoHash(raw: String?): String? {
        val candidate = raw?.trim() ?: return null
        if (HEX_40_REGEX.matches(candidate)) {
            return candidate.lowercase()
        }
        if (BASE32_32_REGEX.matches(candidate)) {
            val decoded = decodeBase32(candidate) ?: return null
            if (decoded.size != 20) return null
            return bytesToHex(decoded)
        }
        return null
    }

    fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "Hex string must have even length" }
        return ByteArray(hex.length / 2) { idx ->
            val hi = hex[idx * 2].digitToInt(16)
            val lo = hex[idx * 2 + 1].digitToInt(16)
            ((hi shl 4) or lo).toByte()
        }
    }

    fun bytesToHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        val hexChars = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = hexChars[v ushr 4]
            chars[i * 2 + 1] = hexChars[v and 0x0F]
        }
        return String(chars)
    }

    fun parseMagnetUri(uri: String): TorrentMetadata? {
        val trimmed = uri.trim()
        if (!trimmed.startsWith("magnet:?", ignoreCase = true)) return null
        val query = trimmed.substringAfter('?').substringBefore('#')
        if (query.isBlank()) return null

        var infoHash: String? = null
        var displayName = ""
        val trackers = LinkedHashSet<String>()

        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eqIdx = pair.indexOf('=')
            if (eqIdx <= 0) continue
            val key = pair.substring(0, eqIdx).lowercase()
            val rawVal = pair.substring(eqIdx + 1)
            val decodedVal = urlDecode(rawVal)
            when {
                key == "xt" && decodedVal.startsWith(BTIH_PREFIX, ignoreCase = true) -> {
                    val candidate = decodedVal.substring(BTIH_PREFIX.length)
                    val normalized = normalizeInfoHash(candidate)
                    if (normalized != null && infoHash == null) {
                        infoHash = normalized
                    }
                }
                key == "dn" && displayName.isEmpty() -> {
                    displayName = decodedVal.trim()
                }
                key == "tr" -> {
                    val tracker = decodedVal.trim()
                    if (tracker.isNotEmpty()) {
                        trackers.add(tracker)
                    }
                }
            }
        }

        val resolvedHash = infoHash ?: return null
        return TorrentMetadata(
            infoHash = resolvedHash,
            name = displayName,
            totalBytes = 0L,
            files = emptyList(),
            trackers = trackers.toList(),
            isPrivate = false,
            rawTorrentBytes = null
        )
    }

    fun parseTorrentBytes(bytes: ByteArray): TorrentMetadata? {
        val root = runCatching { Bencode.decodeDict(bytes) }.getOrNull() ?: return null
        val infoDict = root.getDict("info") ?: return null
        if (infoDict.rawRange.isEmpty()) return null

        val infoBytes = bytes.copyOfRange(infoDict.rawRange.first, infoDict.rawRange.last + 1)
        val infoHash = bytesToHex(MessageDigest.getInstance("SHA-1").digest(infoBytes))

        val isPrivate = (infoDict.getInt("private") ?: 0L) == 1L
        val name = infoDict.getString("name.utf-8")
            ?: infoDict.getString("name")
            ?: infoHash

        val files = mutableListOf<TorrentFileEntry>()
        val multiFiles = infoDict.getList("files")
        var totalBytes = 0L
        if (multiFiles != null) {
            multiFiles.forEachIndexed { index, entry ->
                val dict = entry as? BencodeDict ?: return@forEachIndexed
                val length = (dict.getInt("length") ?: 0L).coerceAtLeast(0L)
                val pathList = dict.getList("path.utf-8") ?: dict.getList("path") ?: emptyList()
                val relPath = pathList.mapNotNull { (it as? BencodeBytes)?.asUtf8()?.takeIf(String::isNotBlank) }
                    .joinToString("/")
                val fullPath = if (relPath.isNotEmpty()) "$name/$relPath" else "$name/file_$index"
                files.add(
                    TorrentFileEntry(
                        index = index,
                        path = fullPath,
                        sizeBytes = length,
                        selected = true
                    )
                )
                totalBytes += length
            }
        } else {
            val length = (infoDict.getInt("length") ?: 0L).coerceAtLeast(0L)
            files.add(
                TorrentFileEntry(
                    index = 0,
                    path = name,
                    sizeBytes = length,
                    selected = true
                )
            )
            totalBytes = length
        }

        val trackers = LinkedHashSet<String>()
        root.getString("announce")?.trim()?.takeIf { it.isNotEmpty() }?.let { trackers.add(it) }
        root.getList("announce-list")?.forEach { tierValue ->
            val tier = tierValue as? BencodeList ?: return@forEach
            tier.items.forEach { urlValue ->
                (urlValue as? BencodeBytes)?.asUtf8()?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    trackers.add(it)
                }
            }
        }

        return TorrentMetadata(
            infoHash = infoHash,
            name = name,
            totalBytes = totalBytes,
            files = files,
            trackers = trackers.toList(),
            isPrivate = isPrivate,
            rawTorrentBytes = bytes
        )
    }

    fun buildMagnetUri(infoHash: String, name: String, trackers: List<String>): String {
        val sb = StringBuilder("magnet:?xt=urn:btih:").append(infoHash.lowercase())
        if (name.isNotBlank()) {
            sb.append("&dn=").append(URLEncoder.encode(name, StandardCharsets.UTF_8.name()).replace("+", "%20"))
        }
        trackers.distinct().forEach { tracker ->
            if (tracker.isNotBlank()) {
                sb.append("&tr=").append(URLEncoder.encode(tracker, StandardCharsets.UTF_8.name()))
            }
        }
        return sb.toString()
    }

    private fun urlDecode(value: String): String = runCatching {
        // Preserve literal '+' only if it was encoded as %2B; standard query decoding handles %XX.
        URLDecoder.decode(value.replace("+", "%20"), StandardCharsets.UTF_8.name())
    }.getOrDefault(value)

    private fun decodeBase32(input: String): ByteArray? {
        val upper = input.uppercase()
        var buffer = 0
        var bitsLeft = 0
        val out = ArrayList<Byte>((upper.length * 5) / 8)
        for (ch in upper) {
            val idx = BASE32_ALPHABET.indexOf(ch)
            if (idx < 0) return null
            buffer = (buffer shl 5) or idx
            bitsLeft += 5
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                out.add(((buffer shr bitsLeft) and 0xFF).toByte())
            }
        }
        return out.toByteArray()
    }
}
