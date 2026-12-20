package com.jhaiian.clint.browser.delegates

import android.os.Build
import android.Manifest
import android.net.Uri
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.jhaiian.clint.R
import com.jhaiian.clint.browser.MainActivity
import com.jhaiian.clint.downloads.ClintDownloadManager
import com.jhaiian.clint.downloads.DownloadConflictDialogRequest
import com.jhaiian.clint.downloads.DownloadFileHelper
import com.jhaiian.clint.downloads.DownloadItem
import com.jhaiian.clint.downloads.DownloadRequestSubmission
import com.jhaiian.clint.downloads.DownloadStatus
import com.jhaiian.clint.downloads.DownloadsActivity
import com.jhaiian.clint.downloads.ytdlp.MediaPlatform
import com.jhaiian.clint.downloads.ytdlp.YtDlpQualityPickerDialog
import com.jhaiian.clint.downloads.ytdlp.YtFbUrlMatcher
import com.jhaiian.clint.mediacapture.DetectedMedia
import com.jhaiian.clint.mediacapture.MediaCaptureDialog
import com.jhaiian.clint.mediacapture.MediaCaptureEntry
import com.jhaiian.clint.mediacapture.MediaKind
import com.jhaiian.clint.mediacapture.MediaCaptureStore
import com.jhaiian.clint.mediacapture.MediaScanBridge
import com.jhaiian.clint.browser.webview.loadJsAsset
import com.jhaiian.clint.mediacapture.download.HlsSubtitleResolver
import com.jhaiian.clint.mediacapture.download.StreamContainerFormat
import com.jhaiian.clint.mediacapture.download.StreamDownloadRequest
import com.jhaiian.clint.mediacapture.download.StreamOutputNaming
import com.jhaiian.clint.mediacapture.isMediaCaptureManifestBased
import com.jhaiian.clint.mediacapture.audioTrackName
import com.jhaiian.clint.mediacapture.compatibleAudioTracks
import com.jhaiian.clint.mediacapture.mediaCaptureEntryBytes
import com.jhaiian.clint.mediacapture.pickSoleSubtitle
import com.jhaiian.clint.mediacapture.suggestMediaCaptureFilename
import com.jhaiian.clint.settings.downloads.DownloadSettingsKeys
import com.jhaiian.clint.ui.listscreen.ConfirmDialogConfig
import com.jhaiian.clint.ui.showClintSnackbar
import com.jhaiian.clint.ui.theme.ClintComposeTheme
import com.jhaiian.clint.util.formatFileSize
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.webkit.WebSettings
import com.jhaiian.clint.browser.webview.TabMediaControl
import com.jhaiian.clint.downloads.resolveDownloadConflict
import com.jhaiian.clint.lucky.LuckyHandoff
import com.jhaiian.clint.profiles.WebProfiles
import com.jhaiian.clint.util.get
import com.jhaiian.clint.util.copyToClipboard
import com.jhaiian.clint.mediacapture.MediaCapturePrefs

