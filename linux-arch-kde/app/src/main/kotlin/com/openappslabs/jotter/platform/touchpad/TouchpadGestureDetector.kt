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

package com.openappslabs.jotter.platform.touchpad

import com.openappslabs.jotter.ui.gestures.GESTURE_COMMIT_PROGRESS
import com.openappslabs.jotter.ui.gestures.NoteGesture
import com.openappslabs.jotter.ui.gestures.NoteGestureProgress
import kotlin.math.abs
import kotlin.math.max

/**
 * Turns the raw multitouch stream of a Linux touchpad into the four editor
 * gestures. It is deliberately independent from Compose and from the device
 * reader so the thresholds can be unit tested with synthetic frames.
 *
 * Coordinates are the raw `ABS_MT_POSITION_*` values: Y grows downwards, so a
 * three-finger swipe up produces a negative DY.
 */
internal class TouchpadGestureDetector(
    private val onProgress: (NoteGestureProgress) -> Unit,
    private val onCommit: (NoteGesture) -> Unit,
    private val onCancel: () -> Unit = {}
) {

    private class Finger(
        var trackingId: Int = -1,
        var x: Float = 0f,
        var y: Float = 0f
    )

    private class Track(
        val targetFingers: Int,
        val startX: Float,
        val startY: Float,
        var gesture: NoteGesture? = null,
        var progress: Float = 0f,
        var maxProgress: Float = 0f,
        var lastDistance: Float = 0f,
        var lastTime: Long = 0L,
        var maxVelocity: Float = 0f
    )

    /** One slot per contact, exactly like the kernel multitouch protocol B. */
    private val slots = HashMap<Int, Finger>()
    private var currentSlot = 0
    private var track: Track? = null
    private var lastCommitAt: Long? = null
    private var lastEmitted = -1f

    fun onAbs(code: Int, value: Int) {
        when (code) {
            ABS_MT_SLOT -> currentSlot = value
            ABS_MT_TRACKING_ID -> {
                if (value == -1) {
                    slots.remove(currentSlot)
                } else {
                    val finger = slots.getOrPut(currentSlot) { Finger() }
                    finger.trackingId = value
                }
            }
            ABS_MT_POSITION_X -> slots.getOrPut(currentSlot) { Finger() }.x = value.toFloat()
            ABS_MT_POSITION_Y -> slots.getOrPut(currentSlot) { Finger() }.y = value.toFloat()
        }
    }

    fun onSyn(timeMs: Long) {
        val fingers = slots.values.filter { it.trackingId != -1 }
        val active = track

        if (active == null) {
            if (fingers.size == 2 || fingers.size == 3) {
                start(fingers, timeMs)
            }
            return
        }

        when {
            fingers.size > active.targetFingers -> {
                // A third finger arrived while the two-finger candidate was
                // still undecided: restart as a three-finger gesture instead
                // of ignoring the sequence.
                if (active.gesture == null) {
                    start(fingers, timeMs)
                } else {
                    cancel()
                }
            }
            fingers.size < active.targetFingers -> finish(timeMs)
            else -> update(fingers, timeMs)
        }
    }

    /** Device lost the stream (SYN_DROPPED): do not interpret the gap. */
    fun reset() {
        slots.clear()
        currentSlot = 0
        track = null
        lastEmitted = -1f
    }

    private fun start(fingers: List<Finger>, timeMs: Long) {
        val last = lastCommitAt
        if (last != null && timeMs - last < COOLDOWN_MS) return
        track = Track(
            targetFingers = fingers.size,
            startX = fingers.map { it.x }.average().toFloat(),
            startY = fingers.map { it.y }.average().toFloat(),
            lastTime = timeMs
        )
        lastEmitted = -1f
    }

    private fun update(fingers: List<Finger>, timeMs: Long) {
        val active = track ?: return
        val x = fingers.map { it.x }.average().toFloat()
        val y = fingers.map { it.y }.average().toFloat()
        val dx = x - active.startX
        val dy = y - active.startY

        if (active.gesture == null) {
            val gesture = when (active.targetFingers) {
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
            } ?: return
            active.gesture = gesture
        }

        val gesture = active.gesture ?: return
        val distance = if (gesture.isVertical()) abs(dy) else abs(dx)
        val fullDistance = if (gesture.isVertical()) FULL_DISTANCE_VERTICAL else FULL_DISTANCE_HORIZONTAL
        val progress = (distance / fullDistance).coerceIn(0f, 1f)

        val elapsed = timeMs - active.lastTime
        if (elapsed > 0) {
            val velocity = max(0f, distance - active.lastDistance) / elapsed
            active.maxVelocity = max(active.maxVelocity, velocity)
        }
        active.lastDistance = distance
        active.lastTime = timeMs
        active.progress = progress
        active.maxProgress = max(active.maxProgress, progress)

        if (abs(progress - lastEmitted) >= PROGRESS_STEP) {
            lastEmitted = progress
            onProgress(NoteGestureProgress(gesture, progress))
        }
    }

    private fun finish(timeMs: Long) {
        val active = track ?: return
        val gesture = active.gesture
        if (gesture != null && active.progress >= GESTURE_COMMIT_PROGRESS) {
            lastCommitAt = timeMs
            onCommit(gesture)
        } else if (gesture != null &&
            active.maxProgress >= MIN_FLICK_PROGRESS &&
            active.maxVelocity >= FLICK_VELOCITY
        ) {
            lastCommitAt = timeMs
            onCommit(gesture)
        } else {
            onCancel()
        }
        track = null
        lastEmitted = -1f
    }

    private fun cancel() {
        track = null
        lastEmitted = -1f
        onCancel()
    }

    private fun NoteGesture.isVertical(): Boolean =
        this == NoteGesture.OPEN_ACTIONS || this == NoteGesture.UNDO

    private companion object {
        const val ABS_MT_SLOT = 0x2f
        const val ABS_MT_POSITION_X = 0x35
        const val ABS_MT_POSITION_Y = 0x36
        const val ABS_MT_TRACKING_ID = 0x39

        /** Raw units the fingers must travel before a direction is chosen. */
        const val START_THRESHOLD = 70f

        /**
         * Raw units for a full swipe. These are tuned for a normal I2C
         * touchpad (1024-ish wide); they only control how soon the panel looks
         * complete, not whether the gesture fires.
         */
        const val FULL_DISTANCE_VERTICAL = 260f
        const val FULL_DISTANCE_HORIZONTAL = 300f

        /** Fast flick: release commits even before the distance threshold. */
        const val FLICK_VELOCITY = 1.8f // raw units per millisecond
        const val MIN_FLICK_PROGRESS = 0.12f

        /** Avoid firing twice for one physical swipe. */
        const val COOLDOWN_MS = 350L

        const val PROGRESS_STEP = 0.005f
    }
}
