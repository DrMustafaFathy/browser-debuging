package com.jhaiian.clint.downloads.torrent

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.AlertListener
import org.libtorrent4j.AnnounceEntry
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.Sha1Hash
import org.libtorrent4j.TcpEndpoint
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.TorrentStatus
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.alerts.FileErrorAlert
import org.libtorrent4j.alerts.ListenSucceededAlert
import org.libtorrent4j.alerts.MetadataReceivedAlert
import org.libtorrent4j.alerts.SaveResumeDataAlert
import org.libtorrent4j.alerts.SocketType
import org.libtorrent4j.alerts.TorrentAlert
import org.libtorrent4j.alerts.TorrentFinishedAlert
import org.libtorrent4j.alerts.TrackerErrorAlert
import org.libtorrent4j.alerts.TrackerReplyAlert
import org.libtorrent4j.swig.settings_pack
import org.libtorrent4j.swig.torrent_flags_t
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Clean LibreTorrent-style singleton wrapping `libtorrent4j:2.1.0-38`.
 *
 * - Normal peer exchange runs unthrottled while actively downloading.
 * - Enforces strict zero post-completion retention via [TorrentCompletionPolicy]:
 *   immediately pauses, removes from session keeping downloaded files intact, and deletes `.fastresume`.
 * - Automatically delegates `https://` tracker TLS/BIO errors to [HttpsTrackerFallback].
 */
object TorrentEngine {

    private const val TAG = "TorrentEngine"
    private const val DHT_BOOTSTRAP_NODES =
        "router.bittorrent.com:6881,router.utorrent.com:6881,dht.transmissionbt.com:6881,dht.aelitis.com:6881,dht.libtorrent.org:25401"
    private const val STATUS_POLL_INTERVAL_MS = 5_000L
    private const val RESUME_SAVE_EVERY_TICKS = 6 // ~30s instead of every 5s
    private const val METADATA_TIMEOUT_MS = 60_000L
    private const val WARM_PREVIEW_TTL_MS = 120_000L
    private const val NETWORK_REOPEN_DEBOUNCE_MS = 2_000L
    private const val MAX_PROACTIVE_HTTPS_TRACKERS = 5
    private const val DEFAULT_ANNOUNCE_PORT = 6881
    private const val MIXED_MODE_PREFER_TCP = 0
    // libtorrent settings_pack::enc_policy: pe_forced=0, pe_enabled=1, pe_disabled=2
    private const val ENC_POLICY_ENABLED = 1
    // libtorrent settings_pack::enc_level: pe_plaintext=1, pe_rc4=2, pe_both=3
    private const val ENC_LEVEL_BOTH = 3
    private const val UTP_TARGET_DELAY_WIFI_MS = 100
    private const val UTP_TARGET_DELAY_CELL_MS = 250
    private const val UTP_MIN_TIMEOUT_WIFI_MS = 500
    private const val UTP_MIN_TIMEOUT_CELL_MS = 1000
    private const val UTP_LOSS_MULT_WIFI = 50
    private const val UTP_LOSS_MULT_CELL = 75

    private val VERIFIED_ALERT_TYPES = intArrayOf(
        AlertType.ADD_TORRENT.swig(),
        AlertType.METADATA_RECEIVED.swig(),
        AlertType.METADATA_FAILED.swig(),
        AlertType.STATE_CHANGED.swig(),
        AlertType.TORRENT_FINISHED.swig(),
        AlertType.TORRENT_ERROR.swig(),
        AlertType.FILE_ERROR.swig(),
        AlertType.TRACKER_REPLY.swig(),
        AlertType.TRACKER_ERROR.swig(),
        AlertType.LISTEN_SUCCEEDED.swig(),
        AlertType.LISTEN_FAILED.swig(),
        AlertType.SAVE_RESUME_DATA.swig(),
        AlertType.SAVE_RESUME_DATA_FAILED.swig(),
        AlertType.TORRENT_REMOVED.swig()
    )

    interface Listener {
        fun onProgress(progress: TorrentProgress)
        fun onCompleted(infoHash: String, wantedDoneBytes: Long, wantedTotalBytes: Long, saveDir: String)
        fun onError(infoHash: String, message: String)
    }

    private val sessionMutex = Mutex()
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpsFallback = HttpsTrackerFallback()

    @Volatile private var appContext: Context? = null
    @Volatile private var sessionManager: SessionManager? = null
    @Volatile private var alertListener: AlertListener? = null
    @Volatile private var pollJob: Job? = null
    @Volatile private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var lastNetworkId: String = ""
    @Volatile private var lastNetworkReopenMs: Long = 0L
    private val activeListenPort = AtomicInteger(0)
    private val hasIpv4TcpListenPort = AtomicBoolean(false)
    private val pollTick = AtomicInteger(0)

    private val listeners = ConcurrentHashMap<String, Listener>()
    private val pendingMetadata = ConcurrentHashMap<String, CompletableDeferred<TorrentMetadata>>()
    private val warmPreviewDirs = ConcurrentHashMap<String, File>()
    private val warmPreviewJobs = ConcurrentHashMap<String, Job>()
    private val activeSaveDirs = ConcurrentHashMap<String, String>()
    private val activeTrackers = ConcurrentHashMap<String, List<String>>()
    private val pendingSelectedIndices = ConcurrentHashMap<String, List<Int>>()
    private val trackerStatusText = ConcurrentHashMap<String, String>()
    private val lastErrorText = ConcurrentHashMap<String, String>()
    private val announcedHashes = ConcurrentHashMap.newKeySet<String>()
    private val privateHashes = ConcurrentHashMap.newKeySet<String>()
    private val completedHashes = ConcurrentHashMap.newKeySet<String>()
    private val finalizingHashes = ConcurrentHashMap.newKeySet<String>()
    private val previewHashes = ConcurrentHashMap.newKeySet<String>()

    fun markCompleted(infoHash: String) {
        completedHashes.add(infoHash.lowercase())
    }

    fun clearCompletedMarker(infoHash: String) {
        val hash = infoHash.lowercase()
        completedHashes.remove(hash)
        finalizingHashes.remove(hash)
    }

