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

import com.openappslabs.jotter.data.source.inTransaction
import com.openappslabs.atena.sdk.AtenaSync
import com.openappslabs.atena.sdk.AtenaSyncConfig
import com.openappslabs.atena.sdk.discovery.JmDnsPeerDiscovery
import com.openappslabs.atena.sdk.discovery.JvmNetworkFacts
import com.openappslabs.atena.sdk.engine.EmbeddedBinding
import com.openappslabs.atena.sdk.engine.SyncMode
import com.openappslabs.atena.sdk.model.AppStreamDto
import com.openappslabs.atena.sdk.network.NetworkPolicy
import com.openappslabs.atena.sdk.store.FileBlobStore
import com.openappslabs.atena.sdk.store.FileStreamStore
import com.openappslabs.atena.sdk.store.StreamKey
import com.openappslabs.jotter.data.model.Category
import com.openappslabs.jotter.data.source.CategoryDao
import com.openappslabs.jotter.data.source.JotterDatabase
import com.openappslabs.jotter.data.source.SyncDao
import com.openappslabs.jotter.platform.Diagnostics
import com.openappslabs.jotter.platform.Xdg
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement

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
 * The three Atena Protocol v1 methods for the desktop app.
 *
 * The SQLite database stays the source of truth; the SDK keeps a file replica
 * of one snapshot (`notes`) and carries it over Embedded, Service and Hub.
 * Only [AtenaSyncEngine.publish] creates a clock, and it is called only when
 * the database has a local edit or the snapshot is missing; a pull copies the
 * winner's clock and is applied with per-note LWW.
 */
class AtenaStreams(
    private val database: JotterDatabase,
    private val syncDao: SyncDao,
    private val categoryDao: CategoryDao,
    private val scope: CoroutineScope
) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
    }

    private val root = Xdg.dataDir.resolve("atena")
    private val store = FileStreamStore(root, deviceId = { deviceId })
    private val blobs = FileBlobStore(root)

    @Volatile
    private var deviceId: String = "local"

    private val mutex = Mutex()
    private val networkFacts = JvmNetworkFacts()
    private var engine: AtenaSync? = null
    private var engineSignature: String = ""

    @Volatile
    var lastError: String? = null
        private set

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
        var outcome = active.syncNow()
        // A failed method does not mean the replica is stale: another method
        // may have converged it, and the daemon replicates the stream on its
        // own. The round only failed when none got through.
        var engineError = streamError(outcome)
        val winner = active.snapshot(APP_ID, ATENA_ID)
        var applied = winner?.let { applySnapshot(it) } ?: 0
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
            outcome = active.syncNow()
            engineError = streamError(outcome)
        }

        val finalWinner = active.snapshot(APP_ID, ATENA_ID)
        if (finalWinner != null && finalWinner.updatedAt != winner?.updatedAt) {
            applied += applySnapshot(finalWinner)
            confirmPublished(finalWinner, pendingNotes, pendingDeletions)
        }

        val plan = active.lastTransportPlan ?: outcome.transport
        val lane = plan?.selected
        val laneReason = if (lane == null) {
            plan?.takeIf { it.selected == null }?.let { choice ->
                choice.candidates.firstOrNull()?.blockers?.firstOrNull() ?: "no_lane"
            } ?: outcome.waitingReason
        } else {
            null
        }

        lastError = engineError
        return StreamRoundResult(
            active = true,
            published = published > 0,
            changes = outcome.changes,
            applied = maxOf(applied, outcome.applied),
            error = engineError,
            transport = lane,
            transportReason = laneReason
        )
    }

    private fun streamError(outcome: com.openappslabs.atena.sdk.SyncOutcome): String? {
        if (outcome.executed) return outcome.error
        return outcome.error ?: outcome.waitingReason
    }

    /** Exposes the unified SDK lifecycle state for the UI/diagnostics. */
    fun sdkState(): kotlinx.coroutines.flow.StateFlow<com.openappslabs.atena.sdk.state.OperationalState>? =
        engine?.state

    /** Current SDK status (method, transport, pending changes, network reason). */
    fun sdkStatus(): kotlinx.coroutines.flow.StateFlow<com.openappslabs.atena.sdk.state.ComponentStatus>? =
        engine?.status

    fun notifyNetworkChanged() {
        engine?.notifyNetworkChanged()
    }

    fun close() {
        engine?.close()
        engine = null
        engineSignature = ""
    }

    // --- Publishing ------------------------------------------------------

    private suspend fun publishIfNeeded(
        engine: AtenaSync,
        pendingNotes: List<com.openappslabs.jotter.data.model.Note>,
        pendingDeletions: List<com.openappslabs.jotter.data.model.DeletedNote>
    ): Int {
        val existing = engine.snapshot(APP_ID, ATENA_ID)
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
            syncNow = false,
            scheduleSync = false
        )
        return pendingNotes.size + pendingDeletions.size
    }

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
            Diagnostics.log("unreadable Jotter snapshot: ${it.message}")
        }.getOrNull()
    }

    private suspend fun applySnapshot(stream: AppStreamDto): Int {
        val snapshot = decode(stream) ?: return 0
        var changed = 0
        database.inTransaction {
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
        // the next round. Local bookkeeping only: no clock is created.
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

    private suspend fun engineFor(config: SyncConfig): AtenaSync? = mutex.withLock {
        val signature = signature(config)
        engine?.takeIf { signature == engineSignature }?.let { return@withLock it }
        closeLocked()

        val name = config.deviceName.ifBlank { "Jotter" }
        val binding = if (SyncMode.EMBEDDED in config.streamModes && config.embeddedToken.isNotBlank()) {
            val token = config.embeddedToken
            EmbeddedBinding(
                port = EMBEDDED_PORT,
                token = token,
                deviceName = name,
                blobs = blobs,
                discovery = { deviceId, deviceName, port, registry ->
                    JmDnsPeerDiscovery(
                        deviceId = deviceId,
                        deviceName = deviceName,
                        port = port,
                        registry = registry
                    )
                }
            )
        } else {
            null
        }

        val created = AtenaSync(
            config = AtenaSyncConfig(
                appId = APP_ID,
                deviceId = config.deviceId.ifBlank { "local" },
                deviceName = name,
                enabledModes = config.streamModes,
                networkPolicy = NetworkPolicy.WIFI_ONLY,
                serviceBaseUrl = config.serverUrl,
                serviceToken = config.token,
                hubBaseUrl = config.hubStreamUrl,
                hubToken = config.hubStreamToken,
                streams = setOf(StreamKey(APP_ID, ATENA_ID))
            ),
            baseStore = store,
            networkFacts = networkFacts,
            embeddedBinding = binding
        )
        created.registerStream(APP_ID, ATENA_ID) { stream -> applySnapshot(stream) }
        created.start()
        engine = created
        engineSignature = signature
        created
    }

    private fun closeLocked() {
        engine?.close()
        engine = null
        engineSignature = ""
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
        /** Jotter owns this port; Agenda uses 18768. */
        const val EMBEDDED_PORT = 18767

        const val APP_ID = "com.openappslabs.jotter"
        const val ATENA_ID = "notes"
        const val CONTRACT = "com.openappslabs.jotter/notes@1"
    }
}
