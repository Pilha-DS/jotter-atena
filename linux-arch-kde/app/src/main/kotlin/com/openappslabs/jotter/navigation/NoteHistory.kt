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

package com.openappslabs.jotter.navigation

/**
 * In-memory order of the notes opened in this session, newest first. The
 * "two fingers to the left" gesture goes to the most recent note that is not
 * the one on screen; with two notes it naturally toggles between them.
 *
 * This is deliberately not persisted: after a restart there is no meaningful
 * "last opened note" yet, and the list would need cleanup for deleted rows.
 */
object NoteHistory {

    private const val MAX_ENTRIES = 20

    private val recent = ArrayDeque<Int>()
    private var current: Int? = null

    /** Called when a note editor is shown, including the initial one. */
    fun open(noteId: Int) {
        if (noteId <= 0) return
        current = noteId
        recent.remove(noteId)
        recent.addFirst(noteId)
        while (recent.size > MAX_ENTRIES) recent.removeLast()
    }

    /** Most recent note that is not the one currently open. */
    fun previous(): Int? = recent.firstOrNull { it != current }

    /**
     * Records a note reached through the gesture itself, so the next gesture
     * goes back to the other one instead of returning to the same row.
     */
    fun activate(noteId: Int) {
        if (noteId <= 0) return
        current = noteId
        recent.remove(noteId)
        recent.addFirst(noteId)
        while (recent.size > MAX_ENTRIES) recent.removeLast()
    }
}
