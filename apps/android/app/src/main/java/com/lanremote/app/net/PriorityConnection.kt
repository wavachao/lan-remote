package com.lanremote.app.net

import com.lanremote.app.proto.AuthMode
import com.lanremote.app.proto.Frame
import com.lanremote.app.proto.Priority
import com.lanremote.app.proto.ProtoException
import com.lanremote.app.proto.RcMessage
import com.lanremote.app.proto.RcProto
import com.lanremote.app.proto.RcProtoConstants
import com.lanremote.app.security.RcSecurity
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class TransportException(message: String, cause: Throwable? = null) : IOException(message, cause)
class AuthRejectedException(val reason: String) : IOException("Authentication rejected: $reason")
class UnsafePathException(message: String) : IOException(message)

sealed class ClientAuth {
    data class Pin(val pin: String) : ClientAuth()
    data class SessionToken(val token: ByteArray) : ClientAuth()
    data class AdbToken(val token: String) : ClientAuth()
}

data class ClientHandshakeOutcome(
    val peerHello: RcMessage.Hello,
    val authResult: RcMessage.AuthResult
)

data class ServerAuthPolicy(
    val currentPin: String? = null,
    val adbToken: String? = null,
    val trustedTokens: List<ByteArray> = emptyList(),
    val grantedCapabilities: Int
)

data class ServerHandshakeOutcome(
    val clientHello: RcMessage.Hello,
    val sessionId: Long,
    val issuedSessionToken: ByteArray
)

class TransportStats {
    val bytesSent = AtomicLong(0)
    val bytesRecv = AtomicLong(0)
    val framesSent = AtomicLong(0)
    val framesRecv = AtomicLong(0)
    val droppedVideoFrames = AtomicLong(0)
    val lastRttUs = AtomicLong(0)
    val keyframeNeeded = AtomicBoolean(false)

    fun takeKeyframeNeeded(): Boolean = keyframeNeeded.getAndSet(false)
}

/**
 * Framed bidirectional TCP/TLS connection with strict 4-level priority writer (P0 > P1 > P2 > P3)
 * and congestion-aware P2 video P-frame dropping.
 */
