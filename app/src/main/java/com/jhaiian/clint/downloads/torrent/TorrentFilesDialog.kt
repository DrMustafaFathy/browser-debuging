package com.jhaiian.clint.downloads.torrent

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import com.jhaiian.clint.downloads.DownloadItem
import com.jhaiian.clint.ui.ClintCheckbox
import com.jhaiian.clint.ui.ClintDialog
import com.jhaiian.clint.ui.ClintDialogButton
import com.jhaiian.clint.ui.ClintDialogFooter
import com.jhaiian.clint.ui.theme.LocalClintColors
import com.jhaiian.clint.util.formatFileSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Dialog allowing users to change which files of an already-started torrent download.
 */
@Composable
fun TorrentFilesDialog(
    item: DownloadItem,
    onDismiss: () -> Unit,
    onApply: (selectedIndices: List<Int>, wantedBytes: Long) -> Unit
) {
    val context = LocalContext.current
    val colors = LocalClintColors.current
    val source = item.torrent ?: run {
        LaunchedEffect(Unit) { onDismiss() }
        return
    }

    var loading by remember(item.id) { mutableStateOf(true) }
    var files by remember(item.id) { mutableStateOf<List<TorrentFileEntry>>(emptyList()) }
    var selectedIndices by remember(item.id) { mutableStateOf<Set<Int>>(source.selectedIndices.toSet()) }

    LaunchedEffect(item.id, source.infoHash) {
        loading = true
        val loaded = withContext(Dispatchers.IO) {
            TorrentEngine.getTorrentFiles(source.infoHash)
                ?: loadFilesFromStoredMetadata(context, source)
        }
        files = loaded.orEmpty()
        if (files.isNotEmpty()) {
            val fromEngine = files.filter { it.selected }.map { it.index }.toSet()
            selectedIndices = fromEngine.ifEmpty { source.selectedIndices.toSet() }
        }
        loading = false
    }

    val selectedBytes = remember(files, selectedIndices) {
        files.filter { it.index in selectedIndices }.sumOf { it.sizeBytes.coerceAtLeast(0L) }
    }

    ClintDialog(
        title = stringResource(R.string.torrent_select_files_title),
        onDismiss = onDismiss,
        footer = {
            ClintDialogFooter {
                ClintDialogButton(stringResource(R.string.action_cancel), onClick = onDismiss)
                val canSave = !loading && files.isNotEmpty() && selectedIndices.isNotEmpty()
                TextButton(
                    enabled = canSave,
                    onClick = {
                        if (canSave) {
                            onApply(selectedIndices.sorted(), selectedBytes)
                        }
                    }
                ) {
                    Text(
                        stringResource(R.string.torrent_select_files_save),
                        color = if (canSave) colors.primary else colors.secondaryText,
                        fontWeight = FontWeight.SemiBold
                    )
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
                files.isEmpty() -> {
                    Text(
                        stringResource(R.string.torrent_select_files_unavailable),
                        color = colors.secondaryText,
                        fontSize = 13.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.cardBackground)
                            .padding(14.dp)
                    )
                }
                else -> {
                    Text(
                        source.displayName,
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
                                files.size,
                                formatFileSize(selectedBytes)
                            ),
                            color = colors.secondaryText,
                            fontSize = 12.sp,
                            modifier = Modifier.weight(1f)
                        )
                        val allSelected = selectedIndices.size == files.size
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
                                    else files.map { it.index }.toSet()
                                }
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                    LazyColumn(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        items(files, key = { it.index }) { file ->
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

private fun loadFilesFromStoredMetadata(
    context: android.content.Context,
    source: TorrentSource
): List<TorrentFileEntry>? {
    val metaFile = source.torrentFilePath?.let(::File)?.takeIf { it.isFile && it.length() > 0L }
        ?: TorrentStorage.metadataFile(context, source.infoHash).takeIf { it.isFile && it.length() > 0L }
        ?: return null
    val bytes = runCatching { metaFile.readBytes() }.getOrNull() ?: return null
    val metadata = TorrentLinkParser.parseTorrentBytes(bytes) ?: return null
    val selectedSet = source.selectedIndices.toSet()
    return metadata.files.map { entry ->
        entry.copy(selected = selectedSet.isEmpty() || entry.index in selectedSet)
    }
}
