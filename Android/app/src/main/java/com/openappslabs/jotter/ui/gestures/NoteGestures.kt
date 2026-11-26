/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Jotter
 *
 * Jotter is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 *
 * Jotter is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY;
 * without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with Jotter.
 * If not, see <https://www.gnu.org/licenses/>.
 */

package com.openappslabs.jotter.ui.gestures

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.openappslabs.jotter.ui.i18n.LocalStrings
import kotlin.math.abs
import kotlin.math.max

/** Actions performed with two/three fingers on the note editor. */
enum class NoteGesture {
    OPEN_ACTIONS,
    UNDO,
    EXIT,
    LAST_NOTE
}

/** Live progress of a gesture, from 0 to 1 as the fingers travel. */
data class NoteGestureProgress(
    val gesture: NoteGesture,
    val progress: Float
)

/** Release above this fraction to run the action; below it, snap back. */
const val GESTURE_COMMIT_PROGRESS = 0.32f

const val GESTURE_MAX_OFFSET_X_DP = 72f
const val GESTURE_MAX_OFFSET_Y_DP = 56f

private const val START_THRESHOLD = 70f
private const val FULL_DISTANCE_VERTICAL = 260f
private const val FULL_DISTANCE_HORIZONTAL = 300f
private const val FLICK_VELOCITY = 1.8f
private const val MIN_FLICK_PROGRESS = 0.12f
private const val COOLDOWN_MS = 350L

/**
 * Recognizes the note gestures on a touchscreen. Single-finger editing and
 * two-finger vertical scrolling pass through untouched; only a recognized
 * horizontal swipe (or a three-finger vertical one) is consumed.
 */
fun Modifier.noteTouchGestures(
    enabled: Boolean,
    onProgress: (NoteGestureProgress?) -> Unit,
    onCommit: (NoteGesture) -> Unit
): Modifier {
    if (!enabled) return this
    return pointerInput(Unit) {
        var lastCommitAt = 0L
        awaitEachGesture {
            var target = 0
            var start = Offset.Zero
            var gesture: NoteGesture? = null
            var progress = 0f
            var maxProgress = 0f
            var maxVelocity = 0f
            var lastDistance = 0f
            var lastTime = 0L
            var consuming = false
            var cancelled = false

            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)

            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val pressed = event.changes.filter { it.pressed }
                if (pressed.isEmpty()) break
                val time = pressed.maxOfOrNull { it.uptimeMillis } ?: 0L

                if (gesture != null) {
                    if (pressed.size > target) {
                        // Extra finger while an action was already recognized:
                        // never guess, cancel the whole sequence.
                        cancelled = true
                        gesture = null
                        break
                    }
                    if (pressed.size < target) break
                } else {
                    when {
                        target != 0 && pressed.size < target -> break
                        target != 0 && pressed.size > 3 -> {
                            target = 0
                            continue
                        }
                        target != 0 && pressed.size > target -> {
                            // A third finger arrived before the two-finger
                            // direction was decided: restart as a three.
                            target = pressed.size
                            start = centroid(pressed)
                            lastDistance = 0f
                            lastTime = time
                            maxProgress = 0f
                            maxVelocity = 0f
                            progress = 0f
                        }
                        target == 0 && (pressed.size == 2 || pressed.size == 3) -> {
                            if (time - lastCommitAt < COOLDOWN_MS) continue
                            target = pressed.size
                            start = centroid(pressed)
                            lastDistance = 0f
                            lastTime = time
                            maxProgress = 0f
                            maxVelocity = 0f
                            progress = 0f
                        }
                        target == 0 -> continue
                    }
                }

                if (target != 2 && target != 3) continue

                val current = centroid(pressed)
                val dx = current.x - start.x
                val dy = current.y - start.y

                if (gesture == null) {
                    val chosen = when (target) {
                        3 -> when {
                            abs(dy) >= START_THRESHOLD && abs(dy) > abs(dx) * 1.15f ->
                                if (dy < 0f) NoteGesture.OPEN_ACTIONS else NoteGesture.UNDO
                            else -> null
                        }
                        2 -> when {
                            abs(dx) >= START_THRESHOLD && abs(dx) > abs(dy) * 1.25f ->
                                if (dx > 0f) NoteGesture.EXIT else NoteGesture.LAST_NOTE
                            else -> null
                        }
                        else -> null
                    } ?: continue
                    gesture = chosen
                }

                val active = gesture ?: continue
                val distance = if (active == NoteGesture.OPEN_ACTIONS || active == NoteGesture.UNDO) {
                    abs(dy)
                } else {
                    abs(dx)
                }
                val full = if (active == NoteGesture.OPEN_ACTIONS || active == NoteGesture.UNDO) {
                    FULL_DISTANCE_VERTICAL
                } else {
                    FULL_DISTANCE_HORIZONTAL
                }
                progress = (distance / full).coerceIn(0f, 1f)
                maxProgress = max(maxProgress, progress)

                val elapsed = time - lastTime
                if (elapsed > 0) {
                    maxVelocity = max(maxVelocity, max(0f, distance - lastDistance) / elapsed)
                }
                lastDistance = distance
                lastTime = time

                if (!consuming) {
                    event.changes.forEach { it.consume() }
                    consuming = true
                }
                onProgress(NoteGestureProgress(active, progress))
            }

            val active = gesture
            if (active != null && !cancelled &&
                (progress >= GESTURE_COMMIT_PROGRESS ||
                    (maxProgress >= MIN_FLICK_PROGRESS && maxVelocity >= FLICK_VELOCITY))
            ) {
                lastCommitAt = lastTime
                onCommit(active)
            } else {
                onProgress(null)
            }
        }
    }
}

