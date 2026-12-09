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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject

/** Default loopback of the Atena Sync daemon (phase 1). */
const val ATENA_SYNC_LOOPBACK = "http://127.0.0.1:18765"

@Serializable
data class AtenaSyncSetup(
    val token: String = "",
    val loopbackUrl: String = ATENA_SYNC_LOOPBACK,
    val deviceId: String = "",
    val deviceName: String = ""
)

@Serializable
data class AtenaSyncLink(
    val id: String = "",
    val kind: String = "",
    val available: Boolean = false,
    val label: String = "",
    val score: Double = 0.0
)

@Serializable
data class AtenaSyncLinksResponse(
    val links: List<AtenaSyncLink> = emptyList(),
    val preferred: String? = null
)

@Serializable
data class AtenaSyncPeer(
    val deviceId: String = "",
    val deviceName: String = "",
    val host: String = "",
    val port: Int = 0,
    val lastSeenAt: Long = 0L,
    val latencyMs: Long? = null,
    val paired: Boolean = false
)

@Serializable
data class AtenaSyncPeersResponse(
    val peers: List<AtenaSyncPeer> = emptyList()
)

/** Answer of the daemon's `POST /v1/streams/refresh`. */
@Serializable
data class AtenaStreamsRefresh(
    val ok: Boolean = true,
    val changed: Int = 0
)

@Serializable
data class AtenaSyncHubConfig(
    val url: String = "",
    val token: String = ""
)

@Serializable
data class AtenaSyncHubStatus(
    val url: String = "",
    val configured: Boolean = false
)

@Serializable
data class AtenaSyncTransport(
    val id: String = "",
    val enabled: Boolean = false,
    val available: Boolean = false,
    val reason: String = "",
    val implemented: Boolean = true
)

@Serializable
data class AtenaSyncTransportsResponse(
    val transports: List<AtenaSyncTransport> = emptyList(),
    val network: String = "unknown"
)

@Serializable
data class AtenaInstanceDto(
    val instanceId: String = "",
    val name: String = "",
    val markers: List<String> = emptyList(),
    val enabled: Boolean = true,
    val deviceId: String = ""
)

@Serializable
data class AtenaRegisterInstanceRequest(
    val instanceId: String = "",
    val name: String = "",
    val markers: List<String> = emptyList(),
    val enabled: Boolean = true
)

@Serializable
data class AtenaDiscoverResponse(
    val instances: List<AtenaInstanceDto> = emptyList()
)

@Serializable
data class AtenaGrantRequest(
    val localInstanceId: String = "",
    val remoteDeviceId: String = "",
    val remoteInstanceId: String = "",
    val marker: String = ""
)

@Serializable
data class AtenaSendMessageRequest(
    val fromInstanceId: String = "",
    val toInstanceId: String = "",
    val toDeviceId: String = "",
    val marker: String = "",
    val contentType: String = "application/json",
    val payloadBase64: String = ""
)

@Serializable
data class AtenaSendMessageResponse(
    val id: String = "",
    val deliveredLocal: Boolean = false,
    val deliveredRemote: Int = 0
)

@Serializable
data class AtenaMessagesResponse(
    val messages: List<AtenaMessageDto> = emptyList()
)

@Serializable
data class AtenaMessageDto(
    val id: String = "",
    val fromInstanceId: String = "",
    val fromDeviceId: String = "",
    val toInstanceId: String = "",
    val payloadBase64: String = "",
    val contentType: String = "",
    val createdAt: Long = 0L
)

@Serializable
data class AtenaAckRequest(val id: String = "")

const val ATENA_MARKER_NOTES = "atena.notes"

/** Talks to the local Atena Sync daemon (setup, link ranking, hub fallback). */
class AtenaSyncLocal @Inject constructor() {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    suspend fun fetchSetup(baseUrl: String = ATENA_SYNC_LOOPBACK): AtenaSyncSetup =
        withContext(Dispatchers.IO) {
            val body = request(baseUrl.trimEnd('/') + "/v1/setup", method = "GET", token = null)
            json.decodeFromString(AtenaSyncSetup.serializer(), body)
        }

