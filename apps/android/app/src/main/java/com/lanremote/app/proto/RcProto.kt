package com.lanremote.app.proto

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

class ProtoException(message: String, cause: Throwable? = null) : Exception(message, cause)

object RcProtoConstants {
    val FRAME_MAGIC: ByteArray = byteArrayOf(0x52, 0x43) // "RC"
    const val PROTOCOL_VERSION: Int = 1
    const val FRAME_HEADER_LEN: Int = 14
    const val MAX_PAYLOAD_LEN: Int = 16 * 1024 * 1024 // 16 MiB
    val DISCOVERY_MAGIC: ByteArray = byteArrayOf(0x52, 0x43, 0x44, 0x31) // "RCD1"
    const val DEFAULT_DISCOVERY_PORT: Int = 29876
    const val DEFAULT_TCP_PORT: Int = 29877
    const val FILE_CHUNK_SIZE: Int = 64 * 1024
}

object Capabilities {
    const val VIDEO_H264: Int = 1 shl 0
    const val VIDEO_H265: Int = 1 shl 1
    const val AUDIO_PCM: Int = 1 shl 2
    const val AUDIO_OPUS: Int = 1 shl 3
    const val INPUT_TOUCH: Int = 1 shl 4
    const val INPUT_MOUSE: Int = 1 shl 5
    const val INPUT_KEY: Int = 1 shl 6
    const val INPUT_TEXT: Int = 1 shl 7
    const val SCREEN_OFF: Int = 1 shl 8
    const val FILE_TRANSFER: Int = 1 shl 9
    const val CLIPBOARD: Int = 1 shl 10
    const val APK_INSTALL: Int = 1 shl 11

    const val ALL_WINDOWS_HOST: Int = VIDEO_H264 or AUDIO_PCM or INPUT_TOUCH or INPUT_MOUSE or
        INPUT_KEY or INPUT_TEXT or FILE_TRANSFER or CLIPBOARD

    const val ALL_ANDROID_APP_HOST: Int = VIDEO_H264 or AUDIO_PCM or INPUT_TOUCH or
        INPUT_KEY or INPUT_TEXT or FILE_TRANSFER or CLIPBOARD

    const val ALL_ANDROID_AGENT_HOST: Int = VIDEO_H264 or VIDEO_H265 or AUDIO_PCM or
        INPUT_TOUCH or INPUT_KEY or INPUT_TEXT or SCREEN_OFF or FILE_TRANSFER or
        CLIPBOARD or APK_INSTALL
}

object RoleFlags {
    const val HOST: Int = 1 shl 0
    const val CONTROLLER: Int = 1 shl 1
    const val PRIVILEGED_AGENT: Int = 1 shl 2
}

object VideoFlags {
    const val KEYFRAME: Int = 1 shl 0
    const val CODEC_CONFIG: Int = 1 shl 1
}

object KeyModifiers {
    const val SHIFT: Int = 1 shl 0
    const val CTRL: Int = 1 shl 1
    const val ALT: Int = 1 shl 2
    const val META: Int = 1 shl 3
}

enum class Priority(val wire: Int) {
    REALTIME_INPUT(0),
    REALTIME_AUDIO_CLIPBOARD(1),
    VIDEO_STREAM(2),
    BULK_FILE(3);

    companion object {
        fun fromWire(v: Int): Priority = entries.firstOrNull { it.wire == v }
            ?: throw ProtoException("Invalid Priority: $v")
    }
}

enum class Platform(val wire: Int) {
    UNKNOWN(0),
    WINDOWS(1),
    ANDROID(2),
    LINUX(3),
    MACOS(4);

    companion object {
        fun fromWire(v: Int): Platform = entries.firstOrNull { it.wire == v }
            ?: throw ProtoException("Invalid Platform: $v")
    }
}

enum class AuthMode(val wire: Int) {
    PIN(0),
    SESSION_TOKEN(1),
    ADB_TOKEN(2);

    companion object {
        fun fromWire(v: Int): AuthMode = entries.firstOrNull { it.wire == v }
            ?: throw ProtoException("Invalid AuthMode: $v")
    }
}

enum class VideoCodec(val wire: Int) {
    H264(0),
    H265(1);

    companion object {
        fun fromWire(v: Int): VideoCodec = entries.firstOrNull { it.wire == v }
            ?: throw ProtoException("Invalid VideoCodec: $v")
    }
}

enum class AudioCodec(val wire: Int) {
    PCM_S16LE(0),
    OPUS(1),
    AAC_RAW(2);

    companion object {
        fun fromWire(v: Int): AudioCodec = entries.firstOrNull { it.wire == v }
            ?: throw ProtoException("Invalid AudioCodec: $v")
    }
}

enum class TouchAction(val wire: Int) {
    DOWN(0),
    MOVE(1),
    UP(2),
    CANCEL(3);

    companion object {
        fun fromWire(v: Int): TouchAction = entries.firstOrNull { it.wire == v }
            ?: throw ProtoException("Invalid TouchAction: $v")
    }
}

enum class MouseAction(val wire: Int) {
    MOVE_ABS(0),
    MOVE_REL(1),
    BUTTON_DOWN(2),
    BUTTON_UP(3),
    WHEEL(4);

    companion object {
        fun fromWire(v: Int): MouseAction = entries.firstOrNull { it.wire == v }
            ?: throw ProtoException("Invalid MouseAction: $v")
    }
}

enum class MouseButton(val wire: Int) {
    NONE(0),
    LEFT(1),
    RIGHT(2),
    MIDDLE(3),
    BACK(4),
    FORWARD(5);

    companion object {
        fun fromWire(v: Int): MouseButton = entries.firstOrNull { it.wire == v }
            ?: throw ProtoException("Invalid MouseButton: $v")
    }
}

enum class KeyAction(val wire: Int) {
    DOWN(0),
    UP(1);

