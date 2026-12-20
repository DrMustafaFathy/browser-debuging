package com.jhaiian.clint.downloads.torrent

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class TrackerPeer(
    val ip: String,
    val port: Int,
    val isIpv6: Boolean
)

data class TrackerAnnounceResult(
    val peers: List<TrackerPeer> = emptyList(),
    val intervalSeconds: Long? = null,
    val complete: Int? = null,
    val incomplete: Int? = null,
    val failureReason: String? = null
)

/**
 * Pure-Kotlin BEP 3 HTTPS tracker request/response helpers.
 * Kept Android-free for fast JVM unit testing.
 */
object HttpsTrackerProtocol {

    private const val MIN_INTERVAL_SECONDS = 60L
    private const val MAX_BACKOFF_SECONDS = 900L
    private const val HEX_UPPER = "0123456789ABCDEF"

    /**
     * Percent-encodes raw bytes per RFC 3986 / BEP 3 using uppercase `%XX` for non-unreserved bytes.
     * Never decodes or re-encodes binary hashes as UTF-8 strings.
     */
    fun percentEncodeBytes(raw: ByteArray): String {
        val sb = StringBuilder(raw.size * 3)
        for (b in raw) {
            val v = b.toInt() and 0xFF
            if (isUnreserved(v)) {
                sb.append(v.toChar())
            } else {
                sb.append('%')
                sb.append(HEX_UPPER[v ushr 4])
                sb.append(HEX_UPPER[v and 0x0F])
            }
        }
        return sb.toString()
    }

    private fun isUnreserved(byteVal: Int): Boolean =
        (byteVal in 'A'.code..'Z'.code) ||
            (byteVal in 'a'.code..'z'.code) ||
            (byteVal in '0'.code..'9'.code) ||
            byteVal == '-'.code ||
            byteVal == '_'.code ||
            byteVal == '.'.code ||
            byteVal == '~'.code

    fun isTlsOrBioFailure(message: String?): Boolean {
        if (message.isNullOrBlank()) return false
        val lower = message.lowercase()
        return lower.contains("bio routines") ||
            lower.contains("init fail") ||
            lower.contains("ssl") ||
            lower.contains("tls") ||
            lower.contains("handshake") ||
            lower.contains("certificate") ||
            lower.contains("x509") ||
            lower.contains("openssl")
    }

    fun buildAnnounceUrl(
        trackerUrl: String,
        infoHashBytes: ByteArray,
        peerIdBytes: ByteArray,
        port: Int,
        downloaded: Long,
        left: Long,
        event: String? = null,
        numwant: Int = 50
    ): String {
        require(infoHashBytes.size == 20) { "info_hash must be exactly 20 bytes" }
        require(peerIdBytes.size == 20) { "peer_id must be exactly 20 bytes" }
        val safePort = port.coerceIn(1, 65535)
        val sep = if (trackerUrl.contains('?')) {
            if (trackerUrl.endsWith('?') || trackerUrl.endsWith('&')) "" else "&"
        } else {
            "?"
        }
        return buildString {
            append(trackerUrl)
            append(sep)
            append("info_hash=").append(percentEncodeBytes(infoHashBytes))
            append("&peer_id=").append(percentEncodeBytes(peerIdBytes))
            append("&port=").append(safePort)
            append("&uploaded=0")
            append("&downloaded=").append(downloaded.coerceAtLeast(0L))
            append("&left=").append(left.coerceAtLeast(0L))
            append("&compact=1")
            append("&numwant=").append(numwant.coerceIn(1, 200))
            if (!event.isNullOrBlank()) {
                append("&event=").append(event)
            }
        }
    }

    fun decodeTrackerResponse(data: ByteArray): TrackerAnnounceResult {
        val dict = try {
            Bencode.decodeDict(data)
        } catch (e: Exception) {
            return TrackerAnnounceResult(failureReason = "Invalid bencode response: ${e.message}")
        }

        val failureReason = dict.getString("failure reason")?.takeIf { it.isNotBlank() }
        val interval = dict.getInt("interval")
        val complete = dict.getInt("complete")?.toInt()
        val incomplete = dict.getInt("incomplete")?.toInt()
        if (failureReason != null) {
            return TrackerAnnounceResult(
                peers = emptyList(),
                intervalSeconds = interval,
                complete = complete,
                incomplete = incomplete,
                failureReason = failureReason
            )
        }

        val peers = LinkedHashSet<TrackerPeer>()
        // Compact IPv4 `peers` (6 bytes per peer) or dict-list `peers` fallback.
        when (val peersValue = dict.entries["peers"]) {
            is BencodeBytes -> decodeCompactIpv4Peers(peersValue.value, peers)
            is BencodeList -> decodeDictPeers(peersValue.items, peers)
            else -> Unit
        }
        // Compact IPv6 `peers6` (18 bytes per peer).
        dict.getBytes("peers6")?.let { decodeCompactIpv6Peers(it, peers) }

        return TrackerAnnounceResult(
            peers = peers.toList(),
            intervalSeconds = interval,
            complete = complete,
            incomplete = incomplete,
            failureReason = null
        )
    }