    /**
     * True when the daemon serves the Atena Protocol v1 app streams. Older
     * daemons answer 404, so the app keeps the legacy document sync.
     */
    suspend fun supportsAppStreams(config: SyncConfig): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            request(baseUrl(config) + "/v1/apps", method = "GET", token = config.token)
            true
        }.getOrDefault(false)
    }

    suspend fun fetchLinks(config: SyncConfig): AtenaSyncLinksResponse =
        withContext(Dispatchers.IO) {
            val body = request(baseUrl(config) + "/v1/links", method = "GET", token = config.token)
            json.decodeFromString(AtenaSyncLinksResponse.serializer(), body)
        }

    suspend fun fetchPeers(config: SyncConfig): AtenaSyncPeersResponse =
        withContext(Dispatchers.IO) {
            val body = request(baseUrl(config) + "/v1/peers", method = "GET", token = config.token)
            json.decodeFromString(AtenaSyncPeersResponse.serializer(), body)
        }

    suspend fun fetchTransports(config: SyncConfig): AtenaSyncTransportsResponse =
        withContext(Dispatchers.IO) {
            val body = request(baseUrl(config) + "/v1/transports", method = "GET", token = config.token)
            json.decodeFromString(AtenaSyncTransportsResponse.serializer(), body)
        }

    /**
     * One immediate replication round in the daemon (peers, then the hub),
     * instead of waiting for its own tick. The "sync now" button calls this so
     * the data really leaves the device when the user asks.
     */
    suspend fun refreshStreams(config: SyncConfig): Int =
        withContext(Dispatchers.IO) {
            val body = request(
                baseUrl(config) + "/v1/streams/refresh",
                method = "POST",
                token = config.token,
                payload = "{}"
            )
            runCatching {
                json.decodeFromString(AtenaStreamsRefresh.serializer(), body).changed
            }.getOrDefault(0)
        }

    suspend fun fetchHub(config: SyncConfig): AtenaSyncHubStatus =
        withContext(Dispatchers.IO) {
            val body = request(baseUrl(config) + "/v1/hub", method = "GET", token = config.token)
            json.decodeFromString(AtenaSyncHubStatus.serializer(), body)
        }

    suspend fun putHub(config: SyncConfig, hubUrl: String, hubToken: String): AtenaSyncHubStatus =
        withContext(Dispatchers.IO) {
            val payload = json.encodeToString(
                AtenaSyncHubConfig.serializer(),
                AtenaSyncHubConfig(url = hubUrl, token = hubToken)
            )
            val body = request(
                baseUrl(config) + "/v1/hub",
                method = "PUT",
                token = config.token,
                payload = payload
            )
            json.decodeFromString(AtenaSyncHubStatus.serializer(), body)
        }

    fun isLocalDaemon(url: String): Boolean {
        val host = url.trim().removePrefix("http://").removePrefix("https://")
            .substringBefore('/').substringBefore(':').lowercase()
        return host == "127.0.0.1" || host == "localhost" || host == "::1"
    }

    fun notesInstanceId(deviceId: String): String =
        "jotter-" + deviceId.trim().ifBlank { "local" }

    suspend fun registerNotesInstance(config: SyncConfig): AtenaInstanceDto =
        withContext(Dispatchers.IO) {
            val id = notesInstanceId(config.deviceId)
            val payload = json.encodeToString(
                AtenaRegisterInstanceRequest.serializer(),
                AtenaRegisterInstanceRequest(
                    instanceId = id,
                    name = config.deviceName.ifBlank { "Jotter" },
                    markers = listOf(ATENA_MARKER_NOTES),
                    enabled = true
                )
            )
            val body = request(
                baseUrl(config) + "/v1/instances",
                method = "POST",
                token = config.token,
                payload = payload
            )
            json.decodeFromString(AtenaInstanceDto.serializer(), body)
        }

    suspend fun discoverNotes(config: SyncConfig): List<AtenaInstanceDto> =
        withContext(Dispatchers.IO) {
            val body = request(
                baseUrl(config) + "/v1/discover?marker=$ATENA_MARKER_NOTES",
                method = "GET",
                token = config.token
            )
            json.decodeFromString(AtenaDiscoverResponse.serializer(), body).instances
        }

    suspend fun ensurePeerGrants(config: SyncConfig): Int =
        withContext(Dispatchers.IO) {
            val localId = notesInstanceId(config.deviceId)
            val peers = discoverNotes(config).filter {
                it.instanceId != localId && it.deviceId.isNotBlank()
            }
            var created = 0
            for (peer in peers) {
                val payload = json.encodeToString(
                    AtenaGrantRequest.serializer(),
                    AtenaGrantRequest(
                        localInstanceId = localId,
                        remoteDeviceId = peer.deviceId,
                        remoteInstanceId = peer.instanceId,
                        marker = ATENA_MARKER_NOTES
                    )
                )
                runCatching {
                    request(
                        baseUrl(config) + "/v1/grants",
                        method = "POST",
                        token = config.token,
                        payload = payload
                    )
                    created++
                }
            }
            created
        }

    suspend fun sendOpaque(
        config: SyncConfig,
        toInstanceId: String,
        toDeviceId: String,
        payloadBase64: String,
        contentType: String = "application/json"
    ): AtenaSendMessageResponse =
        withContext(Dispatchers.IO) {
            val payload = json.encodeToString(
                AtenaSendMessageRequest.serializer(),
                AtenaSendMessageRequest(
                    fromInstanceId = notesInstanceId(config.deviceId),
                    toInstanceId = toInstanceId,
                    toDeviceId = toDeviceId,
                    marker = ATENA_MARKER_NOTES,
                    contentType = contentType,
                    payloadBase64 = payloadBase64
                )
            )
            val body = request(
                baseUrl(config) + "/v1/bus/send",
                method = "POST",
                token = config.token,
                payload = payload
            )
            json.decodeFromString(AtenaSendMessageResponse.serializer(), body)
        }

    suspend fun pullInbox(config: SyncConfig): List<AtenaMessageDto> =
        withContext(Dispatchers.IO) {
            val id = notesInstanceId(config.deviceId)
            val body = request(
                baseUrl(config) + "/v1/bus/inbox?toInstanceId=$id",
                method = "GET",
                token = config.token
            )
            json.decodeFromString(AtenaMessagesResponse.serializer(), body).messages
        }

    suspend fun ackMessage(config: SyncConfig, messageId: String): Boolean =
        withContext(Dispatchers.IO) {
            val payload = json.encodeToString(
                AtenaAckRequest.serializer(),
                AtenaAckRequest(id = messageId)
            )
            runCatching {
                request(
                    baseUrl(config) + "/v1/bus/ack",
                    method = "POST",
                    token = config.token,
                    payload = payload
                )
                true
            }.getOrDefault(false)
        }

    private fun baseUrl(config: SyncConfig): String {
        var url = config.serverUrl.trim().trimEnd('/')
        if (url.isEmpty()) return ATENA_SYNC_LOOPBACK
        if (!url.contains("://")) url = "http://$url"
        return url.trimEnd('/')
    }

    private fun request(
        url: String,
        method: String,
        token: String?,
        payload: String? = null
    ): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 3_000
            readTimeout = 5_000
            setRequestProperty("Accept", "application/json")
            if (!token.isNullOrBlank()) {
                setRequestProperty("Authorization", "Bearer $token")
            }
            if (payload != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                OutputStreamWriter(outputStream, Charsets.UTF_8).use { it.write(payload) }
            }
        }
        val code = connection.responseCode
        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
        val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        if (code !in 200..299) {
            throw SyncException(SyncErrorKind.NETWORK, "HTTP $code from $url")
        }
        return body
    }
}
