package com.lanremote.app.security

import com.lanremote.app.proto.DiscoveryBeacon
import com.lanremote.app.proto.SimpleJson
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.net.InetSocketAddress
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

data class DeviceIdentity(
    val deviceId: String,
    val certificate: X509Certificate,
    val privateKey: PrivateKey,
    val certDer: ByteArray,
    val fingerprint: String
) {
    override fun equals(other: Any?): Boolean =
        other is DeviceIdentity && deviceId == other.deviceId &&
            fingerprint == other.fingerprint && certDer.contentEquals(other.certDer)

    override fun hashCode(): Int = 31 * deviceId.hashCode() + fingerprint.hashCode()
}

data class TrustedPeer(
    val deviceId: String,
    val deviceName: String,
    val fingerprint: String,
    val sessionTokenHex: String
) {
    fun sessionTokenBytes(): ByteArray? {
        if (sessionTokenHex.length != 64) return null
        return ByteArray(32) { i ->
            sessionTokenHex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }
}

class FingerprintMismatchException(
    val expected: String,
    val actual: String
) : CertificateException("TOFU fingerprint mismatch: expected $expected, got $actual")

/**
 * Pure zero-dependency cryptographic utilities:
 * - Self-signed ECDSA P-256 X.509 v3 certificate generation via minimal ASN.1/DER
 * - SHA-256 colon-separated uppercase fingerprint matching Rust rc-security
 * - TLS 1.3 SSLServerSocket / SSLSocket builders with TOFU pinning
 * - 6-digit PIN + HMAC-SHA256 challenge-response + TrustedPeerStore
 */
object RcSecurity {
    private val secureRandom = SecureRandom()

    fun generatePin(): String {
        val n = secureRandom.nextInt(1_000_000)
        return String.format(Locale.US, "%06d", n)
    }

    fun generateRandom32(): ByteArray = ByteArray(32).also { secureRandom.nextBytes(it) }

    fun computeAuthHmac(secret: ByteArray, nonce: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        return mac.doFinal(nonce)
    }

    fun verifyAuthHmac(secret: ByteArray, nonce: ByteArray, candidate: ByteArray): Boolean {
        if (candidate.size != 32) return false
        val expected = computeAuthHmac(secret, nonce)
        return MessageDigest.isEqual(expected, candidate)
    }

    fun certFingerprintSha256(certDer: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(certDer)
        return digest.joinToString(":") { b -> String.format(Locale.US, "%02X", b.toInt() and 0xFF) }
    }

    fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { b -> String.format(Locale.US, "%02x", b.toInt() and 0xFF) }

    fun generateIdentity(deviceId: String): DeviceIdentity {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
        val kp = kpg.generateKeyPair()
        val certDer = buildSelfSignedX509Der(deviceId, kp)
        val cf = CertificateFactory.getInstance("X.509")
        val x509 = cf.generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
        x509.verify(kp.public)
        val fp = certFingerprintSha256(certDer)
        return DeviceIdentity(
            deviceId = deviceId,
            certificate = x509,
            privateKey = kp.private,
            certDer = certDer,
            fingerprint = fp
        )
    }

    fun loadOrGenerateIdentity(dir: File, deviceId: String): DeviceIdentity {
        val certFile = File(dir, "device_cert.der")
        val keyFile = File(dir, "device_key.pkcs8")
        if (certFile.isFile && keyFile.isFile) {
            try {
                val certDer = certFile.readBytes()
                val keyDer = keyFile.readBytes()
                val cf = CertificateFactory.getInstance("X.509")
                val x509 = cf.generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
                val kf = KeyFactory.getInstance("EC")
                val priv = kf.generatePrivate(PKCS8EncodedKeySpec(keyDer))
                val fp = certFingerprintSha256(certDer)
                return DeviceIdentity(deviceId, x509, priv, certDer, fp)
            } catch (_: Exception) {
                // Regenerate if persisted files are corrupt
            }
        }
        dir.mkdirs()
        val id = generateIdentity(deviceId)
        certFile.writeBytes(id.certDer)
        keyFile.writeBytes(id.privateKey.encoded)
        return id
    }

    fun buildServerSslContext(identity: DeviceIdentity): SSLContext {
        val password = "lanremote".toCharArray()
        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, null)
        ks.setKeyEntry("host", identity.privateKey, password, arrayOf(identity.certificate))
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, password)
        val ctx = SSLContext.getInstance("TLSv1.3")
        ctx.init(kmf.keyManagers, null, secureRandom)
        return ctx
    }

    fun createTlsServerSocket(identity: DeviceIdentity, port: Int): SSLServerSocket {
        val ctx = buildServerSslContext(identity)
        val server = ctx.serverSocketFactory.createServerSocket() as SSLServerSocket
        server.reuseAddress = true
        server.enabledProtocols = selectTlsProtocols(server.supportedProtocols)
        server.bind(InetSocketAddress(port))
        return server
    }

    fun connectTls(
        host: String,
        port: Int,
        expectedFingerprint: String? = null,
        timeoutMs: Int = 10_000
    ): Pair<SSLSocket, String> {
        var peerFingerprint: String? = null
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull()
                    ?: throw CertificateException("Server presented no certificate")
                val actual = certFingerprintSha256(leaf.encoded)
                if (!expectedFingerprint.isNullOrBlank() &&
                    !expectedFingerprint.equals(actual, ignoreCase = true)
                ) {
                    throw FingerprintMismatchException(expectedFingerprint, actual)
                }
                peerFingerprint = actual
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        val ctx = SSLContext.getInstance("TLSv1.3")
        ctx.init(null, arrayOf<TrustManager>(tm), secureRandom)
        val socket = ctx.socketFactory.createSocket() as SSLSocket
        socket.tcpNoDelay = true
        socket.enabledProtocols = selectTlsProtocols(socket.supportedProtocols)
        val params = socket.sslParameters
        params.serverNames = listOf(SNIHostName("lan-remote.local"))
        socket.sslParameters = params
        socket.connect(InetSocketAddress(host, port), timeoutMs)
        socket.soTimeout = timeoutMs
        socket.startHandshake()
        socket.soTimeout = 0

        val fp = peerFingerprint ?: run {
            val peerCert = socket.session.peerCertificates.firstOrNull() as? X509Certificate
            peerCert?.let { certFingerprintSha256(it.encoded) } ?: ""
        }
        return socket to fp
    }

    private fun selectTlsProtocols(supported: Array<String>): Array<String> {
        return if (supported.contains("TLSv1.3")) {
            arrayOf("TLSv1.3")
        } else {
            supported.filter { it.startsWith("TLSv1.") }.toTypedArray()
        }
    }

    /**
     * Pure minimal ASN.1/DER self-signed ECDSA P-256 X.509 v3 certificate builder.
     * Compatible with Java/Android SSLSocket and Rust tokio-rustls (ring/webpki).
     */
    private fun buildSelfSignedX509Der(deviceId: String, keyPair: KeyPair): ByteArray {
        val nowMs = System.currentTimeMillis()
        val notBefore = Date(nowMs - 24L * 60 * 60 * 1000)
        val notAfter = Date(nowMs + 10L * 365 * 24 * 60 * 60 * 1000)

        val serialBytes = ByteArray(16).also { secureRandom.nextBytes(it) }
        val serial = BigInteger(1, serialBytes).let { if (it == BigInteger.ZERO) BigInteger.ONE else it }

        // ecdsa-with-SHA256 OID: 1.2.840.10045.4.3.2 (no NULL params per RFC 5758)
        val sigAlgId = derSequence(derOid(intArrayOf(1, 2, 840, 10045, 4, 3, 2)))

        val cnRdn = derSet(derSequence(derOid(intArrayOf(2, 5, 4, 3)), derUtf8String(deviceId)))
        val orgRdn = derSet(derSequence(derOid(intArrayOf(2, 5, 4, 10)), derUtf8String("LAN Remote Control")))
        val name = derSequence(cnRdn, orgRdn)

        val validity = derSequence(derTime(notBefore), derTime(notAfter))
        val spki = keyPair.public.encoded

        // Extensions: BasicConstraints (cA=false), KeyUsage (digitalSignature), EKU (serverAuth, clientAuth), SAN
        val basicConstraints = derSequence(
            derOid(intArrayOf(2, 5, 29, 19)),
            derBoolean(true),
            derOctetString(derSequence())
        )
        val keyUsage = derSequence(
            derOid(intArrayOf(2, 5, 29, 15)),
            derBoolean(true),
            derOctetString(derBitString(byteArrayOf(0x80.toByte()), 7))
        )
        val extKeyUsage = derSequence(
            derOid(intArrayOf(2, 5, 29, 37)),
            derOctetString(
                derSequence(
                    derOid(intArrayOf(1, 3, 6, 1, 5, 5, 7, 3, 1)), // serverAuth
                    derOid(intArrayOf(1, 3, 6, 1, 5, 5, 7, 3, 2))  // clientAuth
                )
            )
        )
        val sanNames = mutableListOf(
            derContextPrimitive(2, "lan-remote.local".toByteArray(Charsets.US_ASCII)),
            derContextPrimitive(2, "localhost".toByteArray(Charsets.US_ASCII))
        )
        val sanitizedDns = deviceId.filter { it.isLetterOrDigit() || it == '-' || it == '.' }
        if (sanitizedDns.isNotEmpty() && sanitizedDns != "localhost" && sanitizedDns != "lan-remote.local") {
            sanNames.add(derContextPrimitive(2, sanitizedDns.toByteArray(Charsets.US_ASCII)))
        }
        val sanExt = derSequence(
            derOid(intArrayOf(2, 5, 29, 17)),
            derOctetString(derSequence(*sanNames.toTypedArray()))
        )

        val extensions = derContextConstructed(3, derSequence(basicConstraints, keyUsage, extKeyUsage, sanExt))
        val versionV3 = derContextConstructed(0, derInteger(BigInteger.valueOf(2)))

        val tbs = derSequence(
            versionV3,
            derInteger(serial),
            sigAlgId,
            name,
            validity,
            name,
            spki,
            extensions
        )

        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(keyPair.private, secureRandom)
        sig.update(tbs)
        val sigBytes = sig.sign()

        return derSequence(tbs, sigAlgId, derBitString(sigBytes, 0))
    }

    private fun derTag(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        writeLength(out, content.size)
        out.write(content)
        return out.toByteArray()
    }

    private fun writeLength(out: ByteArrayOutputStream, len: Int) {
        if (len < 0x80) {
            out.write(len)
        } else {
            val bytes = ByteArrayOutputStream()
            var v = len
            while (v > 0) {
                bytes.write(v and 0xFF)
                v = v ushr 8
            }
            val arr = bytes.toByteArray().reversedArray()
            out.write(0x80 or arr.size)
            out.write(arr)
        }
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (p in parts) out.write(p)
        return out.toByteArray()
    }

    private fun derSequence(vararg parts: ByteArray): ByteArray = derTag(0x30, concat(*parts))
    private fun derSet(vararg parts: ByteArray): ByteArray = derTag(0x31, concat(*parts))
    private fun derContextConstructed(tagNum: Int, content: ByteArray): ByteArray = derTag(0xA0 or tagNum, content)
    private fun derContextPrimitive(tagNum: Int, content: ByteArray): ByteArray = derTag(0x80 or tagNum, content)
    private fun derBoolean(v: Boolean): ByteArray = derTag(0x01, byteArrayOf(if (v) 0xFF.toByte() else 0x00))
    private fun derInteger(v: BigInteger): ByteArray = derTag(0x02, v.toByteArray())
    private fun derOctetString(content: ByteArray): ByteArray = derTag(0x04, content)
    private fun derUtf8String(s: String): ByteArray = derTag(0x0C, s.toByteArray(Charsets.UTF_8))

    private fun derBitString(bytes: ByteArray, unusedBits: Int): ByteArray {
        val body = ByteArray(1 + bytes.size)
        body[0] = (unusedBits and 0xFF).toByte()
        System.arraycopy(bytes, 0, body, 1, bytes.size)
        return derTag(0x03, body)
    }

    private fun derOid(arcs: IntArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(arcs[0] * 40 + arcs[1])
        for (i in 2 until arcs.size) {
            var v = arcs[i]
            val stack = IntArray(5)
            var count = 0
            stack[count++] = v and 0x7F
            v = v ushr 7
            while (v > 0) {
                stack[count++] = (v and 0x7F) or 0x80
                v = v ushr 7
            }
            for (j in count - 1 downTo 0) {
                out.write(stack[j])
            }
        }
        return derTag(0x06, out.toByteArray())
    }

    private fun derTime(date: Date): ByteArray {
        val cal = java.util.Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        cal.time = date
        val year = cal.get(java.util.Calendar.YEAR)
        return if (year in 1950..2049) {
            val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            derTag(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII)) // UTCTime
        } else {
            val fmt = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            derTag(0x18, fmt.format(date).toByteArray(Charsets.US_ASCII)) // GeneralizedTime
        }
    }
}