    private fun decodeCompactIpv4Peers(raw: ByteArray, out: MutableSet<TrackerPeer>) {
        var offset = 0
        while (offset + 6 <= raw.size) {
            val a = raw[offset].toInt() and 0xFF
            val b = raw[offset + 1].toInt() and 0xFF
            val c = raw[offset + 2].toInt() and 0xFF
            val d = raw[offset + 3].toInt() and 0xFF
            val port = ((raw[offset + 4].toInt() and 0xFF) shl 8) or (raw[offset + 5].toInt() and 0xFF)
            if (port in 1..65535 && !(a == 0 && b == 0 && c == 0 && d == 0)) {
                out.add(TrackerPeer(ip = "$a.$b.$c.$d", port = port, isIpv6 = false))
            }
            offset += 6
        }
    }

    private fun decodeCompactIpv6Peers(raw: ByteArray, out: MutableSet<TrackerPeer>) {
        var offset = 0
        while (offset + 18 <= raw.size) {
            val addrBytes = raw.copyOfRange(offset, offset + 16)
            val port = ((raw[offset + 16].toInt() and 0xFF) shl 8) or (raw[offset + 17].toInt() and 0xFF)
            if (port in 1..65535 && addrBytes.any { it != 0.toByte() }) {
                val ip = runCatching { InetAddress.getByAddress(addrBytes).hostAddress }.getOrNull()
                if (!ip.isNullOrBlank()) {
                    out.add(TrackerPeer(ip = ip, port = port, isIpv6 = true))
                }
            }
            offset += 18
        }
    }

    private fun decodeDictPeers(items: List<BencodeValue>, out: MutableSet<TrackerPeer>) {
        for (item in items) {
            val entry = item as? BencodeDict ?: continue
            val ip = entry.getString("ip")?.trim().orEmpty()
            val port = entry.getInt("port")?.toInt() ?: continue
            if (ip.isNotEmpty() && port in 1..65535) {
                out.add(TrackerPeer(ip = ip, port = port, isIpv6 = ip.contains(':')))
            }
        }
    }

    fun nextSuccessDelaySeconds(intervalFromTracker: Long?): Long =
        maxOf(MIN_INTERVAL_SECONDS, intervalFromTracker ?: MIN_INTERVAL_SECONDS)

    fun nextFailureBackoffSeconds(consecutiveFailures: Int): Long {
        val shift = (consecutiveFailures - 1).coerceIn(0, 4)
        return (MIN_INTERVAL_SECONDS shl shift).coerceAtMost(MAX_BACKOFF_SECONDS)
    }

    fun generatePeerId(prefix: String = "-CB1300-"): ByteArray {
        val out = ByteArray(20)
        val prefixBytes = prefix.toByteArray(Charsets.US_ASCII)
        val copyLen = minOf(prefixBytes.size, 8)
        System.arraycopy(prefixBytes, 0, out, 0, copyLen)
        val randomBytes = ByteArray(20 - copyLen)
        SecureRandom().nextBytes(randomBytes)
        val chars = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
        for (i in randomBytes.indices) {
            out[copyLen + i] = chars[(randomBytes[i].toInt() and 0xFF) % chars.length].code.toByte()
        }
        return out
    }
}

/**
 * Android-native TLS BEP 3 fallback client for `https://` trackers that fail inside libtorrent4j's
 * bundled OpenSSL with BIO/init/TLS errors.
 *
 * Uses OkHttp with full standard TLS certificate verification and never alters process-wide env vars.
 */
