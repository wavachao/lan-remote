package com.lanremote.app.controller

import com.lanremote.app.proto.DiscoveryBeacon
import com.lanremote.app.proto.Platform
import com.lanremote.app.proto.RcProtoConstants
import com.lanremote.app.proto.SimpleJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * A saved / recently connected remote device managed in the Connections tab.
 */
data class SavedDevice(
    val id: String,
    val name: String,
    val customAlias: String = "",
    val host: String,
    val port: Int = RcProtoConstants.DEFAULT_TCP_PORT,
    val pin: String = "",
    val useTls: Boolean = true,
    val platform: Platform = Platform.UNKNOWN,
    val fingerprint: String = "",
    val pinned: Boolean = false,
    val lastConnectedAt: Long = 0L
) {
    val displayName: String
        get() = customAlias.trim().ifEmpty { name.trim().ifEmpty { host } }
}

/**
 * Thread-safe persistent store for saved & recently connected devices.
 * Uses flat JSONL via SimpleJson so it works identically on Android and JVM unit tests.
 */
class ConnectionHistoryStore(private val storageFile: File? = null) {

    private val entries = LinkedHashMap<String, SavedDevice>()
    private val _devices = MutableStateFlow<List<SavedDevice>>(emptyList())
    val devices: StateFlow<List<SavedDevice>> = _devices.asStateFlow()

    init {
        load()
        publishLocked()
    }

    @Synchronized
    fun all(): List<SavedDevice> = sortedListLocked()

    @Synchronized
    fun findMatch(deviceId: String?, host: String, port: Int): SavedDevice? {
        if (!deviceId.isNullOrBlank()) {
            entries[deviceId]?.let { return it }
        }
        return entries.values.firstOrNull {
            it.host.equals(host.trim(), ignoreCase = true) && it.port == port
        }
    }

    /**
     * Records a successful connection, preserving custom alias and pin/favorite state.
     * Merges any earlier manual entry for the same host:port into the real deviceId entry.
     */
    @Synchronized
    fun recordConnection(
        peerDeviceId: String,
        peerDeviceName: String,
        host: String,
        port: Int,
        pin: String,
        useTls: Boolean,
        platform: Platform,
        fingerprint: String,
        timestampMs: Long = System.currentTimeMillis()
    ): SavedDevice {
        val cleanHost = host.trim()
        val key = peerDeviceId.trim().ifEmpty { "$cleanHost:$port" }

        // Look for an existing entry either by peerDeviceId or by manual host:port
        val existingById = entries[key]
        val manualKey = "$cleanHost:$port"
        val existingManual = if (manualKey != key) entries.remove(manualKey) else null
        val existingByAddr = if (existingById == null && existingManual == null) {
            entries.values.firstOrNull {
                it.host.equals(cleanHost, ignoreCase = true) && it.port == port && it.id.startsWith("manual:")
            }?.also { entries.remove(it.id) }
        } else {
            null
        }
        val prev = existingById ?: existingManual ?: existingByAddr

        val updated = SavedDevice(
            id = key,
            name = peerDeviceName.trim().ifEmpty { prev?.name ?: cleanHost },
            customAlias = prev?.customAlias.orEmpty(),
            host = cleanHost,
            port = port,
            pin = pin.ifBlank { prev?.pin.orEmpty() },
            useTls = useTls,
            platform = if (platform != Platform.UNKNOWN) platform else (prev?.platform ?: Platform.UNKNOWN),
            fingerprint = fingerprint.ifBlank { prev?.fingerprint.orEmpty() },
            pinned = prev?.pinned ?: false,
            lastConnectedAt = timestampMs
        )
        entries[key] = updated
        saveLocked()
        publishLocked()
        return updated
    }