    companion object {
        fun fromWire(v: Int): KeyAction = entries.firstOrNull { it.wire == v }
            ?: throw ProtoException("Invalid KeyAction: $v")
    }
}

enum class SystemActionType(val wire: Int) {
    HOME(0),
    BACK(1),
    RECENTS(2),
    POWER(3),
    VOLUME_UP(4),
    VOLUME_DOWN(5),
    NOTIFICATIONS(6),
    SCREEN_OFF(7),
    SCREEN_ON(8),
    ROTATE(9),
    WIN_TASK_VIEW(10),
    WIN_SHOW_DESKTOP(11),
    WIN_LOCK(12),
    WAKE(13);

    companion object {
        fun fromWire(v: Int): SystemActionType = entries.firstOrNull { it.wire == v }
            ?: throw ProtoException("Invalid SystemActionType: $v")
    }
}

enum class FileDirection(val wire: Int) {
    UPLOAD(0),
    DOWNLOAD(1),
    APK_INSTALL(2);

    companion object {
        fun fromWire(v: Int): FileDirection = entries.firstOrNull { it.wire == v }
            ?: throw ProtoException("Invalid FileDirection: $v")
    }
}

enum class FileOpType(val wire: Int) {
    MK_DIR(0),
    DELETE(1),
    INSTALL_APK(2);

    companion object {
        fun fromWire(v: Int): FileOpType = entries.firstOrNull { it.wire == v }
            ?: throw ProtoException("Invalid FileOpType: $v")
    }
}

enum class MessageType(val wire: Int) {
    HELLO(0x01),
    AUTH_CHALLENGE(0x02),
    AUTH_RESPONSE(0x03),
    AUTH_RESULT(0x04),
    PING(0x05),
    PONG(0x06),
    STREAM_CONFIG(0x07),
    REQUEST_KEYFRAME(0x08),
    DEVICE_STATE(0x09),
    DISCONNECT(0x0A),
    VIDEO_FRAME(0x10),
    AUDIO_FRAME(0x11),
    TOUCH_EVENT(0x20),
    MOUSE_EVENT(0x21),
    KEY_EVENT(0x22),
    TEXT_INPUT(0x23),
    SYSTEM_ACTION(0x24),
    CLIPBOARD_SYNC(0x30),
    FILE_LIST_REQ(0x40),
    FILE_LIST_RESP(0x41),
    FILE_TRANSFER_INIT(0x42),
    FILE_TRANSFER_ACK(0x43),
    FILE_TRANSFER_CHUNK(0x44),
    FILE_TRANSFER_DONE(0x45),
    FILE_OP_REQ(0x46),
    FILE_OP_RESP(0x47);

    companion object {
        private val byWire = entries.associateBy { it.wire }
        fun fromWire(v: Int): MessageType = byWire[v]
            ?: throw ProtoException("Unknown MessageType: 0x${v.toString(16)}")
    }
}

data class FrameHeader(
    val version: Int,
    val flags: Int,
    val priority: Priority,
    val msgType: MessageType,
    val seq: Int,
    val payloadLen: Int
)

data class Frame(
    val seq: Int,
    val flags: Int = 0,
    val message: RcMessage
)

data class FileEntry(
    val name: String,
    val isDir: Boolean,
    val size: Long,
    val modifiedMs: Long
)

sealed class RcMessage {
    abstract val msgType: MessageType
    abstract val priority: Priority

    data class Hello(
        val protocolVersion: Int,
        val deviceId: String,
        val deviceName: String,
        val platform: Platform,
        val roleFlags: Int,
        val capabilities: Int,
        val screenWidth: Int,
        val screenHeight: Int,
        val rotation: Int,
        val certFingerprint: String
    ) : RcMessage() {
        override val msgType = MessageType.HELLO
        override val priority = Priority.REALTIME_INPUT
    }

    data class AuthChallenge(
        val nonce: ByteArray,
        val requirePin: Boolean
    ) : RcMessage() {
        override val msgType = MessageType.AUTH_CHALLENGE
        override val priority = Priority.REALTIME_INPUT

        override fun equals(other: Any?): Boolean =
            other is AuthChallenge && nonce.contentEquals(other.nonce) && requirePin == other.requirePin

        override fun hashCode(): Int = 31 * nonce.contentHashCode() + requirePin.hashCode()
    }

    data class AuthResponse(
        val authMode: AuthMode,
        val hmacSha256: ByteArray,
        val clientDeviceId: String,
        val clientName: String
    ) : RcMessage() {
        override val msgType = MessageType.AUTH_RESPONSE
        override val priority = Priority.REALTIME_INPUT

        override fun equals(other: Any?): Boolean =
            other is AuthResponse && authMode == other.authMode &&
                hmacSha256.contentEquals(other.hmacSha256) &&
                clientDeviceId == other.clientDeviceId &&
                clientName == other.clientName

        override fun hashCode(): Int {
            var r = authMode.hashCode()
            r = 31 * r + hmacSha256.contentHashCode()
            r = 31 * r + clientDeviceId.hashCode()
            r = 31 * r + clientName.hashCode()
            return r
        }
    }

    data class AuthResult(
        val accepted: Boolean,
        val reason: String,
        val sessionId: Long,
        val grantedCapabilities: Int,
        val sessionToken: ByteArray
    ) : RcMessage() {
        override val msgType = MessageType.AUTH_RESULT
        override val priority = Priority.REALTIME_INPUT

        override fun equals(other: Any?): Boolean =
            other is AuthResult && accepted == other.accepted && reason == other.reason &&
                sessionId == other.sessionId && grantedCapabilities == other.grantedCapabilities &&
                sessionToken.contentEquals(other.sessionToken)

        override fun hashCode(): Int {
            var r = accepted.hashCode()
            r = 31 * r + reason.hashCode()
            r = 31 * r + sessionId.hashCode()
            r = 31 * r + grantedCapabilities
            r = 31 * r + sessionToken.contentHashCode()
            return r
        }
    }