internal fun MainActivity.mountMediaCaptureDialog() {
    val tabId = tabManager.activeTab?.id ?: return
    val webView = tabManager.activeTab?.webView
    val pageUrl = webView?.url ?: ""
    val matchedYtFb = YtFbUrlMatcher.extract(pageUrl)
    if (matchedYtFb?.platform == MediaPlatform.YOUTUBE) {
        val userAgent = webView?.settings?.userAgentString?.takeIf { it.isNotBlank() }
            ?: WebSettings.getDefaultUserAgent(this)
        overlayContent = {
            ClintComposeTheme {
                YtDlpQualityPickerDialog(
                    url = matchedYtFb.url,
                    cookies = null,
                    userAgent = userAgent,
                    referer = pageUrl,
                    useBrowserCookies = false,
                    tabId = tabId,
                    onDismiss = { overlayContent = null },
                    onSelect = { info, option ->
                        overlayContent = null
                        val item = ClintDownloadManager.enqueueYtDlp(
                            context = this@mountMediaCaptureDialog,
                            info = info,
                            option = option,
                            cookies = "",
                            userAgent = userAgent,
                            referer = pageUrl
                        )
                        if (item != null) {
                            showClintSnackbar(
                                message = getString(R.string.mediagrab_started_toast, item.filename),
                                actionLabel = getString(R.string.mediagrab_view_downloads),
                                onAction = { DownloadsActivity.open(this@mountMediaCaptureDialog) }
                            )
                        }
                    }
                )
            }
        }
        return
    }
    val pageTitle = tabManager.activeTab?.title?.takeIf { it.isNotBlank() } ?: pageUrl
    webView?.evaluateJavascript(
        "if(!window.__clintMediaScan){${loadJsAsset(MediaScanBridge.ASSET)}}${MediaScanBridge.RESCAN_SCRIPT}",
        null
    )

    overlayContent = {
        ClintComposeTheme {
            MediaCaptureDialog(
                tabId = tabId,
                onDismiss = { overlayContent = null },
                onCopyLink = { text -> copyMediaCaptureLink(text) },
                onPreviewMediaStarted = {
                    tabManager.activeTab?.webView?.evaluateJavascript(TabMediaControl.PAUSE_SCRIPT, null)
                },
                onDownload = { media, audio, allItems, estimatedBytes, containerExtension ->
                    val activeTitle = MediaCaptureStore.activeContextFor(tabId)?.title
                    val proceed = { showMediaCaptureDownloadDialog(media, audio, pageUrl, pageTitle, allItems, estimatedBytes, containerExtension, activeTitle = activeTitle) }
                    if (!offerMediaRefreshLinkUpdate(media, audio, pageUrl, proceed)) proceed()
                },
                onDownloadSelected = { entries, allItems ->
                    val activeTitle = MediaCaptureStore.activeContextFor(tabId)?.title
                    downloadMediaCaptureSelection(entries, allItems, pageUrl, pageTitle, activeTitle)
                },
                onPlayWithLucky = { media, audio ->
                    tabManager.activeTab?.webView?.evaluateJavascript(TabMediaControl.PAUSE_SCRIPT, null)
                    LuckyHandoff.playMedia(this, media, audio, pageTitle)
                }
            )
        }
    }
}

private fun MainActivity.offerMediaRefreshLinkUpdate(
    media: DetectedMedia,
    audio: DetectedMedia?,
    pageUrl: String,
    onAddNew: () -> Unit
): Boolean {
    val target = refreshLinkTargetFor(media.url, pageUrl) ?: return false
    val existing = ClintDownloadManager.downloadsFlow.value.firstOrNull { it.id == target.downloadId } ?: return false
    if (existing.isStream != isMediaCaptureManifestBased(media)) return false
    offerRefreshLinkUpdate(
        target,
        onUpdate = {
            if (existing.isStream) {
                ClintDownloadManager.updateStreamUrls(existing.id, media.url, audio?.takeIf { media.kind != MediaKind.AUDIO }?.url)
            } else {
                ClintDownloadManager.updateDownloadUrl(
                    existing.id,
                    media.url,
                    mediaCaptureRequestHeader(media, "Referer"),
                    mediaCaptureCookies(media),
                    pageUrl
                )
            }
            overlayContent = null
        },
        onAddNew = onAddNew
    )
    return true
}

private fun MainActivity.copyMediaCaptureLink(text: String) {
    copyToClipboard(getString(R.string.media_capture_link_clip_label), text, getString(R.string.media_capture_link_copied))
}

private fun MainActivity.downloadMediaCaptureSelection(
    entries: List<MediaCaptureEntry>,
    allItems: List<DetectedMedia>,
    pageUrl: String,
    pageTitle: String,
    activeTitle: String? = null
) {
    val single = entries.singleOrNull()
    if (single != null) {
        showMediaCaptureDownloadDialog(single.media, single.audio, pageUrl, pageTitle, allItems, single.estimatedBytes, single.containerExtension, activeTitle = activeTitle)
        return
    }
    if (entries.isEmpty()) return
    showMediaCaptureBatchDialog(entries, allItems, pageUrl, pageTitle, activeTitle)
}

