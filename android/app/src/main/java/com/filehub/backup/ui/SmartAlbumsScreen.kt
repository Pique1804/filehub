package com.filehub.backup.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import com.filehub.backup.*
import com.filehub.backup.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate

@Composable
internal fun SmartAlbumsDialog(onOpenPhotos: (List<Photo>, Int) -> Unit, onClose: () -> Unit) {
    var albums by remember { mutableStateOf(emptyList<SmartAlbum>()) }
    var selected by remember { mutableStateOf<SmartRule?>(null) }
    var edit by remember { mutableStateOf<SmartRule?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    fun back() {
        when {
            edit != null -> edit = null
            selected != null -> { selected = null; refresh++ }
            else -> onClose()
        }
    }

    LaunchedEffect(refresh) {
        loading = true
        failed = false
        try {
            albums = SmartAlbums.list()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        } finally { loading = false }
    }

    Dialog(onDismissRequest = ::back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = Fh.Bg) {
            Box(Modifier.safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
                Column(Modifier.widthIn(max = 780.dp).fillMaxSize()) {
                    val draft = edit
                    val current = selected
                    Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = ::back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, appString(R.string.photo_ui_back)) }
                        val title = when {
                            draft != null -> appString(R.string.smart_rules)
                            current != null -> current.name
                            else -> appString(R.string.smart_title)
                        }
                        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (current == null && draft == null) IconButton(onClick = { refresh++ }, enabled = !loading) {
                            Icon(Icons.Outlined.Refresh, appString(R.string.action_update))
                        }
                    }
                    when {
                        draft != null -> RuleEditor(draft) { edit = null; selected = null; refresh++ }
                        current != null -> SmartAlbumView(current, onEdit = { edit = current }, onDeleted = ::back, onOpenPhotos = onOpenPhotos)
                        else -> {
                            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                            LazyColumn(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
                                contentPadding = PaddingValues(vertical = 8.dp)) {
                                item { Text(appString(R.string.smart_help), color = Fh.Muted, style = MaterialTheme.typography.bodyMedium) }
                                item { Button(onClick = { edit = SmartRule() }, modifier = Modifier.fillMaxWidth()) { Text(appString(R.string.smart_create)) } }
                                if (failed) item { Text(appString(R.string.profile_load_failed), color = MaterialTheme.colorScheme.error) }
                                items(albums, key = { it.rule.id }) { album ->
                                    FhCard(Modifier.fillMaxWidth()) {
                                        Row(Modifier.fillMaxWidth().clickable { selected = album.rule }.padding(12.dp),
                                            verticalAlignment = Alignment.CenterVertically) {
                                            if (album.coverPath.isNotEmpty()) {
                                                AsyncImage(Api.thumbUrl(album.coverSource, album.coverPath, 192), null,
                                                    modifier = Modifier.size(72.dp).clip(Fh.TileShape).background(Fh.BgAlt), contentScale = ContentScale.Crop)
                                                Spacer(Modifier.width(14.dp))
                                            }
                                            Column(Modifier.weight(1f)) {
                                                Text(album.rule.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                                Text(appString(R.string.photo_ui_results_count, album.count), color = Fh.Muted)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SmartAlbumView(rule: SmartRule, onEdit: () -> Unit, onDeleted: () -> Unit, onOpenPhotos: (List<Photo>, Int) -> Unit) {
    val scope = rememberCoroutineScope()
    var photos by remember { mutableStateOf(emptyList<Photo>()) }
    var total by remember { mutableIntStateOf(0) }
    var more by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    fun runRequest(delete: Boolean = false) {
        if (busy) return
        busy = true
        failed = false
        scope.launch {
            try {
                if (delete) {
                    SmartAlbums.delete(rule.id)
                    onDeleted()
                } else {
                    val page = SmartAlbums.photos(rule.id, photos.size)
                    photos = photos + page.photos
                    total = page.total
                    more = page.more && page.photos.isNotEmpty()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            } finally { busy = false }
        }
    }
    LaunchedEffect(rule.id) { runRequest() }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(appString(R.string.photo_ui_results_count, total), Modifier.weight(1f), color = Fh.Muted)
        TextButton(onClick = onEdit, enabled = !busy) { Text(appString(R.string.action_change)) }
        IconButton(onClick = { deleting = true }, enabled = !busy) {
            Icon(Icons.Outlined.DeleteOutline, appString(R.string.photo_ui_delete_album))
        }
    }
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (failed) Text(appString(R.string.profile_load_failed), Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error)
    LazyVerticalGrid(GridCells.Adaptive(104.dp), contentPadding = PaddingValues(8.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        itemsIndexed(photos) { index, photo ->
            Box(Modifier.aspectRatio(1f).clip(Fh.TileShape).background(Fh.BgAlt).clickable { onOpenPhotos(photos, index) }) {
                AsyncImage(Api.photoThumbUrl(photo, 320), photo.name, modifier = Modifier.matchParentSize(), contentScale = ContentScale.Crop)
                if (photo.isVideo) Icon(Icons.Rounded.PlayCircle, appString(R.string.video_library_nav), Modifier.align(Alignment.Center), tint = Color.White)
            }
        }
        if (!busy && (more || (failed && photos.isEmpty()))) item(span = { GridItemSpan(maxLineSpan) }) {
            TextButton(onClick = { runRequest() }) { Text(appString(if (failed) R.string.photo_ui_retry else R.string.photo_ui_load_more)) }
        }
        if (!busy && !failed && photos.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
            Text(appString(R.string.photo_ui_empty_album), Modifier.padding(12.dp))
        }
    }
    if (deleting) AlertDialog(onDismissRequest = { deleting = false },
        title = { Text(appString(R.string.photo_ui_delete_named_album, rule.name)) },
        text = { Text(appString(R.string.photo_ui_delete_album_hint)) },
        confirmButton = { TextButton(onClick = { deleting = false; runRequest(true) }) { Text(appString(R.string.photo_ui_delete)) } },
        dismissButton = { TextButton(onClick = { deleting = false }) { Text(appString(R.string.action_cancel)) } })
}

@Composable
private fun RuleEditor(original: SmartRule, onSaved: () -> Unit) {
    val scope = rememberCoroutineScope()
    var rule by remember { mutableStateOf(original) }
    var preview by remember(rule) { mutableStateOf<SmartMatches?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember(rule) { mutableStateOf(false) }
    var pickDate by remember { mutableStateOf("") }
    var pickPlace by remember { mutableStateOf(false) }
    var locationName by remember { mutableStateOf("") }
    fun submit(save: Boolean) {
        if (busy) return
        busy = true
        failed = false
        val submitted = rule
        scope.launch {
            try {
                if (save) {
                    SmartAlbums.save(submitted)
                    onSaved()
                } else {
                    val result = SmartAlbums.preview(submitted)
                    if (rule == submitted) preview = result
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            } finally { busy = false }
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(appString(R.string.smart_help), color = Fh.Muted, style = MaterialTheme.typography.bodyMedium)
        OutlinedTextField(value = rule.name, onValueChange = { rule = rule.copy(name = it.take(96)) },
            label = { Text(appString(R.string.photo_ui_album_name)) }, modifier = Modifier.fillMaxWidth(), enabled = !busy, singleLine = true)
        OutlinedTextField(value = rule.query, onValueChange = { rule = rule.copy(query = it.take(160)) },
            label = { Text(appString(R.string.smart_contains)) }, modifier = Modifier.fillMaxWidth(), enabled = !busy, singleLine = true)
        FhSegmented(options = listOf("all" to appString(R.string.smart_all), "photo" to appString(R.string.nav_photos),
            "video" to appString(R.string.video_library_nav)), selected = rule.kind, onSelect = { if (!busy) rule = rule.copy(kind = it) }, fitLabels = true)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(modifier = Modifier.weight(1f), onClick = { pickDate = "from" }, enabled = !busy) {
                Text(rule.from.ifEmpty { appString(R.string.photo_ui_from_date) })
            }
            OutlinedButton(modifier = Modifier.weight(1f), onClick = { pickDate = "to" }, enabled = !busy) {
                Text(rule.to.ifEmpty { appString(R.string.photo_ui_to_date) })
            }
        }
        if (rule.from.isNotEmpty() || rule.to.isNotEmpty()) {
            TextButton(onClick = { rule = rule.copy(from = "", to = "") }, enabled = !busy) { Text(appString(R.string.smart_clear_dates)) }
        }
        OutlinedButton(onClick = { pickPlace = true }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
            Text(appString(R.string.smart_place))
        }
        if (rule.lat != null) {
            Text(locationName.ifBlank { "${rule.lat}, ${rule.lon}" }, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(value = rule.radius, onValueChange = { rule = rule.copy(radius = it.take(16)) },
                    modifier = Modifier.weight(1f), label = { Text(appString(R.string.smart_radius)) },
                    singleLine = true, enabled = !busy, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                TextButton(onClick = { rule = rule.copy(lat = null, lon = null) }, enabled = !busy) { Text(appString(R.string.photo_ui_reset)) }
            }
        }
        if (!rule.canPreview) {
            val reason = when {
                !rule.validRange -> R.string.smart_invalid_dates
                !rule.validLocation -> R.string.smart_invalid_radius
                else -> R.string.smart_need_rule
            }
            Text(appString(reason), color = if (rule.hasFilter) MaterialTheme.colorScheme.error else Fh.Muted)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { submit(false) }, enabled = !busy && rule.canPreview, modifier = Modifier.weight(1f)) {
                Text(appString(R.string.smart_preview))
            }
            Button(onClick = { submit(true) }, enabled = !busy && rule.canSave, modifier = Modifier.weight(1f)) {
                Text(appString(R.string.action_save))
            }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (failed) Text(appString(R.string.profile_load_failed), color = MaterialTheme.colorScheme.error)
        preview?.let { result ->
            Text(appString(R.string.photo_ui_results_count, result.total), style = MaterialTheme.typography.titleMedium)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(result.photos) { photo ->
                    AsyncImage(Api.photoThumbUrl(photo, 192), photo.name,
                        modifier = Modifier.size(80.dp).clip(Fh.TileShape).background(Fh.BgAlt), contentScale = ContentScale.Crop)
                }
            }
        }
        Spacer(Modifier.height(20.dp))
    }
    if (pickDate.isNotEmpty()) {
        val from = pickDate == "from"
        val initial = if (from) rule.from else rule.to
        PhotoCalendarDialog(R.string.photo_ui_choose_date, onDismiss = { pickDate = "" }, onConfirm = { millis ->
            if (millis != null) {
                val date = LocalDate.ofEpochDay(millis / 86_400_000L).toString()
                rule = if (from) rule.copy(from = date) else rule.copy(to = date)
            }
            pickDate = ""
        }, initialDateMillis = initial.takeIf { it.isNotBlank() }?.let { LocalDate.parse(it).toEpochDay() * 86_400_000L })
    }
    if (pickPlace) PlacePicker(onDismiss = { pickPlace = false }) {
        rule = rule.copy(lat = it.lat, lon = it.lon)
        locationName = it.name
        pickPlace = false
    }
}

@Composable
private fun PlacePicker(onDismiss: () -> Unit, onSelect: (Place) -> Unit) {
    var places by remember { mutableStateOf<List<Place>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        try {
            val session = checkNotNull(Net.captureProfileSession())
            places = withContext(Dispatchers.IO + session) { Api.places() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(appString(R.string.smart_place)) },
        text = {
            Column {
                val all = places
                when {
                    failed -> Text(appString(R.string.profile_load_failed), color = MaterialTheme.colorScheme.error)
                    all == null -> LinearProgressIndicator()
                    all.isEmpty() -> Text(appString(R.string.photo_ui_empty_map))
                    else -> {
                        OutlinedTextField(filter, { filter = it }, singleLine = true, label = { Text(appString(R.string.smart_contains)) })
                        val filtered = remember(all, filter) { all.filter { it.path.contains(filter, ignoreCase = true) } }
                        LazyColumn(Modifier.heightIn(max = 420.dp)) {
                            items(filtered) { place ->
                                Row(Modifier.fillMaxWidth().clickable { onSelect(place) }.padding(vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    AsyncImage(Api.photoThumbUrl(place.photo(), 128), null, modifier = Modifier.size(56.dp).clip(Fh.TileShape), contentScale = ContentScale.Crop)
                                    Text(place.name, Modifier.weight(1f).padding(start = 10.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(appString(R.string.action_cancel)) } })
}