class PriorityConnection(
    private val socket: Socket,
    val peerFingerprint: String = ""
) : Closeable {
    companion object {
        private const val P0_CAPACITY = 256
        private const val P1_CAPACITY = 128
        private const val P2_CAPACITY = 16
        private const val P3_CAPACITY = 64

        fun nowMicros(): Long = System.currentTimeMillis() * 1000L
    }

    val stats = TransportStats()

    private val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 64 * 1024))
    private val output = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)

    private val p0 = ArrayBlockingQueue<ByteArray>(P0_CAPACITY)
    private val p1 = ArrayBlockingQueue<ByteArray>(P1_CAPACITY)
    private val p2 = ArrayBlockingQueue<ByteArray>(P2_CAPACITY)
    private val p3 = ArrayBlockingQueue<ByteArray>(P3_CAPACITY)

    private val wakeLock = ReentrantLock()
    private val hasWork = wakeLock.newCondition()

    private val seqGen = AtomicInteger(0)
    private val closed = AtomicBoolean(false)
    @Volatile
    private var writerError: Throwable? = null

    private val writerThread = Thread({ runWriterLoop() }, "rc-priority-writer").apply {
        isDaemon = true
        start()
    }

    val isClosed: Boolean get() = closed.get()

    fun send(msg: RcMessage) {
        if (closed.get()) throw TransportException("Connection closed", writerError)
        val seq = seqGen.incrementAndGet()
        val wire = RcProto.encodeFrame(Frame(seq = seq, message = msg))

        when (msg.priority) {
            Priority.REALTIME_INPUT -> enqueueBlocking(p0, wire)
            Priority.REALTIME_AUDIO_CLIPBOARD -> {
                if (!p1.offer(wire)) {
                    // Drop oldest stale audio/clipboard packet if saturated to avoid blocking capture
                    p1.poll()
                    p1.offer(wire)
                }
            }
            Priority.VIDEO_STREAM -> {
                val droppable = msg is RcMessage.VideoFrame && !msg.isKeyframe && !msg.isCodecConfig
                if (droppable) {
                    if (!p2.offer(wire)) {
                        stats.droppedVideoFrames.incrementAndGet()
                        stats.keyframeNeeded.set(true)
                        return
                    }
                } else {
                    if (!p2.offer(wire)) {
                        // Make room for keyframe / codec config by flushing stale queued frames
                        p2.clear()
                        enqueueBlocking(p2, wire)
                    }
                }
            }
            Priority.BULK_FILE -> enqueueBlocking(p3, wire)
        }
        signalWriter()
    }

    fun trySend(msg: RcMessage): Boolean {
        if (closed.get()) return false
        val seq = seqGen.incrementAndGet()
        val wire = RcProto.encodeFrame(Frame(seq = seq, message = msg))
        val target = when (msg.priority) {
            Priority.REALTIME_INPUT -> p0
            Priority.REALTIME_AUDIO_CLIPBOARD -> p1
            Priority.VIDEO_STREAM -> p2
            Priority.BULK_FILE -> p3
        }
        val isEssentialVideo = msg is RcMessage.VideoFrame && (msg.isKeyframe || msg.isCodecConfig)
        var ok = target.offer(wire)
        if (!ok && isEssentialVideo) {
            // Never block encoder thread, but evict stale P-frames so keyframes/CSD get through
            p2.clear()
            ok = p2.offer(wire)
        }
        if (!ok && msg.priority == Priority.VIDEO_STREAM) {
            stats.droppedVideoFrames.incrementAndGet()
            stats.keyframeNeeded.set(true)
        }
        if (ok) signalWriter()
        return ok
    }

    private fun enqueueBlocking(queue: ArrayBlockingQueue<ByteArray>, wire: ByteArray) {
        while (!closed.get()) {
            if (queue.offer(wire, 100, TimeUnit.MILLISECONDS)) {
                return
            }
        }
        throw TransportException("Connection closed while enqueuing", writerError)
    }

    private fun signalWriter() {
        wakeLock.withLock {
            hasWork.signal()
        }
    }

    private fun nextPacket(): ByteArray? {
        p0.poll()?.let { return it }
        p1.poll()?.let { return it }
        p2.poll()?.let { return it }
        p3.poll()?.let { return it }
        return null
    }

    private fun runWriterLoop() {
        try {
            while (!closed.get()) {
                var pkt = nextPacket()
                if (pkt == null) {
                    wakeLock.withLock {
                        while (!closed.get() && p0.isEmpty() && p1.isEmpty() && p2.isEmpty() && p3.isEmpty()) {
                            hasWork.await(200, TimeUnit.MILLISECONDS)
                        }
                    }
                    pkt = nextPacket()
                }
                if (pkt != null) {
                    output.write(pkt)
                    output.flush()
                    stats.bytesSent.addAndGet(pkt.size.toLong())
                    stats.framesSent.incrementAndGet()
                }
            }
        } catch (t: Throwable) {
            writerError = t
            close()
        }
    }

    fun readFrame(): Frame {
        val headerBuf = ByteArray(RcProtoConstants.FRAME_HEADER_LEN)
        try {
            input.readFully(headerBuf)
        } catch (e: EOFException) {
            throw TransportException("Connection closed by peer", e)
        }
        val header = try {
            RcProto.decodeHeader(headerBuf)
        } catch (e: ProtoException) {
            throw TransportException("Invalid frame header: ${e.message}", e)
        }
        val payload = if (header.payloadLen > 0) {
            ByteArray(header.payloadLen).also { buf ->
                try {
                    input.readFully(buf)
                } catch (e: EOFException) {
                    throw TransportException("Connection closed mid-frame", e)
                }
            }
        } else {
            ByteArray(0)
        }
        stats.bytesRecv.addAndGet((RcProtoConstants.FRAME_HEADER_LEN + payload.size).toLong())
        stats.framesRecv.incrementAndGet()

        val msg = try {
            RcProto.decodePayload(header.msgType, payload)
        } catch (e: ProtoException) {
            throw TransportException("Invalid frame payload: ${e.message}", e)
        }
        return Frame(seq = header.seq, flags = header.flags, message = msg)
    }

    fun clientHandshake(
        localHello: RcMessage.Hello,
        auth: ClientAuth
    ): ClientHandshakeOutcome {
        send(localHello)

        var peerHello: RcMessage.Hello? = null
        var challenge: RcMessage.AuthChallenge? = null
        while (challenge == null) {
            when (val msg = readFrame().message) {
                is RcMessage.Hello -> {
                    if (msg.protocolVersion != RcProtoConstants.PROTOCOL_VERSION) {
                        throw TransportException("Unsupported peer protocol version: ${msg.protocolVersion}")
                    }
                    peerHello = msg
                }
                is RcMessage.AuthChallenge -> challenge = msg
                else -> throw TransportException("Unexpected handshake message: ${msg.msgType}")
            }
        }

        val (authMode, hmac) = when (auth) {
            is ClientAuth.Pin -> AuthMode.PIN to RcSecurity.computeAuthHmac(
                auth.pin.toByteArray(Charsets.UTF_8),
                challenge.nonce
            )
            is ClientAuth.SessionToken -> AuthMode.SESSION_TOKEN to RcSecurity.computeAuthHmac(
                auth.token,
                challenge.nonce
            )
            is ClientAuth.AdbToken -> AuthMode.ADB_TOKEN to RcSecurity.computeAuthHmac(
                auth.token.toByteArray(Charsets.UTF_8),
                challenge.nonce
            )
        }

        send(
            RcMessage.AuthResponse(
                authMode = authMode,
                hmacSha256 = hmac,
                clientDeviceId = localHello.deviceId,
                clientName = localHello.deviceName
            )
        )

        var authResult: RcMessage.AuthResult? = null
        while (authResult == null) {
            when (val msg = readFrame().message) {
                is RcMessage.Hello -> peerHello = msg
                is RcMessage.AuthResult -> authResult = msg
                else -> throw TransportException("Unexpected handshake message: ${msg.msgType}")
            }
        }

        if (!authResult.accepted) {
            throw AuthRejectedException(authResult.reason)
        }
        val resolvedHello = peerHello
            ?: throw TransportException("Handshake completed without peer Hello")
        return ClientHandshakeOutcome(resolvedHello, authResult)
    }

    fun serverHandshake(
        localHello: RcMessage.Hello,
        policy: ServerAuthPolicy
    ): ServerHandshakeOutcome {
        val nonce = RcSecurity.generateRandom32()
        val requirePin = policy.currentPin != null

        send(localHello)
        send(RcMessage.AuthChallenge(nonce = nonce, requirePin = requirePin))

        var clientHello: RcMessage.Hello? = null
        var authResp: RcMessage.AuthResponse? = null
        while (authResp == null) {
            when (val msg = readFrame().message) {
                is RcMessage.Hello -> {
                    if (msg.protocolVersion != RcProtoConstants.PROTOCOL_VERSION) {
                        throw TransportException("Unsupported client protocol version: ${msg.protocolVersion}")
                    }
                    clientHello = msg
                }
                is RcMessage.AuthResponse -> authResp = msg
                else -> throw TransportException("Unexpected handshake message: ${msg.msgType}")
            }
        }

        val accepted = when (authResp.authMode) {
            AuthMode.PIN -> policy.currentPin?.let { pin ->
                RcSecurity.verifyAuthHmac(pin.toByteArray(Charsets.UTF_8), nonce, authResp.hmacSha256)
            } ?: false
            AuthMode.SESSION_TOKEN -> policy.trustedTokens.any { tok ->
                RcSecurity.verifyAuthHmac(tok, nonce, authResp.hmacSha256)
            }
            AuthMode.ADB_TOKEN -> policy.adbToken?.let { tok ->
                RcSecurity.verifyAuthHmac(tok.toByteArray(Charsets.UTF_8), nonce, authResp.hmacSha256)
            } ?: false
        }

        if (!accepted) {
            runCatching {
                send(
                    RcMessage.AuthResult(
                        accepted = false,
                        reason = "invalid credentials",
                        sessionId = 0L,
                        grantedCapabilities = 0,
                        sessionToken = ByteArray(32)
                    )
                )
            }
            throw AuthRejectedException("invalid credentials")
        }

        val sessionId = nowMicros()
        val issuedToken = RcSecurity.generateRandom32()
        send(
            RcMessage.AuthResult(
                accepted = true,
                reason = "ok",
                sessionId = sessionId,
                grantedCapabilities = policy.grantedCapabilities,
                sessionToken = issuedToken
            )
        )

        val resolvedHello = clientHello
            ?: throw TransportException("Client did not send Hello")
        return ServerHandshakeOutcome(resolvedHello, sessionId, issuedToken)
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            signalWriter()
            runCatching { socket.close() }
        }
    }
}