private data class MediaCaptureBatch(
    val entries: List<MediaCaptureEntry>,
    val allItems: List<DetectedMedia>,
    val pageUrl: String,
    val pageTitle: String,
    val activeTitle: String?,
    val userAgent: String,
    val convertTsToMp4: Boolean,
    val submission: DownloadRequestSubmission,
    val skipMeteredPrompt: Boolean = false,
    val usedNames: MutableSet<String> = HashSet()
)

private fun MainActivity.showMediaCaptureBatchDialog(
    entries: List<MediaCaptureEntry>,
    allItems: List<DetectedMedia>,
    pageUrl: String,
    pageTitle: String,
    activeTitle: String? = null
) {
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    val userAgent = WebSettings.getDefaultUserAgent(this)
    val convertTsToMp4 = prefs[MediaCapturePrefs.CONVERT_TS_TO_MP4]
    val sizes = entries.map { mediaCaptureEntryBytes(it) ?: 0L }
    val totalBytes = sizes.sum()
    val hasManifestJobs = entries.any { isMediaCaptureManifestBased(it.media) }
    val hasFileJobs = entries.any { !isMediaCaptureManifestBased(it.media) }

    mountDownloadRequestDialog(
        url = entries.first().media.url,
        onCopyLink = {},
        initialFilename = "",
        contentLengthBytes = totalBytes.takeIf { it > 0L } ?: -1L,
        fileSizeDisplayOverride = totalBytes.takeIf { it > 0L }
            ?.let { getString(R.string.download_dialog_file_size_estimated, formatFileSize(it)) },
        fetchUrl = null,
        fetchUserAgent = userAgent,
        checkStorage = true,
        showOptions = true,
        showStorageInfo = true,
        showSplitAndMultithreading = hasFileJobs,
        showConcurrentSegments = hasManifestJobs,
        initialConcurrentSegments = prefs[DownloadSettingsKeys.STREAM_CONCURRENT_SEGMENTS],
        initialLocationMode = prefs[DownloadSettingsKeys.DOWNLOAD_LOCATION_MODE],
        initialCustomUri = prefs.getString(DownloadSettingsKeys.PREF_DOWNLOAD_CUSTOM_URI, null)?.let { Uri.parse(it) },
        initialRetryEnabled = prefs[DownloadSettingsKeys.RETRY_ENABLED],
        initialUnmeteredOnly = prefs[DownloadSettingsKeys.UNMETERED_ONLY],
        initialSplitParts = prefs[DownloadSettingsKeys.SPLIT_PARTS],
        initialMultithreadingParts = prefs[DownloadSettingsKeys.MULTITHREADING_PARTS],
        initialSpeedLimitAmount = prefs[DownloadSettingsKeys.SPEED_LIMIT_AMOUNT],
        initialSpeedLimitUnit = prefs[DownloadSettingsKeys.SPEED_LIMIT_UNIT],
        batchCount = entries.size,
        largestFileBytes = sizes.max(),
        onSubmit = { submission, dismissDialog, _ ->
            dismissDialog()
            startMediaCaptureBatch(
                MediaCaptureBatch(
                    entries = entries,
                    allItems = allItems,
                    pageUrl = pageUrl,
                    pageTitle = pageTitle,
                    activeTitle = activeTitle,
                    userAgent = userAgent,
                    convertTsToMp4 = convertTsToMp4,
                    submission = submission
                ),
                hasFileJobs
            )
        }
    )
}

private fun MainActivity.startMediaCaptureBatch(batch: MediaCaptureBatch, hasFileJobs: Boolean) {
    if (hasFileJobs && Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
        !isSystemPermissionGranted(Manifest.permission.WRITE_EXTERNAL_STORAGE)
    ) {
        uiState.confirmDialogConfig = ConfirmDialogConfig(
            title = getString(R.string.download_storage_permission_title),
            message = getString(R.string.download_storage_permission_message),
            positiveLabel = getString(R.string.action_allow),
            onPositive = {
                requestSystemPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) { granted ->
                    if (granted) resolveMediaCaptureBatchNetwork(batch, hasFileJobs)
                }
            },
            negativeLabel = getString(R.string.action_cancel)
        )
        return
    }
    resolveMediaCaptureBatchNetwork(batch, hasFileJobs)
}

