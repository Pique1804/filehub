package com.filehub.backup.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import com.filehub.backup.Photo
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

private val Night = Color(0xFF090C12)
private val Shade = Brush.verticalGradient(
    0f to Color(0xD0050912), .36f to Color(0x59060912), .62f to Color(0x86060912), 1f to Color(0xFA05080F),
)

@Composable
internal fun storyDate(photo: Photo): String {
    val locale = LocalAppResources.current.configuration.locales[0]
    return remember(locale, photo.modTime) {
        Instant.ofEpochSecond(photo.modTime).atZone(ZoneId.systemDefault()).toLocalDate()
            .format(DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG).withLocale(locale))
    }
}

/** Reveal from the exact tapped tile. Interpolate the crop and image scale separately
 * so portrait and landscape media retain their aspect ratio throughout the motion. */
@Composable
internal fun Modifier.storyClip(tile: Rect?, reveal: () -> Float): Modifier {
    val path = remember { Path() }
    return drawWithContent {
        val t = reveal()
        if (tile == null || t >= 1f) drawContent()
        else {
            val bounds = androidx.compose.ui.geometry.lerp(tile, Rect(Offset.Zero, size), t)
            path.reset()
            path.addRoundRect(RoundRect(bounds, CornerRadius(16.dp.toPx() * (1f - t))))
            clipPath(path) { this@drawWithContent.drawContent() }
        }
    }
}

@Composable
internal fun StoryArtwork(
    frame: StoryFrame,
    tile: Rect?,
    imageArea: Rect,
    compact: Boolean,
    reveal: () -> Float,
    progress: FloatState,
    pan: () -> Float,
    motion: Boolean,
    videoVisible: Boolean,
) {
    val captionTop = with(LocalDensity.current) { imageArea.bottom.toDp() }
    AnimatedContent(
        targetState = frame,
        // The dialog has a transparent window for the tile reveal. Keep the gallery
        // covered even while both moving slides have partial opacity.
        modifier = Modifier.fillMaxSize().background(Night),
        contentKey = { it.index },
        transitionSpec = {
            val direction = if (targetState.index >= initialState.index) 1 else -1
            (fadeIn(tween(240)) + slideInHorizontally(tween(260)) { it * direction / 12 })
                .togetherWith(fadeOut(tween(120, delayMillis = 140)) +
                    slideOutHorizontally(tween(260)) { -it * direction / 10 })
        },
        label = "Memory",
    ) { slide ->
        Box(Modifier.fillMaxSize().background(Night)) {
            val image = slide.painter
            if (slide.colors != null) {
                Image(slide.colors, null, contentScale = ContentScale.FillBounds,
                    filterQuality = FilterQuality.Low, modifier = Modifier.matchParentSize())
            } else {
                Box(Modifier.matchParentSize().background(Brush.verticalGradient(
                    listOf(Color(0xFF18283F), Color(0xFF35465B), Color(0xFF101621)))))
            }
            Box(Modifier.matchParentSize().background(Shade))
            if (image != null && !(videoVisible && slide.index == frame.index)) {
                Image(image, if (slide.ready) slide.photo.name else null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.matchParentSize().graphicsLayer {
                        val t = if (tile != null) reveal() else 1f
                        val initial = tile ?: imageArea
                        val zoom = if (motion && slide.ready && !slide.photo.isVideo) 1f + .03f * progress.floatValue else 1f
                        val intrinsic = image.intrinsicSize
                        if (intrinsic.isSpecified && intrinsic.width > 0 && intrinsic.height > 0) {
                            val base = minOf(size.width / intrinsic.width, size.height / intrinsic.height)
                            val crop = maxOf(initial.width / intrinsic.width, initial.height / intrinsic.height)
                            val fit = minOf(imageArea.width / intrinsic.width, imageArea.height / intrinsic.height)
                            val scale = lerp(crop, fit * zoom, t) / base
                            scaleX = scale
                            scaleY = scale
                        }
                        translationX = lerp(initial.center.x, imageArea.center.x, t) - size.width / 2 + pan() * t
                        translationY = lerp(initial.center.y, imageArea.center.y, t) - size.height / 2
                    })
            }
        }
    }
    // Keep exactly one caption. Two dates cross-fading in the same place are illegible.
    if (!compact) key(frame.index) {
        val caption = remember { Animatable(0f) }
        LaunchedEffect(Unit) { caption.animateTo(1f, tween(175, delayMillis = 85)) }
        Column(Modifier.fillMaxWidth().padding(top = captionTop + 10.dp)
            .graphicsLayer {
                alpha = reveal() * caption.value
                translationY = 7.dp.toPx() * (1f - caption.value)
            }, horizontalAlignment = Alignment.CenterHorizontally) {
            Text(yearsAgoLabel(frame.photo.modTime), maxLines = 1, color = Color.White,
                fontFamily = Golos, fontSize = 25.sp, lineHeight = 30.sp, fontWeight = FontWeight.ExtraBold)
            Spacer(Modifier.height(4.dp))
            Text(storyDate(frame.photo), color = Color.White.copy(alpha = .92f), maxLines = 1,
                fontFamily = Golos, fontSize = 14.sp, lineHeight = 19.sp)
        }
    }
}
