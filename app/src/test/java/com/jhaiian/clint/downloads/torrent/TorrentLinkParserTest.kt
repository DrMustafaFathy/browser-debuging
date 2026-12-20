package com.jhaiian.clint.downloads.torrent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

class TorrentLinkParserTest {

    @Test
    fun parseMagnetUri_hexBtih_preservesAndDeduplicatesTrackers() {
        val hash = "0123456789ABCDEF0123456789ABCDEF01234567"
        val magnet = "magnet:?xt=urn:btih:$hash" +
            "&dn=Sample%20Release" +
            "&tr=udp%3A%2F%2Ftracker.one%3A80%2Fannounce" +
            "&tr=https%3A%2F%2Ftracker.two%2Fannounce" +
            "&tr=udp%3A%2F%2Ftracker.one%3A80%2Fannounce" +
            "&tr=http%3A%2F%2Ftracker.three%3A6969%2Fannounce"

        val meta = TorrentLinkParser.parseMagnetUri(magnet)
        assertNotNull(meta)
        assertEquals(hash.lowercase(), meta!!.infoHash)
        assertEquals("Sample Release", meta.name)
        assertFalse(meta.isPrivate)
        assertEquals(
            listOf(
                "udp://tracker.one:80/announce",
                "https://tracker.two/announce",
                "http://tracker.three:6969/announce"
            ),
            meta.trackers
        )
    }

    @Test
    fun parseMagnetUri_base32Btih_normalizesToLowercaseHex() {
        // 20 bytes: 0x00..0x13
        val raw = ByteArray(20) { it.toByte() }
        val expectedHex = TorrentLinkParser.bytesToHex(raw)
        val base32 = encodeBase32(raw)
        val magnet = "magnet:?xt=urn:btih:$base32&dn=Base32Test"

        val meta = TorrentLinkParser.parseMagnetUri(magnet)
        assertNotNull(meta)
        assertEquals(expectedHex, meta!!.infoHash)
        assertEquals("Base32Test", meta.name)
    }

    @Test
    fun parseMagnetUri_invalidBtih_returnsNull() {
        assertNull(TorrentLinkParser.parseMagnetUri("magnet:?xt=urn:btih:tooshort"))
        assertNull(TorrentLinkParser.parseMagnetUri("https://example.com/file.zip"))
    }

    @Test
    fun parseTorrentBytes_singleFile_computesExactSha1AndTrackers() {
        val infoBytes = bDict(
            "length" to bInt(1048576L),
            "name" to bStr("movie.mp4"),
            "piece length" to bInt(262144L),
            "pieces" to bBytes(ByteArray(20) { 0x11 })
        )
        val expectedHash = sha1Hex(infoBytes)
        val torrentBytes = bDictRaw(
            "announce" to bStr("udp://primary.example:6969/announce"),
            "announce-list" to bList(
                bList(bStr("udp://primary.example:6969/announce"), bStr("https://backup.example/announce")),
                bList(bStr("http://tier2.example/announce"))
            ),
            "info" to infoBytes
        )

        val meta = TorrentLinkParser.parseTorrentBytes(torrentBytes)
        assertNotNull(meta)
        assertEquals(expectedHash, meta!!.infoHash)
        assertEquals("movie.mp4", meta.name)
        assertEquals(1048576L, meta.totalBytes)
        assertFalse(meta.isPrivate)
        assertEquals(1, meta.files.size)
        assertEquals("movie.mp4", meta.files[0].path)
        assertEquals(1048576L, meta.files[0].sizeBytes)
        assertEquals(
            listOf(
                "udp://primary.example:6969/announce",
                "https://backup.example/announce",
                "http://tier2.example/announce"
            ),
            meta.trackers
        )
    }

    @Test
    fun parseTorrentBytes_multiFilePrivate_extractsFilesAndPrivateFlag() {
        val infoBytes = bDict(
            "files" to bList(
                bDict("length" to bInt(100L), "path" to bList(bStr("dir"), bStr("a.txt"))),
                bDict("length" to bInt(250L), "path" to bList(bStr("b.bin")))
            ),
            "name" to bStr("bundle"),
            "piece length" to bInt(16384L),
            "pieces" to bBytes(ByteArray(20) { 0x22 }),
            "private" to bInt(1L)
        )
        val expectedHash = sha1Hex(infoBytes)
        val torrentBytes = bDictRaw(
            "announce" to bStr("https://private.example/announce"),
            "info" to infoBytes
        )

        val meta = TorrentLinkParser.parseTorrentBytes(torrentBytes)
        assertNotNull(meta)
        assertEquals(expectedHash, meta!!.infoHash)
        assertTrue(meta.isPrivate)
        assertEquals(350L, meta.totalBytes)
        assertEquals(2, meta.files.size)
        assertEquals("bundle/dir/a.txt", meta.files[0].path)
        assertEquals(100L, meta.files[0].sizeBytes)
        assertEquals("bundle/b.bin", meta.files[1].path)
        assertEquals(250L, meta.files[1].sizeBytes)
        assertEquals(listOf("https://private.example/announce"), meta.trackers)
    }

    private fun sha1Hex(bytes: ByteArray): String =
        TorrentLinkParser.bytesToHex(MessageDigest.getInstance("SHA-1").digest(bytes))

    private fun encodeBase32(bytes: ByteArray): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        val sb = StringBuilder()
        var buffer = 0
        var bitsLeft = 0
        for (b in bytes) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bitsLeft += 8
            while (bitsLeft >= 5) {
                bitsLeft -= 5
                sb.append(alphabet[(buffer shr bitsLeft) and 0x1F])
            }
        }
        if (bitsLeft > 0) {
            sb.append(alphabet[(buffer shl (5 - bitsLeft)) and 0x1F])
        }
        return sb.toString()
    }

    private fun bInt(value: Long): ByteArray = "i${value}e".toByteArray(StandardCharsets.US_ASCII)

    private fun bStr(value: String): ByteArray = bBytes(value.toByteArray(StandardCharsets.UTF_8))

    private fun bBytes(raw: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("${raw.size}:".toByteArray(StandardCharsets.US_ASCII))
        out.write(raw)
        return out.toByteArray()
    }

    private fun bList(vararg items: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write('l'.code)
        items.forEach { out.write(it) }
        out.write('e'.code)
        return out.toByteArray()
    }

    private fun bDict(vararg pairs: Pair<String, ByteArray>): ByteArray = bDictRaw(*pairs)

    private fun bDictRaw(vararg pairs: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write('d'.code)
        pairs.sortedBy { it.first }.forEach { (k, v) ->
            out.write(bStr(k))
            out.write(v)
        }
        out.write('e'.code)
        return out.toByteArray()
    }
}