private fun MainActivity.resolveMediaCaptureBatchNetwork(batch: MediaCaptureBatch, hasFileJobs: Boolean) {
    val submission = batch.submission
    if (!submission.startPaused && submission.unmeteredOnly && hasFileJobs && isNetworkMetered()) {
        uiState.confirmDialogConfig = ConfirmDialogConfig(
            title = getString(R.string.download_metered_warning_title),
            message = getString(R.string.download_metered_warning_message),
            positiveLabel = getString(R.string.action_yes),
            onPositive = {
                runMediaCaptureBatch(batch.copy(submission = submission.copy(unmeteredOnly = false), skipMeteredPrompt = true), 0)
            },
            negativeLabel = getString(R.string.action_no),
            onNegative = { runMediaCaptureBatch(batch.copy(skipMeteredPrompt = true), 0) },
            neutralLabel = getString(R.string.action_cancel)
        )
        return
    }
    runMediaCaptureBatch(batch, 0)
}

private fun MainActivity.runMediaCaptureBatch(batch: MediaCaptureBatch, index: Int) {
    val entry = batch.entries.getOrNull(index)
    if (entry == null) {
        announceMediaCaptureBatch(batch)
        return
    }
    var advanced = false
    val next = {
        if (!advanced) {
            advanced = true
            window.decorView.post { runMediaCaptureBatch(batch, index + 1) }
        }
    }
    resolveMediaCaptureSubtitle(entry.media, batch.pageUrl) { media ->
        val isAudioPrimary = media.kind == MediaKind.AUDIO
        val pairedAudio = if (isMediaCaptureManifestBased(media) && !isAudioPrimary) entry.audio else null
        val filename = batch.uniqueFilename(
            mediaCaptureTargetFilename(
                media = media,
                pairedAudio = pairedAudio,
                allItems = batch.allItems,
                pageTitle = batch.pageTitle,
                containerExtension = entry.containerExtension,
                convertTsToMp4 = batch.convertTsToMp4,
                activeTitle = batch.activeTitle,
                pageUrl = batch.pageUrl
            ),
            media
        )
        submitMediaCaptureDownload(
            media = media,
            pairedAudio = pairedAudio,
            allItems = batch.allItems,
            pageUrl = batch.pageUrl,
            userAgent = batch.userAgent,
            submission = batch.submission.copy(filename = filename),
            knownLengthBytes = media.sizeBytes?.takeIf { it > 0L },
            estimatedBytes = entry.estimatedBytes,
            convertTsToMp4 = batch.convertTsToMp4,
            silent = true,
            skipMeteredPrompt = batch.skipMeteredPrompt,
            dismiss = next,
            onRename = {
                showMediaCaptureDownloadDialog(
                    media, entry.audio, batch.pageUrl, batch.pageTitle, batch.allItems,
                    entry.estimatedBytes, entry.containerExtension, allowQuick = false, activeTitle = batch.activeTitle, onDone = next
                )
            }
        )
    }
}

private fun MainActivity.announceMediaCaptureBatch(batch: MediaCaptureBatch) {
    val submission = batch.submission
    if (!DownloadFileHelper.isCustomLocationAccessible(this, submission.locationMode, submission.customLocationUri)) return
    val count = batch.entries.size
    if (submission.startPaused) {
        showClintSnackbar(
            message = getString(R.string.media_capture_batch_added, count),
            actionLabel = getString(R.string.download_started_view_action),
            onAction = { DownloadsActivity.open(this) }
        )
    } else {
        showClintSnackbar(
            message = getString(R.string.media_capture_batch_started, count),
            actionLabel = getString(R.string.download_started_view_action),
            onAction = { DownloadsActivity.open(this) }
        )
    }
}

