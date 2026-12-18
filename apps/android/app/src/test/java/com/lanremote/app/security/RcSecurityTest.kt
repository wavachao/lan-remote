package com.lanremote.app.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

class RcSecurityTest {

    @Test
    fun generateAndReloadSelfSignedEcdsaP256Identity() {
        val tmpDir = Files.createTempDirectory("rc-sec-test").toFile()
        try {
            val id1 = RcSecurity.loadOrGenerateIdentity(tmpDir, "android-unit-1")
            assertEquals(32 * 3 - 1, id1.fingerprint.length) // AA:BB:... (95 chars)
            assertTrue(id1.fingerprint.matches(Regex("^([0-9A-F]{2}:){31}[0-9A-F]{2}$")))
            assertEquals("EC", id1.privateKey.algorithm)
            id1.certificate.checkValidity()

            val id2 = RcSecurity.loadOrGenerateIdentity(tmpDir, "android-unit-1")
            assertEquals(id1.fingerprint, id2.fingerprint)
            assertArrayEquals(id1.certDer, id2.certDer)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun tls13HandshakeAndTofuPinning() {
        val identity = RcSecurity.generateIdentity("android-tls-host")
        val server = RcSecurity.createTlsServerSocket(identity, 0)
        val port = server.localPort
        val exec = Executors.newSingleThreadExecutor()

        try {
            // 1. Matching fingerprint succeeds over TLS 1.3
            val serverFuture = exec.submit {
                val clientSock = server.accept() as SSLSocket
                clientSock.use { s ->
                    s.startHandshake()
                    val buf = ByteArray(4)
                    val n = s.inputStream.read(buf)
                    assertEquals(4, n)
                    assertEquals("ping", String(buf, Charsets.UTF_8))
                    s.outputStream.write("pong".toByteArray(Charsets.UTF_8))
                    s.outputStream.flush()
                }
            }

            val (client, peerFp) = RcSecurity.connectTls("127.0.0.1", port, identity.fingerprint)
            client.use { s ->
                assertEquals(identity.fingerprint, peerFp)
                assertEquals("TLSv1.3", s.session.protocol)
                s.outputStream.write("ping".toByteArray(Charsets.UTF_8))
                s.outputStream.flush()
                val resp = ByteArray(4)
                assertEquals(4, s.inputStream.read(resp))
                assertEquals("pong", String(resp, Charsets.UTF_8))
            }
            serverFuture.get(5, TimeUnit.SECONDS)

            // 2. Wrong fingerprint is rejected during TLS handshake
            val serverFuture2 = exec.submit {
                runCatching {
                    val s = server.accept() as SSLSocket
                    s.use { it.startHandshake() }
                }
            }
            try {
                RcSecurity.connectTls("127.0.0.1", port, "00:11:22:33:44:55")
                fail("Expected TLS handshake to fail on mismatched TOFU fingerprint")
            } catch (_: Exception) {
                // expected SSLHandshakeException / FingerprintMismatchException
            }
            serverFuture2.get(5, TimeUnit.SECONDS)
        } finally {
            server.close()
            exec.shutdownNow()
        }
    }

    @Test
    fun pinHmacAndTrustedPeerStore() {
        val pin = RcSecurity.generatePin()
        assertEquals(6, pin.length)
        assertTrue(pin.all(Char::isDigit))

        val nonce = RcSecurity.generateRandom32()
        val mac = RcSecurity.computeAuthHmac(pin.toByteArray(Charsets.UTF_8), nonce)
        assertTrue(RcSecurity.verifyAuthHmac(pin.toByteArray(Charsets.UTF_8), nonce, mac))
        assertFalse(RcSecurity.verifyAuthHmac("000000_bad".toByteArray(Charsets.UTF_8), nonce, mac))

        val tmpFile = File.createTempFile("trusted-peers", ".jsonl")
        tmpFile.delete()
        try {
            val store = TrustedPeerStore(tmpFile)
            val tok = RcSecurity.generateRandom32()
            store.trustPeer("win-1", "Desktop", "AA:BB:CC", tok)
            store.verifyFingerprint("win-1", "AA:BB:CC")

            try {
                store.verifyFingerprint("win-1", "FF:EE:DD")
                fail("Expected FingerprintMismatchException")
            } catch (_: FingerprintMismatchException) {
                // expected
            }

            // Reload from disk
            val reloaded = TrustedPeerStore(tmpFile)
            val peer = reloaded.get("win-1")
            assertEquals("Desktop", peer?.deviceName)
            assertArrayEquals(tok, peer?.sessionTokenBytes())
        } finally {
            tmpFile.delete()
        }
    }
}
