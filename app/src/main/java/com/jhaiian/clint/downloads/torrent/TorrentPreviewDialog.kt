package com.jhaiian.clint.downloads.torrent

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jhaiian.clint.R
import com.jhaiian.clint.downloads.ClintDownloadManager
import com.jhaiian.clint.ui.ClintCheckbox
import com.jhaiian.clint.ui.ClintDialog
import com.jhaiian.clint.ui.ClintDialogButton
import com.jhaiian.clint.ui.ClintDialogFooter
import com.jhaiian.clint.ui.theme.LocalClintColors
import com.jhaiian.clint.util.formatFileSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request

data class TorrentPreviewRequest(
    val sourceUri: String,
    val contentUri: String? = null
)

@Composable
fun TorrentPreviewDialog(
    request: TorrentPreviewRequest,
    onDismiss: () -> Unit,
    onStartDownload: (metadata: TorrentMetadata, selectedIndices: List<Int>) -> Unit
) {
    val context = LocalContext.current
    val colors = LocalClintColors.current

    var loading by remember(request) { mutableStateOf(true) }
    var errorMessage by remember(request) { mutableStateOf<String?>(null) }
    var metadata by remember(request) { mutableStateOf<TorrentMetadata?>(null) }
    var selectedIndices by remember(request) { mutableStateOf<Set<Int>>(emptySet()) }
    var retryToken by remember(request) { mutableStateOf(0) }
    var handedOffToDownload by remember(request) { mutableStateOf(false) }

    LaunchedEffect(request, retryToken) {
        loading = true
        errorMessage = null
        metadata = null
        val result = runCatching { loadTorrentMetadata(context, request) }
        loading = false
        result.onSuccess { meta ->
            metadata = meta
            selectedIndices = meta.files.map { it.index }.toSet()
        }.onFailure { err ->
            errorMessage = err.message ?: context.getString(R.string.torrent_error_metadata_failed)
        }
    }

    val currentMeta = metadata
    DisposableEffect(currentMeta?.infoHash) {
        val hashToRelease = currentMeta?.infoHash
        onDispose {
            if (!handedOffToDownload && hashToRelease != null) {
                TorrentEngine.releasePreview(hashToRelease)
            }
        }
    }
    val selectedBytes = remember(currentMeta, selectedIndices) {
        currentMeta?.files?.filter { it.index in selectedIndices }?.sumOf { it.sizeBytes } ?: 0L
    }

    ClintDialog(
        title = stringResource(R.string.torrent_preview_title),
        onDismiss = onDismiss,
        footer = {
            ClintDialogFooter {
                ClintDialogButton(stringResource(R.string.action_cancel), onClick = onDismiss)
                if (errorMessage != null) {
                    ClintDialogButton(stringResource(R.string.torrent_preview_retry)) {
                        retryToken++
                    }
                } else {
                    val canDownload = currentMeta != null && selectedIndices.isNotEmpty() && !loading
                    TextButton(
                        enabled = canDownload,
                        onClick = {
                            if (currentMeta != null && selectedIndices.isNotEmpty()) {
                                handedOffToDownload = true
                                onStartDownload(currentMeta, selectedIndices.sorted())
                            }
                        }
                    ) {
                        Text(
                            stringResource(R.string.torrent_preview_download),
                            color = if (canDownload) colors.primary else colors.secondaryText,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            when {
                loading -> {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 24.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            strokeWidth = 2.5.dp,
                            color = colors.primary
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            stringResource(R.string.torrent_preview_loading),
                            color = colors.onSurface,
                            fontSize = 14.sp
                        )
                    }
                }
                errorMessage != null -> {
                    Text(
                        errorMessage.orEmpty(),
                        color = colors.colorError,
                        fontSize = 13.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.colorError.copy(alpha = 0.10f))
                            .padding(12.dp)
                    )
                }
                currentMeta != null -> {
                    Text(
                        currentMeta.displayName,
                        color = colors.onSurface,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            stringResource(
                                R.string.torrent_preview_selected_summary,
                                selectedIndices.size,
                                currentMeta.files.size,
                                formatFileSize(selectedBytes)
                            ),
                            color = colors.secondaryText,
                            fontSize = 12.sp,
                            modifier = Modifier.weight(1f)
                        )
                        val allSelected = selectedIndices.size == currentMeta.files.size
                        Text(
                            stringResource(
                                if (allSelected) R.string.torrent_preview_deselect_all
                                else R.string.torrent_preview_select_all
                            ),
                            color = colors.primary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    selectedIndices = if (allSelected) emptySet()
                                    else currentMeta.files.map { it.index }.toSet()
                                }
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                    LazyColumn(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = 300.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        items(currentMeta.files, key = { it.index }) { file ->
                            val checked = file.index in selectedIndices
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(colors.cardBackground)
                                    .clickable {
                                        selectedIndices = if (checked) selectedIndices - file.index
                                        else selectedIndices + file.index
                                    }
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                ClintCheckbox(
                                    checked = checked,
                                    onCheckedChange = { isChecked ->
                                        selectedIndices = if (isChecked) selectedIndices + file.index
                                        else selectedIndices - file.index
                                    }
                                )
                                Column(Modifier.weight(1f).padding(start = 4.dp)) {
                                    Text(
                                        file.path,
                                        color = colors.onSurface,
                                        fontSize = 13.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        formatFileSize(file.sizeBytes),
                                        color = colors.secondaryText,
                                        fontSize = 11.sp
                                    )
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(2.dp))
        }
    }
}

private suspend fun loadTorrentMetadata(
    context: Context,
    request: TorrentPreviewRequest
): TorrentMetadata = withContext(Dispatchers.IO) {
    val contentUriStr = request.contentUri
    if (!contentUriStr.isNullOrBlank()) {
        val uri = Uri.parse(contentUriStr)
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IllegalStateException(context.getString(R.string.torrent_error_read_file))
        return@withContext TorrentLinkParser.parseTorrentBytes(bytes)
            ?: throw IllegalStateException(context.getString(R.string.torrent_error_invalid_torrent))
    }

    val raw = request.sourceUri.trim()
    if (TorrentLinkParser.isMagnetUri(raw)) {
        return@withContext TorrentEngine.fetchMagnetMetadata(context, raw)
    }

    if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) {
        val httpReq = Request.Builder().url(raw).get().build()
        val bytes = ClintDownloadManager.httpClient.newCall(httpReq).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("HTTP ${resp.code}")
            }
            resp.body.bytes()
        }
        return@withContext TorrentLinkParser.parseTorrentBytes(bytes)
            ?: throw IllegalStateException(context.getString(R.string.torrent_error_invalid_torrent))
    }

    if (raw.startsWith("content://", true) || raw.startsWith("file://", true)) {
        val uri = Uri.parse(raw)
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IllegalStateException(context.getString(R.string.torrent_error_read_file))
        return@withContext TorrentLinkParser.parseTorrentBytes(bytes)
            ?: throw IllegalStateException(context.getString(R.string.torrent_error_invalid_torrent))
    }

    throw IllegalArgumentException(context.getString(R.string.torrent_error_invalid_source))
}
