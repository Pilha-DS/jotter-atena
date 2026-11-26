/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Jotter
 */

package com.openappslabs.jotter.data.sync

import kotlinx.serialization.Serializable
import java.util.Base64

/** Opaque jotter sync payload over Atena Sync bus (`content-type` below). */
const val JOTTER_BUS_CONTENT_TYPE = "application/vnd.atena.jotter.sync+json"

@Serializable
data class JotterBusEnvelope(
    val v: Int = 1,
    val kind: String = "jotter.sync",
    val fromInstanceId: String = "",
    val fromDeviceId: String = "",
    val fromDeviceName: String = "",
    val sentAt: Long = 0L,
    val notes: List<SyncNoteDto> = emptyList(),
    val deletions: List<SyncDeletionDto> = emptyList(),
    val categories: List<String> = emptyList()
)

fun JotterBusEnvelope.toBase64(json: kotlinx.serialization.json.Json): String {
    val bytes = json.encodeToString(JotterBusEnvelope.serializer(), this).toByteArray(Charsets.UTF_8)
    return Base64.getEncoder().encodeToString(bytes)
}

fun decodeJotterBusEnvelope(
    payloadBase64: String,
    json: kotlinx.serialization.json.Json
): JotterBusEnvelope? {
    val bytes = runCatching { Base64.getDecoder().decode(payloadBase64) }.getOrNull() ?: return null
    val text = runCatching { bytes.toString(Charsets.UTF_8) }.getOrNull() ?: return null
    return runCatching {
        json.decodeFromString(JotterBusEnvelope.serializer(), text)
    }.getOrNull()
}

/**
 * Result of a bus round. [usedPeers] means at least one remote jotter instance
 * was discovered on the marker — Sync Adapter can be skipped for LAN P2P.
 * When no peers, [usedPeers] is false so the adapter still covers hub/relay.
 */
data class BusSyncRoundResult(
    val drained: Int = 0,
    val sent: Int = 0,
    val deliveredRemote: Int = 0,
    val peers: List<AtenaInstanceDto> = emptyList(),
    val usedPeers: Boolean = false
)