    /**
     * Manually saves or updates a device before/without connecting.
     */
    @Synchronized
    fun upsertManual(
        id: String? = null,
        alias: String,
        host: String,
        port: Int,
        pin: String,
        useTls: Boolean,
        platform: Platform = Platform.UNKNOWN,
        fingerprint: String = "",
        pinned: Boolean? = null
    ): SavedDevice {
        val cleanHost = host.trim()
        val resolvedId = id?.takeIf { it.isNotBlank() }
            ?: findMatch(null, cleanHost, port)?.id
            ?: "manual:$cleanHost:$port"
        val prev = entries[resolvedId]
        val updated = SavedDevice(
            id = resolvedId,
            name = prev?.name?.ifBlank { alias.ifBlank { cleanHost } } ?: alias.ifBlank { cleanHost },
            customAlias = alias.trim(),
            host = cleanHost,
            port = port,
            pin = pin.trim(),
            useTls = useTls,
            platform = if (platform != Platform.UNKNOWN) platform else (prev?.platform ?: Platform.UNKNOWN),
            fingerprint = fingerprint.ifBlank { prev?.fingerprint.orEmpty() },
            pinned = pinned ?: (prev?.pinned ?: false),
            lastConnectedAt = prev?.lastConnectedAt ?: System.currentTimeMillis()
        )
        entries[resolvedId] = updated
        saveLocked()
        publishLocked()
        return updated
    }

    @Synchronized
    fun togglePin(id: String): Boolean {
        val cur = entries[id] ?: return false
        entries[id] = cur.copy(pinned = !cur.pinned)
        saveLocked()
        publishLocked()
        return true
    }

    @Synchronized
    fun delete(id: String): Boolean {
        val removed = entries.remove(id) != null
        if (removed) {
            saveLocked()
            publishLocked()
        }
        return removed
    }

    private fun sortedListLocked(): List<SavedDevice> {
        return entries.values.sortedWith(
            compareByDescending<SavedDevice> { it.pinned }
                .thenByDescending { it.lastConnectedAt }
                .thenBy { it.displayName.lowercase() }
        )
    }

    private fun publishLocked() {
        _devices.value = sortedListLocked()
    }

    private fun load() {
        val f = storageFile ?: return
        if (!f.isFile) return
        try {
            f.readLines().forEach { line ->
                val trimmed = line.trim()
                if (!trimmed.startsWith("{")) return@forEach
                val map = runCatching { SimpleJson.parseFlatObject(trimmed) }.getOrNull() ?: return@forEach
                val id = map["id"] as? String ?: return@forEach
                val host = map["host"] as? String ?: return@forEach
                val name = map["name"] as? String ?: host
                val customAlias = map["alias"] as? String ?: ""
                val port = (map["port"] as? Long)?.toInt() ?: RcProtoConstants.DEFAULT_TCP_PORT
                val pin = map["pin"] as? String ?: ""
                val useTls = map["use_tls"] as? Boolean ?: true
                val platformWire = (map["platform"] as? Long)?.toInt() ?: Platform.UNKNOWN.wire
                val platform = runCatching { Platform.fromWire(platformWire) }.getOrDefault(Platform.UNKNOWN)
                val fp = map["fingerprint"] as? String ?: ""
                val pinned = map["pinned"] as? Boolean ?: false
                val lastConnectedAt = map["last_connected_at"] as? Long ?: 0L
                entries[id] = SavedDevice(
                    id = id,
                    name = name,
                    customAlias = customAlias,
                    host = host,
                    port = port,
                    pin = pin,
                    useTls = useTls,
                    platform = platform,
                    fingerprint = fp,
                    pinned = pinned,
                    lastConnectedAt = lastConnectedAt
                )
            }
        } catch (_: Exception) {
            // Ignore corrupt history file
        }
    }

    private fun saveLocked() {
        val f = storageFile ?: return
        try {
            f.parentFile?.mkdirs()
            val content = entries.values.joinToString("\n") { d ->
                "{\"id\":\"${DiscoveryBeacon.escapeJson(d.id)}\"," +
                    "\"name\":\"${DiscoveryBeacon.escapeJson(d.name)}\"," +
                    "\"alias\":\"${DiscoveryBeacon.escapeJson(d.customAlias)}\"," +
                    "\"host\":\"${DiscoveryBeacon.escapeJson(d.host)}\"," +
                    "\"port\":${d.port}," +
                    "\"pin\":\"${DiscoveryBeacon.escapeJson(d.pin)}\"," +
                    "\"use_tls\":${d.useTls}," +
                    "\"platform\":${d.platform.wire}," +
                    "\"fingerprint\":\"${DiscoveryBeacon.escapeJson(d.fingerprint)}\"," +
                    "\"pinned\":${d.pinned}," +
                    "\"last_connected_at\":${d.lastConnectedAt}}"
            }
            f.writeText(content)
        } catch (_: Exception) {
            // Best-effort persistence
        }
    }
}