    data class Ping(val clientTimestampUs: Long) : RcMessage() {
        override val msgType = MessageType.PING
        override val priority = Priority.REALTIME_INPUT
    }

    data class Pong(val clientTimestampUs: Long, val serverTimestampUs: Long) : RcMessage() {
        override val msgType = MessageType.PONG
        override val priority = Priority.REALTIME_INPUT
    }

    data class StreamConfig(
        val codec: VideoCodec,
        val width: Int,
        val height: Int,
        val fps: Int,
        val bitrateKbps: Int,
        val audioEnabled: Boolean,
        val rotationLock: Int
    ) : RcMessage() {
        override val msgType = MessageType.STREAM_CONFIG
        override val priority = Priority.REALTIME_INPUT
    }

    data class RequestKeyframe(val reason: Int) : RcMessage() {
        override val msgType = MessageType.REQUEST_KEYFRAME
        override val priority = Priority.REALTIME_INPUT
    }

    data class DeviceState(
        val width: Int,
        val height: Int,
        val rotation: Int,
        val screenOn: Boolean,
        val batteryPct: Int
    ) : RcMessage() {
        override val msgType = MessageType.DEVICE_STATE
        override val priority = Priority.REALTIME_INPUT
    }

    data class Disconnect(val code: Int, val reason: String) : RcMessage() {
        override val msgType = MessageType.DISCONNECT
        override val priority = Priority.REALTIME_INPUT
    }

    data class VideoFrame(
        val codec: VideoCodec,
        val frameFlags: Int,
        val ptsUs: Long,
        val width: Int,
        val height: Int,
        val rotation: Int,
        val data: ByteArray
    ) : RcMessage() {
        override val msgType = MessageType.VIDEO_FRAME
        override val priority = Priority.VIDEO_STREAM

        val isKeyframe: Boolean get() = (frameFlags and VideoFlags.KEYFRAME) != 0
        val isCodecConfig: Boolean get() = (frameFlags and VideoFlags.CODEC_CONFIG) != 0

        override fun equals(other: Any?): Boolean =
            other is VideoFrame && codec == other.codec && frameFlags == other.frameFlags &&
                ptsUs == other.ptsUs && width == other.width && height == other.height &&
                rotation == other.rotation && data.contentEquals(other.data)

        override fun hashCode(): Int {
            var r = codec.hashCode()
            r = 31 * r + frameFlags
            r = 31 * r + ptsUs.hashCode()
            r = 31 * r + width
            r = 31 * r + height
            r = 31 * r + rotation
            r = 31 * r + data.contentHashCode()
            return r
        }
    }

    data class AudioFrame(
        val codec: AudioCodec,
        val sampleRate: Int,
        val channels: Int,
        val ptsUs: Long,
        val data: ByteArray
    ) : RcMessage() {
        override val msgType = MessageType.AUDIO_FRAME
        override val priority = Priority.REALTIME_AUDIO_CLIPBOARD

        override fun equals(other: Any?): Boolean =
            other is AudioFrame && codec == other.codec && sampleRate == other.sampleRate &&
                channels == other.channels && ptsUs == other.ptsUs && data.contentEquals(other.data)

        override fun hashCode(): Int {
            var r = codec.hashCode()
            r = 31 * r + sampleRate
            r = 31 * r + channels
            r = 31 * r + ptsUs.hashCode()
            r = 31 * r + data.contentHashCode()
            return r
        }
    }

    data class TouchEvent(
        val action: TouchAction,
        val pointerId: Int,
        val xNorm: Float,
        val yNorm: Float,
        val pressure: Float,
        val screenW: Int,
        val screenH: Int
    ) : RcMessage() {
        override val msgType = MessageType.TOUCH_EVENT
        override val priority = Priority.REALTIME_INPUT
    }

    data class MouseEvent(
        val action: MouseAction,
        val button: MouseButton,
        val x: Float,
        val y: Float,
        val deltaX: Int,
        val deltaY: Int
    ) : RcMessage() {
        override val msgType = MessageType.MOUSE_EVENT
        override val priority = Priority.REALTIME_INPUT
    }

    data class KeyEvent(
        val action: KeyAction,
        val keyCode: Int,
        val modifiers: Int,
        val repeat: Boolean
    ) : RcMessage() {
        override val msgType = MessageType.KEY_EVENT
        override val priority = Priority.REALTIME_INPUT
    }

    data class TextInput(val text: String) : RcMessage() {
        override val msgType = MessageType.TEXT_INPUT
        override val priority = Priority.REALTIME_INPUT
    }

    data class SystemAction(val action: SystemActionType) : RcMessage() {
        override val msgType = MessageType.SYSTEM_ACTION
        override val priority = Priority.REALTIME_INPUT
    }

    data class ClipboardSync(
        val originId: String,
        val contentHash: ByteArray,
        val text: String
    ) : RcMessage() {
        override val msgType = MessageType.CLIPBOARD_SYNC
        override val priority = Priority.REALTIME_AUDIO_CLIPBOARD

        companion object {
            fun fromText(originId: String, text: String): ClipboardSync {
                val hash = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
                return ClipboardSync(originId, hash, text)
            }
        }

        override fun equals(other: Any?): Boolean =
            other is ClipboardSync && originId == other.originId &&
                contentHash.contentEquals(other.contentHash) && text == other.text

        override fun hashCode(): Int {
            var r = originId.hashCode()
            r = 31 * r + contentHash.contentHashCode()
            r = 31 * r + text.hashCode()
            return r
        }
    }

    data class FileListReq(val reqId: Int, val path: String) : RcMessage() {
        override val msgType = MessageType.FILE_LIST_REQ
        override val priority = Priority.BULK_FILE
    }

    data class FileListResp(
        val reqId: Int,
        val ok: Boolean,
        val error: String,
        val entries: List<FileEntry>
    ) : RcMessage() {
        override val msgType = MessageType.FILE_LIST_RESP
        override val priority = Priority.BULK_FILE
    }

