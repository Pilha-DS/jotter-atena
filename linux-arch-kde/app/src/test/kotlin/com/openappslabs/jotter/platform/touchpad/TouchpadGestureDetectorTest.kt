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

import com.openappslabs.jotter.ui.gestures.NoteGesture
import com.openappslabs.jotter.ui.gestures.NoteGestureProgress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TouchpadGestureDetectorTest {

    private val commits = mutableListOf<NoteGesture>()
    private val progress = mutableListOf<NoteGestureProgress>()
    private var now = 0L

    private val detector = TouchpadGestureDetector(
        onProgress = { progress += it },
        onCommit = { commits += it },
        onCancel = {}
    )

    @Test
    fun threeFingerUpOpensActions() {
        frame(3, y = 600)
        frame(3, y = 520)
        frame(3, y = 500)
        lift(3)

        assertEquals(listOf(NoteGesture.OPEN_ACTIONS), commits)
        assertTrue(progress.any { it.gesture == NoteGesture.OPEN_ACTIONS && it.progress > 0.3f })
    }

    @Test
    fun threeFingerDownUndoes() {
        frame(3, y = 500)
        frame(3, y = 580)
        frame(3, y = 600)
        lift(3)

        assertEquals(listOf(NoteGesture.UNDO), commits)
    }

    @Test
    fun twoFingerToTheRightExits() {
        frame(2, x = 400)
        frame(2, x = 480)
        frame(2, x = 520)
        lift(2)

        assertEquals(listOf(NoteGesture.EXIT), commits)
    }

    @Test
    fun twoFingerToTheLeftGoesToLastNote() {
        frame(2, x = 520)
        frame(2, x = 440)
        frame(2, x = 400)
        lift(2)

        assertEquals(listOf(NoteGesture.LAST_NOTE), commits)
    }

    @Test
    fun twoFingerVerticalScrollIsIgnored() {
        frame(2, y = 400)
        frame(2, y = 500)
        frame(2, y = 600)
        lift(2)

        assertTrue(commits.isEmpty())
    }

    @Test
    fun oneFingerIsIgnored() {
        frame(1, x = 400)
        frame(1, x = 600)
        lift(1)

        assertTrue(commits.isEmpty())
    }

    @Test
    fun smallMovementCancels() {
        frame(3, y = 500)
        frame(3, y = 490)
        lift(3)

        assertTrue(commits.isEmpty())
    }

    @Test
    fun fastFlickCommitsEvenBelowDistanceThreshold() {
        frame(3, y = 500, time = 0)
        frame(3, y = 420, time = 8)
        lift(3, time = 9)

        assertEquals(listOf(NoteGesture.OPEN_ACTIONS), commits)
    }

    @Test
    fun thirdFingerRestartsAnUndecidedTwoFingerCandidate() {
        frame(2, y = 500)
        frame(2, y = 490)
        frame(3, y = 480)
        frame(3, y = 380)
        lift(3)

        assertEquals(listOf(NoteGesture.OPEN_ACTIONS), commits)
    }

    @Test
    fun inputEventIsDecodedAsLittleEndian() {
        val bytes = ByteBuffer.allocate(EVENT_SIZE).order(ByteOrder.LITTLE_ENDIAN).apply {
            putLong(123)
            putLong(456_000)
            putShort(0x03)
            putShort(0x35)
            putInt(321)
        }.array()

        val event = decodeInputEvent(bytes)!!

        assertEquals(123_456L, event.timeMs)
        assertEquals(0x03, event.type)
        assertEquals(0x35, event.code)
        assertEquals(321, event.value)
    }

    private fun frame(fingers: Int, x: Int = 500, y: Int = 500, time: Long = -1) {
        if (time >= 0) now = time else now += 16
        for (slot in 0 until fingers) {
            detector.onAbs(ABS_MT_SLOT, slot)
            detector.onAbs(ABS_MT_TRACKING_ID, slot + 1)
            detector.onAbs(ABS_MT_POSITION_X, x)
            detector.onAbs(ABS_MT_POSITION_Y, y)
        }
        detector.onSyn(now)
    }

    private fun lift(fingers: Int, time: Long = -1) {
        if (time >= 0) now = time else now += 16
        for (slot in 0 until fingers) {
            detector.onAbs(ABS_MT_SLOT, slot)
            detector.onAbs(ABS_MT_TRACKING_ID, -1)
        }
        detector.onSyn(now)
    }

    private companion object {
        const val ABS_MT_SLOT = 0x2f
        const val ABS_MT_POSITION_X = 0x35
        const val ABS_MT_POSITION_Y = 0x36
        const val ABS_MT_TRACKING_ID = 0x39
    }
}
