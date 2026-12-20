package com.jhaiian.clint.downloads.ytdlp

import android.content.Context
import android.util.Log
import com.jhaiian.clint.R
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URI
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

sealed class YtDlpInfoResult {
    data class Success(val info: YtDlpMediaInfo) : YtDlpInfoResult()
    data class Failure(val error: YtDlpError) : YtDlpInfoResult()
}

sealed class YtDlpDownloadResult {
    data class Success(val outputFile: File) : YtDlpDownloadResult()
    data object Cancelled : YtDlpDownloadResult()
    data class Failure(val error: YtDlpError) : YtDlpDownloadResult()
}

sealed class YtDlpUpdateResult {
    data class Updated(val version: String) : YtDlpUpdateResult()
    data class UpToDate(val version: String) : YtDlpUpdateResult()
    data class Failure(val message: String) : YtDlpUpdateResult()
}

/**
 * Thread-safe wrapper over `youtubedl-android:0.18.1` + `ffmpeg:0.18.1`.
 * Handles lazy off-main-thread initialization, optional QuickJS detection,
 * ephemeral Netscape cookie files (deleted in `finally`), metadata fetch,
 * resumable downloads with progress callbacks, cancellation, and updates.
 */
object YtDlpEngine {

    private const val TAG = "YtDlpEngine"
    private const val PROCESS_PREFIX = "clint_ytdlp_"

    private val initScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initMutex = Mutex()
    private val cancelledIds = ConcurrentHashMap.newKeySet<Int>()

    @Volatile
    private var initialized = false

    @Volatile
    private var ffmpegReady = false

    @Volatile
    private var lastInitError: String? = null

    fun initAsync(context: Context) {
        val appContext = context.applicationContext
        initScope.launch {
            ensureInitialized(appContext)
        }
    }

    suspend fun ensureInitialized(context: Context): Boolean {
        if (initialized) return true
        val appContext = context.applicationContext
        return initMutex.withLock {
            if (initialized) return@withLock true
            try {
                YoutubeDL.getInstance().init(appContext)
                initialized = true
                lastInitError = null
                try {
                    FFmpeg.getInstance().init(appContext)
                    ffmpegReady = true
                } catch (e: Throwable) {
                    ffmpegReady = false
                    Log.w(TAG, "FFmpeg initialization failed; continuing with yt-dlp only", e)
                }
                true
            } catch (e: Throwable) {
                lastInitError = e.message ?: e.javaClass.simpleName
                Log.e(TAG, "YoutubeDL initialization failed", e)
                false
            }
        }
    }