/**
 * Thread-safe TOFU Trusted Peer store with simple JSON line persistence.
 */
class TrustedPeerStore(private val storageFile: File? = null) {
    private val peers = LinkedHashMap<String, TrustedPeer>()

    init {
        load()
    }

    @Synchronized
    fun get(deviceId: String): TrustedPeer? = peers[deviceId]

    @Synchronized
    fun all(): List<TrustedPeer> = peers.values.toList()

    @Synchronized
    fun allSessionTokens(): List<ByteArray> = peers.values.mapNotNull { it.sessionTokenBytes() }

    @Synchronized
    fun verifyFingerprint(deviceId: String, actualFingerprint: String) {
        val existing = peers[deviceId] ?: return
        if (!existing.fingerprint.equals(actualFingerprint, ignoreCase = true)) {
            throw FingerprintMismatchException(existing.fingerprint, actualFingerprint)
        }
    }

    @Synchronized
    fun trustPeer(deviceId: String, deviceName: String, fingerprint: String, sessionToken: ByteArray) {
        peers[deviceId] = TrustedPeer(
            deviceId = deviceId,
            deviceName = deviceName,
            fingerprint = fingerprint,
            sessionTokenHex = RcSecurity.bytesToHex(sessionToken)
        )
        save()
    }

    @Synchronized
    fun revoke(deviceId: String): Boolean {
        val removed = peers.remove(deviceId) != null
        if (removed) save()
        return removed
    }

