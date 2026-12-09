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

package com.openappslabs.jotter.data.sync

import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import com.openappslabs.atena.sdk.android.NsdPeerDiscovery
import com.openappslabs.atena.sdk.client.AppStreamClient
import com.openappslabs.atena.sdk.discovery.PeerRegistry
import com.openappslabs.atena.sdk.engine.AtenaSyncEngine
import com.openappslabs.atena.sdk.engine.SyncMethods
import com.openappslabs.atena.sdk.engine.SyncMode
import com.openappslabs.atena.sdk.model.AppStreamDto
import com.openappslabs.atena.sdk.peer.PeerServer
import com.openappslabs.atena.sdk.store.FileBlobStore
import com.openappslabs.atena.sdk.store.FileStreamStore
import com.openappslabs.atena.sdk.transport.RemoteAppTransport
import com.openappslabs.jotter.data.model.Category
import com.openappslabs.jotter.data.source.CategoryDao
import com.openappslabs.jotter.data.source.JotterDatabase
import com.openappslabs.jotter.data.source.SyncDao
import com.openappslabs.jotter.di.ApplicationScope
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Snapshot of the whole notebook. The protocol does not interpret it; the
 * `contract` in [AtenaStreams] is what says whose format this is.
 */
@Serializable
data class JotterSnapshot(
    val notes: List<SyncNoteDto> = emptyList(),
    val deletions: List<SyncDeletionDto> = emptyList(),
    val categories: List<String> = emptyList()
)

/** Outcome of one universal-stream round, folded into [SyncState]. */
data class StreamRoundResult(
    val active: Boolean = false,
    val published: Boolean = false,
    val changes: Int = 0,
    val applied: Int = 0,
    val error: String? = null,
    /** Lane chosen by the SDK selector for the last peer it evaluated. */
    val transport: String? = null,
    /** Why no lane won, when that is the case. */
    val transportReason: String? = null
)

/**
 * The three Atena Protocol v1 methods for Jotter.
 *
 * The app's SQLite stays the source of truth; the SDK keeps a file replica of
 * one snapshot (`notes`) and carries it over Embedded, Service and Hub. The
 * anti-loop rule is respected by construction: [AtenaSyncEngine.publish] is the
 * only place that creates a clock, and it is called only when the database has
 * a local edit or the snapshot is missing. A pull copies the winner's clock and
 * is applied here with per-note LWW without touching `needsSync` upward.
 */
