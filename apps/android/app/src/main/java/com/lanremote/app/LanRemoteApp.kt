package com.lanremote.app

import android.app.Application
import android.os.Build
import com.lanremote.app.controller.ConnectionHistoryStore
import com.lanremote.app.security.DeviceIdentity
import com.lanremote.app.security.RcSecurity
import com.lanremote.app.security.TrustedPeerStore
import java.io.File
import java.util.UUID

class LanRemoteApp : Application() {
    lateinit var deviceId: String
        private set
    lateinit var deviceName: String
        private set
    lateinit var identity: DeviceIdentity
        private set
    lateinit var trustedPeerStore: TrustedPeerStore
        private set
    lateinit var connectionHistoryStore: ConnectionHistoryStore
        private set

    override fun onCreate() {
        super.onCreate()
        val idFile = File(filesDir, "device_id.txt")
        deviceId = if (idFile.isFile) {
            idFile.readText().trim().ifEmpty { generateAndSaveId(idFile) }
        } else {
            generateAndSaveId(idFile)
        }
        deviceName = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android Device"
        identity = RcSecurity.loadOrGenerateIdentity(File(filesDir, "identity"), deviceId)
        trustedPeerStore = TrustedPeerStore(File(filesDir, "trusted_peers.jsonl"))
        connectionHistoryStore = ConnectionHistoryStore(File(filesDir, "saved_devices.jsonl"))
    }

    private fun generateAndSaveId(file: File): String {
        val id = "android-" + UUID.randomUUID().toString().replace("-", "").take(8)
        runCatching { file.writeText(id) }
        return id
    }
}
