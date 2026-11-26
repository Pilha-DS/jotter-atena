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
import androidx.compose.material.icons.filled.ExitToApp
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Undo
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.openappslabs.jotter.ui.i18n.LocalStrings

/** Actions performed with two/three fingers on the note editor. */
enum class NoteGesture {
    OPEN_ACTIONS,
    UNDO,
    EXIT,
    LAST_NOTE
}

/**
 * Live progress of a gesture. [progress] goes from 0 to 1 while the fingers
 * travel; the screen follows it directly so the drag feels 1:1.
 */
data class NoteGestureProgress(
    val gesture: NoteGesture,
    val progress: Float
)

/** Release above this fraction to run the action; below it, snap back. */
const val GESTURE_COMMIT_PROGRESS = 0.32f

/** How far the editor follows the fingers. */
const val GESTURE_MAX_OFFSET_X_DP = 72f
const val GESTURE_MAX_OFFSET_Y_DP = 56f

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
            icon = Icons.Default.Undo
            label = strings.gestureUndo
        }
        NoteGesture.EXIT -> {
            icon = Icons.Default.ExitToApp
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

/**
 * The shape of the sliding editor: horizontal gestures move it sideways,
 * vertical gestures lift/drop it just enough to expose the panel.
 */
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