    suspend fun getInstalledVersion(context: Context): String? = withContext(Dispatchers.IO) {
        if (!ensureInitialized(context)) return@withContext null
        runCatching {
            YoutubeDL.getInstance().version(context.applicationContext)
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    suspend fun updateEngine(context: Context): YtDlpUpdateResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (!ensureInitialized(appContext)) {
            return@withContext YtDlpUpdateResult.Failure(
                lastInitError ?: appContext.getString(R.string.ytdlp_error_engine_init)
            )
        }
        try {
            val status = YoutubeDL.getInstance().updateYoutubeDL(appContext, YoutubeDL.UpdateChannel.STABLE)
            val version = runCatching { YoutubeDL.getInstance().version(appContext) }.getOrNull().orEmpty()
            when (status) {
                YoutubeDL.UpdateStatus.DONE -> YtDlpUpdateResult.Updated(version.ifBlank { "latest" })
                YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> YtDlpUpdateResult.UpToDate(version.ifBlank { "latest" })
                else -> YtDlpUpdateResult.UpToDate(version.ifBlank { "latest" })
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to update yt-dlp", e)
            YtDlpUpdateResult.Failure(e.message ?: e.javaClass.simpleName)
        }
    }

    fun cancelProcess(downloadId: Int) {
        cancelledIds.add(downloadId)
        cancelProcessById("$PROCESS_PREFIX$downloadId")
    }

    fun cancelProcessById(processId: String) {
        runCatching {
            YoutubeDL.getInstance().destroyProcessById(processId)
        }
    }

    fun newInfoProcessId(): String = "${PROCESS_PREFIX}info_${UUID.randomUUID()}"

    fun clearCancelled(downloadId: Int) {
        cancelledIds.remove(downloadId)
    }

    suspend fun fetchInfo(
        context: Context,
        rawUrl: String,
        cookies: String? = null,
        userAgent: String = "",
        referer: String = "",
        useBrowserCookies: Boolean = false,
        processId: String = newInfoProcessId()
    ): YtDlpInfoResult = withContext(Dispatchers.IO) {
        val matched = YtFbUrlMatcher.extract(rawUrl)
            ?: return@withContext YtDlpInfoResult.Failure(
                YtDlpError(YtDlpErrorKind.PARSE_OR_UNSUPPORTED, "Unsupported URL")
            )
        val appContext = context.applicationContext
        if (!ensureInitialized(appContext)) {
            return@withContext YtDlpInfoResult.Failure(
                YtDlpError(YtDlpErrorKind.ENGINE_INIT, lastInitError.orEmpty())
            )
        }

        val cookieFile = if (useBrowserCookies && !cookies.isNullOrBlank()) {
            writeEphemeralCookieFile(appContext, matched.url, cookies)
        } else {
            null
        }
        try {
            val request = YoutubeDLRequest(matched.url).apply {
                addOption("--dump-single-json")
                addOption("--no-playlist")
                addOption("--no-warnings")
                addOption("--skip-download")
                addOption("--socket-timeout", "25")
                addOption("--retries", "2")
                applyCommonOptions(appContext, cookieFile, userAgent, referer)
            }
            val response = YoutubeDL.getInstance().execute(request, processId)
            val json = response.out.orEmpty().trim()
            if (json.isEmpty()) {
                return@withContext YtDlpInfoResult.Failure(
                    YtDlpOutputParser.classifyError(response.err)
                )
            }
            when (val parsed = FormatBuilder.parse(json, rawUrl, matched)) {
                is YtDlpParseResult.Success -> YtDlpInfoResult.Success(parsed.info)
                is YtDlpParseResult.Failure -> YtDlpInfoResult.Failure(parsed.error)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val msg = e.message.orEmpty()
            if (msg.contains("canceled", ignoreCase = true) || msg.contains("destroyed", ignoreCase = true)) {
                throw CancellationException(msg, e)
            }
            val classified = YtDlpOutputParser.classifyError(e.message)
            YtDlpInfoResult.Failure(classified)
        } finally {
            safeDelete(cookieFile)
        }
    }

    suspend fun download(
        context: Context,
        downloadId: Int,
        sourceUrl: String,
        formatSelector: String,
        outputDir: File,
        baseNameWithoutExt: String,
        targetExtension: String,
        extractAudioFormat: String? = null,
        cookies: String? = null,
        userAgent: String = "",
        referer: String = "",
        useBrowserCookies: Boolean = false,
        onProgress: (YtDlpProgress) -> Unit
    ): YtDlpDownloadResult = withContext(Dispatchers.IO) {
        cancelledIds.remove(downloadId)
        val appContext = context.applicationContext
        if (!ensureInitialized(appContext)) {
            return@withContext YtDlpDownloadResult.Failure(
                YtDlpError(YtDlpErrorKind.ENGINE_INIT, lastInitError.orEmpty())
            )
        }

        if (!outputDir.exists() && !outputDir.mkdirs()) {
            return@withContext YtDlpDownloadResult.Failure(
                YtDlpError(YtDlpErrorKind.UNKNOWN, "Unable to create staging directory")
            )
        }

        val targetUrl = YtFbUrlMatcher.extract(sourceUrl)?.url ?: sourceUrl
        val cookieFile = if (useBrowserCookies && !cookies.isNullOrBlank()) {
            writeEphemeralCookieFile(appContext, targetUrl, cookies)
        } else {
            null
        }
        val processId = "$PROCESS_PREFIX$downloadId"
        val outputTemplate = File(outputDir, "$baseNameWithoutExt.%(ext)s").absolutePath

        try {
            val request = YoutubeDLRequest(targetUrl).apply {
                addOption("-f", formatSelector)
                addOption("--no-playlist")
                addOption("--no-mtime")
                addOption("--newline")
                addOption("--continue")
                addOption("--retries", "3")
                addOption("--fragment-retries", "3")
                addOption("--socket-timeout", "30")
                addOption("-o", outputTemplate)
                if (extractAudioFormat != null) {
                    addOption("-x")
                    addOption("--audio-format", extractAudioFormat)
                    addOption("--audio-quality", "0")
                } else if (targetExtension.equals("mp4", true)) {
                    addOption("--merge-output-format", "mp4")
                } else if (targetExtension.equals("m4a", true)) {
                    addOption("--remux-video", "m4a")
                }
                applyCommonOptions(appContext, cookieFile, userAgent, referer)
            }

            onProgress(YtDlpProgress.Preparing)

            val response = YoutubeDL.getInstance().execute(request, processId) { progress, etaInSeconds, line ->
                val parsed = YtDlpOutputParser.parseLine(line)
                if (parsed != null) {
                    onProgress(parsed)
                } else if (progress >= 0f) {
                    onProgress(
                        YtDlpProgress.Downloading(
                            percent = progress.coerceIn(0f, 100f),
                            downloadedBytes = null,
                            totalBytes = null,
                            speedBytesPerSec = null,
                            etaSeconds = etaInSeconds.takeIf { it >= 0L }
                        )
                    )
                }
            }

            if (downloadId in cancelledIds) {
                return@withContext YtDlpDownloadResult.Cancelled
            }

            if (response.exitCode != 0) {
                return@withContext YtDlpDownloadResult.Failure(
                    YtDlpOutputParser.classifyError(response.err.ifBlank { response.out })
                )
            }

            val outputFile = findCompletedOutput(outputDir, baseNameWithoutExt, targetExtension)
                ?: return@withContext YtDlpDownloadResult.Failure(
                    YtDlpError(YtDlpErrorKind.INVALID_OUTPUT, "No output file produced")
                )

            if (!isValidMediaOutput(outputFile)) {
                safeDelete(outputFile)
                return@withContext YtDlpDownloadResult.Failure(
                    YtDlpError(YtDlpErrorKind.INVALID_OUTPUT, "Output file was empty or invalid HTML")
                )
            }

            YtDlpDownloadResult.Success(outputFile)
        } catch (e: Throwable) {
            if (downloadId in cancelledIds || e.message?.contains("canceled", ignoreCase = true) == true ||
                e.message?.contains("destroyed", ignoreCase = true) == true
            ) {
                YtDlpDownloadResult.Cancelled
            } else {
                YtDlpDownloadResult.Failure(YtDlpOutputParser.classifyError(e.message))
            }
        } finally {
            safeDelete(cookieFile)
            cancelledIds.remove(downloadId)
        }
    }

    fun localizeError(context: Context, error: YtDlpError): String = when (error.kind) {
        YtDlpErrorKind.PRIVATE_OR_LOGIN -> context.getString(R.string.ytdlp_error_private_login)
        YtDlpErrorKind.AGE_RESTRICTED -> context.getString(R.string.ytdlp_error_age_restricted)
        YtDlpErrorKind.REGION_BLOCKED -> context.getString(R.string.ytdlp_error_region_blocked)
        YtDlpErrorKind.UNAVAILABLE -> context.getString(R.string.ytdlp_error_unavailable)
        YtDlpErrorKind.PARSE_OR_UNSUPPORTED -> context.getString(R.string.ytdlp_error_parse_or_browser)
        YtDlpErrorKind.DRM_PROTECTED -> context.getString(R.string.ytdlp_error_drm)
        YtDlpErrorKind.NETWORK -> context.getString(R.string.ytdlp_error_network)
        YtDlpErrorKind.LIVE_UNSUPPORTED -> context.getString(R.string.ytdlp_error_live)
        YtDlpErrorKind.ENGINE_INIT -> context.getString(R.string.ytdlp_error_engine_init)
        YtDlpErrorKind.INVALID_OUTPUT -> context.getString(R.string.ytdlp_error_invalid_output)
        YtDlpErrorKind.UNKNOWN -> context.getString(R.string.ytdlp_error_unknown, error.detail.ifBlank { "" }).trim()
    }

    private fun YoutubeDLRequest.applyCommonOptions(
        context: Context,
        cookieFile: File?,
        userAgent: String,
        referer: String
    ) {
        val qjs = File(context.applicationInfo.nativeLibraryDir, "libqjs.so")
        if (qjs.exists()) {
            addOption("--js-runtimes", "quickjs:${qjs.absolutePath}")
        }
        if (cookieFile != null && cookieFile.exists()) {
            addOption("--cookies", cookieFile.absolutePath)
        }
        if (userAgent.isNotBlank()) {
            addOption("--user-agent", userAgent)
        }
        if (referer.isNotBlank()) {
            addOption("--referer", referer)
        }
    }

    private fun writeEphemeralCookieFile(context: Context, url: String, rawCookies: String): File? {
        if (rawCookies.isBlank()) return null
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return null
        val domain = when {
            host.endsWith("youtube.com") || host.endsWith("youtu.be") -> ".youtube.com"
            host.endsWith("facebook.com") || host.endsWith("fb.watch") || host.endsWith("fb.com") -> ".facebook.com"
            else -> ".$host"
        }
        val lines = buildList {
            add("# Netscape HTTP Cookie File")
            for (pair in rawCookies.split(';')) {
                val trimmed = pair.trim()
                val eq = trimmed.indexOf('=')
                if (eq <= 0) continue
                val name = trimmed.substring(0, eq).trim()
                val value = trimmed.substring(eq + 1).trim()
                if (name.isEmpty()) continue
                add("$domain\tTRUE\t/\tTRUE\t0\t$name\t$value")
            }
        }
        if (lines.size <= 1) return null
        return runCatching {
            val file = File.createTempFile("ytdlp_ck_", ".txt", context.cacheDir)
            file.writeText(lines.joinToString("\n") + "\n")
            file
        }.getOrNull()
    }

    private fun findCompletedOutput(dir: File, baseName: String, expectedExt: String): File? {
        val exact = File(dir, "$baseName.$expectedExt")
        if (exact.isFile && exact.length() > 0L) return exact
        return dir.listFiles()
            ?.filter { file ->
                file.isFile &&
                    !file.name.endsWith(".part", true) &&
                    !file.name.endsWith(".ytdl", true) &&
                    !file.name.endsWith(".temp", true) &&
                    file.length() > 0L
            }
            ?.maxByOrNull { it.lastModified() }
    }

    private fun isValidMediaOutput(file: File): Boolean {
        if (!file.isFile || file.length() <= 0L) return false
        return try {
            val header = ByteArray(256)
            val read = file.inputStream().use { it.read(header) }
            if (read <= 0) return false
            val prefix = String(header, 0, read, Charsets.UTF_8).trimStart().lowercase()
            !(prefix.startsWith("<!doctype html") || prefix.startsWith("<html"))
        } catch (_: Exception) {
            false
        }
    }

    private fun safeDelete(file: File?) {
        if (file == null) return
        runCatching { if (file.exists()) file.delete() }
    }
}
