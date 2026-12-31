package com.filehub.backup.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.filehub.backup.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

@Stable
internal class StoryDrag(private val scope: CoroutineScope) {
    var pressed by mutableStateOf(false)
    var settling by mutableStateOf(false)
        private set
    var offset by mutableStateOf(Offset.Zero)
        private set
    private var rebound: Job? = null

    fun move(delta: Offset, vertical: Boolean) {
        rebound?.cancel()
        offset = if (vertical) Offset(delta.x * .12f, delta.y.coerceAtLeast(0f))
                 else Offset(delta.x * .38f, 0f)
    }

    fun release() {
        if (offset == Offset.Zero) return
        rebound?.cancel()
        rebound = scope.launch {
            settling = true
            try {
                Animatable(offset, Offset.VectorConverter).animateTo(Offset.Zero,
                    spring(dampingRatio = .82f, stiffness = 430f)) { offset = value }
            } finally { settling = false }
        }
    }
}

// Observe the first contact even if a child (e.g. the filmstrip) handles the gesture.
internal fun Modifier.pauseOnTouch(drag: StoryDrag) = pointerInput(drag) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        drag.pressed = true
        try {
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
            } while (event.changes.any { it.pressed })
        } finally { drag.pressed = false }
    }
}

@Composable
internal fun Modifier.storyGestures(
    drag: StoryDrag,
    index: Int,
    paused: Boolean,
    step: (Int) -> Unit,
    toggle: () -> Unit,
    dismiss: () -> Unit,
    openFull: () -> Unit,
): Modifier {
    val latestStep by rememberUpdatedState(step)
    val latestToggle by rememberUpdatedState(toggle)
    val latestDismiss by rememberUpdatedState(dismiss)
    val latestFull by rememberUpdatedState(openFull)
    val previous = appString(R.string.story_previous)
    val next = appString(R.string.story_next)
    val full = appString(R.string.story_full)
    val action = appString(if (paused) R.string.story_resume else R.string.story_pause)
    return semantics {
        onClick(action) { toggle(); true }
        customActions = listOf(
            CustomAccessibilityAction(previous) { step(-1); true },
            CustomAccessibilityAction(next) { step(1); true },
            CustomAccessibilityAction(full) { openFull(); true },
        )
    }.pointerInput(index, drag) {
        var lastCenterTap = 0L
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            var vertical: Boolean? = null
            var closing = false
            try {
                while (true) {
                    val event = awaitPointerEvent()
                    val pointer = event.changes.singleOrNull() ?: break
                    if (pointer.id != down.id || pointer.isConsumed) break
                    val delta = pointer.position - down.position
                    if (vertical == null && delta.getDistance() > viewConfiguration.touchSlop) {
                        vertical = abs(delta.y) >= abs(delta.x)
                    }
                    val axis = vertical
                    pointer.consume()
                    if (axis != null) drag.move(delta, axis)
                    if (pointer.pressed) continue

                    when (axis) {
                        true -> if (delta.y > minOf(size.height * .15f, 112.dp.toPx())) {
                            latestDismiss()
                            closing = true
                        }
                        false -> if (abs(delta.x) > minOf(size.width * .15f, 68.dp.toPx())) {
                            latestStep(if (delta.x < 0) 1 else -1)
                        }
                        null -> if (pointer.uptimeMillis - down.uptimeMillis < 250L) {
                            val x = down.position.x / size.width
                            when {
                                x < .33f -> latestStep(-1)
                                x > .67f -> latestStep(1)
                                lastCenterTap > 0L && down.uptimeMillis - lastCenterTap < viewConfiguration.doubleTapTimeoutMillis -> {
                                    lastCenterTap = 0L
                                    latestFull()
                                }
                                else -> {
                                    lastCenterTap = pointer.uptimeMillis
                                    latestToggle()
                                }
                            }
                        }
                    }
                    break
                }
            } finally {
                if (!closing) drag.release()
            }
        }
    }
}
