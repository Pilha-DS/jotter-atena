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
import androidx.compose.runtime.Immutable
import androidx.room.withTransaction
import com.openappslabs.atena.sdk.android.AtenaSyncWaker
import com.openappslabs.jotter.data.model.Category
import com.openappslabs.jotter.data.source.CategoryDao
import com.openappslabs.jotter.data.source.JotterDatabase
import com.openappslabs.jotter.data.source.SyncDao
import com.openappslabs.jotter.di.ApplicationScope
import com.openappslabs.atena.sdk.engine.SyncMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlin.math.abs

@Immutable
data class SyncState(
    val configured: Boolean = false,
    val running: Boolean = false,
    val cursor: Long = 0L,
    val lastSyncAt: Long = 0L,
    val pushed: Int = 0,
    val pulled: Int = 0,
    val error: SyncErrorKind? = null,
    val errorDetail: String? = null,
    /** Server clock minus this device's clock, in milliseconds. */
    val clockSkewMs: Long = 0L,
    /** The automatic pull is running on mobile data, so it is backing off. */
    val metered: Boolean = false,
    /** There is no usable connection right now; the pull is paused instead of failing. */
    val offline: Boolean = false,
    /** Atena Sync has a live LAN peer — pull cadence drops to ~1 s. */
    val lanPeerActive: Boolean = false,
    /** Preferred link kind from Atena Sync (`lan`, `hub_wifi`, …), if known. */
    val preferredLink: String? = null,
    /** Preferred link label (peer name or hub host), if known. */
    val preferredLabel: String? = null,
    /** Other Atena Sync daemons seen on the LAN (device names). */
    val peerNames: List<String> = emptyList(),
    /** Enabled transports from GET /v1/transports, e.g. `lan,hub_wifi`. */
    val enabledTransports: String = "",
    val busPeerNames: List<String> = emptyList(),
    val usedBus: Boolean = false,
    val busMessagingEnabled: Boolean = true,
    /** Atena Protocol v1 methods enabled in the app settings. */
    val streamModes: Set<SyncMode> = emptySet(),
    /** Last error from the universal-stream round, if any. */
    val streamError: String? = null,
    /** Lane chosen by the SDK selector in the last stream round. */
    val streamTransport: String? = null,
    /** Why no lane won (`not_eligible`, `backoff`, `no_lane`). */
    val streamTransportReason: String? = null
) {
    /** LWW is decided by client clocks, so a big difference is worth warning about. */
    val hasClockSkew: Boolean get() = abs(clockSkewMs) > CLOCK_SKEW_WARNING_MS

    private companion object {
        const val CLOCK_SKEW_WARNING_MS = 5 * 60 * 1000L
    }
}

/**
 * Runs the sync loop for the Android app.
 *
 * Triggers: local changes (the pending counter is observed, debounced),
 * a periodic pull so notes written on the Linux desktop show up, and the
 * manual button. Everything goes through one mutex, so two triggers never
 * overlap.
 *
 * The cadence follows the connection: a metered one is six times slower and
 * never waits less than the capped interval, and with no connection at all the
 * pull pauses instead of failing every five minutes.
 */
