package com.filehub.backup.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteForever
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.filehub.backup.Api
import com.filehub.backup.Net
import com.filehub.backup.TrashItem
import com.filehub.backup.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
private fun ago(ts: Long): String {
    val sec = (System.currentTimeMillis() / 1000 - ts).coerceAtLeast(0)
    return when {
        sec < 3600 -> appQuantity(R.plurals.file_ui_minutes_ago, (sec / 60).coerceAtLeast(1).toInt())
        sec < 86400 -> appQuantity(R.plurals.file_ui_hours_ago, (sec / 3600).toInt())
        else -> appQuantity(R.plurals.file_ui_days_ago, (sec / 86400).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    }
}

/** Tinted extension square per the design handoff (42dp, radius 12). */
@Composable
private fun TrashBadge(name: String, isDir: Boolean) {
    if (isDir) {
        Box(Modifier.size(42.dp).background(Fh.AccentSoft, RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.Folder, null, Modifier.size(20.dp), tint = Fh.AccentDeep)
        }
    } else {
        val ext = name.substringAfterLast('.', "").take(4).uppercase()
        val (bg, fg) = when (ext) {
            "JPG", "JPEG" -> Color(0xFFDCEDFF) to Color(0xFF005ECB)
            "PNG" -> Color(0xFFD7F0FA) to Color(0xFF00688F)
            "MP4", "MOV" -> Color(0xFFF3E5FB) to Color(0xFF8324A8)
            "ZIP", "RAR" -> Color(0xFFF6ECD4) to Color(0xFF8A6A00)
            "PDF" -> Color(0xFFFBE4DE) to Color(0xFFB3341F)
            "TXT", "DOC", "DOCX" -> Color(0xFFD8F1EC) to Color(0xFF00745F)
            else -> Color(0xFFDCEDFF) to Color(0xFF005ECB)
        }
        Box(Modifier.size(42.dp).background(bg, RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) {
            Text(
                if (ext.isEmpty()) appString(R.string.file_ui_extension_missing) else ext,
                color = fg, fontFamily = Golos, fontSize = 10.5.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 0.4.sp
            )
        }
    }
}

private sealed interface TrashConfirmation {
    data class Delete(val item: TrashItem) : TrashConfirmation
    data object Empty : TrashConfirmation
}

@Composable
fun TrashScreen(source: String, onClose: () -> Unit, onChanged: () -> Unit) {
    key(source) { TrashContents(source, onClose, onChanged) }
}

@Composable
private fun TrashContents(source: String, onClose: () -> Unit, onChanged: () -> Unit) {
    val scope = rememberCoroutineScope()
    val session = remember { Net.captureSession() }
    var items by remember { mutableStateOf<List<TrashItem>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var pending by remember { mutableStateOf<TrashConfirmation?>(null) }
    var busy by remember { mutableStateOf(false) }
    var stale by remember { mutableStateOf(false) }
    var actionError by remember { mutableIntStateOf(0) }
    val enabled = !loading && !busy && !stale

    suspend fun refresh() {
        loading = true
        val result = session?.let { withContext(Dispatchers.IO + it) { Api.trashList(source) } }
        stale = result == null
        if (result != null) items = result
        loading = false
    }

    fun perform(error: Int, restore: Boolean = false, action: () -> Boolean) {
        if (busy || loading || stale) return
        busy = true
        actionError = 0
        scope.launch {
            try {
                val success = session != null && withContext(Dispatchers.IO + session) { action() }
                if (!success) actionError = error
                if (success && restore) onChanged()
                // A failed response can follow a committed mutation. Re-read, never auto-retry a POST.
                refresh()
            } finally { busy = false }
        }
    }
    LaunchedEffect(Unit) { refresh() }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = Fh.Bg) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.statusBarsPadding().fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FhRoundButton(onClick = onClose) { Icon(Icons.Rounded.Close, appString(R.string.action_close), Modifier.size(18.dp), tint = Fh.Text2) }
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(appString(R.string.file_ui_trash), fontFamily = Golos, fontSize = 22.sp, fontWeight = FontWeight.ExtraBold,
                            letterSpacing = (-0.5).sp, color = Fh.Text)
                        Text(source, fontFamily = Golos, fontSize = 12.5.sp, color = Fh.Muted)
                    }
                    if (items.isNotEmpty()) Surface(
                        enabled = enabled, onClick = { pending = TrashConfirmation.Empty },
                        shape = RoundedCornerShape(12.dp), color = Fh.AccentSoft,
                    ) {
                        Text(appString(R.string.file_ui_trash_empty_action), Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                            fontFamily = Golos, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Fh.AccentDeep)
                    }
                }
                if (loading || busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Fh.Accent, trackColor = Fh.AccentSoft)
                if (actionError != 0 || stale) {
                    val message = listOfNotNull(
                        if (actionError != 0) appString(actionError) else null,
                        if (stale) appString(R.string.trash_refresh_failed) else null,
                    ).joinToString(" ")
                    if (!loading && !busy) RetryNotice(message, Modifier.padding(horizontal = 18.dp, vertical = 6.dp),
                        label = appString(R.string.refresh_list)) {
                        if (!busy && !loading) scope.launch { actionError = 0; refresh() }
                    }
                }
                if (!loading && !stale && items.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(appString(R.string.file_ui_trash_empty), fontFamily = Golos, fontSize = 13.5.sp, color = Fh.Muted)
                    }
                } else if (items.isNotEmpty()) LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 18.dp, end = 18.dp, bottom = 24.dp)) {
                    item {
                        FhSectionLabel(appString(R.string.file_ui_trash_retention),
                            Modifier.padding(start = 4.dp, bottom = 10.dp))
                    }
                    itemsIndexed(items, key = { _, t -> t.id }) { i, t ->
                        // Lazy rows that together read as one white rounded-20 card:
                        // first/last segments carry the rounded corners, dividers separate rows.
                        val shape = when {
                            items.size == 1 -> Fh.CardShape
                            i == 0 -> RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)
                            i == items.lastIndex -> RoundedCornerShape(bottomStart = 20.dp, bottomEnd = 20.dp)
                            else -> RoundedCornerShape(0.dp)
                        }
                        Column(Modifier.fillMaxWidth().background(Fh.Card, shape)) {
                            if (i > 0) HorizontalDivider(color = Fh.Divider)
                            Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                TrashBadge(t.name, t.isDir)
                                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                    Text(t.name, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        fontFamily = Golos, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Fh.Text)
                                    val from = t.origPath.substringBeforeLast('/', "")
                                    Text(if (from.isBlank()) ago(t.deletedAt) else appString(R.string.file_ui_trash_origin, from, ago(t.deletedAt)),
                                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        fontFamily = Golos, fontSize = 12.sp, color = Fh.Muted)
                                }
                                IconButton(enabled = enabled, onClick = {
                                    perform(R.string.trash_restore_failed, restore = true) { Api.trashRestore(source, t.id) }
                                }) { Icon(Icons.Outlined.Restore, appString(R.string.file_ui_trash_restore), Modifier.size(21.dp), tint = Fh.AccentDeep) }
                                IconButton(enabled = enabled, onClick = {
                                    pending = TrashConfirmation.Delete(t)
                                }) { Icon(Icons.Outlined.DeleteForever, appString(R.string.file_ui_trash_delete_permanently), Modifier.size(21.dp), tint = MaterialTheme.colorScheme.error) }
                            }
                        }
                    }
                }
            }
        }
    }

    val confirmation = pending ?: return
    val single = (confirmation as? TrashConfirmation.Delete)?.item
    AlertDialog(
        onDismissRequest = { pending = null },
        shape = RoundedCornerShape(22.dp), containerColor = Fh.Card, titleContentColor = Fh.Text, textContentColor = Fh.Text2,
        title = { Text(appString(if (single == null) R.string.file_ui_trash_empty_title else R.string.trash_delete_title),
            fontFamily = Golos, fontWeight = FontWeight.Bold) },
        text = {
            val message = if (single == null) appString(R.string.file_ui_trash_empty_warning, source)
            else {
                val location = source + "/" + single.origPath.ifBlank { single.name }.trimStart('/')
                appString(if (single.isDir) R.string.trash_delete_folder else R.string.trash_delete_warning, location)
            }
            Text(message, fontFamily = Golos)
        },
        confirmButton = {
            TextButton(enabled = enabled, onClick = {
                if (pending == confirmation) {
                    pending = null
                    if (single == null) perform(R.string.trash_empty_failed) { Api.trashEmpty(source) }
                    else perform(R.string.trash_delete_failed) { Api.trashDelete(source, single.id) }
                }
            }) {
                Text(appString(if (single == null) R.string.file_ui_trash_empty_action else R.string.file_ui_trash_delete_permanently),
                    fontFamily = Golos, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = { pending = null }) { Text(appString(R.string.action_cancel), fontFamily = Golos, color = Fh.Muted) } }
    )
}