    private suspend fun ensureSession(context: Context): SessionManager {
        appContext = context.applicationContext
        sessionManager?.let { if (it.isRunning) return it }
        return sessionMutex.withLock {
            val ctx = context.applicationContext
            appContext = ctx
            sessionManager?.let { if (it.isRunning) return@withLock it }

            val isCellular = isCellularActive(ctx)
            val settings = buildSessionSettings(isCellular)

            val sm = SessionManager()
            val listener = createAlertListener()
            activeListenPort.set(0)
            hasIpv4TcpListenPort.set(false)
            sm.addListener(listener)
            sm.start(SessionParams(settings))
            sessionManager = sm
            alertListener = listener
            registerNetworkCallback(ctx)
            startSnapshotPoller()
            Log.i(TAG, "session_started listenPort=${activeListenPort.get()} dht=true cellular=$isCellular")
            sm
        }
    }

    private fun buildSessionSettings(isCellular: Boolean): SettingsPack = SettingsPack().apply {
        activeDownloads(4)
        activeSeeds(0)
        activeLimit(8)
        connectionsLimit(400)
        setEnableDht(true)
        setString(settings_pack.string_types.dht_bootstrap_nodes.swigValue(), DHT_BOOTSTRAP_NODES)
        setString(settings_pack.string_types.listen_interfaces.swigValue(), "0.0.0.0:0,[::]:0")
        // Announce to all trackers and tiers in parallel to slash startup latency.
        setBoolean(settings_pack.bool_types.announce_to_all_trackers.swigValue(), true)
        setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(), true)
        setBoolean(settings_pack.bool_types.enable_outgoing_tcp.swigValue(), true)
        setBoolean(settings_pack.bool_types.enable_incoming_tcp.swigValue(), true)
        setBoolean(settings_pack.bool_types.enable_outgoing_utp.swigValue(), true)
        setBoolean(settings_pack.bool_types.enable_incoming_utp.swigValue(), true)
        setBoolean(settings_pack.bool_types.enable_ip_notifier.swigValue(), true)
        setBoolean(settings_pack.bool_types.close_redundant_connections.swigValue(), true)
        setBoolean(settings_pack.bool_types.no_connect_privileged_ports.swigValue(), false)
        setBoolean(settings_pack.bool_types.validate_https_trackers.swigValue(), false)
        // Always run DHT immediately (not only when trackers fail) with wider parallel lookups.
        setBoolean(settings_pack.bool_types.use_dht_as_fallback.swigValue(), false)
        setBoolean(settings_pack.bool_types.dht_aggressive_lookups.swigValue(), true)
        // Faster connection ramp-up, higher BDP request pipeline, and quicker turnover of slow peers.
        setInteger(settings_pack.int_types.connection_speed.swigValue(), 100)
        setInteger(settings_pack.int_types.torrent_connect_boost.swigValue(), 80)
        setInteger(settings_pack.int_types.handshake_timeout.swigValue(), 15)
        setInteger(settings_pack.int_types.num_want.swigValue(), 100)
        setInteger(settings_pack.int_types.peer_connect_timeout.swigValue(), 7)
        setInteger(settings_pack.int_types.tracker_completion_timeout.swigValue(), 15)
        setInteger(settings_pack.int_types.tracker_receive_timeout.swigValue(), 10)
        setInteger(settings_pack.int_types.max_concurrent_http_announces.swigValue(), 32)
        setInteger(settings_pack.int_types.request_timeout.swigValue(), 15)
        setInteger(settings_pack.int_types.request_queue_time.swigValue(), 5)
        setInteger(settings_pack.int_types.max_out_request_queue.swigValue(), 1000)
        setInteger(settings_pack.int_types.max_allowed_in_request_queue.swigValue(), 1000)
        setInteger(settings_pack.int_types.peer_turnover.swigValue(), 8)
        setInteger(settings_pack.int_types.peer_turnover_cutoff.swigValue(), 90)
        setInteger(settings_pack.int_types.peer_turnover_interval.swigValue(), 120)
        setInteger(settings_pack.int_types.max_peerlist_size.swigValue(), 3000)
        setInteger(settings_pack.int_types.max_queued_disk_bytes.swigValue(), 4 * 1024 * 1024)
        setInteger(settings_pack.int_types.min_reconnect_time.swigValue(), 5)
        setInteger(settings_pack.int_types.max_failcount.swigValue(), 3)
        setInteger(settings_pack.int_types.active_dht_limit.swigValue(), 88)
        setInteger(settings_pack.int_types.active_tracker_limit.swigValue(), 1600)
        setInteger(settings_pack.int_types.active_lsd_limit.swigValue(), 60)
        setInteger(settings_pack.int_types.dht_announce_interval.swigValue(), 120)
        setInteger(settings_pack.int_types.dht_max_peers_reply.swigValue(), 100)
        setInteger(settings_pack.int_types.dht_search_branching.swigValue(), 8)
        applyTransportProfile(this, isCellular)
    }

    /**
     * Applies transport-dependent settings identically on startup and on Wi-Fi/cellular switches:
     * - Disables LAN/CGNAT multicast overhead (LSD/UPnP/NAT-PMP) on mobile data.
     * - Stops preferring UDP trackers on cellular so HTTP/HTTPS trackers race immediately.
     * - Widens uTP LEDBAT delay/timeout tolerances so 4G/5G jitter does not collapse throughput.
     * - Enables MSE/PE (preferring full RC4 on cellular) to resist carrier DPI throttling without
     *   dropping peers that only support plaintext.
     */
    private fun applyTransportProfile(pack: SettingsPack, isCellular: Boolean) {
        pack.setBoolean(settings_pack.bool_types.enable_lsd.swigValue(), !isCellular)
        pack.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), !isCellular)
        pack.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), !isCellular)
        pack.setBoolean(settings_pack.bool_types.prefer_udp_trackers.swigValue(), !isCellular)
        pack.setInteger(settings_pack.int_types.mixed_mode_algorithm.swigValue(), MIXED_MODE_PREFER_TCP)
        pack.setInteger(
            settings_pack.int_types.utp_target_delay.swigValue(),
            if (isCellular) UTP_TARGET_DELAY_CELL_MS else UTP_TARGET_DELAY_WIFI_MS
        )
        pack.setInteger(
            settings_pack.int_types.utp_min_timeout.swigValue(),
            if (isCellular) UTP_MIN_TIMEOUT_CELL_MS else UTP_MIN_TIMEOUT_WIFI_MS
        )
        pack.setInteger(
            settings_pack.int_types.utp_loss_multiplier.swigValue(),
            if (isCellular) UTP_LOSS_MULT_CELL else UTP_LOSS_MULT_WIFI
        )
        pack.setInteger(settings_pack.int_types.out_enc_policy.swigValue(), ENC_POLICY_ENABLED)
        pack.setInteger(settings_pack.int_types.in_enc_policy.swigValue(), ENC_POLICY_ENABLED)
        pack.setInteger(settings_pack.int_types.allowed_enc_level.swigValue(), ENC_LEVEL_BOTH)
        pack.setBoolean(settings_pack.bool_types.prefer_rc4.swigValue(), isCellular)
    }

    private fun isCellularActive(context: Context): Boolean = runCatching<Boolean> {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return@runCatching false
        val active = cm.activeNetwork ?: return@runCatching false
        val caps = cm.getNetworkCapabilities(active) ?: return@runCatching false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }.getOrDefault(false)

    private fun registerNetworkCallback(context: Context) {
        if (networkCallback != null) return
        val cm = runCatching<ConnectivityManager?> {
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        }.getOrNull() ?: return
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                handleNetworkShift(context, network)
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val transport = when {
                    networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
                    networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELLULAR"
                    else -> "OTHER"
                }
                val id = "${network.networkHandle}:$transport"
                if (id != lastNetworkId) {
                    handleNetworkShift(context, network)
                }
            }
        }
        runCatching {
            cm.registerNetworkCallback(req, cb)
            networkCallback = cb
        }.onFailure { err ->
            Log.w(TAG, "network_callback_register_failed err=${err.message}")
        }
    }

    private fun handleNetworkShift(context: Context, network: Network) {
        val sm = sessionManager ?: return
        if (!sm.isRunning) return
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val caps = cm?.getNetworkCapabilities(network)
        val isCellular = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true &&
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == false
        val transport = when {
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "WIFI"
            isCellular -> "CELLULAR"
            else -> "OTHER"
        }
        val netId = "${network.networkHandle}:$transport"
        val now = System.currentTimeMillis()
        if (netId == lastNetworkId || now - lastNetworkReopenMs < NETWORK_REOPEN_DEBOUNCE_MS) return
        val isFirstSeen = lastNetworkId.isEmpty()
        lastNetworkId = netId
        lastNetworkReopenMs = now
        if (isFirstSeen) return

        engineScope.launch {
            runCatching {
                val patch = SettingsPack().apply {
                    applyTransportProfile(this, isCellular)
                }
                sm.applySettings(patch)
                sm.reopenNetworkSockets()
                Log.i(TAG, "network_shifted transport=$transport reopen_sockets=true")
                for (hash in listeners.keys) {
                    if (hash in completedHashes || hash in previewHashes) continue
                    findHandle(sm, hash)?.let { handle ->
                        handle.forceReannounce()
                        handle.forceDHTAnnounce()
                    }
                    scheduleProactiveHttpsFallback(hash, activeTrackers[hash].orEmpty())
                }
            }.onFailure { err ->
                Log.w(TAG, "network_shift_reopen_failed err=${err.message}")
            }
        }
    }

    private fun startSnapshotPoller() {
        pollJob?.cancel()
        pollTick.set(0)
        pollJob = engineScope.launch {
            while (isActive) {
                delay(STATUS_POLL_INTERVAL_MS)
                emitSnapshots()
            }
        }
    }

    private fun emitSnapshots() {
        val sm = sessionManager ?: return
        if (!sm.isRunning) return
        val saveResumeTick = pollTick.incrementAndGet() % RESUME_SAVE_EVERY_TICKS == 0
        val dhtNodes = runCatching<Long> { sm.dhtNodes() }.getOrDefault(0L)
        for ((hash, listener) in listeners) {
            if (hash in completedHashes || hash in previewHashes) continue
            val handle = findHandle(sm, hash) ?: continue
            if (!handle.isValid) continue
            val status = runCatching<TorrentStatus> { handle.status() }.getOrNull() ?: continue
            val wantedTotal = status.totalWanted()
            val wantedDone = status.totalWantedDone()
            val totalDone = status.totalDone()
            val isFinished = status.isFinished
            val isSeed = status.isSeeding
            val saveDir = activeSaveDirs[hash].orEmpty()

            if (TorrentCompletionPolicy.shouldFinalizeAndRemove(
                    isFinishedAlert = false,
                    isFinished = isFinished,
                    isSeed = isSeed,
                    totalWantedBytes = wantedTotal,
                    totalWantedDoneBytes = wantedDone
                )
            ) {
                finalizeCompletedTorrent(hash, wantedDone, wantedTotal, "status_poll")
                continue
            }

            val mappedState = mapState(status)
            val downRate = status.downloadPayloadRate().toLong().coerceAtLeast(0L)
            val seeds = status.numSeeds()
            val peers = status.numPeers()
            val listSeeds = status.listSeeds()
            val listPeers = status.listPeers()
            val pct = if (wantedTotal > 0L) (wantedDone * 100L / wantedTotal) else 0L
            val transportTag = appContext?.let { if (isCellularActive(it)) "CELL" else "WIFI" } ?: "UNK"

            Log.i(
                TAG,
                "snapshot hash=$hash net=$transportTag state=$mappedState progress=$pct% downRate=$downRate " +
                    "S/P=$seeds/$peers listS/listP=$listSeeds/$listPeers dhtNodes=$dhtNodes " +
                    "listenPort=${activeListenPort.get()} wantedDone/wantedTotal=$wantedDone/$wantedTotal saveDir=$saveDir"
            )

            listener.onProgress(
                TorrentProgress(
                    infoHash = hash,
                    state = mappedState,
                    wantedDoneBytes = wantedDone,
                    wantedTotalBytes = wantedTotal,
                    totalDoneBytes = totalDone,
                    downloadRateBps = downRate,
                    diagnostics = TorrentDiagnostics(
                        seeds = seeds,
                        peers = peers,
                        listSeeds = listSeeds,
                        listPeers = listPeers,
                        dhtNodes = dhtNodes,
                        listenPort = activeListenPort.get(),
                        trackerStatus = trackerStatusText[hash].orEmpty(),
                        lastError = lastErrorText[hash],
                        activeTrackers = activeTrackers[hash]?.size ?: 0
                    ),
                    saveDir = saveDir,
                    errorMessage = lastErrorText[hash]
                )
            )
            if (saveResumeTick && mappedState == TorrentState.Downloading) {
                runCatching { handle.saveResumeData() }
            }
        }
    }

    private fun mapState(status: TorrentStatus): TorrentState = when (status.state()) {
        TorrentStatus.State.CHECKING_FILES,
        TorrentStatus.State.CHECKING_RESUME_DATA -> TorrentState.Checking
        TorrentStatus.State.DOWNLOADING_METADATA -> TorrentState.FetchingMetadata
        TorrentStatus.State.DOWNLOADING -> TorrentState.Downloading
        TorrentStatus.State.FINISHED,
        TorrentStatus.State.SEEDING -> TorrentState.Downloading // Never expose a post-completion upload state; completion guard finalizes immediately.
        else -> TorrentState.Queued
    }

    /**
     * Fetches metadata for a magnet link while keeping the session warm.
     * On success, holds the paused warm handle with metadata + peers intact so [startOrResume]
     * starts instantly without re-fetching metadata. Call [releasePreview] if the user cancels.
     */
    suspend fun fetchMagnetMetadata(
        context: Context,
        magnetUri: String,
        timeoutMs: Long = METADATA_TIMEOUT_MS
    ): TorrentMetadata = withContext(Dispatchers.IO) {
        val parsed = TorrentLinkParser.parseMagnetUri(magnetUri)
            ?: throw IllegalArgumentException("Invalid magnet link")
        val hash = parsed.infoHash.lowercase()
        val sm = ensureSession(context)

        // Cancel any previous TTL cleanup if re-previewing the same hash.
        warmPreviewJobs.remove(hash)?.cancel()

        val deferred = CompletableDeferred<TorrentMetadata>()
        pendingMetadata[hash] = deferred
        previewHashes.add(hash)

        val tempDir = File(TorrentStorage.metaDir(context), "preview_$hash").apply { mkdirs() }
        var addedPreview = false
        var succeeded = false
        try {
            if (parsed.trackers.isNotEmpty() && !listeners.containsKey(hash)) {
                activeTrackers[hash] = parsed.trackers.distinct()
            }
            val existing = findHandle(sm, hash)
            if (existing == null) {
                sm.download(magnetUri, tempDir, torrent_flags_t())
                addedPreview = true
            }
            findHandle(sm, hash)?.let { handle ->
                ensureTrackers(handle, parsed.trackers, isPrivate = false)
                resumeHandleCleanly(handle, forceAnnounce = announcedHashes.add(hash))
            }
            // Proactively hit https:// trackers via Android TLS without waiting for libtorrent OpenSSL failure.
            scheduleProactiveHttpsFallback(hash, parsed.trackers)

            val metadata = withTimeoutOrNull(timeoutMs) { deferred.await() }
                ?: throw IllegalStateException("Timed out waiting for torrent metadata")

            // Persist metadata bytes if present so future resumes skip magnet fetch.
            metadata.rawTorrentBytes?.let { raw ->
                runCatching { TorrentStorage.saveMetadataBytes(context, hash, raw) }
            }
            succeeded = true
            if (addedPreview) {
                warmPreviewDirs[hash] = tempDir
                warmPreviewJobs[hash] = engineScope.launch {
                    delay(WARM_PREVIEW_TTL_MS)
                    releasePreview(hash)
                }
            }
            metadata.copy(
                trackers = (metadata.trackers + parsed.trackers).distinct()
            )
        } finally {
            pendingMetadata.remove(hash)
            if (!succeeded) {
                previewHashes.remove(hash)
                if (!listeners.containsKey(hash)) {
                    activeTrackers.remove(hash)
                    announcedHashes.remove(hash)
                }
                httpsFallback.cancelForHash(hash)
                if (addedPreview) {
                    findHandle(sm, hash)?.let { handle ->
                        runCatching {
                            handle.unsetFlags(TorrentFlags.AUTO_MANAGED)
                            handle.pause()
                            sm.remove(handle)
                        }
                    }
                    TorrentStorage.deleteResumeData(context, hash)
                    runCatching { tempDir.deleteRecursively() }
                }
            }
        }
    }

    /**
     * Releases a warm magnet preview handle when the user dismisses/cancels the preview dialog.
     * Safe to call even if [startOrResume] already adopted the handle.
     */
    fun releasePreview(infoHash: String) {
        val hash = infoHash.lowercase()
        warmPreviewJobs.remove(hash)?.cancel()
        val tempDir = warmPreviewDirs.remove(hash)
        if (listeners.containsKey(hash)) {
            previewHashes.remove(hash)
            return
        }
        if (!previewHashes.remove(hash) && tempDir == null) return
        activeTrackers.remove(hash)
        announcedHashes.remove(hash)
        httpsFallback.cancelForHash(hash)
        val sm = sessionManager
        if (sm != null && sm.isRunning) {
            findHandle(sm, hash)?.let { handle ->
                runCatching {
                    handle.unsetFlags(TorrentFlags.AUTO_MANAGED)
                    handle.pause()
                    sm.remove(handle)
                }
            }
        }
        appContext?.let { ctx -> TorrentStorage.deleteResumeData(ctx, hash) }
        tempDir?.let { dir -> runCatching { dir.deleteRecursively() } }
        Log.i(TAG, "preview_released hash=$hash")
    }

    /**
     * Starts or resumes a torrent download with validated storage, preserved trackers,
     * and exact per-file priorities. Never re-adds torrents already marked completed.
     */
    suspend fun startOrResume(
        context: Context,
        source: TorrentSource,
        listener: Listener
    ): Result<File> = withContext(Dispatchers.IO) {
        val hash = source.infoHash.lowercase()
        if (hash in completedHashes) {
            Log.i(TAG, "skip_readd_completed hash=$hash")
            return@withContext Result.failure(IllegalStateException("Torrent already completed"))
        }
        if (source.selectedIndices.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("At least one file must be selected"))
        }

        val preferredDir = source.saveDir.takeIf { it.isNotBlank() }?.let { File(it) }
        val saveDir = TorrentStorage.resolveSaveDir(context, preferredDir)
        if (!TorrentStorage.ensureAndProbeRandomAccess(saveDir)) {
            return@withContext Result.failure(IllegalStateException("Save directory is not random-access writable: ${saveDir.absolutePath}"))
        }

        val sm = runCatching { ensureSession(context) }.getOrElse { return@withContext Result.failure(it) }
        // Adopt any warm preview handle without removing it.
        warmPreviewJobs.remove(hash)?.cancel()
        val adoptedPreviewDir = warmPreviewDirs.remove(hash)
        previewHashes.remove(hash)

        listeners[hash] = listener
        activeSaveDirs[hash] = saveDir.absolutePath
        pendingSelectedIndices[hash] = source.selectedIndices
        if (source.isPrivate) {
            privateHashes.add(hash)
        } else {
            privateHashes.remove(hash)
        }
        val initialTrackers = source.trackers.distinct()
        activeTrackers[hash] = initialTrackers
        lastErrorText.remove(hash)

        try {
            val rawBytes = source.torrentFilePath?.let { path ->
                val f = File(path)
                if (f.isFile && f.length() > 0L) runCatching { f.readBytes() }.getOrNull() else null
            } ?: TorrentStorage.readMetadataBytes(context, hash)

            val existing = findHandle(sm, hash)
            if (existing != null && existing.isValid) {
                val ti = runCatching<TorrentInfo?> { existing.torrentFile() }.getOrNull()
                if (ti != null) {
                    applyFilePriorities(existing, ti, source.selectedIndices)
                }
                val currentPath = runCatching<String?> { existing.savePath() }.getOrNull().orEmpty()
                if (adoptedPreviewDir != null || (currentPath.isNotBlank() && currentPath != saveDir.absolutePath)) {
                    runCatching { existing.moveStorage(saveDir.absolutePath) }
                }
                ensureTrackers(existing, initialTrackers, source.isPrivate)
                resumeHandleCleanly(existing, forceAnnounce = true)
                announcedHashes.add(hash)
                scheduleProactiveHttpsFallback(hash, initialTrackers)
                adoptedPreviewDir?.let { dir -> runCatching { dir.deleteRecursively() } }
                Log.i(
                    TAG,
                    "resumed_existing hash=$hash adoptedPreview=${adoptedPreviewDir != null} " +
                        "hasMeta=${ti != null} saveDir=${saveDir.absolutePath}"
                )
                return@withContext Result.success(saveDir)
            }

            val resumeFile = TorrentStorage.resumeFile(context, hash).takeIf { it.isFile && it.length() > 0L }
            val mergedTrackers: List<String>
            if (rawBytes != null) {
                val ti = TorrentInfo.bdecode(rawBytes)
                val priorities = buildFilePriorities(ti, source.selectedIndices)
                    ?: return@withContext Result.failure(IllegalArgumentException("File selection does not match torrent metadata"))
                mergedTrackers = initialTrackers
                sm.download(ti, saveDir, resumeFile, priorities, emptyList<TcpEndpoint>(), torrent_flags_t())
            } else {
                val parsedMagnet = TorrentLinkParser.parseMagnetUri(source.sourceUri)
                    ?: return@withContext Result.failure(IllegalStateException("Missing torrent metadata and invalid magnet URI"))
                mergedTrackers = LinkedHashSet<String>().apply {
                    addAll(initialTrackers)
                    addAll(parsedMagnet.trackers)
                }.toList()
                activeTrackers[hash] = mergedTrackers
                sm.download(source.sourceUri, saveDir, torrent_flags_t())
            }

            findHandle(sm, hash)?.let { handle ->
                val ti = runCatching<TorrentInfo?> { handle.torrentFile() }.getOrNull()
                if (ti != null) {
                    applyFilePriorities(handle, ti, source.selectedIndices)
                }
                ensureTrackers(handle, mergedTrackers, source.isPrivate)
                resumeHandleCleanly(handle, forceAnnounce = announcedHashes.add(hash))
            }
            scheduleProactiveHttpsFallback(hash, mergedTrackers)
            Log.i(
                TAG,
                "started hash=$hash trackers=${mergedTrackers.size} selected=${source.selectedIndices.size} " +
                    "saveDir=${saveDir.absolutePath} private=${source.isPrivate}"
            )
            Result.success(saveDir)
        } catch (e: Exception) {
            Log.e(TAG, "start_failed hash=$hash err=${e.message}", e)
            Result.failure(e)
        }
    }

    fun pause(infoHash: String) {
        val hash = infoHash.lowercase()
        announcedHashes.remove(hash)
        httpsFallback.cancelForHash(hash)
        val sm = sessionManager ?: return
        val handle = findHandle(sm, hash) ?: return
        if (!handle.isValid) return
        runCatching {
            handle.saveResumeData()
            handle.unsetFlags(TorrentFlags.AUTO_MANAGED)
            handle.pause()
            Log.i(TAG, "paused hash=$hash")
        }
    }

    fun getTorrentFiles(infoHash: String): List<TorrentFileEntry>? {
        val hash = infoHash.lowercase()
        val sm = sessionManager ?: return null
        if (!sm.isRunning) return null
        val handle = findHandle(sm, hash) ?: return null
        val ti = runCatching<TorrentInfo?> { handle.torrentFile() }.getOrNull() ?: return null
        val files = ti.files()
        val count = files.numFiles()
        if (count <= 0) return null
        val priorities = runCatching<Array<Priority>?> { handle.filePriorities() }.getOrNull()
        val pendingSet = pendingSelectedIndices[hash]?.toSet()
        return (0 until count).map { idx ->
            val selected = when {
                priorities != null && idx < priorities.size -> priorities[idx] != Priority.IGNORE
                pendingSet != null -> idx in pendingSet
                else -> true
            }
            val rawPath = runCatching<String> { files.filePath(idx) }.getOrDefault("")
                .ifBlank { runCatching<String> { files.fileName(idx) }.getOrDefault("file_$idx") }
            val size = runCatching<Long> { files.fileSize(idx) }.getOrDefault(0L).coerceAtLeast(0L)
            TorrentFileEntry(index = idx, path = rawPath, sizeBytes = size, selected = selected)
        }
    }

    fun updateFileSelection(infoHash: String, selectedIndices: List<Int>): Long? {
        val hash = infoHash.lowercase()
        val normalized = selectedIndices.distinct().sorted()
        if (normalized.isEmpty()) return null
        pendingSelectedIndices[hash] = normalized
        val sm = sessionManager ?: return null
        if (!sm.isRunning) return null
        val handle = findHandle(sm, hash) ?: return null
        val ti = runCatching<TorrentInfo?> { handle.torrentFile() }.getOrNull() ?: return null
        val priorities = buildFilePriorities(ti, normalized) ?: return null
        handle.prioritizeFiles(priorities)
        runCatching { handle.saveResumeData() }
        val files = ti.files()
        val wantedBytes = normalized.sumOf { idx ->
            if (idx in 0 until files.numFiles()) runCatching<Long> { files.fileSize(idx) }.getOrDefault(0L).coerceAtLeast(0L)
            else 0L
        }
        Log.i(TAG, "updated_file_selection hash=$hash selected=${normalized.size}/${files.numFiles()} wanted=$wantedBytes")
        return wantedBytes
    }

    fun remove(context: Context, infoHash: String, keepFiles: Boolean = true) {
        val hash = infoHash.lowercase()
        warmPreviewJobs.remove(hash)?.cancel()
        warmPreviewDirs.remove(hash)?.let { dir -> runCatching { dir.deleteRecursively() } }
        previewHashes.remove(hash)
        announcedHashes.remove(hash)
        httpsFallback.cancelForHash(hash)
        listeners.remove(hash)
        activeSaveDirs.remove(hash)
        activeTrackers.remove(hash)
        pendingSelectedIndices.remove(hash)
        privateHashes.remove(hash)
        trackerStatusText.remove(hash)
        lastErrorText.remove(hash)
        finalizingHashes.remove(hash)

        val sm = sessionManager
        if (sm != null && sm.isRunning) {
            val handle = findHandle(sm, hash)
            if (handle != null && handle.isValid) {
                runCatching {
                    handle.unsetFlags(TorrentFlags.AUTO_MANAGED)
                    handle.pause()
                    // Remove without file-deletion flags so downloaded files stay intact on completion.
                    sm.remove(handle)
                    Log.i(TAG, "removed hash=$hash keepFiles=$keepFiles")
                }
            }
        }
        TorrentStorage.deleteResumeData(context, hash)
        if (!keepFiles) {
            TorrentStorage.deleteMetadata(context, hash)
        }
    }

    private fun finalizeCompletedTorrent(
        infoHash: String,
        wantedDoneBytes: Long,
        wantedTotalBytes: Long,
        reason: String
    ) {
        val hash = infoHash.lowercase()
        if (hash in previewHashes) return
        // Idempotent per-hash completion lock.
        if (!finalizingHashes.add(hash)) return
        if (!completedHashes.add(hash)) {
            finalizingHashes.remove(hash)
            return
        }
        Log.i(TAG, "finalizing_completed hash=$hash reason=$reason wantedDone=$wantedDoneBytes wantedTotal=$wantedTotalBytes")
        httpsFallback.cancelForHash(hash)

        val saveDir = activeSaveDirs[hash].orEmpty()
        val listener = listeners.remove(hash)

        // 1. Persist Completed state, update queue/UI, cancel ongoing & post finished notification.
        runCatching {
            listener?.onCompleted(hash, wantedDoneBytes, wantedTotalBytes, saveDir)
        }.onFailure { err ->
            Log.e(TAG, "completion_callback_error hash=$hash err=${err.message}")
        }

        // 2. Unset AUTO_MANAGED and pause handle.
        val sm = sessionManager
        if (sm != null && sm.isRunning) {
            val handle = findHandle(sm, hash)
            if (handle != null && handle.isValid) {
                runCatching {
                    handle.unsetFlags(TorrentFlags.AUTO_MANAGED)
                    handle.pause()
                }
                // 3. Remove from SessionManager keeping downloaded files intact.
                runCatching {
                    sm.remove(handle)
                }.onFailure { err ->
                    Log.w(TAG, "remove_after_complete_failed hash=$hash err=${err.message}")
                }
            }
        }

        // 4. Delete .fastresume so restarts never re-add this completed torrent.
        appContext?.let { ctx ->
            TorrentStorage.deleteResumeData(ctx, hash)
        }
        activeSaveDirs.remove(hash)
        activeTrackers.remove(hash)
        pendingSelectedIndices.remove(hash)
        privateHashes.remove(hash)
        announcedHashes.remove(hash)
        trackerStatusText.remove(hash)
        lastErrorText.remove(hash)
        Log.i(TAG, "completed_and_removed hash=$hash")
    }

    private fun buildFilePriorities(ti: TorrentInfo, selectedIndices: List<Int>): Array<Priority>? {
        val count = ti.numFiles()
        if (count <= 0) return null
        val selectedSet = selectedIndices.toSet()
        val validSelection = selectedSet.any { it in 0 until count }
        if (!validSelection) return null
        return Array(count) { idx ->
            if (idx in selectedSet) Priority.DEFAULT else Priority.IGNORE
        }
    }

    private fun applyFilePriorities(handle: TorrentHandle, ti: TorrentInfo, selectedIndices: List<Int>) {
        val priorities = buildFilePriorities(ti, selectedIndices) ?: return
        if (priorities.size == ti.numFiles()) {
            handle.prioritizeFiles(priorities)
        }
    }

    private fun ensureTrackers(handle: TorrentHandle, trackers: List<String>, isPrivate: Boolean) {
        if (trackers.isEmpty()) return
        val existing = runCatching<Set<String>> {
            handle.trackers().map { it.url() }.toSet()
        }.getOrDefault(emptySet<String>())
        trackers.distinct().forEach { url ->
            if (url.isNotBlank() && url !in existing) {
                if (!isPrivate || existing.isEmpty()) {
                    runCatching { handle.addTracker(AnnounceEntry(url)) }
                }
            }
        }
    }

    private fun scheduleProactiveHttpsFallback(hash: String, trackers: List<String>) {
        if (trackers.isEmpty()) return
        val httpsTrackers = trackers.filter { it.startsWith("https://", ignoreCase = true) }
            .distinct()
            .take(MAX_PROACTIVE_HTTPS_TRACKERS)
        if (httpsTrackers.isEmpty()) return
        val port = activeListenPort.get().takeIf { it in 1..65535 } ?: DEFAULT_ANNOUNCE_PORT
        val sm = sessionManager
        val status = if (sm != null && sm.isRunning) {
            findHandle(sm, hash)?.let { runCatching<TorrentStatus> { it.status() }.getOrNull() }
        } else null
        val downloaded = status?.totalDone() ?: 0L
        val wanted = status?.totalWanted() ?: 0L
        val left = (wanted - (status?.totalWantedDone() ?: 0L)).coerceAtLeast(0L)
        for (url in httpsTrackers) {
            httpsFallback.scheduleIfNeeded(
                HttpsTrackerFallback.AnnounceParams(
                    infoHash = hash,
                    trackerUrl = url,
                    port = port,
                    downloadedBytes = downloaded,
                    leftBytes = left
                )
            ) { targetHash, peer ->
                val activeSm = sessionManager ?: return@scheduleIfNeeded false
                val targetHandle = findHandle(activeSm, targetHash) ?: return@scheduleIfNeeded false
                targetHandle.swig().connect_peer(TcpEndpoint(peer.ip, peer.port).swig())
                true
            }
        }
    }

    private fun resumeHandleCleanly(handle: TorrentHandle, forceAnnounce: Boolean) {
        handle.unsetFlags(TorrentFlags.PAUSED)
        handle.unsetFlags(TorrentFlags.STOP_WHEN_READY)
        handle.unsetFlags(TorrentFlags.UPLOAD_MODE)
        handle.unsetFlags(TorrentFlags.DISABLE_DHT)
        handle.resume()
        if (forceAnnounce) {
            handle.forceReannounce()
            handle.forceDHTAnnounce()
        }
    }

    private fun findHandle(sm: SessionManager, infoHash: String): TorrentHandle? = runCatching {
        val handle = sm.find(Sha1Hash.parseHex(infoHash.lowercase()))
        if (handle != null && handle.isValid) handle else null
    }.getOrNull()

    private fun createAlertListener(): AlertListener = object : AlertListener {
        override fun types(): IntArray = VERIFIED_ALERT_TYPES

        override fun alert(alert: Alert<*>) {
            when (alert.type()) {
                AlertType.LISTEN_SUCCEEDED -> {
                    val a = alert as ListenSucceededAlert
                    val port = a.port()
                    if (a.socketType() == SocketType.TCP && port in 1..65535) {
                        if (a.address()?.isV4 == true) {
                            activeListenPort.set(port)
                            hasIpv4TcpListenPort.set(true)
                        } else if (!hasIpv4TcpListenPort.get()) {
                            activeListenPort.compareAndSet(0, port)
                        }
                    }
                    Log.i(
                        TAG,
                        "listen_succeeded addr=${a.address()} port=$port type=${a.socketType()} activeListenPort=${activeListenPort.get()}"
                    )
                }
                AlertType.LISTEN_FAILED -> {
                    Log.w(TAG, "listen_failed msg=${alert.message()}")
                }
                AlertType.ADD_TORRENT -> {
                    val h = (alert as? TorrentAlert<*>)?.handle()
                    if (h != null && h.isValid) {
                        val hash = h.infoHash().toHex().lowercase()
                        Log.i(TAG, "add_torrent hash=$hash msg=${alert.message()}")
                        if (hash in previewHashes) {
                            ensureTrackers(h, activeTrackers[hash].orEmpty(), isPrivate = false)
                            resumeHandleCleanly(h, forceAnnounce = announcedHashes.add(hash))
                        } else if (listeners.containsKey(hash) && hash !in completedHashes) {
                            val ti = runCatching<TorrentInfo?> { h.torrentFile() }.getOrNull()
                            if (ti != null) {
                                pendingSelectedIndices[hash]?.let { applyFilePriorities(h, ti, it) }
                            }
                            ensureTrackers(h, activeTrackers[hash].orEmpty(), isPrivate = hash in privateHashes)
                            resumeHandleCleanly(h, forceAnnounce = announcedHashes.add(hash))
                        }
                    }
                }
                AlertType.METADATA_RECEIVED -> {
                    val a = alert as MetadataReceivedAlert
                    val h = a.handle() ?: return
                    if (!h.isValid) return
                    val hash = h.infoHash().toHex().lowercase()
                    val ti = runCatching<TorrentInfo?> { h.torrentFile() }.getOrNull() ?: return
                    if (hash in previewHashes) {
                        // Pause preview immediately and ignore all files so zero unwanted bytes are written
                        // while the warm handle + metadata wait for user selection in the preview dialog.
                        runCatching {
                            val count = ti.numFiles()
                            if (count > 0) {
                                h.prioritizeFiles(Array(count) { Priority.IGNORE })
                            }
                            h.unsetFlags(TorrentFlags.AUTO_MANAGED)
                            h.pause()
                        }
                    } else if (listeners.containsKey(hash) && hash !in completedHashes) {
                        pendingSelectedIndices[hash]?.let { applyFilePriorities(h, ti, it) }
                    }
                    // TorrentInfo.bencode() does not exist in libtorrent4j:2.1.0-38.
                    val files = (0 until ti.numFiles()).map { idx ->
                        TorrentFileEntry(
                            index = idx,
                            path = ti.files().filePath(idx),
                            sizeBytes = ti.files().fileSize(idx),
                            selected = true
                        )
                    }
                    val totalBytes = files.sumOf { it.sizeBytes }
                    val trackers = runCatching<List<String>> {
                        h.trackers().mapNotNull { entry ->
                            entry.url()?.takeIf { url -> url.isNotBlank() }
                        }.distinct()
                    }.getOrDefault(emptyList<String>())
                    val metadata = TorrentMetadata(
                        infoHash = hash,
                        name = ti.name().ifBlank { hash },
                        totalBytes = totalBytes,
                        files = files,
                        trackers = trackers,
                        isPrivate = ti.isPrivate,
                        rawTorrentBytes = null
                    )
                    Log.i(TAG, "metadata_received hash=$hash name=${metadata.name} files=${files.size} totalBytes=$totalBytes")
                    pendingMetadata[hash]?.complete(metadata)
                }
                AlertType.METADATA_FAILED -> {
                    val h = (alert as? TorrentAlert<*>)?.handle() ?: return
                    val hash = h.infoHash().toHex().lowercase()
                    val msg: String = alert.message().orEmpty()
                    Log.w(TAG, "metadata_failed hash=$hash err=$msg")
                    pendingMetadata[hash]?.completeExceptionally(IllegalStateException("Metadata failed: $msg"))
                }
                AlertType.STATE_CHANGED -> {
                    val h = (alert as? TorrentAlert<*>)?.handle() ?: return
                    val hash = h.infoHash().toHex().lowercase()
                    Log.i(TAG, "state_changed hash=$hash msg=${alert.message()}")
                }
                AlertType.TORRENT_FINISHED -> {
                    val a = alert as TorrentFinishedAlert
                    val h = a.handle() ?: return
                    if (!h.isValid) return
                    val hash = h.infoHash().toHex().lowercase()
                    if (hash in previewHashes) return
                    val status = runCatching<TorrentStatus> { h.status() }.getOrNull() ?: return
                    val wantedTotal = status.totalWanted()
                    val wantedDone = status.totalWantedDone()
                    if (TorrentCompletionPolicy.shouldFinalizeAndRemove(
                            isFinishedAlert = true,
                            isFinished = status.isFinished,
                            isSeed = status.isSeeding,
                            totalWantedBytes = wantedTotal,
                            totalWantedDoneBytes = wantedDone
                        )
                    ) {
                        finalizeCompletedTorrent(hash, wantedDone, wantedTotal, "TORRENT_FINISHED")
                    }
                }
                AlertType.TRACKER_REPLY -> {
                    val a = alert as TrackerReplyAlert
                    val h = a.handle() ?: return
                    val hash = h.infoHash().toHex().lowercase()
                    trackerStatusText[hash] = "OK (${a.numPeers()} peers)"
                    Log.i(TAG, "tracker_reply hash=$hash url=${a.trackerUrl()} peers=${a.numPeers()}")
                }
                AlertType.TRACKER_ERROR -> {
                    val a = alert as TrackerErrorAlert
                    val h = a.handle() ?: return
                    val hash = h.infoHash().toHex().lowercase()
                    val url = a.trackerUrl().orEmpty()
                    val code: Int = a.error().value
                    val errText: String = a.errorMessage().orEmpty()
                    val msg: String = errText.ifBlank { a.error().message.orEmpty() }
                    trackerStatusText[hash] = "Tracker error ($code)"
                    Log.w(TAG, "tracker_error hash=$hash url=$url code=$code msg=$msg")

                    if (url.startsWith("https://", ignoreCase = true) &&
                        HttpsTrackerProtocol.isTlsOrBioFailure(msg)
                    ) {
                        val status = runCatching<TorrentStatus> { h.status() }.getOrNull()
                        val port = activeListenPort.get().takeIf { it in 1..65535 } ?: DEFAULT_ANNOUNCE_PORT
                        val downloaded = status?.totalDone() ?: 0L
                        val wanted = status?.totalWanted() ?: 0L
                        val left = (wanted - (status?.totalWantedDone() ?: 0L)).coerceAtLeast(0L)
                        httpsFallback.scheduleIfNeeded(
                            HttpsTrackerFallback.AnnounceParams(
                                infoHash = hash,
                                trackerUrl = url,
                                port = port,
                                downloadedBytes = downloaded,
                                leftBytes = left
                            )
                        ) { targetHash, peer ->
                            val sm = sessionManager ?: return@scheduleIfNeeded false
                            val targetHandle = findHandle(sm, targetHash) ?: return@scheduleIfNeeded false
                            targetHandle.swig().connect_peer(TcpEndpoint(peer.ip, peer.port).swig())
                            true
                        }
                    }
                }
                AlertType.FILE_ERROR -> {
                    val a = alert as FileErrorAlert
                    val h = a.handle() ?: return
                    val hash = h.infoHash().toHex().lowercase()
                    val errMsg: String = a.error().message.orEmpty()
                    val msg: String = "File error: $errMsg"
                    lastErrorText[hash] = msg
                    Log.e(TAG, "file_error hash=$hash file=${a.filename()} msg=$errMsg")
                    if (hash !in previewHashes) listeners[hash]?.onError(hash, msg)
                }
                AlertType.TORRENT_ERROR -> {
                    val h = (alert as? TorrentAlert<*>)?.handle() ?: return
                    val hash = h.infoHash().toHex().lowercase()
                    val msg: String = "Torrent error: ${alert.message().orEmpty()}"
                    lastErrorText[hash] = msg
                    Log.e(TAG, "torrent_error hash=$hash msg=$msg")
                    if (hash !in previewHashes) listeners[hash]?.onError(hash, msg)
                }
                AlertType.SAVE_RESUME_DATA -> {
                    val a = alert as SaveResumeDataAlert
                    val h = a.handle() ?: return
                    val hash = h.infoHash().toHex().lowercase()
                    if (hash in completedHashes || hash in previewHashes) return
                    val ctx = appContext ?: return
                    runCatching {
                        val buf = AddTorrentParams.writeResumeDataBuf(a.params())
                        val dest = TorrentStorage.resumeFile(ctx, hash)
                        val tmp = File(dest.parentFile, "${dest.name}.tmp")
                        tmp.writeBytes(buf)
                        tmp.renameTo(dest)
                    }.onFailure { err ->
                        Log.w(TAG, "save_resume_failed hash=$hash err=${err.message}")
                    }
                }
                AlertType.SAVE_RESUME_DATA_FAILED -> {
                    val h = (alert as? TorrentAlert<*>)?.handle() ?: return
                    val hash = h.infoHash().toHex().lowercase()
                    Log.w(TAG, "save_resume_data_failed hash=$hash msg=${alert.message()}")
                }
                AlertType.TORRENT_REMOVED -> {
                    Log.i(TAG, "torrent_removed msg=${alert.message()}")
                }
                else -> Unit
            }
        }
    }
}