private fun MediaCaptureBatch.uniqueFilename(filename: String, media: DetectedMedia): String {
    if (usedNames.add(filename.lowercase(Locale.ROOT))) return filename
    val base = media.height?.takeIf { it > 0 }?.let { withFilenameSuffix(filename, "${it}p") } ?: filename
    if (usedNames.add(base.lowercase(Locale.ROOT))) return base
    var counter = 2
    while (true) {
        val candidate = withFilenameSuffix(base, counter.toString())
        if (usedNames.add(candidate.lowercase(Locale.ROOT))) return candidate
        counter++
    }
}

private fun withFilenameSuffix(filename: String, suffix: String): String {
    val dot = filename.lastIndexOf('.')
    return if (dot > 0) "${filename.substring(0, dot)} ($suffix)${filename.substring(dot)}" else "$filename ($suffix)"
}

private fun MainActivity.resolveMediaCaptureSubtitle(
    media: DetectedMedia,
    pageUrl: String,
    onResolved: (DetectedMedia) -> Unit
) {
    if (media.kind == MediaKind.SUBTITLE && !media.isHlsPlaylist && media.cueCount == null) {
        val userAgent = WebSettings.getDefaultUserAgent(this)
        lifecycleScope.launch {
            val isPlaylist = withContext(Dispatchers.IO) {
                HlsSubtitleResolver.sniffPlaylist(media.url, pageUrl, userAgent, media.requestHeaders)
            }
            onResolved(media.copy(isHlsPlaylist = isPlaylist))
        }
        return
    }
    onResolved(media)
}

private fun MainActivity.showMediaCaptureDownloadDialog(
    media: DetectedMedia,
    audio: DetectedMedia?,
    pageUrl: String,
    pageTitle: String,
    allItems: List<DetectedMedia>,
    estimatedBytes: Long?,
    containerExtension: String?,
    allowQuick: Boolean = true,
    activeTitle: String? = null,
    onDone: () -> Unit = {}
) {
    resolveMediaCaptureSubtitle(media, pageUrl) { resolved ->
        showMediaCaptureDownloadDialogReady(resolved, audio, pageUrl, pageTitle, allItems, estimatedBytes, containerExtension, allowQuick, activeTitle, onDone)
    }
}

private fun mediaCaptureTargetFilename(
    media: DetectedMedia,
    pairedAudio: DetectedMedia?,
    allItems: List<DetectedMedia>,
    pageTitle: String,
    containerExtension: String?,
    convertTsToMp4: Boolean,
    activeTitle: String? = null,
    pageUrl: String? = null
): String {
    val realExtension = if (isMediaCaptureManifestBased(media)) {
        StreamOutputNaming.suggestedExtension(
            containerExtension, media.format.equals("DASH", true), pairedAudio != null, media.kind == MediaKind.AUDIO, convertTsToMp4
        )
    } else null
    val baseFilename = suggestMediaCaptureFilename(media, pageTitle, realExtension, activeTitle = activeTitle, pageUrl = pageUrl)
    return if (pairedAudio != null && compatibleAudioTracks(media, allItems).size > 1) {
        val audioSuffix = audioTrackName(pairedAudio)?.replace(Regex("[/\\\\:*?\"<>|]"), "_")?.trim()
        if (audioSuffix.isNullOrBlank()) baseFilename else withFilenameSuffix(baseFilename, audioSuffix)
    } else baseFilename
}

