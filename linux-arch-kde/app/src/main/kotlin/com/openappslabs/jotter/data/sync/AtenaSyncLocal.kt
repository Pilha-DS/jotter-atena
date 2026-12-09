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
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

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
data class AtenaGrantDto(
    val id: String = "",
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

@Serializable
data class AtenaOkResponse(val ok: Boolean = true)

const val ATENA_MARKER_NOTES = "atena.notes"

/**
 * Talks to the local Atena Sync daemon (setup, link ranking, hub fallback).
 * Kept separate from [SyncClient] so the note wire format stays untouched.
 */
class AtenaSyncLocal(
    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(3))
        .build()
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    suspend fun fetchSetup(baseUrl: String = ATENA_SYNC_LOOPBACK): AtenaSyncSetup =
        withContext(Dispatchers.IO) {
            val body = get(baseUrl.trimEnd('/') + "/v1/setup", token = null)
            json.decodeFromString(AtenaSyncSetup.serializer(), body)
        }

    suspend fun fetchLinks(config: SyncConfig): AtenaSyncLinksResponse =
        withContext(Dispatchers.IO) {
            val body = get(baseUrl(config) + "/v1/links", token = config.token)
            json.decodeFromString(AtenaSyncLinksResponse.serializer(), body)
        }

    suspend fun fetchPeers(config: SyncConfig): AtenaSyncPeersResponse =
        withContext(Dispatchers.IO) {
            val body = get(baseUrl(config) + "/v1/peers", token = config.token)
            json.decodeFromString(AtenaSyncPeersResponse.serializer(), body)
        }

    suspend fun fetchTransports(config: SyncConfig): AtenaSyncTransportsResponse =
        withContext(Dispatchers.IO) {
            val body = get(baseUrl(config) + "/v1/transports", token = config.token)
            json.decodeFromString(AtenaSyncTransportsResponse.serializer(), body)
        }

    /**
     * One immediate replication round in the daemon (peers, then the hub),
     * instead of waiting for its own tick. The "sync now" button calls this so
     * the data really leaves the machine when the user asks.
     */
    suspend fun refreshStreams(config: SyncConfig): Int =
        withContext(Dispatchers.IO) {
            val body = post(baseUrl(config) + "/v1/streams/refresh", config.token, "{}")
            runCatching {
                json.decodeFromString(AtenaStreamsRefresh.serializer(), body).changed
            }.getOrDefault(0)
        }

    suspend fun fetchHub(config: SyncConfig): AtenaSyncHubStatus =
        withContext(Dispatchers.IO) {
            val body = get(baseUrl(config) + "/v1/hub", token = config.token)
            json.decodeFromString(AtenaSyncHubStatus.serializer(), body)
        }

    suspend fun putHub(config: SyncConfig, hubUrl: String, hubToken: String): AtenaSyncHubStatus =
        withContext(Dispatchers.IO) {
            val payload = json.encodeToString(
                AtenaSyncHubConfig.serializer(),
                AtenaSyncHubConfig(url = hubUrl, token = hubToken)
            )
            val body = put(baseUrl(config) + "/v1/hub", token = config.token, payload)
            json.decodeFromString(AtenaSyncHubStatus.serializer(), body)
        }

    fun isLocalDaemon(url: String): Boolean {
        val host = url.trim().removePrefix("http://").removePrefix("https://")
            .substringBefore('/').substringBefore(':').lowercase()
        return host == "127.0.0.1" || host == "localhost" || host == "::1"
    }

    fun notesInstanceId(deviceId: String): String =
        "jotter-" + deviceId.trim().ifBlank { "local" }

    /** Register this Jotter install as an instance with marker atena.notes. */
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
            val body = post(baseUrl(config) + "/v1/instances", config.token, payload)
            json.decodeFromString(AtenaInstanceDto.serializer(), body)
        }

    suspend fun discoverNotes(config: SyncConfig): List<AtenaInstanceDto> =
        withContext(Dispatchers.IO) {
            val body = get(
                baseUrl(config) + "/v1/discover?marker=$ATENA_MARKER_NOTES",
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
                    post(baseUrl(config) + "/v1/grants", config.token, payload)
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
            val body = post(baseUrl(config) + "/v1/bus/send", config.token, payload)
            json.decodeFromString(AtenaSendMessageResponse.serializer(), body)
        }

    suspend fun pullInbox(config: SyncConfig): List<AtenaMessageDto> =
        withContext(Dispatchers.IO) {
            val id = notesInstanceId(config.deviceId)
            val body = get(
                baseUrl(config) + "/v1/bus/inbox?toInstanceId=$id",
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
                post(baseUrl(config) + "/v1/bus/ack", config.token, payload)
                true
            }.getOrDefault(false)
        }

    private fun baseUrl(config: SyncConfig): String {
        var url = config.serverUrl.trim().trimEnd('/')
        if (url.isEmpty()) return ATENA_SYNC_LOOPBACK
        if (!url.contains("://")) url = "http://$url"
        return url.trimEnd('/')
    }

    private fun get(url: String, token: String?): String {
        val request = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(5))
            .header("Accept", "application/json")
            .apply { if (!token.isNullOrBlank()) header("Authorization", "Bearer $token") }
            .GET()
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() !in 200..299) {
            throw SyncException(SyncErrorKind.NETWORK, "HTTP ${response.statusCode()} from $url")
        }
        return response.body()
    }

    private fun put(url: String, token: String?, payload: String): String {
        val request = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(5))
            .header("Accept", "application/json")
            .header("Content-Type", "application/json; charset=utf-8")
            .apply { if (!token.isNullOrBlank()) header("Authorization", "Bearer $token") }
            .PUT(HttpRequest.BodyPublishers.ofString(payload))
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() !in 200..299) {
            throw SyncException(SyncErrorKind.NETWORK, "HTTP ${response.statusCode()} from $url")
        }
        return response.body()
    }

    private fun post(url: String, token: String?, payload: String): String {
        val request = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(8))
            .header("Accept", "application/json")
            .header("Content-Type", "application/json; charset=utf-8")
            .apply { if (!token.isNullOrBlank()) header("Authorization", "Bearer $token") }
            .POST(HttpRequest.BodyPublishers.ofString(payload))
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() !in 200..299) {
            throw SyncException(SyncErrorKind.NETWORK, "HTTP ${response.statusCode()} from $url")
        }
        return response.body()
    }
}