    private fun load() {
        val f = storageFile ?: return
        if (!f.isFile) return
        try {
            f.readLines().forEach { line ->
                val trimmed = line.trim()
                if (trimmed.startsWith("{")) {
                    val map = SimpleJson.parseFlatObject(trimmed)
                    val id = map["device_id"] as? String ?: return@forEach
                    val name = map["device_name"] as? String ?: id
                    val fp = map["fingerprint"] as? String ?: ""
                    val tok = map["session_token"] as? String ?: ""
                    peers[id] = TrustedPeer(id, name, fp, tok)
                }
            }
        } catch (_: Exception) {
            // Ignore malformed cache
        }
    }

    private fun save() {
        val f = storageFile ?: return
        try {
            f.parentFile?.mkdirs()
            val content = peers.values.joinToString("\n") { p ->
                "{\"device_id\":\"${DiscoveryBeacon.escapeJson(p.deviceId)}\"," +
                    "\"device_name\":\"${DiscoveryBeacon.escapeJson(p.deviceName)}\"," +
                    "\"fingerprint\":\"${DiscoveryBeacon.escapeJson(p.fingerprint)}\"," +
                    "\"session_token\":\"${DiscoveryBeacon.escapeJson(p.sessionTokenHex)}\"}"
            }
            f.writeText(content)
        } catch (_: Exception) {
            // Best-effort persistence
        }
    }
}
