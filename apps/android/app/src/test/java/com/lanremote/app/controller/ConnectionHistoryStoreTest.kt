package com.lanremote.app.controller

import com.lanremote.app.proto.KeyCodeMap
import com.lanremote.app.proto.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ConnectionHistoryStoreTest {

    @Test
    fun charToHidMapsShortcutsAccurately() {
        assertEquals(KeyCodeMap.Hid.KEY_A, KeyCodeMap.charToHid('a'))
        assertEquals(KeyCodeMap.Hid.KEY_A, KeyCodeMap.charToHid('A'))
        assertEquals(KeyCodeMap.Hid.KEY_C, KeyCodeMap.charToHid('c'))
        assertEquals(KeyCodeMap.Hid.KEY_V, KeyCodeMap.charToHid('V'))
        assertEquals(KeyCodeMap.Hid.KEY_Z, KeyCodeMap.charToHid('z'))
        assertEquals(KeyCodeMap.Hid.SPACE, KeyCodeMap.charToHid(' '))
        assertNull(KeyCodeMap.charToHid('中'))
    }

    @Test
    fun recordsMergesPinsAndPersistsDevices() {
        val tmpFile = File.createTempFile("rc_saved_devices_", ".jsonl")
        tmpFile.deleteOnExit()
        tmpFile.delete()

        val store = ConnectionHistoryStore(tmpFile)
        val manual = store.upsertManual(
            alias = "书房电脑",
            host = "192.168.1.50",
            port = 29877,
            pin = "123456",
            useTls = true,
            platform = Platform.WINDOWS
        )
        assertTrue(manual.id.startsWith("manual:"))

        // Connecting to the same host:port upgrades manual entry to real deviceId while keeping alias
        val connected = store.recordConnection(
            peerDeviceId = "win-desktop-01",
            peerDeviceName = "WORKSTATION-PC",
            host = "192.168.1.50",
            port = 29877,
            pin = "123456",
            useTls = true,
            platform = Platform.WINDOWS,
            fingerprint = "AA:BB:CC",
            timestampMs = 1000L
        )
        assertEquals("win-desktop-01", connected.id)
        assertEquals("书房电脑", connected.displayName)
        assertEquals(1, store.all().size)

        // Add a second newer device
        store.recordConnection(
            peerDeviceId = "android-phone-02",
            peerDeviceName = "Pixel 9",
            host = "192.168.1.60",
            port = 29877,
            pin = "654321",
            useTls = true,
            platform = Platform.ANDROID,
            fingerprint = "DD:EE:FF",
            timestampMs = 2000L
        )
        assertEquals("android-phone-02", store.all().first().id)

        // Pin the older Windows device -> moves to top
        assertTrue(store.togglePin("win-desktop-01"))
        assertEquals("win-desktop-01", store.all().first().id)

        // Reload from disk and verify full parity
        val reloaded = ConnectionHistoryStore(tmpFile)
        assertEquals(2, reloaded.all().size)
        val first = reloaded.all().first()
        assertEquals("win-desktop-01", first.id)
        assertEquals("书房电脑", first.displayName)
        assertEquals("123456", first.pin)
        assertTrue(first.pinned)
        assertEquals(Platform.WINDOWS, first.platform)
        assertNotNull(reloaded.findMatch(null, "192.168.1.60", 29877))

        assertTrue(reloaded.delete("android-phone-02"))
        assertFalse(reloaded.delete("missing"))
        assertEquals(1, reloaded.all().size)
    }
}