@Singleton
class SyncEngine @Inject constructor(
    private val database: JotterDatabase,
    private val syncDao: SyncDao,
    private val categoryDao: CategoryDao,
    private val preferences: SyncPreferencesRepository,
    private val client: SyncClient,
    private val network: NetworkMonitor,
    private val atenaSync: AtenaSyncLocal,
    private val streams: AtenaStreams,
    @ApplicationContext private val context: Context,
    @ApplicationScope private val scope: CoroutineScope
) {

    private val initialCost = network.current()
    private val _state = MutableStateFlow(
        SyncState(
            metered = initialCost == NetworkCost.METERED,
            offline = initialCost == NetworkCost.OFFLINE
        )
    )
    val state: StateFlow<SyncState> = _state.asStateFlow()

    private val mutex = Mutex()
    private val started = AtomicBoolean(false)

    /** Throttles the loopback adoption; uninstalled daemon must stay cheap. */
    @Volatile
    private var lastDaemonAdoptAt = 0L

    private suspend fun adoptLocalDaemonIfDue() {
        val now = System.currentTimeMillis()
        if (now - lastDaemonAdoptAt < DAEMON_ADOPT_INTERVAL_MS) return
        lastDaemonAdoptAt = now
        runCatching { adoptLocalDaemon() }
            .onFailure { Log.d("AtenaSync", "no local daemon: ${it.message}") }
    }
    private val busJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** Called once from `Application.onCreate`. Safe to call more than once. */
    fun start() {
        if (!started.compareAndSet(false, true)) return

        scope.launch {
            preferences.configFlow.collect { config ->
                _state.update {
                    it.copy(
                        configured = config.isConfigured || config.hasStreams,
                        cursor = config.cursor,
                        lastSyncAt = config.lastSyncAt,
                        busMessagingEnabled = config.busMessagingActive(),
                        streamModes = config.streamModes
                    )
                }
            }
        }

        // Track the cost of the connection so the UI can say "mobile data" and
        // the loop can pick the right cadence.
        scope.launch {
            var previous = network.cost.value
            network.cost.collect { cost ->
                _state.update {
                    it.copy(
                        metered = cost == NetworkCost.METERED,
                        offline = cost == NetworkCost.OFFLINE
                    )
                }
                // Back online after an outage: the edits are already on disk, so
                // one round delivers them instead of waiting for the (possibly
                // capped) periodic tick.
                if (previous == NetworkCost.OFFLINE && cost != NetworkCost.OFFLINE) {
                    runSync(manual = false)
                }
                previous = cost
            }
        }

        // Something changed locally: push it soon, but coalesce a burst of
        // auto-saves from the editor into one request. Deletions count too, so
        // emptying the trash pushes even when no row is left to upload.
        scope.launch {
            combine(
                syncDao.observePendingCount(),
                syncDao.observePendingDeletionCount()
            ) { notes, deletions ->
                notes + deletions
            }
                .debounce(SyncCadence.PUSH_DEBOUNCE_MS)
                .collect { pending ->
                    if (pending > 0) runSync(manual = false)
                }
        }

        // Startup pull, then keep pulling so the other device's edits arrive
        // even when this device is idle. The wait is recomputed every round,
        // because the phone may have moved to mobile data (or lost the network)
        // since the last one.
        scope.launch {
            // End users should not type URL/token: pick up the local daemon when
            // it is running, and park a former hub URL as fallback automatically.
            runCatching { adoptLocalDaemon() }
            if (preferences.read().isConfigured) runSync(manual = false)
            while (true) {
                val config = preferences.read()
                if (config.hasStreams) {
                    // The unified SDK facade owns the event-driven coordinator,
                    // reconciliation and waiting/backoff for universal streams.
                    // The app only reacts to connectivity transitions; there is
                    // no fixed pull timer while the SDK is idle.
                    refreshLinkState()
                    val currentCost = network.cost.value
                    network.cost.first { it != currentCost }
                    if (network.cost.value != NetworkCost.OFFLINE) runSync(manual = false)
                    continue
                }
                refreshLinkState()
                waitForNextPull(network.current(), _state.value.lanPeerActive)
                // Offline there is nobody to talk to, and a failed request every
                // five minutes would only paint an error over a device that is
                // doing nothing wrong. The next round picks it up when the
                // network is back (the cost flow also triggers one right away).
                if (network.current() != NetworkCost.OFFLINE) runSync(manual = false)
            }
        }
    }

    /**
     * Sleeps until the next automatic pull, cutting the wait short the moment
     * the device is back on free data: sitting out the whole metered interval
     * with Wi-Fi available would save nothing.
     */
    private suspend fun waitForNextPull(cost: NetworkCost, lanPeerActive: Boolean) {
        // A daemon on this device is a localhost round-trip, so it gets the
        // short cadence too: the daemon owns the network work.
        val localDaemon = atenaSync.isLocalDaemon(preferences.read().serverUrl)
        val wait = SyncCadence.periodicDelay(cost, lanPeerActive, localDaemon)
        if (cost == NetworkCost.UNMETERED || lanPeerActive || localDaemon) {
            delay(wait)
            return
        }
        withTimeoutOrNull(wait) { network.cost.first { it == NetworkCost.UNMETERED } }
    }

    private suspend fun refreshLinkState() {
        val config = preferences.read()
        if (!config.isConfigured || !atenaSync.isLocalDaemon(config.serverUrl)) {
            _state.update {
                it.copy(
                    lanPeerActive = false,
                    preferredLink = null,
                    preferredLabel = null,
                    peerNames = emptyList()
                )
            }
            return
        }
        runCatching { atenaSync.fetchLinks(config) }
            .onSuccess { links ->
                val preferred = links.links.firstOrNull { it.id == links.preferred }
                val lanActive = links.links.any {
                    it.available && it.kind.equals("lan", ignoreCase = true)
                }
                val preferredKind = preferred?.kind ?: links.preferred
                val preferredLabel = preferred?.label?.takeIf { it.isNotBlank() }
                val peers = runCatching { atenaSync.fetchPeers(config) }
                    .getOrNull()
                    ?.peers
                    .orEmpty()
                    .map { peer -> peer.deviceName.ifBlank { peer.host } }
                    .filter { it.isNotBlank() }
                    .distinct()
                val transports = runCatching { atenaSync.fetchTransports(config) }
                    .getOrNull()
                    ?.transports
                    ?.filter { it.enabled && it.implemented }
                    ?.joinToString(",") { it.id }
                    .orEmpty()
                _state.update {
                    it.copy(
                        lanPeerActive = lanActive,
                        preferredLink = preferredKind,
                        preferredLabel = preferredLabel,
                        peerNames = peers,
                        enabledTransports = transports
                    )
                }
            }
            .onFailure {
                // A failed probe is not a peer leaving. Keeping the previous
                // cadence avoids falling back to the five-minute idle wait,
                // which would silence pulls right after a daemon hiccup.
                _state.update { state ->
                    state.copy(
                        preferredLabel = null,
                        peerNames = emptyList()
                    )
                }
            }
    }

    /** The "sync now" button and the first sync right after connecting. */
    suspend fun syncNow() = runSync(manual = true)

    /**
     * Validates a URL + token before saving anything, so a typo never leaves a
     * half-configured device behind. Returns the server clock on success.
     */
    suspend fun testConnection(serverUrl: String, token: String): Result<Long> = runCatching {
        client.ping(SyncConfig(serverUrl = serverUrl.trim(), token = token.trim()))
    }

    /** Discovers the local Atena Sync daemon and returns URL + pairing token. */
    suspend fun discoverLocalSync(): Result<AtenaSyncSetup> = runCatching {
        atenaSync.fetchSetup()
    }

    suspend fun configureHubFallback(hubUrl: String, hubToken: String): Result<AtenaSyncHubStatus> =
        runCatching {
            val config = preferences.read()
            atenaSync.putHub(config, hubUrl, hubToken)
        }

    /**
     * Prefer the local Atena Sync daemon with zero user typing.
     * If the app was pointed at a remote hub, that URL/token become the daemon's
     * hub fallback so internet sync keeps working when LAN is down.
     */
    suspend fun adoptLocalDaemon(deviceNameHint: String = ""): Result<Boolean> = runCatching {
        val setup = atenaSync.fetchSetup()
        val loopback = setup.loopbackUrl.ifBlank { ATENA_SYNC_LOOPBACK }
        val current = preferences.read()
        if (current.isConfigured && atenaSync.isLocalDaemon(current.serverUrl)) {
            // The daemon mints a new pairing token when its database is
            // recreated. A stale token would keep this app on 401 forever, and
            // the setup endpoint is loopback-only, so adopting it is safe.
            val adopted = if (setup.token.isNotBlank() && setup.token != current.token) {
                preferences.saveConnection(
                    serverUrl = current.serverUrl,
                    token = setup.token,
                    deviceName = current.deviceName
                )
                preferences.read()
            } else {
                current
            }
            runCatching {
                atenaSync.registerNotesInstance(adopted)
                if (adopted.busMessagingActive()) atenaSync.ensurePeerGrants(adopted)
            }
            adoptStreamMethods(preferences.read())
            return@runCatching adopted.token != current.token
        }
        if (current.isConfigured && !atenaSync.isLocalDaemon(current.serverUrl)) {
            val daemonConfig = current.copy(serverUrl = loopback, token = setup.token)
            runCatching {
                atenaSync.putHub(daemonConfig, current.serverUrl, current.token)
            }
        }
        val name = current.deviceName.ifBlank {
            deviceNameHint.ifBlank { setup.deviceName }.ifBlank { "Jotter" }
        }.take(40)
        preferences.saveConnection(
            serverUrl = loopback,
            token = setup.token,
            deviceName = name
        )
        runCatching {
            val config = preferences.read()
            atenaSync.registerNotesInstance(config)
            if (config.busMessagingActive()) atenaSync.ensurePeerGrants(config)
        }
        adoptStreamMethods(preferences.read())
        true
    }

    /**
     * Automatic mode should not stay on the legacy document sync when the
     * device's daemon already serves app streams: flipping SERVICE on here is
     * what makes the daemon replication carry the notes back and forth.
     */
    private suspend fun adoptStreamMethods(config: SyncConfig) {
        if (config.hasStreams || !config.isConfigured) return
        if (!atenaSync.supportsAppStreams(config)) return
        preferences.saveStreamMethods(
            modes = setOf(SyncMode.SERVICE),
            embeddedToken = config.embeddedToken,
            hubUrl = config.hubStreamUrl,
            hubToken = config.hubStreamToken
        )
    }

    /** Background trigger: local edit, app start or the periodic pull. */
    suspend fun requestSync() = runSync(manual = false)

    /**
     * A note was just created: push it right away instead of waiting for the
     * debounce that coalesces the editor's auto-saves. The other device does
     * not have to be online - the round lands on the daemon/hub, which keeps
     * the note until the peer pulls it.
     */
    fun pushNow() {
        scope.launch { runSync(manual = false) }
    }

    /** After the local database is replaced, the next sync must pull everything. */
    suspend fun resetCursor() = preferences.resetCursor()

    fun clearError() {
        _state.update { it.copy(error = null, errorDetail = null) }
    }

    suspend fun setBusMessagingEnabled(enabled: Boolean) {
        preferences.setBusMessagingEnabled(enabled)
    }

    private suspend fun runBusSync(
        config: SyncConfig,
        pendingNotes: List<SyncNoteDto>,
        pendingDeletions: List<SyncDeletionDto>,
        pendingNotePairs: List<Pair<String, Long>>,
        pendingDeletionIds: List<String>
    ): BusSyncRoundResult {
        atenaSync.registerNotesInstance(config)
        atenaSync.ensurePeerGrants(config)

        var drained = 0
        val inbox = atenaSync.pullInbox(config)
        for (message in inbox) {
            if (message.contentType.isNotBlank() &&
                message.contentType != JOTTER_BUS_CONTENT_TYPE &&
                !message.contentType.contains("jotter.sync")
            ) {
                atenaSync.ackMessage(config, message.id)
                continue
            }
            val envelope = decodeJotterBusEnvelope(message.payloadBase64, busJson) ?: continue
            applyResponse(
                response = SyncResponseDto(
                    cursor = config.cursor,
                    serverTime = envelope.sentAt,
                    notes = envelope.notes,
                    deletions = envelope.deletions,
                    categories = envelope.categories
                ),
                pushedNotes = emptyList(),
                pushedDeletions = emptyList()
            )
            atenaSync.ackMessage(config, message.id)
            drained += envelope.notes.size + envelope.deletions.size
        }

        val localId = atenaSync.notesInstanceId(config.deviceId)
        val peers = atenaSync.discoverNotes(config).filter {
            it.instanceId != localId && it.deviceId.isNotBlank() && it.deviceId != config.deviceId
        }
        if (peers.isEmpty()) {
            return BusSyncRoundResult(drained = drained, peers = emptyList(), usedPeers = false)
        }

        if (pendingNotes.isEmpty() && pendingDeletions.isEmpty()) {
            return BusSyncRoundResult(
                drained = drained,
                peers = peers,
                usedPeers = true,
                deliveredRemote = 1
            )
        }

        val envelope = JotterBusEnvelope(
            fromInstanceId = localId,
            fromDeviceId = config.deviceId,
            fromDeviceName = config.deviceName,
            sentAt = System.currentTimeMillis(),
            notes = pendingNotes,
            deletions = pendingDeletions
        )
        val payload = envelope.toBase64(busJson)
        var deliveredRemote = 0
        for (peer in peers) {
            val result = runCatching {
                atenaSync.sendOpaque(
                    config = config,
                    toInstanceId = peer.instanceId,
                    toDeviceId = peer.deviceId,
                    payloadBase64 = payload,
                    contentType = JOTTER_BUS_CONTENT_TYPE
                )
            }.getOrNull()
            if (result != null && result.deliveredRemote > 0) {
                deliveredRemote += result.deliveredRemote
            }
        }

        if (deliveredRemote > 0) {
            applyResponse(
                response = SyncResponseDto(
                    cursor = config.cursor,
                    serverTime = System.currentTimeMillis()
                ),
                pushedNotes = pendingNotePairs,
                pushedDeletions = pendingDeletionIds
            )
        }

        return BusSyncRoundResult(
            drained = drained,
            sent = pendingNotes.size + pendingDeletions.size,
            deliveredRemote = deliveredRemote,
            peers = peers,
            usedPeers = true
        )
    }

    private suspend fun runSync(manual: Boolean) {
        mutex.withLock {
            // The daemon on this device is a foreground service that ColorOS
            // freezes now and then. Ask it to start before the round: one
            // cheap loopback probe when it is already up, the invisible wake
            // Activity when it is not. A round that loses this race fails and
            // the next tick finds the daemon running.
            val saved = preferences.read()
            AtenaSyncWaker.ensureRunning(context, saved.serverUrl.ifBlank { ATENA_SYNC_LOOPBACK })

            // Automatic configuration, same as the Agenda app: the notes app
            // only talks to the daemon on this device, so adopting it on every
            // round keeps a re-minted token working without user action.
            adoptLocalDaemonIfDue()
            val config = preferences.read()
            if (!config.isConfigured && !config.hasStreams) {
                // Nothing to say: the Sync screen shows a neutral "not
                // connected" state instead of an error on every tick.
                _state.update {
                    it.copy(configured = false, running = false, streamModes = config.streamModes)
                }
                return
            }

            // A background trigger with no connection would spend nothing but
            // would paint a network error over a device that is fine. The
            // manual button still tries: the user asked, and the error is the
            // answer to "why is nothing arriving?".
            if (!manual && network.current() == NetworkCost.OFFLINE) {
                _state.update { it.copy(configured = true, running = false, offline = true) }
                return
            }

            _state.update {
                it.copy(configured = true, running = true, error = null, errorDetail = null)
            }

            try {
                // The universal-stream methods replace the legacy document
                // sync once the user enables any of them.
                if (config.hasStreams) {
                    // The daemon replicates on its own tick. "Sync now" has to
                    // mean: ask it to talk to the peer *now*, read what came in,
                    // publish what is pending, push it out. Without the two
                    // refreshes the button only moves data between the app and
                    // the daemon.
                    val forced = manual && atenaSync.isLocalDaemon(config.serverUrl)
                    if (forced) {
                        runCatching { atenaSync.refreshStreams(config) }
                            .onFailure { Log.d(TAG, "stream refresh failed: ${it.message}") }
                    }
                    val round = streams.sync(config)
                    if (forced) {
                        runCatching { atenaSync.refreshStreams(config) }
                            .onFailure { Log.d(TAG, "stream refresh failed: ${it.message}") }
                    }
                    val now = System.currentTimeMillis()
                    if (round.error == null) {
                        preferences.saveCursor(cursor = config.cursor, syncedAt = now)
                    }
                    _state.update {
                        it.copy(
                            configured = true,
                            running = false,
                            lastSyncAt = if (round.error == null) now else it.lastSyncAt,
                            pushed = round.changes,
                            pulled = round.applied,
                            clockSkewMs = 0L,
                            error = if (round.error == null) null else SyncErrorKind.NETWORK,
                            errorDetail = round.error,
                            offline = false,
                            streamModes = config.streamModes,
                            streamError = round.error,
                            streamTransport = round.transport,
                            streamTransportReason = round.transportReason
                        )
                    }
                    if (round.error == null) {
                        Log.i(
                            TAG,
                            "stream sync ok (${config.streamModes}): " +
                                "changes=${round.changes} applied=${round.applied} " +
                                "published=${round.published}"
                        )
                    } else {
                        Log.w(TAG, "stream sync failed: ${round.error}")
                    }
                    return
                }

                val pendingNotes = syncDao.getPendingNotes()
                val pendingDeletions = syncDao.getPendingDeletions()
                val pendingNotePairs = pendingNotes.map { it.uuid to it.updatedTime }
                val pendingDeletionIds = pendingDeletions.map { it.uuid }

                val busRound = if (
                    config.busMessagingActive() && atenaSync.isLocalDaemon(config.serverUrl)
                ) {
                    runCatching {
                        runBusSync(
                            config = config,
                            pendingNotes = pendingNotes.map { it.toSyncDto() },
                            pendingDeletions = pendingDeletions.map {
                                SyncDeletionDto(uuid = it.uuid, deletedAt = it.deletedAt)
                            },
                            pendingNotePairs = pendingNotePairs,
                            pendingDeletionIds = pendingDeletionIds
                        )
                    }.onFailure {
                        Log.w(TAG, "bus sync failed: ${it.message}")
                    }.getOrNull()
                } else {
                    null
                }

                val skipAdapter = busRound != null &&
                    busRound.usedPeers &&
                    busRound.deliveredRemote > 0

                val now = System.currentTimeMillis()
                if (skipAdapter) {
                    preferences.saveCursor(cursor = config.cursor, syncedAt = now)
                    _state.update {
                        it.copy(
                            running = false,
                            cursor = config.cursor,
                            lastSyncAt = now,
                            pushed = busRound!!.sent,
                            pulled = busRound.drained,
                            clockSkewMs = 0L,
                            error = null,
                            errorDetail = null,
                            offline = false,
                            busPeerNames = busRound.peers.map {
                                it.name.ifBlank { it.instanceId }
                            },
                            usedBus = true,
                            busMessagingEnabled = config.busMessagingActive()
                        )
                    }
                    Log.i(
                        TAG,
                        "bus sync ok: sent=${busRound.sent} drained=${busRound.drained} " +
                            "peers=${busRound.peers.size}"
                    )
                    return
                }

                val request = SyncRequestDto(
                    cursor = config.cursor,
                    deviceId = config.deviceId,
                    deviceName = config.deviceName,
                    notes = pendingNotes.map { it.toSyncDto() },
                    deletions = pendingDeletions.map {
                        SyncDeletionDto(uuid = it.uuid, deletedAt = it.deletedAt)
                    }
                )

                val response = client.sync(config, request)
                applyResponse(
                    response = response,
                    pushedNotes = pendingNotePairs,
                    pushedDeletions = pendingDeletionIds
                )

                preferences.saveCursor(cursor = response.cursor, syncedAt = now)

                _state.update {
                    it.copy(
                        running = false,
                        cursor = response.cursor,
                        lastSyncAt = now,
                        pushed = pendingNotes.size + pendingDeletions.size,
                        pulled = response.notes.size + response.deletions.size +
                            (busRound?.drained ?: 0),
                        clockSkewMs = response.serverTime - now,
                        error = null,
                        errorDetail = null,
                        offline = false,
                        busPeerNames = busRound?.peers?.map {
                            it.name.ifBlank { it.instanceId }
                        }.orEmpty(),
                        usedBus = false,
                        busMessagingEnabled = config.busMessagingActive()
                    )
                }
                Log.i(
                    TAG,
                    "sync ok: pushed ${pendingNotes.size}/${pendingDeletions.size} " +
                        "pulled ${response.notes.size}/${response.deletions.size} " +
                        "cursor=${response.cursor}"
                )
            } catch (error: SyncException) {
                Log.w(TAG, "sync failed (${error.kind}): ${error.message}")
                _state.update {
                    it.copy(
                        running = false,
                        error = error.kind,
                        errorDetail = error.message,
                        offline = error.kind == SyncErrorKind.NETWORK &&
                            network.current() == NetworkCost.OFFLINE
                    )
                }
            } catch (error: Exception) {
                Log.w(TAG, "sync failed: ${error.message}", error)
                _state.update {
                    it.copy(
                        running = false,
                        error = SyncErrorKind.NETWORK,
                        errorDetail = error.message
                    )
                }
            }
        }
    }

    /**
     * Applies the pull and then acknowledges the push, in a single transaction:
     * either the whole step lands or the cursor is not advanced, so a crash in
     * the middle cannot lose a change.
     */
    private suspend fun applyResponse(
        response: SyncResponseDto,
        pushedNotes: List<Pair<String, Long>>,
        pushedDeletions: List<String>
    ) {
        database.withTransaction {
            for (dto in response.notes) {
                if (dto.uuid.isBlank()) continue
                val local = syncDao.getNoteByUuid(dto.uuid)
                when {
                    local == null -> syncDao.insertFromServer(dto.toNote())
                    dto.updatedTime > local.updatedTime -> syncDao.updateFromServer(
                        dto.toNote(id = local.id, isArchived = local.isArchived)
                    )
                    // Local is newer or equal: it stays dirty and wins on the
                    // next push (LWW by updatedTime).
                }
            }

            for (deletion in response.deletions) {
                val local = syncDao.getNoteByUuid(deletion.uuid) ?: continue
                // A note edited after the deletion is newer than it: the edit
                // wins and the note comes back on the next push.
                if (deletion.deletedAt >= local.updatedTime) {
                    syncDao.deleteByUuid(deletion.uuid)
                }
            }

            for (name in response.categories) {
                if (name.isNotBlank()) categoryDao.insertCategory(Category(name = name))
            }

            // Only acknowledge what the server actually kept. When the server
            // holds a newer version of a pushed note, it is not confirmed here;
            // it was just overwritten above (or wins on the next round).
            val serverUpdated = response.notes.associate { it.uuid to it.updatedTime }
            val confirmed = pushedNotes
                .filterNot { (uuid, localUpdated) -> (serverUpdated[uuid] ?: -1L) > localUpdated }
                .map { it.first }
            if (confirmed.isNotEmpty()) syncDao.markSynced(confirmed)
            if (pushedDeletions.isNotEmpty()) syncDao.clearDeletions(pushedDeletions)
        }
    }

    private companion object {
        const val TAG = "JotterSync"

        /** How often a sync round re-checks the loopback daemon (token self-heal). */
        const val DAEMON_ADOPT_INTERVAL_MS = 60_000L
    }
}
