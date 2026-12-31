package com.filehub.backup.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.view.TextureView
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import coil.compose.AsyncImagePainter
import coil.compose.rememberAsyncImagePainter
import coil.imageLoader
import coil.request.ImageRequest
import com.filehub.backup.Api
import com.filehub.backup.Net
import com.filehub.backup.Photo
import com.filehub.backup.StoryClock
import kotlinx.coroutines.delay

internal fun storyRequest(ctx: Context, account: String, photo: Photo, small: Boolean): ImageRequest {
    val width = if (small) 192 else 1280
    val suffix = if (small) "192v2" else "story"
    val key = "$account|${photo.source}|${photo.path}|${photo.revision}@$suffix"
    return ImageRequest.Builder(ctx).data(Api.photoThumbUrl(photo, width)).size(width)
        .apply { if (!small) allowHardware(false) }
        .memoryCacheKey(key).diskCacheKey(key).crossfade(false).build()
}

internal data class StoryFrame(
    val index: Int, val photo: Photo, val painter: Painter?, val ready: Boolean, val colors: ImageBitmap?,
)

/** Average 6×6 samples per cell. Filtering this tiny texture produces a soft backdrop
 * even on devices without RenderEffect, with no second full-resolution bitmap. */
private fun backdrop(bitmap: Bitmap): ImageBitmap? {
    if (bitmap.config == Bitmap.Config.HARDWARE || bitmap.isRecycled) return null
    val sample = Bitmap.createScaledBitmap(bitmap, 36, 36, true)
    val pixels = IntArray(36 * 36)
    sample.getPixels(pixels, 0, 36, 0, 0, 36, 36)
    if (sample !== bitmap) sample.recycle()
    val colors = IntArray(36) { cell ->
        val start = cell / 6 * 6 * 36 + cell % 6 * 6
        var r = 0
        var g = 0
        var b = 0
        for (dy in 0..5) for (dx in 0..5) {
            val pixel = pixels[start + 36 * dy + dx]
            r += (pixel ushr 16) and 255
            g += (pixel ushr 8) and 255
            b += pixel and 255
        }
        android.graphics.Color.rgb(r / 36, g / 36, b / 36)
    }
    return Bitmap.createBitmap(colors, 6, 6, Bitmap.Config.ARGB_8888).asImageBitmap()
}

/** Called inside a key for the current photo and attempt. Never reuse another slide's painter. */
@Composable
internal fun rememberStoryFrame(
    account: String, photos: List<Photo>, index: Int, onError: () -> Unit,
): StoryFrame {
    val context = LocalContext.current
    val photo = photos[index]
    val small = rememberAsyncImagePainter(remember { storyRequest(context, account, photo, true) })
    val large = rememberAsyncImagePainter(remember { storyRequest(context, account, photo, false) })
    val preview = large.state as? AsyncImagePainter.State.Success
    val failed = large.state is AsyncImagePainter.State.Error
    LaunchedEffect(failed) { if (failed && !photo.isVideo) onError() }
    // A single, cancellable look-ahead. Do not retry failed previews in a loop.
    val ready = preview != null || photo.isVideo
    LaunchedEffect(ready) {
        if (ready) photos.getOrNull(index + 1)?.let {
            context.imageLoader.execute(storyRequest(context, account, it, false))
        }
    }
    val painter = preview?.painter ?: (small.state as? AsyncImagePainter.State.Success)?.painter
    val bitmap = (preview?.result?.drawable as? BitmapDrawable)?.bitmap
    val colors = remember(bitmap) { bitmap?.let(::backdrop) }
    return remember(painter, ready, colors) { StoryFrame(index, photo, painter, ready, colors) }
}

@Composable
internal fun StoryTimer(running: Boolean, progress: MutableFloatState, advance: () -> Unit) {
    val clock = remember { StoryClock() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val next by rememberUpdatedState(advance)
    LaunchedEffect(lifecycle, running) {
        if (!running) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                while (progress.floatValue < 1f) {
                    progress.floatValue = clock.frame(withFrameNanos { it })
                }
                next()
            } finally { clock.pause() }
        }
    }
}

/** Only the active slide owns a decoder. The outgoing transition uses the poster. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun StoryVideo(
    photo: Photo,
    playing: Boolean,
    progress: MutableFloatState,
    onFirstFrame: () -> Unit,
    onFailure: () -> Unit,
    advance: () -> Unit,
    modifier: Modifier,
) {
    val ctx = LocalContext.current
    val show by rememberUpdatedState(onFirstFrame)
    val fail by rememberUpdatedState(onFailure)
    val next by rememberUpdatedState(advance)
    var aspect by remember { mutableFloatStateOf(1f) }
    var rendered by remember { mutableStateOf(false) }
    val player = remember {
        // A missing file stays missing until the user retries. Don't spend most
        // of a short story repeating the same request for a permanent error.
        val policy = object : DefaultLoadErrorHandlingPolicy(1) {
            override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
                val http = loadErrorInfo.exception as? HttpDataSource.InvalidResponseCodeException
                return when (http?.responseCode) {
                    400, 401, 403, 404, 410, 416 -> C.TIME_UNSET
                    else -> super.getRetryDelayMsFor(loadErrorInfo)
                }
            }
        }
        ExoPlayer.Builder(ctx)
            .setMediaSourceFactory(DefaultMediaSourceFactory(OkHttpDataSource.Factory(Net.client))
                .setLoadErrorHandlingPolicy(policy))
            .build()
    }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) { fail() }
            override fun onRenderedFirstFrame() {
                rendered = true
                show()
            }
            override fun onVideoSizeChanged(size: VideoSize) {
                if (size.width > 0 && size.height > 0) aspect = size.width * size.pixelWidthHeightRatio / size.height
            }
        }
        player.addListener(listener)
        player.setMediaItem(MediaItem.fromUri(Api.downloadUrl(photo.source, photo.path, inline = true)))
        player.prepare()
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(playing, lifecycle) {
        if (!playing) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            player.play()
            try {
                while (true) {
                    if (player.playbackState == Player.STATE_ENDED) {
                        if (rendered) next() else fail()
                        break
                    }
                    if (rendered && player.duration > 0) {
                        progress.floatValue = (player.currentPosition.toFloat() / player.duration).coerceIn(0f, 1f)
                    }
                    delay(60)
                }
            } finally { player.pause() }
        }
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        AndroidView(
            factory = { TextureView(it).apply { player.setVideoTextureView(this) } },
            update = { it.alpha = if (rendered) 1f else 0f },
            modifier = Modifier.aspectRatio(aspect),
        )
    }
}