private fun MainActivity.showMediaCaptureDownloadDialogReady(
    media: DetectedMedia,
    audio: DetectedMedia?,
    pageUrl: String,
    pageTitle: String,
    allItems: List<DetectedMedia>,
    estimatedBytes: Long?,
    containerExtension: String?,
    allowQuick: Boolean,
    activeTitle: String?,
    onDone: () -> Unit
) {
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    val userAgent = WebSettings.getDefaultUserAgent(this)
    val isManifestBased = isMediaCaptureManifestBased(media)
    val isHlsSubtitle = media.kind == MediaKind.SUBTITLE && media.isHlsPlaylist
    val isStreamJob = isManifestBased || isHlsSubtitle
    val isAudioPrimary = media.kind == MediaKind.AUDIO
    val convertTsToMp4 = prefs[MediaCapturePrefs.CONVERT_TS_TO_MP4]
    val pairedAudio = if (isManifestBased && !isAudioPrimary) audio else null
    val filename = mediaCaptureTargetFilename(
        media = media,
        pairedAudio = pairedAudio,
        allItems = allItems,
        pageTitle = pageTitle,
        containerExtension = containerExtension,
        convertTsToMp4 = convertTsToMp4,
        activeTitle = activeTitle,
        pageUrl = pageUrl
    )
    val knownLengthBytes = media.sizeBytes?.takeIf { it > 0L }
    val fileSizeDisplayOverride = if (isManifestBased && knownLengthBytes == null) {
        estimatedBytes?.takeIf { it > 0L }?.let { getString(R.string.download_dialog_file_size_estimated, formatFileSize(it)) }
    } else null

    mountDownloadRequestDialog(
        allowQuick = allowQuick,
        url = media.url,
        onCopyLink = { copyMediaCaptureLink(media.url) },
        initialFilename = filename,
        contentLengthBytes = knownLengthBytes ?: estimatedBytes ?: -1L,
        fileSizeDisplayOverride = fileSizeDisplayOverride,
        fetchUrl = if (!isStreamJob && knownLengthBytes == null) media.url else null,
        fetchUserAgent = userAgent,
        checkStorage = true,
        showOptions = true,
        showStorageInfo = true,
        showSplitAndMultithreading = !isStreamJob,
        showConcurrentSegments = isManifestBased,
        initialConcurrentSegments = prefs[DownloadSettingsKeys.STREAM_CONCURRENT_SEGMENTS],
        initialLocationMode = prefs[DownloadSettingsKeys.DOWNLOAD_LOCATION_MODE],
        initialCustomUri = prefs.getString(DownloadSettingsKeys.PREF_DOWNLOAD_CUSTOM_URI, null)?.let { Uri.parse(it) },
        initialRetryEnabled = prefs[DownloadSettingsKeys.RETRY_ENABLED],
        initialUnmeteredOnly = prefs[DownloadSettingsKeys.UNMETERED_ONLY],
        initialSplitParts = prefs[DownloadSettingsKeys.SPLIT_PARTS],
        initialMultithreadingParts = prefs[DownloadSettingsKeys.MULTITHREADING_PARTS],
        initialSpeedLimitAmount = prefs[DownloadSettingsKeys.SPEED_LIMIT_AMOUNT],
        initialSpeedLimitUnit = prefs[DownloadSettingsKeys.SPEED_LIMIT_UNIT],
        onSubmit = { submission, dismissDialog, onRename ->
            var finished = false
            val dismiss = {
                dismissDialog()
                if (!finished) {
                    finished = true
                    onDone()
                }
            }
            submitMediaCaptureDownload(
                media = media,
                pairedAudio = pairedAudio,
                allItems = allItems,
                pageUrl = pageUrl,
                userAgent = userAgent,
                submission = submission,
                knownLengthBytes = knownLengthBytes,
                estimatedBytes = estimatedBytes,
                convertTsToMp4 = convertTsToMp4,
                silent = false,
                skipMeteredPrompt = false,
                dismiss = dismiss,
                onRename = onRename
            )
        }
    )
}

