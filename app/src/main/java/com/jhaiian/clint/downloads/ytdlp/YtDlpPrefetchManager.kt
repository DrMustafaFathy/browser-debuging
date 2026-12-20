package com.jhaiian.clint.downloads.ytdlp

import android.content.Context
import com.jhaiian.clint.mediacapture.PageMediaIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

sealed class YtDlpPrefetchState {
    data object Idle : YtDlpPrefetchState()
    data class Loading(val url: String, val videoId: String, val processId: String) : YtDlpPrefetchState()
    data class Ready(val url: String, val videoId: String, val info: YtDlpMediaInfo) : YtDlpPrefetchState()
    data class Error(val url: String, val videoId: String, val error: YtDlpError) : YtDlpPrefetchState()
}

/**
 * Per-tab silent background `yt-dlp` metadata prefetch cache for single YouTube video pages.
 * Always runs cookieless (`cookies = null`, `useBrowserCookies = false`), debounces rapid
 * navigation/Shorts swipes, deduplicates by YouTube video ID, and cancels immediately when
 * the tab navigates away or closes.
 */
object YtDlpPrefetchManager {

    private const val DEBOUNCE_MS = 400L

    private class TabEntry {
        val state = MutableStateFlow<YtDlpPrefetchState>(YtDlpPrefetchState.Idle)
        var job: Job? = null
        var processId: String? = null
        var videoId: String? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val entries = ConcurrentHashMap<String, TabEntry>()

    private fun entryFor(tabId: String): TabEntry = entries.getOrPut(tabId) { TabEntry() }

    fun observe(tabId: String): StateFlow<YtDlpPrefetchState> = entryFor(tabId).state.asStateFlow()

    fun stateFor(tabId: String?): YtDlpPrefetchState =
        if (tabId == null) YtDlpPrefetchState.Idle else entries[tabId]?.state?.value ?: YtDlpPrefetchState.Idle

    /**
     * Called on main-frame / SPA URL updates for a tab.
     * Cancels stale fetches immediately when the canonical YouTube video ID changes or the tab
     * leaves a YouTube video page. Auto-prefetches only for the visible/active tab.
     */
    fun onUrlChanged(
        context: Context,
        tabId: String,
        url: String?,
        isActiveTab: Boolean,
        userAgent: String
    ) {
        val matched = url?.let { YtFbUrlMatcher.extract(it) }
            ?.takeIf { it.platform == MediaPlatform.YOUTUBE && !it.videoId.isNullOrBlank() }
        val videoId = matched?.videoId
        val entry = entryFor(tabId)

        synchronized(entry) {
            if (matched == null || videoId == null) {
                cancelEntryLocked(entry)
                return
            }
            // Same video: never restart on duplicate callbacks, t=, si=, feature=, or #hash.
            if (entry.videoId == videoId) {
                val current = entry.state.value
                if (current is YtDlpPrefetchState.Loading || current is YtDlpPrefetchState.Ready) {
                    return
                }
                if (current is YtDlpPrefetchState.Error) {
                    return
                }
            } else {
                cancelEntryLocked(entry)
            }
            if (!isActiveTab) return
            launchFetchLocked(
                appContext = context.applicationContext,
                entry = entry,
                url = matched.url,
                videoId = videoId,
                userAgent = userAgent,
                debounceMs = DEBOUNCE_MS
            )
        }
    }

    /**
     * Called when switching active tabs so background restored tabs never launch needless
     * `yt-dlp` processes on startup.
     */
    fun onActiveTabChanged(context: Context, tabId: String, url: String?, userAgent: String) {
        val videoId = PageMediaIdentity.youtubeVideoId(url) ?: return
        val matched = url?.let { YtFbUrlMatcher.extract(it) }
            ?.takeIf { it.platform == MediaPlatform.YOUTUBE && it.videoId == videoId } ?: return
        val entry = entryFor(tabId)
        synchronized(entry) {
            val current = entry.state.value
            if (entry.videoId == videoId && (current is YtDlpPrefetchState.Loading || current is YtDlpPrefetchState.Ready || current is YtDlpPrefetchState.Error)) {
                return
            }
            cancelEntryLocked(entry)
            launchFetchLocked(
                appContext = context.applicationContext,
                entry = entry,
                url = matched.url,
                videoId = videoId,
                userAgent = userAgent,
                debounceMs = DEBOUNCE_MS
            )
        }
    }