    data class FileTransferInit(
        val transferId: Long,
        val direction: FileDirection,
        val remotePath: String,
        val totalSize: Long,
        val offset: Long,
        val sha256: ByteArray
    ) : RcMessage() {
        override val msgType = MessageType.FILE_TRANSFER_INIT
        override val priority = Priority.BULK_FILE

        override fun equals(other: Any?): Boolean =
            other is FileTransferInit && transferId == other.transferId &&
                direction == other.direction && remotePath == other.remotePath &&
                totalSize == other.totalSize && offset == other.offset &&
                sha256.contentEquals(other.sha256)

        override fun hashCode(): Int {
            var r = transferId.hashCode()
            r = 31 * r + direction.hashCode()
            r = 31 * r + remotePath.hashCode()
            r = 31 * r + totalSize.hashCode()
            r = 31 * r + offset.hashCode()
            r = 31 * r + sha256.contentHashCode()
            return r
        }
    }

    data class FileTransferAck(
        val transferId: Long,
        val accepted: Boolean,
        val resumeOffset: Long,
        val error: String
    ) : RcMessage() {
        override val msgType = MessageType.FILE_TRANSFER_ACK
        override val priority = Priority.BULK_FILE
    }

    data class FileTransferChunk(
        val transferId: Long,
        val offset: Long,
        val isLast: Boolean,
        val data: ByteArray
    ) : RcMessage() {
        override val msgType = MessageType.FILE_TRANSFER_CHUNK
        override val priority = Priority.BULK_FILE

        override fun equals(other: Any?): Boolean =
            other is FileTransferChunk && transferId == other.transferId &&
                offset == other.offset && isLast == other.isLast && data.contentEquals(other.data)

        override fun hashCode(): Int {
            var r = transferId.hashCode()
            r = 31 * r + offset.hashCode()
            r = 31 * r + isLast.hashCode()
            r = 31 * r + data.contentHashCode()
            return r
        }
    }

    data class FileTransferDone(
        val transferId: Long,
        val ok: Boolean,
        val sha256: ByteArray,
        val error: String
    ) : RcMessage() {
        override val msgType = MessageType.FILE_TRANSFER_DONE
        override val priority = Priority.BULK_FILE

        override fun equals(other: Any?): Boolean =
            other is FileTransferDone && transferId == other.transferId &&
                ok == other.ok && sha256.contentEquals(other.sha256) && error == other.error

        override fun hashCode(): Int {
            var r = transferId.hashCode()
            r = 31 * r + ok.hashCode()
            r = 31 * r + sha256.contentHashCode()
            r = 31 * r + error.hashCode()
            return r
        }
    }

    data class FileOpReq(
        val reqId: Int,
        val op: FileOpType,
        val path: String
    ) : RcMessage() {
        override val msgType = MessageType.FILE_OP_REQ
        override val priority = Priority.BULK_FILE
    }

    data class FileOpResp(
        val reqId: Int,
        val ok: Boolean,
        val error: String
    ) : RcMessage() {
        override val msgType = MessageType.FILE_OP_RESP
        override val priority = Priority.BULK_FILE
    }
}

/**
 * UDP LAN Discovery Beacon ("RCD1" + UTF-8 JSON).
 */