private fun MainActivity.submitMediaCaptureDownload(
    media: DetectedMedia,
    pairedAudio: DetectedMedia?,
    allItems: List<DetectedMedia>,
    pageUrl: String,
    userAgent: String,
    submission: DownloadRequestSubmission,
    knownLengthBytes: Long?,
    estimatedBytes: Long?,
    convertTsToMp4: Boolean,
    silent: Boolean,
    skipMeteredPrompt: Boolean,
    dismiss: () -> Unit,
    onRename: () -> Unit
) {
    val isHlsSubtitle = media.kind == MediaKind.SUBTITLE && media.isHlsPlaylist
    val isStreamJob = isMediaCaptureManifestBased(media) || isHlsSubtitle

    fun proceed() {
        if (isStreamJob) {
            if (!silent && DownloadFileHelper.isCustomLocationAccessible(this, submission.locationMode, submission.customLocationUri)) {
                if (submission.startPaused) {
                    showDownloadAddedSnackbar(submission.filename)
                } else {
                    showClintSnackbar(
                        message = getString(R.string.toast_downloading, submission.filename),
                        actionLabel = getString(R.string.download_started_view_action),
                        onAction = { DownloadsActivity.open(this) }
                    )
                }
            }
            dismiss()
            if (isHlsSubtitle) {
                enqueueMediaCaptureHlsSubtitle(media, pageUrl, userAgent, submission)
            } else {
                enqueueMediaCaptureStream(media, pairedAudio, allItems, pageUrl, userAgent, submission, knownLengthBytes ?: estimatedBytes ?: 0L, convertTsToMp4)
            }
        } else {
            initiateDownload(
                media.url, submission.filename,
                mediaCaptureRequestHeader(media, "User-Agent") ?: userAgent,
                mediaCaptureRequestHeader(media, "Referer") ?: pageUrl,
                mediaCaptureCookies(media),
                submission.retryEnabled, submission.unmeteredOnly, submission.splitParts, submission.multithreadingParts, submission.speedLimitBytesPerSec,
                submission.locationMode, submission.customLocationUri, submission.categorizeEnabled, submission.scheduledStartAtMillis,
                onDismiss = dismiss,
                onRename = onRename,
                onStarted = {
                    if (!silent) {
                        if (submission.startPaused) showDownloadAddedSnackbar(submission.filename)
                        else showDownloadStartedSnackbar(submission.filename, submission.locationMode, submission.customLocationUri)
                    }
                },
                pageUrl = pageUrl,
                startPaused = submission.startPaused,
                skipMeteredPrompt = skipMeteredPrompt
            )
        }
    }

    val existing = findExistingMediaCaptureDownload(media, pairedAudio)
    if (existing != null) {
        val isPending = existing.status in DownloadStatus.NOT_FINISHED
        uiState.conflictDialogRequest = resolveDownloadConflict(this, !isPending, DownloadConflictDialogRequest(
            onAddDuplicate = { proceed() },
            onOverride = {
                ClintDownloadManager.remove(this, existing.id, deleteFile = true)
                proceed()
            },
            onRename = onRename,
            onUpdateLink = if (isPending) {
                {
                    if (existing.isStream) ClintDownloadManager.updateStreamUrls(existing.id, media.url, pairedAudio?.url)
                    else ClintDownloadManager.updateDownloadUrl(existing.id, media.url, pageUrl = pageUrl)
                    dismiss()
                    showClintSnackbar(message = getString(R.string.media_capture_duplicate_link_updated))
                }
            } else null
        ))
    } else {
        proceed()
    }
}

private fun MainActivity.findExistingMediaCaptureDownload(media: DetectedMedia, audio: DetectedMedia?): DownloadItem? =
    ClintDownloadManager.downloadsFlow.value.firstOrNull { item ->
        if (item.status == DownloadStatus.FAILED) return@firstOrNull false
        if (!item.isStream) return@firstOrNull item.url == media.url
        val primaryRepresentation = if (media.kind == MediaKind.AUDIO) item.streamVideoRepresentationId ?: item.streamAudioRepresentationId else item.streamVideoRepresentationId
        item.streamVideoUrl == media.url &&
            primaryRepresentation == media.representationId &&
            item.streamAudioUrl == audio?.url &&
            (audio == null || item.streamAudioRepresentationId == audio.representationId)
    }

