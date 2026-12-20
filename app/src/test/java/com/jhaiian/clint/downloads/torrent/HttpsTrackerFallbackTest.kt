package com.jhaiian.clint.downloads.torrent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

class HttpsTrackerFallbackTest {

    @Test
    fun percentEncodeBytes_encodesBinaryInfoHashWithUppercaseHex() {
        val raw = byteArrayOf(
            0x12, 0x34, 0x56, 0xAB.toByte(), 0xCD.toByte(), 0xEF.toByte(),
            'A'.code.toByte(), 'z'.code.toByte(), '0'.code.toByte(),
            '-'.code.toByte(), '_'.code.toByte(), '.'.code.toByte(), '~'.code.toByte(),
            0x00, 0xFF.toByte(), 0x20, 0x0A, 0x2F, 0x3A, 0x7F
        )
        assertEquals(
            "%124V%AB%CD%EFAz0-_.~%00%FF%20%0A%2F%3A%7F",
            HttpsTrackerProtocol.percentEncodeBytes(raw)
        )
    }

    @Test
    fun buildAnnounceUrl_appendsQueryCorrectlyWithExistingParams() {
        val hash = ByteArray(20) { if (it == 0) 0xAB.toByte() else 0x01 }
        val peerId = "-CL1000-012345678901".toByteArray(StandardCharsets.US_ASCII)
        val url = HttpsTrackerProtocol.buildAnnounceUrl(
            trackerUrl = "https://tracker.example/announce?passkey=abc",
            infoHashBytes = hash,
            peerIdBytes = peerId,
            port = 51413,
            downloaded = 1234L,
            left = 5678L,
            event = "started",
            numwant = 50
        )

        assertTrue(url.startsWith("https://tracker.example/announce?passkey=abc&info_hash=%AB"))
        assertTrue(url.contains("&peer_id=-CL1000-012345678901"))
        assertTrue(url.contains("&port=51413"))
        assertTrue(url.contains("&uploaded=0"))
        assertTrue(url.contains("&downloaded=1234"))
        assertTrue(url.contains("&left=5678"))
        assertTrue(url.contains("&compact=1"))
        assertTrue(url.contains("&event=started"))
    }

    @Test
    fun decodeTrackerResponse_parsesCompactIpv4AndIpv6Peers() {
        val ipv4Bytes = byteArrayOf(
            // 192.0.2.10:6881 (0x1A, 0xE1)
            192.toByte(), 0, 2, 10, 0x1A, 0xE1.toByte(),
            // 198.51.100.7:51413 (0xC8, 0xD5)
            198.toByte(), 51, 100, 7, 0xC8.toByte(), 0xD5.toByte()
        )
        // 2001:db8::1 port 6889 (0x1A, 0xE9)
        val ipv6Bytes = byteArrayOf(
            0x20, 0x01, 0x0D, 0xB8.toByte(), 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 1,
            0x1A, 0xE9.toByte()
        )
        val body = bDict(
            "complete" to bInt(4L),
            "incomplete" to bInt(9L),
            "interval" to bInt(1800L),
            "peers" to bBytes(ipv4Bytes),
            "peers6" to bBytes(ipv6Bytes)
        )

        val result = HttpsTrackerProtocol.decodeTrackerResponse(body)
        assertNull(result.failureReason)
        assertEquals(1800L, result.intervalSeconds)
        assertEquals(4, result.complete)
        assertEquals(9, result.incomplete)
        assertEquals(3, result.peers.size)
        assertEquals(TrackerPeer("192.0.2.10", 6881, isIpv6 = false), result.peers[0])
        assertEquals(TrackerPeer("198.51.100.7", 51413, isIpv6 = false), result.peers[1])
        assertTrue(result.peers[2].isIpv6)
        assertEquals(6889, result.peers[2].port)
    }

    @Test
    fun decodeTrackerResponse_parsesDictPeerList() {
        val body = bDict(
            "interval" to bInt(900L),
            "peers" to bList(
                bDict(
                    "ip" to bStr("203.0.113.5"),
                    "peer id" to bStr("-TR3000-123456789012"),
                    "port" to bInt(6882L)
                )
            )
        )

        val result = HttpsTrackerProtocol.decodeTrackerResponse(body)
        assertNull(result.failureReason)
        assertEquals(900L, result.intervalSeconds)
        assertEquals(listOf(TrackerPeer("203.0.113.5", 6882, isIpv6 = false)), result.peers)
    }

    @Test
    fun decodeTrackerResponse_parsesFailureReason() {
        val body = bDict("failure reason" to bStr("Torrent not registered"))
        val result = HttpsTrackerProtocol.decodeTrackerResponse(body)
        assertNotNull(result.failureReason)
        assertEquals("Torrent not registered", result.failureReason)
        assertTrue(result.peers.isEmpty())
    }

    @Test
    fun isTlsOrBioFailure_matchesExpectedOpenSslAndTlsErrors() {
        assertTrue(HttpsTrackerProtocol.isTlsOrBioFailure("init fail (BIO routines)"))
        assertTrue(HttpsTrackerProtocol.isTlsOrBioFailure("SSL handshake failed"))
        assertTrue(HttpsTrackerProtocol.isTlsOrBioFailure("certificate verify failed"))
        assertFalse(HttpsTrackerProtocol.isTlsOrBioFailure("connection timed out"))
        assertFalse(HttpsTrackerProtocol.isTlsOrBioFailure(null))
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

    private fun bDict(vararg pairs: Pair<String, ByteArray>): ByteArray {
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
