package com.filehub.backup.ui

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudDone
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.work.WorkInfo
import com.filehub.backup.FolderMaxEntries
import com.filehub.backup.FolderPin
import com.filehub.backup.Net
import com.filehub.backup.OfflineFolderWorker
import com.filehub.backup.OfflineFolders
import com.filehub.backup.Prefs
import com.filehub.backup.R
import com.filehub.backup.localizedSize
import java.text.DateFormat
import java.util.Date

@Composable
internal fun OfflineFolderAction(
    source: String, path: String, onClose: () -> Unit, onOpenDownloads: () -> Unit,
) {
    val ctx = LocalContext.current
    val owner = OfflineFolders.account(ctx)
    var confirming by remember(owner, source, path) { mutableStateOf(false) }
    val managed = remember(owner, source, path) {
        OfflineFolders.list(ctx, owner).any { it.overlaps(source, path) }
    }
    fun open() {
        onClose()
        onOpenDownloads()
    }
    Row(Modifier.fillMaxWidth().clickable { if (managed) open() else confirming = true }
        .heightIn(min = 48.dp).padding(horizontal = 22.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(if (managed) Icons.Outlined.CloudDone else Icons.Outlined.CloudDownload,
            null, Modifier.size(21.dp), tint = Fh.AccentDeep)
        Spacer(Modifier.width(16.dp))
        Text(appString(if (managed) R.string.offline_folder_title else R.string.offline_folder_pin),
            fontSize = 14.5.sp, fontWeight = FontWeight.Medium, color = Fh.Text)
    }
    if (confirming) FolderLimitDialog(owner, source, path, null,
        onDismiss = { confirming = false }, onSaved = { open() })
}

@Composable
private fun FolderLimitDialog(
    owner: String, source: String, path: String, pin: FolderPin?,
    onDismiss: () -> Unit, onSaved: () -> Unit,
) {
    val ctx = LocalContext.current
    val resources = LocalAppResources.current
    var limit by remember(pin) { mutableLongStateOf(pin?.limit ?: FolderPin.DefaultLimit) }
    val supported = Net.supportsBackgroundBackup(Prefs(ctx).server)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(appString(if (pin == null) R.string.offline_folder_pin else R.string.offline_folder_change)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("$source / $path", style = MaterialTheme.typography.titleSmall)
                Text(appString(R.string.offline_folder_detail))
                Text(appString(R.string.offline_folder_limit), style = MaterialTheme.typography.titleSmall)
                FhSegmented(FolderPin.limits.map { it.toString() to localizedSize(resources, it) },
                    limit.toString(), { limit = it.toLong() }, fitLabels = true)
                if (!supported) Text(appString(R.string.offline_folder_network_error), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            Button(enabled = supported, onClick = {
                if (OfflineFolders.pin(ctx, owner, source, path, limit, pin)) onSaved()
                else Toast.makeText(ctx, resources.getString(R.string.offline_folder_overlap), Toast.LENGTH_LONG).show()
            }) { Text(appString(R.string.action_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(appString(R.string.action_cancel)) } },
    )
}

internal data class FolderSummary(val pin: FolderPin, val count: Int, val bytes: Long, val older: Set<String>)

@Composable
internal fun OfflineFolderCard(
    owner: String, summary: FolderSummary, jobs: List<WorkInfo>, onOpen: () -> Unit, onChanged: () -> Unit,
) {
    val ctx = LocalContext.current
    val resources = LocalAppResources.current
    val pin = summary.pin
    val current = jobs.filter { pin.id in it.tags && !it.state.isFinished }
    val running = current.firstOrNull { it.state == WorkInfo.State.RUNNING }
    val queued = current.any { OfflineFolders.immediate(it.tags, pin.id) }
    var stop by remember(pin.id) { mutableStateOf(false) }
    var edit by remember(pin.id) { mutableStateOf(false) }
    val ui = MaterialTheme.typography
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.FolderOpen, null, Modifier.size(22.dp), tint = Fh.AccentDeep)
                Spacer(Modifier.width(10.dp))
                Text(pin.path.substringAfterLast('/'), Modifier.weight(1f), style = ui.titleMedium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Text("${pin.source} / ${pin.path}", color = Fh.Muted, style = ui.bodySmall)
            Text(appString(R.string.offline_folder_total, summary.count,
                localizedSize(resources, summary.bytes), localizedSize(resources, pin.limit)), style = ui.bodyMedium)
            if (pin.checked > 0) {
                val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT,
                    resources.configuration.locales[0]).format(Date(pin.checked))
                Text(appString(R.string.offline_folder_checked, date), color = Fh.Muted, style = ui.bodySmall)
            }
            when {
                running != null -> {
                    val total = running.progress.getInt(OfflineFolderWorker.Total, 0)
                    val done = running.progress.getInt(OfflineFolderWorker.Done, 0)
                    Text(if (total > 0) appString(R.string.offline_folder_progress, done, total)
                        else appString(R.string.offline_folder_scanning), style = ui.bodySmall)
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                pin.error.isNotEmpty() -> Text(folderError(pin.error), style = ui.bodySmall,
                    color = if (pin.error == "wifi") Fh.Muted else MaterialTheme.colorScheme.error)
                queued -> Text(appString(R.string.offline_folder_wait), color = Fh.Muted, style = ui.bodySmall)
                pin.checked == 0L -> Text(appString(R.string.offline_folder_never), color = Fh.Muted, style = ui.bodySmall)
            }
            if (pin.retained > 0) Text(appString(R.string.offline_folder_kept, pin.retained),
                color = Fh.Muted, style = ui.bodySmall)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Button(enabled = summary.count > 0, onClick = onOpen, modifier = Modifier.weight(1f)) {
                    Text(appString(R.string.offline_folder_files))
                }
                TextButton(enabled = running == null && !queued,
                    onClick = { OfflineFolders.refresh(ctx, owner, pin.id) }, modifier = Modifier.weight(1f)) {
                    Text(appString(R.string.offline_folder_refresh))
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { edit = true }, modifier = Modifier.weight(1f)) {
                    Text(appString(R.string.offline_folder_change), style = ui.labelMedium)
                }
                TextButton(onClick = { stop = true }, modifier = Modifier.weight(1f)) {
                    Text(appString(R.string.offline_folder_stop), style = ui.labelMedium)
                }
            }
        }
    }
    if (edit) FolderLimitDialog(owner, pin.source, pin.path, pin, onDismiss = { edit = false },
        onSaved = { edit = false; onChanged() })
    if (stop) AlertDialog(
        onDismissRequest = { stop = false },
        title = { Text(appString(R.string.offline_folder_stop_title)) },
        text = { Text(appString(R.string.offline_folder_stop_detail)) },
        confirmButton = {
            TextButton(onClick = {
                OfflineFolders.unpin(ctx, owner, pin.id)
                stop = false
                onChanged()
            }) { Text(appString(R.string.offline_folder_stop)) }
        },
        dismissButton = { TextButton(onClick = { stop = false }) { Text(appString(R.string.action_cancel)) } },
    )
}

@Composable
private fun folderError(error: String): String = when (error) {
    "access" -> appString(R.string.offline_folder_access_error)
    "limit" -> appString(R.string.offline_folder_limit_error)
    "space" -> appString(R.string.offline_folder_space_error)
    "large" -> appString(R.string.offline_folder_large_error, FolderMaxEntries)
    "network" -> appString(R.string.offline_folder_network_error)
    "wifi" -> appString(R.string.offline_folder_wifi_error)
    "changed" -> appString(R.string.offline_folder_changed_error)
    else -> appString(R.string.offline_folder_sync_error)
}
