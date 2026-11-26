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

import com.openappslabs.jotter.platform.Diagnostics
import com.openappslabs.jotter.ui.gestures.NoteGesture
import com.openappslabs.jotter.ui.gestures.NoteGestureProgress
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One Linux `struct input_event` after decoding. */
internal data class LinuxInputEvent(
    val timeMs: Long,
    val type: Int,
    val code: Int,
    val value: Int
)

internal data class TouchpadDevice(
    val name: String,
    val eventPath: String
)

/** `struct input_event` on 64-bit Linux: 16-byte timeval + type/code/value. */
internal const val EVENT_SIZE = 24

internal fun decodeInputEvent(bytes: ByteArray): LinuxInputEvent? {
    if (bytes.size < EVENT_SIZE) return null
    val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val seconds = buffer.getLong(0)
    val micros = buffer.getLong(8)
    val type = buffer.getShort(16).toInt() and 0xffff
    val code = buffer.getShort(18).toInt() and 0xffff
    val value = buffer.getInt(20)
    return LinuxInputEvent(
        timeMs = seconds * 1000L + micros / 1000L,
        type = type,
        code = code,
        value = value
    )
}

/**
 * On KDE Wayland the compositor keeps touchpad swipes for itself, so Compose
 * never receives a three-finger gesture and AWT drops horizontal wheel events.
 * Reading the touchpad's own multitouch stream is the only reliable way to see
 * the physical fingers. The node is opened read-only; keyboard devices are
 * never touched.
 */
/**
 * Logged only once per process: the note screen starts/stops the reader every
 * time the widget gains or loses focus.
 */
@Volatile
private var touchpadPermissionLogged = false

internal object TouchpadDeviceLocator {

    fun find(): TouchpadDevice? {
        val devicesFile = File("/proc/bus/input/devices")
        if (!devicesFile.canRead()) return null
        val blocks = runCatching { devicesFile.readText() }.getOrNull()
            ?.split(Regex("\\n\\s*\\n"))
            ?: return null

        var fallback: TouchpadDevice? = null
        for (block in blocks) {
            val name = NAME_PATTERN.find(block)?.groupValues?.get(1) ?: continue
            val handlers = HANDLERS_PATTERN.find(block)?.groupValues?.get(1) ?: continue
            val event = EVENT_PATTERN.find(handlers)?.value ?: continue
            val abs = ABS_PATTERN.find(block)?.groupValues?.get(1) ?: ""
            if (!isTouchpadName(name) || !hasMultitouch(abs)) continue

            val device = TouchpadDevice(name = name, eventPath = "/dev/input/$event")
            if (name.contains("touchpad", ignoreCase = true)) return device
            if (fallback == null) fallback = device
        }
        return fallback
    }

    private fun isTouchpadName(name: String): Boolean {
        val lower = name.lowercase()
        if (lower.contains("touchscreen") || lower.contains("touch screen")) return false
        return lower.contains("touchpad") ||
            lower.contains("trackpad") ||
            lower.contains("synaptics") ||
            lower.contains("elan") ||
            lower.contains("pixart") ||
            lower.contains("pixa")
    }

    /** Protocol B: the device must expose slots, positions and tracking IDs. */
    private fun hasMultitouch(absMask: String): Boolean {
        val bits = absMask.toLongOrNull(16) ?: return false
        return bits and (1L shl 0x2f) != 0L &&
            bits and (1L shl 0x35) != 0L &&
            bits and (1L shl 0x36) != 0L &&
            bits and (1L shl 0x39) != 0L
    }

    private val NAME_PATTERN = Regex("""N: Name="([^"]*)"""")
    private val HANDLERS_PATTERN = Regex("""H: Handlers=(.*)""")
    private val EVENT_PATTERN = Regex("""\bevent\d+\b""")
    private val ABS_PATTERN = Regex("""B: ABS=([0-9a-fA-F]+)""")
}

/**
 * Background reader that turns the touchpad stream into [progress] updates and
 * commits. [progress] is a StateFlow so Compose can follow the fingers without
 * one coroutine per input frame.
 */
internal class TouchpadGestureSource(
    private val device: TouchpadDevice
) {

    private val _progress = MutableStateFlow<NoteGestureProgress?>(null)
    val progress: StateFlow<NoteGestureProgress?> = _progress.asStateFlow()

    val commits = Channel<NoteGesture>(Channel.BUFFERED)

    private val running = AtomicBoolean(false)
    private var thread: Thread? = null
    private var stream: FileInputStream? = null

    private val detector = TouchpadGestureDetector(
        onProgress = { _progress.value = it },
        onCommit = {
            _progress.value = null
            commits.trySend(it)
        },
        onCancel = { _progress.value = null }
    )

    fun start() {
        if (!running.compareAndSet(false, true)) return
        thread = Thread({ readLoop() }, "jotter-touchpad-gestures").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        runCatching { stream?.close() }
        stream = null
        thread?.interrupt()
        thread = null
        _progress.value = null
    }

    private fun readLoop() {
        val input = try {
            FileInputStream(device.eventPath).also { stream = it }
        } catch (error: Exception) {
            logFailure(error)
            running.set(false)
            return
        }

        val buffer = ByteArray(EVENT_SIZE)
        try {
            while (running.get()) {
                if (!readFully(input, buffer)) break
                val event = decodeInputEvent(buffer) ?: continue
                when (event.type) {
                    EV_SYN -> {
                        if (event.code == SYN_REPORT) {
                            detector.onSyn(event.timeMs)
                        } else if (event.code == SYN_DROPPED) {
                            detector.reset()
                        }
                    }
                    EV_ABS -> detector.onAbs(event.code, event.value)
                }
            }
        } catch (error: Exception) {
            if (running.get()) logFailure(error)
        } finally {
            runCatching { input.close() }
            if (stream === input) stream = null
            running.set(false)
        }
    }

    private fun logFailure(error: Exception) {
        if (error is java.io.FileNotFoundException || error is java.nio.file.AccessDeniedException) {
            if (!touchpadPermissionLogged) {
                touchpadPermissionLogged = true
                Diagnostics.log(
                    "touchpad gestures: cannot read ${device.eventPath}; " +
                        "run scripts/install.sh --touchpad-gestures to grant access"
                )
            }
        } else {
            Diagnostics.log("touchpad gestures: ${error.javaClass.simpleName}: ${error.message}")
        }
    }

    private fun readFully(input: InputStream, buffer: ByteArray): Boolean {
        var offset = 0
        while (offset < buffer.size) {
            val read = input.read(buffer, offset, buffer.size - offset)
            if (read < 0) return false
            offset += read
        }
        return true
    }

    private companion object {
        const val EV_SYN = 0x00
        const val EV_ABS = 0x03
        const val SYN_REPORT = 0
        const val SYN_DROPPED = 3
    }
}