private fun centroid(changes: List<PointerInputChange>): Offset {
    var x = 0f
    var y = 0f
    for (change in changes) {
        x += change.position.x
        y += change.position.y
    }
    val count = changes.size.coerceAtLeast(1)
    return Offset(x / count, y / count)
}

/**
 * Painted below the editor. The Scaffold slides over it while the fingers
 * move, revealing the action that a release will run.
 */
@Composable
fun NoteGestureBackdrop(
    gesture: NoteGesture?,
    progress: Float,
    modifier: Modifier = Modifier
) {
    if (gesture == null || progress <= 0.01f) return

    val strings = LocalStrings.current
    val armed = progress >= GESTURE_COMMIT_PROGRESS
    val color = if (armed) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val contentColor = if (armed) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    val icon: ImageVector
    val label: String
    when (gesture) {
        NoteGesture.OPEN_ACTIONS -> {
            icon = Icons.Default.Tune
            label = strings.gestureOpenActions
        }
        NoteGesture.UNDO -> {
            icon = Icons.AutoMirrored.Filled.Undo
            label = strings.gestureUndo
        }
        NoteGesture.EXIT -> {
            icon = Icons.AutoMirrored.Filled.ExitToApp
            label = strings.gestureExit
        }
        NoteGesture.LAST_NOTE -> {
            icon = Icons.Default.History
            label = strings.gestureLastNote
        }
    }

    val scale = 0.9f + 0.1f * progress.coerceIn(0f, 1f)
    val panelAlignment = when (gesture) {
        NoteGesture.EXIT -> Alignment.CenterStart
        NoteGesture.LAST_NOTE -> Alignment.CenterEnd
        NoteGesture.OPEN_ACTIONS -> Alignment.BottomCenter
        NoteGesture.UNDO -> Alignment.TopCenter
    }
    val panelSize = when (gesture) {
        NoteGesture.EXIT, NoteGesture.LAST_NOTE -> Modifier
            .width(132.dp)
            .fillMaxHeight()

        NoteGesture.OPEN_ACTIONS, NoteGesture.UNDO -> Modifier
            .fillMaxWidth()
            .height(104.dp)
    }
    val innerAlignment = when (gesture) {
        NoteGesture.EXIT -> Alignment.CenterStart
        NoteGesture.LAST_NOTE -> Alignment.CenterEnd
        NoteGesture.OPEN_ACTIONS -> Alignment.TopCenter
        NoteGesture.UNDO -> Alignment.BottomCenter
    }

    Box(modifier = modifier.fillMaxSize()) {
        Box(
            modifier = panelSize
                .align(panelAlignment)
                .background(color)
                .graphicsLayer {
                    alpha = progress.coerceIn(0f, 1f)
                    scaleX = scale
                    scaleY = scale
                },
            contentAlignment = innerAlignment
        ) {
            if (gesture == NoteGesture.OPEN_ACTIONS || gesture == NoteGesture.UNDO) {
                Row(
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = contentColor,
                        modifier = Modifier.size(22.dp)
                    )
                    Text(
                        text = label,
                        color = contentColor,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            } else {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = contentColor,
                        modifier = Modifier.size(24.dp)
                    )
                    Text(
                        text = label,
                        color = contentColor,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}

fun noteGestureOffsetX(gesture: NoteGesture?, progress: Float): Float = when (gesture) {
    NoteGesture.EXIT -> progress * GESTURE_MAX_OFFSET_X_DP
    NoteGesture.LAST_NOTE -> -progress * GESTURE_MAX_OFFSET_X_DP
    else -> 0f
}

fun noteGestureOffsetY(gesture: NoteGesture?, progress: Float): Float = when (gesture) {
    NoteGesture.OPEN_ACTIONS -> -progress * GESTURE_MAX_OFFSET_Y_DP
    NoteGesture.UNDO -> progress * GESTURE_MAX_OFFSET_Y_DP
    else -> 0f
}