@Singleton
class AtenaStreams @Inject constructor(
    @ApplicationContext private val context: Context,
    private val database: JotterDatabase,
    private val syncDao: SyncDao,
    private val categoryDao: CategoryDao,
    @ApplicationScope private val scope: CoroutineScope
) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
    }

    private val root = File(context.filesDir, "atena").toPath()
    private val store = FileStreamStore(root, deviceId = { deviceId })
    private val blobs = FileBlobStore(root)

    /** Updated before every use, so the store stamps pushes with the right id. */
    @Volatile
    private var deviceId: String = "local"

    private val mutex = Mutex()
    private var engine: AtenaSyncEngine? = null
    private var engineSignature: String = ""
    private var embeddedServer: PeerServer? = null
    private var embeddedDiscovery: NsdPeerDiscovery? = null

    /** True when at least one method is configured; the UI reads it live. */
    @Volatile
    var lastError: String? = null
        private set

    /**
     * One round: publish what changed locally, converge the replica through
     * every enabled method, then apply the winner to the database.
     */
    suspend fun sync(config: SyncConfig): StreamRoundResult {
        if (!config.hasStreams) return StreamRoundResult(active = false)
        deviceId = config.deviceId
        val active = engineFor(config)
            ?: return StreamRoundResult(
                active = true,
                error = "no sync method has all the required fields"
            )

        val pendingNotes = syncDao.getPendingNotes()
        val pendingDeletions = syncDao.getPendingDeletions()

        // Converge first, apply second, publish last. Publishing before the
        // pull sends this device's snapshot as the new winner and drops every
        // note that only the other side had.
        var changes = active.syncNow()
        // A failed method does not mean the replica is stale: another method
        // may have converged it, and the daemon replicates the stream on its
        // own. The round only failed when none got through.
        var engineError = streamError(active)
        val winner = active.snapshot(APP_ID, ATENA_ID)
        val applied = winner?.let { applySnapshot(it) } ?: 0
        if (winner != null) confirmPublished(winner, pendingNotes, pendingDeletions)

        // The winner may have just confirmed everything that was pending at the
        // start of the round. Ask the database again before publishing: a
        // confirmed edit must not go out a second time with a fresh clock,
        // which would break the anti-loop rule and raise the whole-snapshot
        // clock over a concurrent edit from the other device.
        val stillPendingNotes = syncDao.getPendingNotes()
        val stillPendingDeletions = syncDao.getPendingDeletions()

        val published = publishIfNeeded(active, stillPendingNotes, stillPendingDeletions)
        if (published > 0) {
            changes += active.syncNow()
            engineError = streamError(active)
        }

        val plan = active.lastTransportPlan
        val lane = plan?.selected
        val laneReason = plan?.takeIf { it.selected == null }?.let { choice ->
            choice.candidates.firstOrNull()?.blockers?.firstOrNull() ?: "no_lane"
        }

        lastError = engineError
        return StreamRoundResult(
            active = true,
            published = published > 0,
            changes = changes,
            applied = applied,
            error = engineError,
            transport = lane,
            transportReason = laneReason
        )
    }

    private fun streamError(engine: AtenaSyncEngine): String? {
        val state = engine.state.value
        return if (state.methods.values.any { it.ok }) null else state.lastError
    }

    /** Frees the embedded server and the discovery; called when the app stops. */
    fun close() {
        engine?.close()
        engine = null
        engineSignature = ""
        embeddedDiscovery?.close()
        embeddedDiscovery = null
        embeddedServer?.close()
        embeddedServer = null
    }

    // --- Publishing ------------------------------------------------------

    private suspend fun publishIfNeeded(
        engine: AtenaSyncEngine,
        pendingNotes: List<com.openappslabs.jotter.data.model.Note>,
        pendingDeletions: List<com.openappslabs.jotter.data.model.DeletedNote>
    ): Int {
        val existing = engine.snapshot(APP_ID, ATENA_ID)
        // Nothing changed and the replica already exists: the round is a pull.
        if (existing != null && pendingNotes.isEmpty() && pendingDeletions.isEmpty()) return 0

        val allNotes = syncDao.getAllNotes().filter { it.uuid.isNotBlank() }
        val snapshot = JotterSnapshot(
            notes = allNotes.map { it.toSyncDto() },
            deletions = pendingDeletions.map { SyncDeletionDto(uuid = it.uuid, deletedAt = it.deletedAt) },
            categories = categoryDao.getAllCategoriesSync().map { it.name }
        )
        engine.publish(
            appId = APP_ID,
            atenaId = ATENA_ID,
            contract = CONTRACT,
            data = json.encodeToJsonElement(JotterSnapshot.serializer(), snapshot),
            syncNow = false
        )
        return pendingNotes.size + pendingDeletions.size
    }

    /**
     * The round is over: mark as synced only what the winning snapshot actually
     * carries. A note another device changed in the meantime stays dirty, so
     * the merged local state is published again on the next round.
     */
    private suspend fun confirmPublished(
        winner: AppStreamDto,
        pendingNotes: List<com.openappslabs.jotter.data.model.Note>,
        pendingDeletions: List<com.openappslabs.jotter.data.model.DeletedNote>
    ) {
        val snapshot = decode(winner) ?: return
        val remoteNotes = snapshot.notes.associateBy { it.uuid }
        val remoteDeletions = snapshot.deletions.associateBy { it.uuid }

        val confirmed = pendingNotes
            .filter { note -> remoteNotes[note.uuid]?.updatedTime == note.updatedTime }
            .map { it.uuid }
        if (confirmed.isNotEmpty()) syncDao.markSynced(confirmed)

        val carriedDeletions = pendingDeletions
            .filter { deletion -> (remoteDeletions[deletion.uuid]?.deletedAt ?: -1L) >= deletion.deletedAt }
            .map { it.uuid }
        if (carriedDeletions.isNotEmpty()) syncDao.clearDeletions(carriedDeletions)
    }

    // --- Applying the winner --------------------------------------------

    private fun decode(stream: AppStreamDto): JotterSnapshot? {
        val data = stream.data ?: return null
        return runCatching {
            json.decodeFromJsonElement(JotterSnapshot.serializer(), data)
        }.onFailure {
            Log.w(TAG, "unreadable Jotter snapshot: ${it.message}")
        }.getOrNull()
    }

    private suspend fun applySnapshot(stream: AppStreamDto): Int {
        val snapshot = decode(stream) ?: return 0
        var changed = 0
        database.withTransaction {
            for (dto in snapshot.notes) {
                if (dto.uuid.isBlank()) continue
                val local = syncDao.getNoteByUuid(dto.uuid)
                when {
                    local == null -> {
                        syncDao.insertFromServer(dto.toNote())
                        changed++
                    }
                    dto.updatedTime > local.updatedTime -> {
                        syncDao.updateFromServer(
                            dto.toNote(id = local.id, isArchived = local.isArchived)
                        )
                        changed++
                    }
                    // Local is newer or equal: it stays and is published again.
                }
            }
            for (deletion in snapshot.deletions) {
                val local = syncDao.getNoteByUuid(deletion.uuid) ?: continue
                if (deletion.deletedAt >= local.updatedTime) {
                    syncDao.deleteByUuid(deletion.uuid)
                    changed++
                }
            }
            for (name in snapshot.categories) {
                if (name.isNotBlank()) categoryDao.insertCategory(Category(name = name))
            }
        }

        // Local rows the snapshot does not know (or knows older) must go out on
        // the next round. This is local bookkeeping only: no clock is created.
        val remote = snapshot.notes.associateBy { it.uuid }
        val dirty = syncDao.getAllNotes().mapNotNull { note ->
            val winner = remote[note.uuid]
            val newer = winner == null || note.updatedTime > winner.updatedTime
            if (note.uuid.isNotBlank() && newer) note.uuid else null
        }
        if (dirty.isNotEmpty()) syncDao.markDirty(dirty)
        return changed
    }

    // --- Method construction and lifecycle ------------------------------

    private suspend fun engineFor(config: SyncConfig): AtenaSyncEngine? = mutex.withLock {
        val signature = signature(config)
        engine?.let { if (signature == engineSignature) return@withLock it }
        closeLocked()

        val methods = buildMap {
            if (SyncMode.EMBEDDED in config.streamModes) {
                val token = config.embeddedToken
                if (token.isNotBlank()) {
                    val name = config.deviceName.ifBlank { "Jotter" }
                    val server = PeerServer(
                        port = EMBEDDED_PORT,
                        store = store,
                        blobs = blobs,
                        tokenValidator = { it == token },
                        deviceId = config.deviceId,
                        deviceName = name
                    )
                    server.start()
                    embeddedServer = server
                    val registry = PeerRegistry()
                    val discovery = NsdPeerDiscovery(
                        context = context,
                        deviceId = config.deviceId,
                        deviceName = name,
                        port = server.actualPort,
                        registry = registry
                    )
                    discovery.start()
                    embeddedDiscovery = discovery
                    val transport = RemoteAppTransport(
                        id = "lan",
                        client = AppStreamClient(),
                        token = { token }
                    )
                    put(
                        SyncMode.EMBEDDED,
                        SyncMethods.embedded(registry, store, listOf(transport))
                    )
                }
            }
            if (SyncMode.SERVICE in config.streamModes && config.serverUrl.isNotBlank()) {
                put(
                    SyncMode.SERVICE,
                    SyncMethods.service(
                        baseUrl = { config.serverUrl },
                        token = { config.token },
                        store = store
                    )
                )
            }
            if (SyncMode.HUB in config.streamModes && config.hubStreamUrl.isNotBlank()) {
                put(
                    SyncMode.HUB,
                    SyncMethods.hub(
                        baseUrl = { config.hubStreamUrl },
                        token = { config.hubStreamToken },
                        store = store
                    )
                )
            }
        }
        if (methods.isEmpty()) return@withLock null

        val created = AtenaSyncEngine(
            local = store,
            methods = methods,
            deviceId = config.deviceId,
            scope = scope
        )
        engine = created
        engineSignature = signature
        created
    }

    private fun closeLocked() {
        engine?.close()
        engine = null
        engineSignature = ""
        embeddedDiscovery?.close()
        embeddedDiscovery = null
        embeddedServer?.close()
        embeddedServer = null
    }

    private fun signature(config: SyncConfig): String = buildString {
        append(config.streamModes.sortedBy { it.name }.joinToString(",") { it.name })
        append('|').append(config.deviceId)
        append('|').append(config.deviceName)
        append('|').append(config.serverUrl)
        append('|').append(config.token)
        append('|').append(config.embeddedToken)
        append('|').append(config.hubStreamUrl)
        append('|').append(config.hubStreamToken)
    }

    private companion object {
        const val TAG = "JotterStreams"

        /** Jotter owns this port; Agenda uses 18768. */
        const val EMBEDDED_PORT = 18767

        const val APP_ID = "com.openappslabs.jotter"
        const val ATENA_ID = "notes"
        const val CONTRACT = "com.openappslabs.jotter/notes@1"
    }
}
