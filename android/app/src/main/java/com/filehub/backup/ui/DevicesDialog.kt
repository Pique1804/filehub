package com.filehub.backup.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.filehub.backup.*
import com.filehub.backup.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

@Composable
internal fun DevicesDialog(reporting: Boolean, onReporting: (Boolean) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { Prefs(context) }
    val thisId = remember { DeviceReports.id(context, prefs.accountScope()) }
    var refresh by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var devices by remember { mutableStateOf(emptyList<JSONObject>()) }
    var server by remember { mutableStateOf<JSONObject?>(null) }
    var sendFailed by remember { mutableStateOf(false) }
    var showPending by remember { mutableStateOf(false) }
    val locale = LocalAppResources.current.configuration.locales[0]
    val format = remember(locale) { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale) }
    val unknown = appString(R.string.device_unknown)
    fun time(value: Long) = if (value > 0) format.format(Date(value * 1000)) else unknown

    LaunchedEffect(refresh, reporting) {
        loading = true
        failed = false
        sendFailed = false
        try {
            if (reporting) {
                val scope = prefs.backupScope()
                val albums = prefs.selectedAlbums
                val counts = DeviceReports.measure(context, scope, albums)
                sendFailed = !DeviceReports.report(context, scope, albums, counts)
            }
            val result = profileRequest("/api/devices")
            server = result.optJSONObject("serverBackup")
            val list = result.getJSONArray("devices")
            devices = List(list.length()) { list.getJSONObject(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        } finally { loading = false }
    }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = Fh.Bg) {
            Column(Modifier.safeDrawingPadding().padding(horizontal = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.widthIn(max = 730.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onClose) { Icon(Icons.Outlined.Close, appString(R.string.action_close)) }
                    Text(appString(R.string.devices_title), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    IconButton(onClick = { refresh++ }, enabled = !loading) {
                        Icon(Icons.Outlined.Refresh, appString(R.string.action_update))
                    }
                }
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                LazyColumn(Modifier.widthIn(max = 730.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(vertical = 12.dp)) {
                    item {
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(appString(R.string.devices_report), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                                FhSwitch(reporting, onReporting, appString(R.string.devices_report))
                            }
                            Text(appString(R.string.devices_help), color = Fh.Muted, style = MaterialTheme.typography.bodySmall)
                            if (sendFailed) Text(appString(R.string.devices_send_failed), color = MaterialTheme.colorScheme.error)
                        }
                    }
                    if (failed) item { Text(appString(R.string.profile_load_failed), color = MaterialTheme.colorScheme.error) }
                    server?.takeIf { it.optString("state") in setOf("ok", "error", "running") }?.let { job ->
                        item {
                            FhCard(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(appString(R.string.devices_server_title), style = MaterialTheme.typography.titleMedium)
                                    val state = when (job.optString("state")) {
                                        "running" -> R.string.devices_server_running
                                        "error" -> R.string.devices_server_failed
                                        else -> R.string.devices_server_ok
                                    }
                                    Text(appString(state), color = if (job.optString("state") == "error") MaterialTheme.colorScheme.error else Fh.Text)
                                    if (job.optBoolean("stale")) Text(appString(R.string.devices_stale), color = MaterialTheme.colorScheme.error)
                                    if (job.optLong("completed") > 0) Text(appString(R.string.devices_completed, time(job.optLong("completed"))))
                                    if (job.optLong("files", -1) >= 0) Text(appString(R.string.devices_server_files, job.optLong("files")))
                                    Text(appString(if (job.optBoolean("checksumVerified")) R.string.devices_checksum else R.string.devices_no_checksum))
                                    Text(appString(R.string.devices_server_help), color = Fh.Muted, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                    if (!loading && !failed && devices.isEmpty()) item { Text(appString(R.string.devices_empty)) }
                    items(devices) { device ->
                        val local = device.optString("id") == thisId && device.optString("username") == prefs.user
                        FhCard(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(device.optString("name"), style = MaterialTheme.typography.titleLarge)
                                Text(device.optString("username") + if (local) " · " + appString(R.string.devices_here) else "", color = Fh.Muted)
                                if (device.optBoolean("stale")) Text(appString(R.string.devices_stale), color = MaterialTheme.colorScheme.error)
                                Text(appString(if (device.optBoolean("auto")) R.string.backup_sync_enabled else R.string.backup_sync_disabled))
                                val total = device.optInt("total", -1)
                                val confirmed = device.optInt("confirmed", -1)
                                val pending = device.optInt("pending", -1)
                                val errors = device.optInt("errors", -1)
                                if (total >= 0 && confirmed in 0..total) {
                                    if (total > 0) LinearProgressIndicator(progress = { confirmed.toFloat() / total },
                                        modifier = Modifier.fillMaxWidth(), color = Fh.Accent, trackColor = Fh.Track)
                                    Text(appString(R.string.devices_confirmed, confirmed, total))
                                    if (pending >= 0) Text(appString(R.string.sync_pending, pending))
                                    if (errors >= 0) Text(appString(R.string.devices_errors, errors),
                                        color = if (errors > 0) MaterialTheme.colorScheme.error else Fh.Muted)
                                    Text(appString(R.string.devices_checked, time(device.optLong("checkedAt"))), color = Fh.Muted)
                                } else Text(appString(R.string.backup_sync_counts_unknown), color = Fh.Muted)
                                Text(appString(R.string.devices_sync, time(device.optLong("lastSync"))))
                                val checked = device.optInt("secondChecked", -1)
                                val second = device.optInt("second", -1)
                                if (checked > 0 && second in 0..checked) {
                                    Text(appString(R.string.devices_second, second, checked, time(device.optLong("secondAt"))))
                                } else Text(appString(R.string.devices_no_second), color = Fh.Muted)
                                Text(appString(R.string.devices_seen, time(device.optLong("seenAt"))), style = MaterialTheme.typography.bodySmall, color = Fh.Muted)
                                if (local) TextButton(onClick = { showPending = true }) { Text(appString(R.string.devices_local)) }
                            }
                        }
                    }
                }
            }
        }
        if (showPending) PendingMediaDialog { showPending = false }
    }
}

/** Filenames stay on this phone. Re-read local receipts so the list can be newer than the report. */
@Composable
private fun PendingMediaDialog(onClose: () -> Unit) {
    val ctx = LocalContext.current
    var names by remember { mutableStateOf<List<String>?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        val prefs = Prefs(ctx)
        val scope = prefs.backupScope()
        val albums = prefs.selectedAlbums
        names = withContext(Dispatchers.IO) {
            runCatching {
                check(DeviceReports.canRead(ctx))
                val records = BackupLedger(ctx).use { it.all(scope) }
                val items = MediaScanner.scan(ctx, albums, chronological = false)
                check(prefs.backupScope() == scope && prefs.selectedAlbums == albums)
                items.filterNot { BackupLedger.matches(records[it.backupKey], it) }
                    .map { it.album + " / " + it.name }
            }.getOrNull()
        }
        failed = names == null
    }
    AlertDialog(onDismissRequest = onClose, title = { Text(appString(R.string.devices_local)) },
        text = {
            val list = names
            when {
                failed -> Text(appString(R.string.backup_sync_counts_unknown))
                list == null -> LinearProgressIndicator()
                list.isEmpty() -> Text(appString(R.string.backup_sync_nothing_new))
                else -> LazyColumn(Modifier.heightIn(max = 440.dp)) {
                    items(list) { name -> Text(name, Modifier.padding(vertical = 6.dp), maxLines = 3, overflow = TextOverflow.Ellipsis) }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text(appString(R.string.action_close)) } })
}
