package com.filehub.backup.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.filehub.backup.DeviceSave
import com.filehub.backup.R
import com.filehub.backup.SaveQueue
import com.filehub.backup.SaveStatus
import com.filehub.backup.localizedSize

@Composable
internal fun DeviceSaveBanner(queue: SaveQueue) {
    val state by queue.status.collectAsStateWithLifecycle()
    if (state.rows.isEmpty()) return
    var details by remember(queue) { mutableStateOf(false) }
    val summary = if (state.failed == 0) appString(R.string.save_count, state.saved, state.rows.size)
                  else appString(R.string.save_result_count, state.saved, state.rows.size, state.failed)
    val line = when {
        state.running -> state.current?.name.orEmpty()
        state.failed > 0 -> (state.rows.first { it.result is DeviceSave.Failed }.result as DeviceSave.Failed).reason
        else -> (state.rows.lastOrNull()?.result as? DeviceSave.Saved)?.location.orEmpty()
    }
    Surface(onClick = { details = true }, color = Fh.Card, contentColor = Fh.Text, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
            Row {
                Text(summary, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                Text(appString(R.string.save_details), color = Fh.AccentDeep)
            }
            Text(line, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
                color = if (!state.running && state.failed > 0) MaterialTheme.colorScheme.error else Fh.Text2)
            if (state.running) SaveProgress(state)
            else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                if (state.failed > 0) TextButton(onClick = queue::retryFailed) {
                    Text(appString(R.string.save_retry_failed, state.failed))
                }
                TextButton(onClick = queue::dismiss) { Text(appString(R.string.save_dismiss)) }
            }
        }
    }
    if (details) {
        AlertDialog(
            onDismissRequest = { details = false },
            title = { Text(summary) },
            text = {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    itemsIndexed(state.rows) { index, row ->
                        Column {
                            Text(row.name, style = MaterialTheme.typography.labelLarge)
                            when (val result = row.result) {
                                is DeviceSave.Saved -> Text(result.location, style = MaterialTheme.typography.bodySmall)
                                is DeviceSave.Failed -> Text(result.reason, color = MaterialTheme.colorScheme.error)
                                null -> if (index == state.active) SaveProgress(state)
                                        else Text(appString(R.string.save_queued))
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { details = false }) { Text(appString(R.string.save_close)) } },
            dismissButton = {
                if (!state.running && state.failed > 0) TextButton(onClick = queue::retryFailed) {
                    Text(appString(R.string.save_retry_failed, state.failed))
                }
            },
        )
    }
}

@Composable
private fun SaveProgress(state: SaveStatus) {
    if (state.length > 0) {
        val fraction = (state.bytes.toDouble() / state.length).coerceIn(0.0, 1.0).toFloat()
        LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
        Text(appString(R.string.save_progress, (100 * fraction).toInt()), style = MaterialTheme.typography.bodySmall)
    } else {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        Text(appString(R.string.save_bytes, localizedSize(LocalAppResources.current, state.bytes)),
            style = MaterialTheme.typography.bodySmall)
    }
}