/**
 * Strict path sanitizer preventing null bytes, drive prefixes, and `..` directory traversal escapes.
 */
object PathSanitizer {
    fun sanitize(root: File, remotePath: String): File {
        if (remotePath.indexOf('\u0000') >= 0) {
            throw UnsafePathException("Null byte in path")
        }
        val normalized = remotePath.trim().replace('\\', '/')
        if (normalized.length >= 2 && normalized[1] == ':') {
            throw UnsafePathException("Drive prefix rejected: $remotePath")
        }
        val rel = normalized.trimStart('/')
        val segments = ArrayList<String>()
        if (rel.isNotEmpty()) {
            for (part in rel.split('/')) {
                when (part) {
                    "", "." -> continue
                    ".." -> {
                        if (segments.isEmpty()) {
                            throw UnsafePathException("Path traversal rejected: $remotePath")
                        }
                        segments.removeAt(segments.lastIndex)
                    }
                    else -> segments.add(part)
                }
            }
        }
        var current = root
        for (seg in segments) {
            current = File(current, seg)
        }
        val rootCanonical = root.canonicalFile
        val targetCanonical = current.canonicalFile
        val rootPath = rootCanonical.path
        val targetPath = targetCanonical.path
        if (targetPath != rootPath && !targetPath.startsWith(rootPath + File.separator)) {
            throw UnsafePathException("Symlink/canonical escape rejected: $remotePath")
        }
        return targetCanonical
    }
}