private fun MainActivity.enqueueMediaCaptureStream(
    media: DetectedMedia,
    pairedAudio: DetectedMedia?,
    allItems: List<DetectedMedia>,
    pageUrl: String,
    userAgent: String,
    submission: DownloadRequestSubmission,
    estimatedTotalBytes: Long,
    convertTsToMp4: Boolean
) {
    val isDash = media.format.equals("DASH", true)
    val isAudioPrimary = media.kind == MediaKind.AUDIO
    val audio = if (!isAudioPrimary) pairedAudio else null
    val subtitle = pickSoleSubtitle(media, allItems)
    val headers = media.requestHeaders.ifEmpty { audio?.requestHeaders ?: emptyMap() }

    val request = StreamDownloadRequest(
        format = if (isDash) StreamContainerFormat.DASH else StreamContainerFormat.HLS,
        videoUrl = if (!isAudioPrimary) media.url else null,
        audioUrl = audio?.url ?: (if (isAudioPrimary) media.url else null),
        subtitleUrl = subtitle?.url,
        pageUrl = pageUrl,
        referer = pageUrl,
        cookies = "",
        userAgent = userAgent,
        filename = submission.filename,
        headers = headers,
        estimatedTotalBytes = estimatedTotalBytes,
        speedLimitBytesPerSec = submission.speedLimitBytesPerSec,
        concurrentSegments = submission.concurrentSegments,
        isLive = media.isLive,
        convertTsToMp4 = convertTsToMp4
    )
    ClintDownloadManager.enqueueStream(
        context = this,
        request = request,
        videoWidth = if (!isAudioPrimary) media.width else null,
        videoHeight = if (!isAudioPrimary) media.height else null,
        videoBandwidth = media.bandwidthBitsPerSec,
        audioBandwidth = audio?.bandwidthBitsPerSec ?: (if (isAudioPrimary) media.bandwidthBitsPerSec else null),
        primaryIsAudio = isAudioPrimary,
        locationMode = submission.locationMode,
        customLocationUri = submission.customLocationUri,
        categorizeEnabled = submission.categorizeEnabled,
        videoRepresentationId = media.representationId,
        audioRepresentationId = audio?.representationId ?: (if (isAudioPrimary) media.representationId else null),
        audioLanguage = (audio ?: media.takeIf { isAudioPrimary })?.language,
        audioLabel = audio?.let { audioTrackName(it) },
        retryEnabled = submission.retryEnabled,
        unmeteredOnly = submission.unmeteredOnly,
        scheduledStartAtMillis = submission.scheduledStartAtMillis,
        startPaused = submission.startPaused
    )
}

private fun MainActivity.enqueueMediaCaptureHlsSubtitle(
    media: DetectedMedia,
    pageUrl: String,
    userAgent: String,
    submission: DownloadRequestSubmission
) {
    val request = StreamDownloadRequest(
        format = StreamContainerFormat.HLS,
        videoUrl = media.url,
        audioUrl = null,
        subtitleUrl = null,
        pageUrl = pageUrl,
        referer = pageUrl,
        cookies = "",
        userAgent = userAgent,
        filename = submission.filename,
        headers = media.requestHeaders,
        speedLimitBytesPerSec = submission.speedLimitBytesPerSec,
        concurrentSegments = submission.concurrentSegments,
        subtitleOnly = true
    )
    ClintDownloadManager.enqueueStream(
        context = this,
        request = request,
        videoWidth = null,
        videoHeight = null,
        videoBandwidth = null,
        audioBandwidth = null,
        locationMode = submission.locationMode,
        customLocationUri = submission.customLocationUri,
        categorizeEnabled = submission.categorizeEnabled,
        retryEnabled = submission.retryEnabled,
        unmeteredOnly = submission.unmeteredOnly,
        scheduledStartAtMillis = submission.scheduledStartAtMillis,
        startPaused = submission.startPaused
    )
}

private fun mediaCaptureRequestHeader(media: DetectedMedia, name: String): String? =
    media.requestHeaders.entries
        .firstOrNull { it.key.equals(name, ignoreCase = true) }
        ?.value
        ?.takeIf { it.isNotBlank() }

private fun mediaCaptureCookies(media: DetectedMedia): String =
    WebProfiles.cookieForHeaders(media.requestHeaders, media.url)