data class DiscoveryBeacon(
    val deviceId: String,
    val deviceName: String,
    val platform: String,
    val roleFlags: Int,
    val tcpPort: Int,
    val capabilities: Int,
    val certFingerprint: String
) {
    fun encode(): ByteArray {
        val json = buildString {
            append('{')
            append("\"device_id\":\"").append(escapeJson(deviceId)).append("\",")
            append("\"device_name\":\"").append(escapeJson(deviceName)).append("\",")
            append("\"platform\":\"").append(escapeJson(platform)).append("\",")
            append("\"role_flags\":").append(roleFlags and 0xFF).append(',')
            append("\"tcp_port\":").append(tcpPort and 0xFFFF).append(',')
            append("\"capabilities\":").append(capabilities.toLong() and 0xFFFFFFFFL).append(',')
            append("\"cert_fingerprint\":\"").append(escapeJson(certFingerprint)).append('"')
            append('}')
        }
        val jsonBytes = json.toByteArray(Charsets.UTF_8)
        val out = ByteArray(RcProtoConstants.DISCOVERY_MAGIC.size + jsonBytes.size)
        System.arraycopy(RcProtoConstants.DISCOVERY_MAGIC, 0, out, 0, 4)
        System.arraycopy(jsonBytes, 0, out, 4, jsonBytes.size)
        return out
    }

    companion object {
        fun decode(data: ByteArray): DiscoveryBeacon {
            if (data.size < 4 ||
                data[0] != RcProtoConstants.DISCOVERY_MAGIC[0] ||
                data[1] != RcProtoConstants.DISCOVERY_MAGIC[1] ||
                data[2] != RcProtoConstants.DISCOVERY_MAGIC[2] ||
                data[3] != RcProtoConstants.DISCOVERY_MAGIC[3]
            ) {
                throw ProtoException("Invalid discovery beacon magic")
            }
            val json = String(data, 4, data.size - 4, Charsets.UTF_8)
            val map = SimpleJson.parseFlatObject(json)
            return DiscoveryBeacon(
                deviceId = map["device_id"] as? String
                    ?: throw ProtoException("Missing device_id"),
                deviceName = map["device_name"] as? String
                    ?: throw ProtoException("Missing device_name"),
                platform = map["platform"] as? String
                    ?: throw ProtoException("Missing platform"),
                roleFlags = (map["role_flags"] as? Number)?.toInt()
                    ?: throw ProtoException("Missing role_flags"),
                tcpPort = (map["tcp_port"] as? Number)?.toInt()
                    ?: throw ProtoException("Missing tcp_port"),
                capabilities = (map["capabilities"] as? Number)?.toLong()?.toInt()
                    ?: throw ProtoException("Missing capabilities"),
                certFingerprint = map["cert_fingerprint"] as? String
                    ?: throw ProtoException("Missing cert_fingerprint")
            )
        }

        internal fun escapeJson(s: String): String = buildString(s.length) {
            for (ch in s) {
                when (ch) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\b' -> append("\\b")
                    '\u000C' -> append("\\f")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> {
                        if (ch.code < 0x20) {
                            append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                        } else {
                            append(ch)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Minimal zero-dependency flat JSON object parser so JVM unit tests work without Android stubs.
 */
object SimpleJson {
    fun parseFlatObject(json: String): Map<String, Any> {
        val result = LinkedHashMap<String, Any>()
        var i = 0
        val n = json.length
        fun skipWs() {
            while (i < n && json[i].isWhitespace()) i++
        }
        fun parseString(): String {
            if (i >= n || json[i] != '"') throw ProtoException("Expected '\"' at $i")
            i++
            val sb = StringBuilder()
            while (i < n) {
                val c = json[i++]
                if (c == '"') return sb.toString()
                if (c == '\\') {
                    if (i >= n) throw ProtoException("Unterminated escape")
                    when (val esc = json[i++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (i + 4 > n) throw ProtoException("Invalid unicode escape")
                            val hex = json.substring(i, i + 4)
                            i += 4
                            sb.append(hex.toInt(16).toChar())
                        }
                        else -> throw ProtoException("Unknown escape \\$esc")
                    }
                } else {
                    sb.append(c)
                }
            }
            throw ProtoException("Unterminated JSON string")
        }
        skipWs()
        if (i >= n || json[i] != '{') throw ProtoException("Expected '{'")
        i++
        skipWs()
        if (i < n && json[i] == '}') return result
        while (i < n) {
            skipWs()
            val key = parseString()
            skipWs()
            if (i >= n || json[i] != ':') throw ProtoException("Expected ':'")
            i++
            skipWs()
            if (i >= n) throw ProtoException("Unexpected EOF")
            val value: Any = when (json[i]) {
                '"' -> parseString()
                't' -> {
                    if (!json.startsWith("true", i)) throw ProtoException("Invalid literal")
                    i += 4
                    true
                }
                'f' -> {
                    if (!json.startsWith("false", i)) throw ProtoException("Invalid literal")
                    i += 5
                    false
                }
                else -> {
                    val start = i
                    while (i < n && (json[i].isDigit() || json[i] == '-')) i++
                    val numStr = json.substring(start, i)
                    numStr.toLongOrNull() ?: throw ProtoException("Invalid number: $numStr")
                }
            }
            result[key] = value
            skipWs()
            if (i < n && json[i] == ',') {
                i++
                continue
            }
            if (i < n && json[i] == '}') {
                return result
            }
            throw ProtoException("Expected ',' or '}' at $i")
        }
        throw ProtoException("Unterminated JSON object")
    }
}

object RcProto {
    private class WireWriter(initialCapacity: Int = 128) {
        private val out = ByteArrayOutputStream(initialCapacity)

        fun u8(v: Int) {
            out.write(v and 0xFF)
        }

        fun bool(v: Boolean) {
            out.write(if (v) 1 else 0)
        }

        fun u16(v: Int) {
            out.write((v ushr 8) and 0xFF)
            out.write(v and 0xFF)
        }

        fun u32(v: Int) {
            out.write((v ushr 24) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write(v and 0xFF)
        }

        fun i32(v: Int) = u32(v)

        fun u64(v: Long) {
            out.write(((v ushr 56) and 0xFF).toInt())
            out.write(((v ushr 48) and 0xFF).toInt())
            out.write(((v ushr 40) and 0xFF).toInt())
            out.write(((v ushr 32) and 0xFF).toInt())
            out.write(((v ushr 24) and 0xFF).toInt())
            out.write(((v ushr 16) and 0xFF).toInt())
            out.write(((v ushr 8) and 0xFF).toInt())
            out.write((v and 0xFF).toInt())
        }

        fun f32(v: Float) = u32(v.toRawBits())

        fun fixed32(arr: ByteArray) {
            if (arr.size != 32) {
                throw ProtoException("Expected 32-byte array, got ${arr.size}")
            }
            out.write(arr)
        }

        fun bytes(data: ByteArray) {
            if (data.size > RcProtoConstants.MAX_PAYLOAD_LEN) {
                throw ProtoException("Payload too large: ${data.size}")
            }
            u32(data.size)
            out.write(data)
        }

        fun str(s: String) {
            bytes(s.toByteArray(Charsets.UTF_8))
        }

        fun toByteArray(): ByteArray = out.toByteArray()
    }

    private class WireReader(private val buf: ByteArray, private val offset: Int, private val length: Int) {
        private var pos: Int = offset
        private val end: Int = offset + length

        val remaining: Int get() = end - pos

        private fun require(n: Int) {
            if (n < 0 || remaining < n) {
                throw ProtoException("Unexpected EOF: needed $n, remaining $remaining")
            }
        }

        fun u8(): Int {
            require(1)
            return buf[pos++].toInt() and 0xFF
        }

        fun bool(): Boolean = when (val b = u8()) {
            0 -> false
            1 -> true
            else -> throw ProtoException("Invalid bool byte: $b")
        }

        fun u16(): Int {
            require(2)
            val v = ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
            pos += 2
            return v
        }

        fun u32(): Int {
            require(4)
            val v = ((buf[pos].toInt() and 0xFF) shl 24) or
                ((buf[pos + 1].toInt() and 0xFF) shl 16) or
                ((buf[pos + 2].toInt() and 0xFF) shl 8) or
                (buf[pos + 3].toInt() and 0xFF)
            pos += 4
            return v
        }

        fun i32(): Int = u32()

        fun u64(): Long {
            require(8)
            var v = 0L
            for (i in 0 until 8) {
                v = (v shl 8) or (buf[pos + i].toLong() and 0xFFL)
            }
            pos += 8
            return v
        }

        fun f32(): Float = Float.fromBits(u32())

        fun fixed32(): ByteArray {
            require(32)
            val out = buf.copyOfRange(pos, pos + 32)
            pos += 32
            return out
        }

        fun bytes(): ByteArray {
            val lenU = u32().toLong() and 0xFFFFFFFFL
            if (lenU > RcProtoConstants.MAX_PAYLOAD_LEN.toLong()) {
                throw ProtoException("Byte blob exceeds MAX_PAYLOAD_LEN: $lenU")
            }
            val len = lenU.toInt()
            require(len)
            val out = buf.copyOfRange(pos, pos + len)
            pos += len
            return out
        }

        fun str(): String {
            val lenU = u32().toLong() and 0xFFFFFFFFL
            if (lenU > RcProtoConstants.MAX_PAYLOAD_LEN.toLong()) {
                throw ProtoException("String exceeds MAX_PAYLOAD_LEN: $lenU")
            }
            val len = lenU.toInt()
            require(len)
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            return try {
                val decoded = decoder.decode(ByteBuffer.wrap(buf, pos, len)).toString()
                pos += len
                decoded
            } catch (e: CharacterCodingException) {
                throw ProtoException("Invalid UTF-8 string", e)
            }
        }

        fun finish() {
            if (remaining != 0) {
                throw ProtoException("Trailing bytes in payload: $remaining")
            }
        }
    }

    private fun validateFinite(v: Float, field: String): Float {
        if (!v.isFinite()) throw ProtoException("Non-finite coordinate in $field")
        return v
    }

    private fun validateNorm(v: Float, field: String): Float {
        if (!v.isFinite()) throw ProtoException("Non-finite coordinate in $field")
        return v.coerceIn(0.0f, 1.0f)
    }

    fun decodeHeader(headerBytes: ByteArray, offset: Int = 0): FrameHeader {
        if (headerBytes.size - offset < RcProtoConstants.FRAME_HEADER_LEN) {
            throw ProtoException("Header too short")
        }
        if (headerBytes[offset] != RcProtoConstants.FRAME_MAGIC[0] ||
            headerBytes[offset + 1] != RcProtoConstants.FRAME_MAGIC[1]
        ) {
            throw ProtoException("Invalid magic bytes")
        }
        val version = headerBytes[offset + 2].toInt() and 0xFF
        if (version != RcProtoConstants.PROTOCOL_VERSION) {
            throw ProtoException("Unsupported protocol version: $version")
        }
        val flags = headerBytes[offset + 3].toInt() and 0xFF
        val priority = Priority.fromWire(headerBytes[offset + 4].toInt() and 0xFF)
        val msgType = MessageType.fromWire(headerBytes[offset + 5].toInt() and 0xFF)
        val bb = ByteBuffer.wrap(headerBytes, offset + 6, 8).order(ByteOrder.BIG_ENDIAN)
        val seq = bb.int
        val payloadLenU = bb.int.toLong() and 0xFFFFFFFFL
        if (payloadLenU > RcProtoConstants.MAX_PAYLOAD_LEN.toLong()) {
            throw ProtoException("Payload too large: $payloadLenU")
        }
        return FrameHeader(
            version = version,
            flags = flags,
            priority = priority,
            msgType = msgType,
            seq = seq,
            payloadLen = payloadLenU.toInt()
        )
    }

    fun encodeFrame(frame: Frame): ByteArray {
        val payload = encodePayload(frame.message)
        if (payload.size > RcProtoConstants.MAX_PAYLOAD_LEN) {
            throw ProtoException("Payload too large: ${payload.size}")
        }
        val out = ByteArray(RcProtoConstants.FRAME_HEADER_LEN + payload.size)
        out[0] = RcProtoConstants.FRAME_MAGIC[0]
        out[1] = RcProtoConstants.FRAME_MAGIC[1]
        out[2] = RcProtoConstants.PROTOCOL_VERSION.toByte()
        out[3] = (frame.flags and 0xFF).toByte()
        out[4] = (frame.message.priority.wire and 0xFF).toByte()
        out[5] = (frame.message.msgType.wire and 0xFF).toByte()
        val bb = ByteBuffer.wrap(out, 6, 8).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(frame.seq)
        bb.putInt(payload.size)
        System.arraycopy(payload, 0, out, RcProtoConstants.FRAME_HEADER_LEN, payload.size)
        return out
    }

    fun decodeFrame(wire: ByteArray): Frame {
        if (wire.size < RcProtoConstants.FRAME_HEADER_LEN) {
            throw ProtoException("Frame shorter than header: ${wire.size}")
        }
        val header = decodeHeader(wire, 0)
        val expectedTotal = RcProtoConstants.FRAME_HEADER_LEN + header.payloadLen
        if (wire.size < expectedTotal) {
            throw ProtoException("Truncated frame: expected $expectedTotal, got ${wire.size}")
        }
        if (wire.size > expectedTotal) {
            throw ProtoException("Trailing bytes after frame: ${wire.size - expectedTotal}")
        }
        val msg = decodePayload(header.msgType, wire, RcProtoConstants.FRAME_HEADER_LEN, header.payloadLen)
        return Frame(seq = header.seq, flags = header.flags, message = msg)
    }

    fun encodePayload(msg: RcMessage): ByteArray {
        val w = WireWriter()
        when (msg) {
            is RcMessage.Hello -> {
                w.u8(msg.protocolVersion)
                w.str(msg.deviceId)
                w.str(msg.deviceName)
                w.u8(msg.platform.wire)
                w.u8(msg.roleFlags)
                w.u32(msg.capabilities)
                w.u32(msg.screenWidth)
                w.u32(msg.screenHeight)
                w.u16(msg.rotation)
                w.str(msg.certFingerprint)
            }
            is RcMessage.AuthChallenge -> {
                w.fixed32(msg.nonce)
                w.bool(msg.requirePin)
            }
            is RcMessage.AuthResponse -> {
                w.u8(msg.authMode.wire)
                w.fixed32(msg.hmacSha256)
                w.str(msg.clientDeviceId)
                w.str(msg.clientName)
            }
            is RcMessage.AuthResult -> {
                w.bool(msg.accepted)
                w.str(msg.reason)
                w.u64(msg.sessionId)
                w.u32(msg.grantedCapabilities)
                w.fixed32(msg.sessionToken)
            }
            is RcMessage.Ping -> {
                w.u64(msg.clientTimestampUs)
            }
            is RcMessage.Pong -> {
                w.u64(msg.clientTimestampUs)
                w.u64(msg.serverTimestampUs)
            }
            is RcMessage.StreamConfig -> {
                w.u8(msg.codec.wire)
                w.u32(msg.width)
                w.u32(msg.height)
                w.u16(msg.fps)
                w.u32(msg.bitrateKbps)
                w.bool(msg.audioEnabled)
                w.u8(msg.rotationLock)
            }
            is RcMessage.RequestKeyframe -> {
                w.u8(msg.reason)
            }
            is RcMessage.DeviceState -> {
                w.u32(msg.width)
                w.u32(msg.height)
                w.u16(msg.rotation)
                w.bool(msg.screenOn)
                w.u8(msg.batteryPct)
            }
            is RcMessage.Disconnect -> {
                w.u16(msg.code)
                w.str(msg.reason)
            }
            is RcMessage.VideoFrame -> {
                w.u8(msg.codec.wire)
                w.u8(msg.frameFlags)
                w.u64(msg.ptsUs)
                w.u32(msg.width)
                w.u32(msg.height)
                w.u16(msg.rotation)
                w.bytes(msg.data)
            }
            is RcMessage.AudioFrame -> {
                w.u8(msg.codec.wire)
                w.u32(msg.sampleRate)
                w.u8(msg.channels)
                w.u64(msg.ptsUs)
                w.bytes(msg.data)
            }
            is RcMessage.TouchEvent -> {
                val x = validateNorm(msg.xNorm, "TouchEvent.xNorm")
                val y = validateNorm(msg.yNorm, "TouchEvent.yNorm")
                val p = validateNorm(msg.pressure, "TouchEvent.pressure")
                w.u8(msg.action.wire)
                w.u32(msg.pointerId)
                w.f32(x)
                w.f32(y)
                w.f32(p)
                w.u32(msg.screenW)
                w.u32(msg.screenH)
            }
            is RcMessage.MouseEvent -> {
                val x = validateFinite(msg.x, "MouseEvent.x")
                val y = validateFinite(msg.y, "MouseEvent.y")
                w.u8(msg.action.wire)
                w.u8(msg.button.wire)
                w.f32(x)
                w.f32(y)
                w.i32(msg.deltaX)
                w.i32(msg.deltaY)
            }
            is RcMessage.KeyEvent -> {
                w.u8(msg.action.wire)
                w.u32(msg.keyCode)
                w.u16(msg.modifiers)
                w.bool(msg.repeat)
            }
            is RcMessage.TextInput -> {
                w.str(msg.text)
            }
            is RcMessage.SystemAction -> {
                w.u8(msg.action.wire)
            }
            is RcMessage.ClipboardSync -> {
                w.str(msg.originId)
                w.fixed32(msg.contentHash)
                w.str(msg.text)
            }
            is RcMessage.FileListReq -> {
                w.u32(msg.reqId)
                w.str(msg.path)
            }
            is RcMessage.FileListResp -> {
                w.u32(msg.reqId)
                w.bool(msg.ok)
                w.str(msg.error)
                w.u32(msg.entries.size)
                for (entry in msg.entries) {
                    w.str(entry.name)
                    w.bool(entry.isDir)
                    w.u64(entry.size)
                    w.u64(entry.modifiedMs)
                }
            }
            is RcMessage.FileTransferInit -> {
                w.u64(msg.transferId)
                w.u8(msg.direction.wire)
                w.str(msg.remotePath)
                w.u64(msg.totalSize)
                w.u64(msg.offset)
                w.fixed32(msg.sha256)
            }
            is RcMessage.FileTransferAck -> {
                w.u64(msg.transferId)
                w.bool(msg.accepted)
                w.u64(msg.resumeOffset)
                w.str(msg.error)
            }
            is RcMessage.FileTransferChunk -> {
                w.u64(msg.transferId)
                w.u64(msg.offset)
                w.bool(msg.isLast)
                w.bytes(msg.data)
            }
            is RcMessage.FileTransferDone -> {
                w.u64(msg.transferId)
                w.bool(msg.ok)
                w.fixed32(msg.sha256)
                w.str(msg.error)
            }
            is RcMessage.FileOpReq -> {
                w.u32(msg.reqId)
                w.u8(msg.op.wire)
                w.str(msg.path)
            }
            is RcMessage.FileOpResp -> {
                w.u32(msg.reqId)
                w.bool(msg.ok)
                w.str(msg.error)
            }
        }
        return w.toByteArray()
    }

    fun decodePayload(
        msgType: MessageType,
        buf: ByteArray,
        offset: Int = 0,
        length: Int = buf.size - offset
    ): RcMessage {
        val r = WireReader(buf, offset, length)
        val msg: RcMessage = when (msgType) {
            MessageType.HELLO -> RcMessage.Hello(
                protocolVersion = r.u8(),
                deviceId = r.str(),
                deviceName = r.str(),
                platform = Platform.fromWire(r.u8()),
                roleFlags = r.u8(),
                capabilities = r.u32(),
                screenWidth = r.u32(),
                screenHeight = r.u32(),
                rotation = r.u16(),
                certFingerprint = r.str()
            )
            MessageType.AUTH_CHALLENGE -> RcMessage.AuthChallenge(
                nonce = r.fixed32(),
                requirePin = r.bool()
            )
            MessageType.AUTH_RESPONSE -> RcMessage.AuthResponse(
                authMode = AuthMode.fromWire(r.u8()),
                hmacSha256 = r.fixed32(),
                clientDeviceId = r.str(),
                clientName = r.str()
            )
            MessageType.AUTH_RESULT -> RcMessage.AuthResult(
                accepted = r.bool(),
                reason = r.str(),
                sessionId = r.u64(),
                grantedCapabilities = r.u32(),
                sessionToken = r.fixed32()
            )
            MessageType.PING -> RcMessage.Ping(
                clientTimestampUs = r.u64()
            )
            MessageType.PONG -> RcMessage.Pong(
                clientTimestampUs = r.u64(),
                serverTimestampUs = r.u64()
            )
            MessageType.STREAM_CONFIG -> RcMessage.StreamConfig(
                codec = VideoCodec.fromWire(r.u8()),
                width = r.u32(),
                height = r.u32(),
                fps = r.u16(),
                bitrateKbps = r.u32(),
                audioEnabled = r.bool(),
                rotationLock = r.u8()
            )
            MessageType.REQUEST_KEYFRAME -> RcMessage.RequestKeyframe(
                reason = r.u8()
            )
            MessageType.DEVICE_STATE -> RcMessage.DeviceState(
                width = r.u32(),
                height = r.u32(),
                rotation = r.u16(),
                screenOn = r.bool(),
                batteryPct = r.u8()
            )
            MessageType.DISCONNECT -> RcMessage.Disconnect(
                code = r.u16(),
                reason = r.str()
            )
            MessageType.VIDEO_FRAME -> RcMessage.VideoFrame(
                codec = VideoCodec.fromWire(r.u8()),
                frameFlags = r.u8(),
                ptsUs = r.u64(),
                width = r.u32(),
                height = r.u32(),
                rotation = r.u16(),
                data = r.bytes()
            )
            MessageType.AUDIO_FRAME -> RcMessage.AudioFrame(
                codec = AudioCodec.fromWire(r.u8()),
                sampleRate = r.u32(),
                channels = r.u8(),
                ptsUs = r.u64(),
                data = r.bytes()
            )
            MessageType.TOUCH_EVENT -> {
                val action = TouchAction.fromWire(r.u8())
                val pointerId = r.u32()
                val x = validateNorm(r.f32(), "TouchEvent.xNorm")
                val y = validateNorm(r.f32(), "TouchEvent.yNorm")
                val p = validateNorm(r.f32(), "TouchEvent.pressure")
                val sw = r.u32()
                val sh = r.u32()
                RcMessage.TouchEvent(action, pointerId, x, y, p, sw, sh)
            }
            MessageType.MOUSE_EVENT -> {
                val action = MouseAction.fromWire(r.u8())
                val button = MouseButton.fromWire(r.u8())
                val x = validateFinite(r.f32(), "MouseEvent.x")
                val y = validateFinite(r.f32(), "MouseEvent.y")
                val dx = r.i32()
                val dy = r.i32()
                RcMessage.MouseEvent(action, button, x, y, dx, dy)
            }
            MessageType.KEY_EVENT -> RcMessage.KeyEvent(
                action = KeyAction.fromWire(r.u8()),
                keyCode = r.u32(),
                modifiers = r.u16(),
                repeat = r.bool()
            )
            MessageType.TEXT_INPUT -> RcMessage.TextInput(
                text = r.str()
            )
            MessageType.SYSTEM_ACTION -> RcMessage.SystemAction(
                action = SystemActionType.fromWire(r.u8())
            )
            MessageType.CLIPBOARD_SYNC -> RcMessage.ClipboardSync(
                originId = r.str(),
                contentHash = r.fixed32(),
                text = r.str()
            )
            MessageType.FILE_LIST_REQ -> RcMessage.FileListReq(
                reqId = r.u32(),
                path = r.str()
            )
            MessageType.FILE_LIST_RESP -> {
                val reqId = r.u32()
                val ok = r.bool()
                val error = r.str()
                val countU = r.u32().toLong() and 0xFFFFFFFFL
                if (countU > (r.remaining / 21).toLong()) {
                    throw ProtoException("FileListResp count exceeds remaining bytes: $countU")
                }
                val count = countU.toInt()
                val entries = ArrayList<FileEntry>(count)
                for (i in 0 until count) {
                    entries.add(
                        FileEntry(
                            name = r.str(),
                            isDir = r.bool(),
                            size = r.u64(),
                            modifiedMs = r.u64()
                        )
                    )
                }
                RcMessage.FileListResp(reqId, ok, error, entries)
            }
            MessageType.FILE_TRANSFER_INIT -> RcMessage.FileTransferInit(
                transferId = r.u64(),
                direction = FileDirection.fromWire(r.u8()),
                remotePath = r.str(),
                totalSize = r.u64(),
                offset = r.u64(),
                sha256 = r.fixed32()
            )
            MessageType.FILE_TRANSFER_ACK -> RcMessage.FileTransferAck(
                transferId = r.u64(),
                accepted = r.bool(),
                resumeOffset = r.u64(),
                error = r.str()
            )
            MessageType.FILE_TRANSFER_CHUNK -> RcMessage.FileTransferChunk(
                transferId = r.u64(),
                offset = r.u64(),
                isLast = r.bool(),
                data = r.bytes()
            )
            MessageType.FILE_TRANSFER_DONE -> RcMessage.FileTransferDone(
                transferId = r.u64(),
                ok = r.bool(),
                sha256 = r.fixed32(),
                error = r.str()
            )
            MessageType.FILE_OP_REQ -> RcMessage.FileOpReq(
                reqId = r.u32(),
                op = FileOpType.fromWire(r.u8()),
                path = r.str()
            )
            MessageType.FILE_OP_RESP -> RcMessage.FileOpResp(
                reqId = r.u32(),
                ok = r.bool(),
                error = r.str()
            )
        }
        r.finish()
        return msg
    }
}
