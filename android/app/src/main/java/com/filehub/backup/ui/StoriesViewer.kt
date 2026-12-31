package com.filehub.backup.ui

import android.animation.ValueAnimator
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.filehub.backup.MemoryPlayback
import com.filehub.backup.Photo
import com.filehub.backup.R

@Composable
internal fun StoriesViewer(
    playback: MemoryPlayback, account: String, tileFor: (Photo) -> Rect?,
    onOpenFull: (Int) -> Unit, onClose: () -> Unit,
    onSlideSelected: suspend (Photo) -> Unit = {},
) {
    val photos = playback.photos
    var index by remember(playback) { mutableIntStateOf(playback.start) }
    val photo = photos[index]
    val scope = rememberCoroutineScope()
    val drag = remember { StoryDrag(scope) }
    val reveal = remember { Animatable(0f) }
    var closing by remember { mutableStateOf(false) }
    // At close, resolve the current card again. Its position may have changed.
    val tile = remember(playback, closing) { tileFor(photo) }
    var paused by remember { mutableStateOf(false) }
    var retry by remember(index) { mutableIntStateOf(0) }
    var failed by remember(index, retry) { mutableStateOf(false) }
    var videoReady by remember(index, retry) { mutableStateOf(false) }
    val progress = remember(index, retry) { mutableFloatStateOf(0f) }
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val foreground = lifecycle.isAtLeast(Lifecycle.State.RESUMED)
    val running = foreground && !closing && !paused && !drag.pressed && !drag.settling && !failed
    var motion by remember { mutableStateOf(ValueAnimator.areAnimatorsEnabled()) }
    LaunchedEffect(Unit) {
        val scale = coroutineContext[MotionDurationScale]
        snapshotFlow { scale?.scaleFactor ?: 1f }.collect { motion = it > 0f && ValueAnimator.areAnimatorsEnabled() }
    }

    fun close() {
        if (closing) return
        closing = true
    }
    fun step(direction: Int) {
        if (closing) return
        val target = index + direction
        if (target in photos.indices) index = target else close()
    }
    fun toggle() { if (!closing) paused = !paused }

    LaunchedEffect(index) { onSlideSelected(photo) }
    LaunchedEffect(closing) {
        if (closing) {
            reveal.animateTo(0f, tween(230))
            onClose()
        } else reveal.animateTo(1f, tween(320))
    }

    Dialog(onDismissRequest = ::close, properties = DialogProperties(
        usePlatformDefaultWidth = false, decorFitsSystemWindows = false, dismissOnClickOutside = false,
    )) {
        val view = LocalView.current
        DisposableEffect(view) {
            val window = (view.parent as? DialogWindowProvider)?.window
            if (window != null) {
                window.setDimAmount(0f)
                window.setWindowAnimations(0)
                WindowCompat.getInsetsController(window, view).apply {
                    isAppearanceLightStatusBars = false
                    isAppearanceLightNavigationBars = false
                }
            }
            onDispose { }
        }
        DisposableEffect(view, running) {
            view.keepScreenOn = running
            onDispose { view.keepScreenOn = false }
        }
        val frame = key(index, retry) {
            rememberStoryFrame(account, photos, index) { failed = true }
        }
        if (!photo.isVideo) key(index, retry) {
            StoryTimer(running && frame.ready, progress) {
                if (!drag.pressed && !paused) step(1)
            }
        }

        BoxWithConstraints(Modifier.fillMaxSize().pauseOnTouch(drag)) {
            val density = LocalDensity.current
            val direction = LocalLayoutDirection.current
            val safe = WindowInsets.safeDrawing.asPaddingValues()
            val left = safe.calculateLeftPadding(direction)
            val right = safe.calculateRightPadding(direction)
            val top = safe.calculateTopPadding()
            val bottom = safe.calculateBottomPadding()
            val compact = maxHeight - top - bottom < 460.dp
            val header = if (compact) 72.dp else 70.dp
            val strip = if (compact) 62.dp else 78.dp
            val caption = if (compact) 0.dp else 26.dp + 54.dp * density.fontScale.coerceAtMost(2f)
            val area = with(density) {
                val y = (header + top).toPx()
                Rect(left.toPx(), y, (maxWidth - right).toPx().coerceAtLeast(left.toPx() + 1f),
                    (maxHeight - bottom - strip - caption).toPx().coerceAtLeast(y + 1f))
            }
            val imagePadding = PaddingValues(
                start = safe.calculateStartPadding(direction), top = top + header,
                end = safe.calculateEndPadding(direction), bottom = bottom + strip + caption,
            )
            // Gesture coordinates must stay in the window, not travel with the card.
            // Buttons and the scrollable filmstrip above this hit plane get first refusal.
            Box(Modifier.matchParentSize().storyGestures(
                drag, index, paused, ::step, ::toggle, ::close,
                openFull = { if (!closing) onOpenFull(index) },
            ))
            Box(Modifier.fillMaxSize().graphicsLayer {
                // A short pull springs back. A committed pull shrinks into the visible tile.
                val pull = drag.offset
                val amount = (pull.y / size.height).coerceIn(0f, 1f)
                val fraction = reveal.value
                translationX = if (amount > 0) pull.x * fraction else 0f
                val fading = tile == null && closing
                translationY = if (fading) pull.y * (2f - fraction) else pull.y * fraction
                scaleX = 1f - amount * .24f * (if (fading) 1f else fraction)
                scaleY = scaleX
                alpha = if (tile == null) fraction else 1f
                if (amount > 0f) {
                    shape = RoundedCornerShape(24.dp * (amount * 10f).coerceAtMost(1f))
                    clip = true
                } else clip = false
            }.storyClip(tile) { reveal.value }) {
                StoryArtwork(frame, tile, area, compact, { reveal.value }, progress,
                    pan = { if (drag.offset.y == 0f) drag.offset.x else 0f },
                    motion = motion, videoVisible = videoReady && !failed && !closing)
                if (photo.isVideo && !failed) key(index, retry) {
                    StoryVideo(
                        photo, running, progress, onFirstFrame = { videoReady = true }, onFailure = { failed = true },
                        advance = { if (!drag.pressed && !paused) step(1) },
                        modifier = Modifier.fillMaxSize().padding(imagePadding).graphicsLayer {
                            alpha = if (closing) 0f else reveal.value
                            translationX = if (drag.offset.y == 0f) drag.offset.x else 0f
                        },
                    )
                }
                val controls = Modifier.padding(safe).graphicsLayer { alpha = reveal.value }
                StoryHeader(photos, index, progress, paused || drag.pressed, compact, ::toggle, ::close,
                    controls.align(Alignment.TopCenter).fillMaxWidth())
                StoryFilmstrip(account, photos, index, onSelect = { selected ->
                    if (!closing) {
                        if (selected == index) retry++ else index = selected
                    }
                }, modifier = controls.align(Alignment.BottomCenter).padding(bottom = if (compact) 3.dp else 12.dp))
                if (failed || !frame.ready || (photo.isVideo && !videoReady)) {
                    Box(Modifier.fillMaxSize().padding(imagePadding), contentAlignment = Alignment.Center) {
                        if (failed) StoryFailure(photo.isVideo,
                            retry = { retry++ }, skip = { step(1) }, open = { onOpenFull(index) })
                        else CircularProgressIndicator(Modifier.size(32.dp), color = Color.White, strokeWidth = 3.dp)
                    }
                }
            }
        }
    }
}

@Composable
private fun StoryFailure(video: Boolean, retry: () -> Unit, skip: () -> Unit, open: () -> Unit) {
    Surface(shape = RoundedCornerShape(22.dp), color = Color(0xED151B25), contentColor = Color.White) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Text(appString(if (video) R.string.story_video_failed else R.string.story_failed))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = retry) { Text(appString(R.string.photo_ui_retry)) }
                TextButton(onClick = skip) { Text(appString(R.string.story_skip), color = Color.White) }
            }
            if (video) TextButton(onClick = open) { Text(appString(R.string.photo_ui_open_video), color = Color.White) }
        }
    }
}
