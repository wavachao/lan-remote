package com.lanremote.app.proto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

class RcProtoGoldenTest {

    @Test
    fun verifyAll26GoldenVectorsByteForByte() {
        val goldenDir = File("../../../protocol/golden").canonicalFile
        assertTrue(
            "Golden directory must exist: ${goldenDir.absolutePath}",
            goldenDir.isDirectory
        )
        val binFiles = goldenDir.listFiles { f -> f.isFile && f.name.endsWith(".bin") }
            ?.sortedBy { it.name }
            ?: emptyList()

        assertEquals("Expected exactly 26 golden vectors", 26, binFiles.size)

        for (file in binFiles) {
            val originalBytes = file.readBytes()
            val frame = RcProto.decodeFrame(originalBytes)
            val reEncoded = RcProto.encodeFrame(frame)
            assertArrayEquals(
                "Byte-for-byte roundtrip mismatch for ${file.name} (${frame.message.msgType})",
                originalBytes,
                reEncoded
            )
            // Also verify re-decoding produces an equal Frame object
            val reDecoded = RcProto.decodeFrame(reEncoded)
            assertEquals("Decoded object mismatch for ${file.name}", frame, reDecoded)
        }
    }

    @Test
    fun discoveryBeaconRoundtrip() {
        val beacon = DiscoveryBeacon(
            deviceId = "android-test-01",
            deviceName = "Pixel 9 \"Pro\"",
            platform = "android",
            roleFlags = RoleFlags.HOST or RoleFlags.CONTROLLER,
            tcpPort = RcProtoConstants.DEFAULT_TCP_PORT,
            capabilities = Capabilities.ALL_ANDROID_APP_HOST,
            certFingerprint = "AA:BB:CC:DD"
        )
        val encoded = beacon.encode()
        assertEquals('R'.code.toByte(), encoded[0])
        assertEquals('C'.code.toByte(), encoded[1])
        assertEquals('D'.code.toByte(), encoded[2])
        assertEquals('1'.code.toByte(), encoded[3])
        val decoded = DiscoveryBeacon.decode(encoded)
        assertEquals(beacon, decoded)
    }

    @Test
    fun keyCodeMapBidirectionalSanity() {
        assertEquals(29, KeyCodeMap.hidToAndroidKeyCode(KeyCodeMap.Hid.KEY_A))
        assertEquals(KeyCodeMap.Hid.KEY_A, KeyCodeMap.androidKeyCodeToHid(29))
        assertEquals(66, KeyCodeMap.hidToAndroidKeyCode(KeyCodeMap.Hid.ENTER))
        assertEquals(KeyCodeMap.Hid.ENTER, KeyCodeMap.androidKeyCodeToHid(66))
        assertEquals(111, KeyCodeMap.hidToAndroidKeyCode(KeyCodeMap.Hid.ESCAPE))
        assertEquals(KeyCodeMap.Hid.ESCAPE, KeyCodeMap.androidKeyCodeToHid(111))
    }

    @Test
    fun rejectsInvalidMagicVersionAndNanCoordinates() {
        val badMagic = ByteArray(14)
        badMagic[0] = 'X'.code.toByte()
        badMagic[1] = 'Y'.code.toByte()
        try {
            RcProto.decodeHeader(badMagic)
            fail("Expected ProtoException for invalid magic")
        } catch (_: ProtoException) {
            // expected
        }

        val badVer = ByteArray(14)
        badVer[0] = 'R'.code.toByte()
        badVer[1] = 'C'.code.toByte()
        badVer[2] = 99
        try {
            RcProto.decodeHeader(badVer)
            fail("Expected ProtoException for invalid version")
        } catch (_: ProtoException) {
            // expected
        }

        val badTouch = Frame(
            seq = 1,
            message = RcMessage.TouchEvent(
                action = TouchAction.DOWN,
                pointerId = 0,
                xNorm = Float.NaN,
                yNorm = 0.5f,
                pressure = 1.0f,
                screenW = 1080,
                screenH = 2340
            )
        )
        try {
            RcProto.encodeFrame(badTouch)
            fail("Expected ProtoException for NaN coordinate")
        } catch (_: ProtoException) {
            // expected
        }
    }
}
