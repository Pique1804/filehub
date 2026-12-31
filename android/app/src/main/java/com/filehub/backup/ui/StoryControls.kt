package com.filehub.backup.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.filehub.backup.Photo
import com.filehub.backup.R
import com.filehub.backup.storySegments

@Composable
internal fun StoryHeader(
    photos: List<Photo>, index: Int, progress: FloatState, paused: Boolean, compact: Boolean,
    onToggle: () -> Unit, onClose: () -> Unit, modifier: Modifier,
) {
    Column(modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
        Canvas(Modifier.fillMaxWidth().height(3.dp)) {
            val gap = 4.dp.toPx()
            val range = storySegments(photos.size, index, (size.width / 26.dp.toPx()).toInt())
            val width = ((size.width + gap) / range.count() - gap).coerceAtLeast(1f)
            val radius = CornerRadius(size.height / 2)
            for (i in range) {
                val pos = Offset((i - range.first) * (width + gap), 0f)
                val fraction = when {
                    i < index -> 1f
                    i == index -> progress.floatValue
                    else -> 0f
                }
                drawRoundRect(Color.White.copy(alpha = .32f), pos, Size(width, size.height), radius)
                if (fraction > 0) drawRoundRect(Color.White, pos, Size(width * fraction, size.height), radius)
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(horizontal = 6.dp)) {
                Text(appString(R.string.story_position, index + 1, photos.size), color = Color.White,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp,
                    fontWeight = FontWeight.Bold, fontFamily = Golos)
                if (compact) Text(storyDate(photos[index]), color = Color.White.copy(alpha = .9f), fontSize = 12.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, fontFamily = Golos)
            }
            IconButton(onClick = onToggle, modifier = Modifier.background(Color.Black.copy(alpha = .24f), CircleShape)) {
                Icon(if (paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                    appString(if (paused) R.string.story_resume else R.string.story_pause), tint = Color.White)
            }
            Spacer(Modifier.width(4.dp))
            IconButton(onClick = onClose, modifier = Modifier.background(Color.Black.copy(alpha = .24f), CircleShape)) {
                Icon(Icons.Rounded.Close, appString(R.string.action_close), tint = Color.White)
            }
        }
    }
}

@Composable
internal fun StoryFilmstrip(
    account: String, photos: List<Photo>, index: Int, onSelect: (Int) -> Unit, modifier: Modifier,
) {
    val context = LocalContext.current
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val visible = (maxWidth / 52.dp).toInt().coerceAtLeast(1)
        val first = (index - visible / 2).coerceIn(0, (photos.size - visible).coerceAtLeast(0))
        val list = rememberLazyListState(initialFirstVisibleItemIndex = first)
        LaunchedEffect(index, visible) {
            if (list.firstVisibleItemIndex != first || list.firstVisibleItemScrollOffset > 0) {
                list.animateScrollToItem(first)
            }
        }
        LazyRow(Modifier.fillMaxWidth(), state = list,
            horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterHorizontally)) {
            itemsIndexed(photos, key = { i, _ -> i }) { i, photo ->
                val selected = i == index
                val shape = RoundedCornerShape(12.dp)
                Box(Modifier.size(50.dp, 56.dp).clip(shape)
                    .selectable(selected, role = Role.Button, onClick = { onSelect(i) })
                    .then(if (selected) Modifier.border(2.dp, Color.White, shape) else Modifier)
                    .padding(4.dp)) {
                    AsyncImage(
                        model = remember(account, photo) { storyRequest(context, account, photo, true) },
                        contentDescription = appString(R.string.story_choose, i + 1, photos.size, storyDate(photo)),
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize().graphicsLayer { alpha = if (selected) 1f else .62f }
                            .clip(RoundedCornerShape(9.dp)).background(Color(0xFF2A3040)),
                    )
                    if (photo.isVideo) Icon(Icons.Rounded.PlayArrow, null, tint = Color.White,
                        modifier = Modifier.align(Alignment.Center).size(20.dp))
                }
            }
        }
    }
}
