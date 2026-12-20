package com.jhaiian.clint.mediacapture

import android.content.SharedPreferences
import android.webkit.JavascriptInterface
import org.json.JSONObject
import com.jhaiian.clint.util.get

class MediaScanBridge(
    private val prefs: SharedPreferences,
    private val tabIdProvider: () -> String?,
    private val onNavigationChanged: ((String, String) -> Unit)? = null
) {

    @JavascriptInterface
    fun isEnabled(): Boolean = prefs[MediaCapturePrefs.ENABLED]

    @JavascriptInterface
    fun report(payload: String?) {
        if (payload.isNullOrEmpty() || payload.length > MAX_PAYLOAD_CHARS || !isEnabled()) return
        val tabId = tabIdProvider() ?: return
        val message = runCatching { JSONObject(payload) }.getOrNull() ?: return
        val items = message.optJSONArray("items") ?: return
        val candidates = (0 until minOf(items.length(), MAX_CANDIDATES)).mapNotNull { index ->
            val item = items.optJSONObject(index) ?: return@mapNotNull null
            val url = item.optString("u").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            PageMediaCandidate(
                url = url,
                label = item.optString("l").takeIf { it.isNotBlank() },
                language = item.optString("g").takeIf { it.isNotBlank() },
                isTrack = item.optBoolean("tr", false)
            )
        }
        if (candidates.isEmpty()) return
        MediaCaptureDetector.onPageMediaFound(
            tabId,
            MediaCaptureStore.pageUrlFor(tabId),
            message.optString("f").takeIf { it.isNotBlank() },
            message.optString("ua").takeIf { it.isNotBlank() },
            candidates
        )
    }

    @JavascriptInterface
    fun reportActiveVideo(payload: String?) {
        if (payload.isNullOrEmpty() || payload.length > 32_768 || !isEnabled()) return
        val tabId = tabIdProvider() ?: return
        val json = runCatching { JSONObject(payload) }.getOrNull() ?: return
        val pageUrl = json.optString("f").takeIf { it.isNotBlank() } ?: MediaCaptureStore.pageUrlFor(tabId).orEmpty()
        val srcsArray = json.optJSONArray("srcs")
        val srcs = buildSet {
            if (srcsArray != null) {
                for (i in 0 until minOf(srcsArray.length(), 16)) {
                    srcsArray.optString(i).takeIf { it.isNotBlank() }?.let(::add)
                }
            }
        }
        val poster = json.optString("poster").takeIf { it.isNotBlank() }.orEmpty()
        val rawTitle = json.optString("title").trim().take(240)
        val width = json.optInt("w", 0).takeIf { it > 0 }
        val height = json.optInt("h", 0).takeIf { it > 0 }
        val sourceKey = PageMediaIdentity.canonicalKey(pageUrl)
            ?: srcs.firstOrNull { FacebookMediaFilter.isHttpUrl(it) }?.let { FacebookMediaFilter.stripRangeParams(it) }
            ?: poster.takeIf { it.isNotBlank() }
            ?: "${width ?: 0}x${height ?: 0}:$rawTitle"
        val now = System.currentTimeMillis()
        val previous = MediaCaptureStore.activeContextFor(tabId)
        val title = if (rawTitle.isNotBlank()) {
            rawTitle
        } else if (previous != null && previous.sourceKey == sourceKey) {
            previous.title
        } else {
            ""
        }
        val switchedAt = if (previous == null || previous.sourceKey != sourceKey) now else previous.switchedAtMillis
        MediaCaptureStore.updateActiveContext(
            tabId,
            ActiveVideoContext(
                pageUrl = pageUrl,
                sourceKey = sourceKey,
                activeSrcs = srcs,
                poster = poster,
                title = title,
                width = width,
                height = height,
                switchedAtMillis = switchedAt,
                updatedAtMillis = now
            )
        )
    }

    @JavascriptInterface
    fun onSpaNavigation(url: String?) {
        if (url.isNullOrBlank()) return
        val tabId = tabIdProvider() ?: return
        onNavigationChanged?.invoke(tabId, url)
    }

    companion object {
        const val NAME = "ClintMediaBridge"
        const val ASSET = "media_scanner.js"
        const val RESCAN_SCRIPT = "window.__clintMediaScan&&window.__clintMediaScan({full:true});"
        private const val MAX_PAYLOAD_CHARS = 1_000_000
        private const val MAX_CANDIDATES = 200
    }
}