    /**
     * Attaches the quality picker to an existing in-flight/ready prefetch for [url], or starts
     * an immediate (undebounced) cookieless fetch if Idle or when [forceRetry] is true.
     */
    fun ensureFetch(
        context: Context,
        tabId: String,
        url: String,
        userAgent: String,
        forceRetry: Boolean = false
    ) {
        val matched = YtFbUrlMatcher.extract(url)
            ?.takeIf { it.platform == MediaPlatform.YOUTUBE && !it.videoId.isNullOrBlank() } ?: return
        val videoId = matched.videoId ?: return
        val entry = entryFor(tabId)
        synchronized(entry) {
            if (!forceRetry && entry.videoId == videoId) {
                when (entry.state.value) {
                    is YtDlpPrefetchState.Ready,
                    is YtDlpPrefetchState.Loading -> return
                    is YtDlpPrefetchState.Error,
                    is YtDlpPrefetchState.Idle -> Unit
                }
            }
            cancelEntryLocked(entry)
            launchFetchLocked(
                appContext = context.applicationContext,
                entry = entry,
                url = matched.url,
                videoId = videoId,
                userAgent = userAgent,
                debounceMs = 0L
            )
        }
    }

    fun cancelAndClear(tabId: String) {
        val entry = entries[tabId] ?: return
        synchronized(entry) {
            cancelEntryLocked(entry)
        }
    }

    fun removeTab(tabId: String) {
        val entry = entries.remove(tabId) ?: return
        synchronized(entry) {
            cancelEntryLocked(entry)
        }
    }

    fun cancelAll() {
        val keys = entries.keys.toList()
        for (key in keys) {
            removeTab(key)
        }
    }

    private fun cancelEntryLocked(entry: TabEntry) {
        val pid = entry.processId
        val job = entry.job
        entry.processId = null
        entry.job = null
        entry.videoId = null
        entry.state.value = YtDlpPrefetchState.Idle
        job?.cancel()
        if (pid != null) {
            YtDlpEngine.cancelProcessById(pid)
        }
    }

    private fun launchFetchLocked(
        appContext: Context,
        entry: TabEntry,
        url: String,
        videoId: String,
        userAgent: String,
        debounceMs: Long
    ) {
        val processId = YtDlpEngine.newInfoProcessId()
        entry.videoId = videoId
        entry.processId = processId
        entry.state.value = YtDlpPrefetchState.Loading(url, videoId, processId)
        val launched = scope.launch {
            try {
                if (debounceMs > 0L) delay(debounceMs)
                val result = YtDlpEngine.fetchInfo(
                    context = appContext,
                    rawUrl = url,
                    cookies = null,
                    userAgent = userAgent,
                    referer = url,
                    useBrowserCookies = false,
                    processId = processId
                )
                synchronized(entry) {
                    if (entry.processId != processId) return@synchronized
                    entry.processId = null
                    entry.job = null
                    entry.state.value = when (result) {
                        is YtDlpInfoResult.Success -> YtDlpPrefetchState.Ready(url, videoId, result.info)
                        is YtDlpInfoResult.Failure -> YtDlpPrefetchState.Error(url, videoId, result.error)
                    }
                }
            } catch (_: CancellationException) {
                // Cancelled cleanly by navigation, tab close, or manual clear.
            } catch (e: Throwable) {
                synchronized(entry) {
                    if (entry.processId != processId) return@synchronized
                    entry.processId = null
                    entry.job = null
                    entry.state.value = YtDlpPrefetchState.Error(
                        url,
                        videoId,
                        YtDlpOutputParser.classifyError(e.message)
                    )
                }
            }
        }
        entry.job = launched
    }
}
