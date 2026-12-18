package com.lanremote.app.net

import com.lanremote.app.proto.Capabilities
import com.lanremote.app.proto.DiscoveryBeacon
import com.lanremote.app.proto.Platform
import com.lanremote.app.proto.RcMessage
import com.lanremote.app.proto.RcProtoConstants
import com.lanremote.app.proto.RoleFlags
import com.lanremote.app.security.RcSecurity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

class TransportTest {

    @Test
    fun tlsHandshakeAndPingPongLoopback() {
        val identity = RcSecurity.generateIdentity("android-host-test")
        val pin = "482913"
        val server = RcSecurity.createTlsServerSocket(identity, 0)
        val port = server.localPort
        val exec = Executors.newSingleThreadExecutor()

        try {
            val serverFuture = exec.submit<ServerHandshakeOutcome> {
                val sock = server.accept() as SSLSocket
                sock.startHandshake()
                PriorityConnection(sock).use { conn ->
                    val hostHello = RcMessage.Hello(
                        protocolVersion = RcProtoConstants.PROTOCOL_VERSION,
                        deviceId = "android-host-test",
                        deviceName = "Test Host",
                        platform = Platform.ANDROID,
                        roleFlags = RoleFlags.HOST,
                        capabilities = Capabilities.ALL_ANDROID_APP_HOST,
                        screenWidth = 720,
                        screenHeight = 1280,
                        rotation = 0,
                        certFingerprint = identity.fingerprint
                    )
                    val outcome = conn.serverHandshake(
                        hostHello,
                        ServerAuthPolicy(
                            currentPin = pin,
                            grantedCapabilities = Capabilities.ALL_ANDROID_APP_HOST
                        )
                    )
                    val ping = conn.readFrame().message as RcMessage.Ping
                    conn.send(RcMessage.Pong(ping.clientTimestampUs, PriorityConnection.nowMicros()))
                    Thread.sleep(50)
                    outcome
                }
            }

            val (clientSock, peerFp) = RcSecurity.connectTls("127.0.0.1", port, identity.fingerprint)
            PriorityConnection(clientSock, peerFp).use { conn ->
                val clientHello = RcMessage.Hello(
                    protocolVersion = RcProtoConstants.PROTOCOL_VERSION,
                    deviceId = "android-ctrl-test",
                    deviceName = "Test Controller",
                    platform = Platform.ANDROID,
                    roleFlags = RoleFlags.CONTROLLER,
                    capabilities = Capabilities.ALL_ANDROID_APP_HOST,
                    screenWidth = 1080,
                    screenHeight = 2340,
                    rotation = 0,
                    certFingerprint = ""
                )
                val outcome = conn.clientHandshake(clientHello, ClientAuth.Pin(pin))
                assertTrue(outcome.authResult.accepted)
                assertEquals("android-host-test", outcome.peerHello.deviceId)

                val ts = PriorityConnection.nowMicros()
                conn.send(RcMessage.Ping(ts))
                val pong = conn.readFrame().message as RcMessage.Pong
                assertEquals(ts, pong.clientTimestampUs)
            }

            val serverOutcome = serverFuture.get(5, TimeUnit.SECONDS)
            assertEquals("android-ctrl-test", serverOutcome.clientHello.deviceId)
        } finally {
            server.close()
            exec.shutdownNow()
        }
    }

    @Test
    fun pathSanitizerBlocksTraversal() {
        val root = Files.createTempDirectory("rc-path-test").toFile()
        try {
            val safe = PathSanitizer.sanitize(root, "/docs/sub/../hello.txt")
            assertTrue(safe.path.startsWith(root.canonicalPath))
            assertEquals("hello.txt", safe.name)

            for (bad in listOf("../escape.txt", "a/../../escape.txt", "bad\u0000name", "C:/Windows/System32")) {
                try {
                    PathSanitizer.sanitize(root, bad)
                    fail("Expected UnsafePathException for $bad")
                } catch (_: UnsafePathException) {
                    // expected
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun lanDiscoveryLoopback() {
        val scanner = DiscoveryScanner(listenPort = 0, localDeviceId = "self-device")
        val port = scanner.startAndWaitBound()
        assertTrue("Scanner must bind ephemeral port", port > 0)

        val beacon = DiscoveryBeacon(
            deviceId = "win-peer-42",
            deviceName = "Workstation",
            platform = "windows",
            roleFlags = RoleFlags.HOST,
            tcpPort = RcProtoConstants.DEFAULT_TCP_PORT,
            capabilities = Capabilities.ALL_WINDOWS_HOST,
            certFingerprint = "AA:BB:CC:DD"
        )
        val adv = DiscoveryAdvertiser(
            beacon = beacon,
            targetHost = "127.0.0.1",
            targetPort = port,
            intervalMs = 80L
        )
        try {
            var found = false
            for (i in 0 until 25) {
                if (scanner.peers.value.any { it.beacon == beacon }) {
                    found = true
                    break
                }
                Thread.sleep(60)
            }
            assertTrue("DiscoveryScanner should receive advertised beacon", found)
        } finally {
            adv.close()
            scanner.close()
        }
    }
}