class HttpsTrackerFallback(
    private val httpClient: OkHttpClient = defaultClient()
) {

    data class AnnounceParams(
        val infoHash: String,
        val trackerUrl: String,
        val port: Int,
        val downloadedBytes: Long,
        val leftBytes: Long
    )

    private data class ThrottleState(
        var nextAllowedAtMs: Long = 0L,
        var consecutiveFailures: Int = 0,
        var hasAnnouncedStarted: Boolean = false
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val throttleStates = ConcurrentHashMap<String, ThrottleState>()
    private val activeJobs = ConcurrentHashMap<String, MutableSet<Job>>()
    private val peerIds = ConcurrentHashMap<String, ByteArray>()

    fun scheduleIfNeeded(
        params: AnnounceParams,
        onInjectPeer: (infoHash: String, peer: TrackerPeer) -> Boolean
    ) {
        val normalizedHash = params.infoHash.lowercase()
        val trackerUrl = params.trackerUrl.trim()
        if (!trackerUrl.startsWith("https://", ignoreCase = true)) return
        if (normalizedHash.length != 40) return

        val key = "$normalizedHash|$trackerUrl"
        val now = System.currentTimeMillis()
        val state = throttleStates.getOrPut(key) { ThrottleState() }
        if (now < state.nextAllowedAtMs) return
        // Optimistically reserve window so rapid duplicate alerts don't spam the tracker.
        state.nextAllowedAtMs = now + 60_000L

        val job = scope.launch {
            executeAnnounce(normalizedHash, key, state, params, onInjectPeer)
        }
        val bucket = activeJobs.getOrPut(normalizedHash) { ConcurrentHashMap.newKeySet() }
        bucket.add(job)
        job.invokeOnCompletion {
            bucket.remove(job)
            if (bucket.isEmpty()) activeJobs.remove(normalizedHash, bucket)
        }
    }

    private suspend fun executeAnnounce(
        infoHash: String,
        throttleKey: String,
        state: ThrottleState,
        params: AnnounceParams,
        onInjectPeer: (infoHash: String, peer: TrackerPeer) -> Boolean
    ) {
        val infoHashBytes = runCatching { TorrentLinkParser.hexToBytes(infoHash) }.getOrNull() ?: return
        if (infoHashBytes.size != 20) return
        val peerId = peerIds.getOrPut(infoHash) { HttpsTrackerProtocol.generatePeerId() }
        val event = if (!state.hasAnnouncedStarted) "started" else null
        val port = if (params.port in 1..65535) params.port else 6881
        val announceUrl = HttpsTrackerProtocol.buildAnnounceUrl(
            trackerUrl = params.trackerUrl,
            infoHashBytes = infoHashBytes,
            peerIdBytes = peerId,
            port = port,
            downloaded = params.downloadedBytes,
            left = params.leftBytes,
            event = event
        )

        var httpCode = -1
        try {
            val request = Request.Builder()
                .url(announceUrl)
                .header("User-Agent", "ClintBrowser/1.3")
                .header("Accept", "*/*")
                .get()
                .build()
            httpClient.newCall(request).execute().use { response ->
                httpCode = response.code
                if (!response.isSuccessful) {
                    recordFailure(state, params.trackerUrl, "http_$httpCode", httpCode)
                    return
                }
                val bodyBytes = response.body.bytes()
                val decoded = HttpsTrackerProtocol.decodeTrackerResponse(bodyBytes)
                if (decoded.failureReason != null) {
                    recordFailure(state, params.trackerUrl, decoded.failureReason, httpCode)
                    return
                }
                state.hasAnnouncedStarted = true
                state.consecutiveFailures = 0
                val delaySec = HttpsTrackerProtocol.nextSuccessDelaySeconds(decoded.intervalSeconds)
                state.nextAllowedAtMs = System.currentTimeMillis() + delaySec * 1000L

                var injected = 0
                // Inject IPv4 peers first so dual-stack/IPv4-only networks always connect cleanly.
                val sortedPeers = decoded.peers.sortedBy { if (it.isIpv6) 1 else 0 }
                for (peer in sortedPeers) {
                    val ok = runCatching { onInjectPeer(infoHash, peer) }.getOrDefault(false)
                    if (ok) injected++
                }
                Log.i(
                    TAG,
                    "https_fallback url=${params.trackerUrl} httpCode=$httpCode peersInjected=$injected " +
                        "seeds=${decoded.complete ?: -1} leechers=${decoded.incomplete ?: -1}"
                )
            }
        } catch (e: Exception) {
            recordFailure(state, params.trackerUrl, e.message ?: e.javaClass.simpleName, httpCode)
            // Small yield keeps coroutine cancellation responsive during rapid stop/pause.
            delay(10L)
        }
        // Keep map tidy if caller cancelled while running.
        if (throttleStates[throttleKey] == null) return
    }

    private fun recordFailure(state: ThrottleState, url: String, reason: String, httpCode: Int) {
        state.consecutiveFailures += 1
        val backoffSec = HttpsTrackerProtocol.nextFailureBackoffSeconds(state.consecutiveFailures)
        state.nextAllowedAtMs = System.currentTimeMillis() + backoffSec * 1000L
        Log.w(TAG, "https_fallback url=$url httpCode=$httpCode error=$reason backoffSec=$backoffSec")
    }

    fun cancelForHash(infoHash: String) {
        val normalized = infoHash.lowercase()
        activeJobs.remove(normalized)?.forEach { it.cancel() }
        val prefix = "$normalized|"
        throttleStates.keys.removeIf { it.startsWith(prefix) }
        peerIds.remove(normalized)
    }

    fun shutdown() {
        activeJobs.values.forEach { set -> set.forEach { it.cancel() } }
        activeJobs.clear()
        throttleStates.clear()
        peerIds.clear()
        scope.cancel()
    }

    companion object {
        private const val TAG = "TorrentEngine"

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }
}
