package com.lanremote.agent;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure-Java implementation of the rc-proto v1 wire protocol (docs/protocol.md).
 * Uses only standard Java library classes so it can be unit-tested directly on desktop JVM
 * against protocol/golden/*.bin as well as packaged into android-agent.dex.
 */
public final class RcProto {
    public static final byte MAGIC_0 = 'R';
    public static final byte MAGIC_1 = 'C';
    public static final int PROTOCOL_VERSION = 1;
    public static final int FRAME_HEADER_LEN = 14;
    public static final int MAX_PAYLOAD_LEN = 16 * 1024 * 1024; // 16 MiB
    public static final int FILE_CHUNK_SIZE = 64 * 1024; // 64 KiB

    // Priority levels
    public static final int PRIORITY_REALTIME_INPUT = 0;
    public static final int PRIORITY_REALTIME_AUDIO_CLIPBOARD = 1;
    public static final int PRIORITY_VIDEO_STREAM = 2;
    public static final int PRIORITY_BULK_FILE = 3;

    // Platform
    public static final int PLATFORM_UNKNOWN = 0;
    public static final int PLATFORM_WINDOWS = 1;
    public static final int PLATFORM_ANDROID = 2;
    public static final int PLATFORM_LINUX = 3;
    public static final int PLATFORM_MACOS = 4;

    // RoleFlags
    public static final int ROLE_HOST = 1 << 0;
    public static final int ROLE_CONTROLLER = 1 << 1;
    public static final int ROLE_PRIVILEGED_AGENT = 1 << 2;

    // Capabilities
    public static final int CAP_VIDEO_H264 = 1 << 0;
    public static final int CAP_VIDEO_H265 = 1 << 1;
    public static final int CAP_AUDIO_PCM = 1 << 2;
    public static final int CAP_AUDIO_OPUS = 1 << 3;
    public static final int CAP_INPUT_TOUCH = 1 << 4;
    public static final int CAP_INPUT_MOUSE = 1 << 5;
    public static final int CAP_INPUT_KEY = 1 << 6;
    public static final int CAP_INPUT_TEXT = 1 << 7;
    public static final int CAP_SCREEN_OFF = 1 << 8;
    public static final int CAP_FILE_TRANSFER = 1 << 9;
    public static final int CAP_CLIPBOARD = 1 << 10;
    public static final int CAP_APK_INSTALL = 1 << 11;

    public static final int CAP_ALL_ANDROID_AGENT_HOST =
            CAP_VIDEO_H264
                    | CAP_VIDEO_H265
                    | CAP_AUDIO_PCM
                    | CAP_INPUT_TOUCH
                    | CAP_INPUT_MOUSE
                    | CAP_INPUT_KEY
                    | CAP_INPUT_TEXT
                    | CAP_SCREEN_OFF
                    | CAP_FILE_TRANSFER
                    | CAP_CLIPBOARD
                    | CAP_APK_INSTALL;

    // VideoFlags
    public static final int VIDEO_FLAG_KEYFRAME = 1 << 0;
    public static final int VIDEO_FLAG_CODEC_CONFIG = 1 << 1;

    // AuthMode
    public static final int AUTH_MODE_PIN = 0;
    public static final int AUTH_MODE_SESSION_TOKEN = 1;
    public static final int AUTH_MODE_ADB_TOKEN = 2;

    // VideoCodec
    public static final int VIDEO_CODEC_H264 = 0;
    public static final int VIDEO_CODEC_H265 = 1;

    // AudioCodec
    public static final int AUDIO_CODEC_PCM_S16LE = 0;
    public static final int AUDIO_CODEC_OPUS = 1;
    public static final int AUDIO_CODEC_AAC_RAW = 2;

    // TouchAction
    public static final int TOUCH_ACTION_DOWN = 0;
    public static final int TOUCH_ACTION_MOVE = 1;
    public static final int TOUCH_ACTION_UP = 2;
    public static final int TOUCH_ACTION_CANCEL = 3;

    // MouseAction
    public static final int MOUSE_ACTION_MOVE_ABS = 0;
    public static final int MOUSE_ACTION_MOVE_REL = 1;
    public static final int MOUSE_ACTION_BUTTON_DOWN = 2;
    public static final int MOUSE_ACTION_BUTTON_UP = 3;
    public static final int MOUSE_ACTION_WHEEL = 4;

    // MouseButton
    public static final int MOUSE_BUTTON_NONE = 0;
    public static final int MOUSE_BUTTON_LEFT = 1;
    public static final int MOUSE_BUTTON_RIGHT = 2;
    public static final int MOUSE_BUTTON_MIDDLE = 3;
    public static final int MOUSE_BUTTON_BACK = 4;
    public static final int MOUSE_BUTTON_FORWARD = 5;

    // KeyAction
    public static final int KEY_ACTION_DOWN = 0;
    public static final int KEY_ACTION_UP = 1;

    // KeyModifiers
    public static final int MOD_SHIFT = 1 << 0;
    public static final int MOD_CTRL = 1 << 1;
    public static final int MOD_ALT = 1 << 2;
    public static final int MOD_META = 1 << 3;

    // SystemActionType
    public static final int SYS_ACTION_HOME = 0;
    public static final int SYS_ACTION_BACK = 1;
    public static final int SYS_ACTION_RECENTS = 2;
    public static final int SYS_ACTION_POWER = 3;
    public static final int SYS_ACTION_VOLUME_UP = 4;
    public static final int SYS_ACTION_VOLUME_DOWN = 5;
    public static final int SYS_ACTION_NOTIFICATIONS = 6;
    public static final int SYS_ACTION_SCREEN_OFF = 7;
    public static final int SYS_ACTION_SCREEN_ON = 8;
    public static final int SYS_ACTION_ROTATE = 9;
    public static final int SYS_ACTION_WIN_TASK_VIEW = 10;
    public static final int SYS_ACTION_WIN_SHOW_DESKTOP = 11;
    public static final int SYS_ACTION_WIN_LOCK = 12;
    public static final int SYS_ACTION_WAKE = 13;

    // FileDirection
    public static final int FILE_DIR_UPLOAD = 0;
    public static final int FILE_DIR_DOWNLOAD = 1;
    public static final int FILE_DIR_APK_INSTALL = 2;

    // FileOpType
    public static final int FILE_OP_MKDIR = 0;
    public static final int FILE_OP_DELETE = 1;
    public static final int FILE_OP_INSTALL_APK = 2;

    // MessageType (26 total)
    public static final int MSG_HELLO = 0x01;
    public static final int MSG_AUTH_CHALLENGE = 0x02;
    public static final int MSG_AUTH_RESPONSE = 0x03;
    public static final int MSG_AUTH_RESULT = 0x04;
    public static final int MSG_PING = 0x05;
    public static final int MSG_PONG = 0x06;
    public static final int MSG_STREAM_CONFIG = 0x07;
    public static final int MSG_REQUEST_KEYFRAME = 0x08;
    public static final int MSG_DEVICE_STATE = 0x09;
    public static final int MSG_DISCONNECT = 0x0A;
    public static final int MSG_VIDEO_FRAME = 0x10;
    public static final int MSG_AUDIO_FRAME = 0x11;
    public static final int MSG_TOUCH_EVENT = 0x20;
    public static final int MSG_MOUSE_EVENT = 0x21;
    public static final int MSG_KEY_EVENT = 0x22;
    public static final int MSG_TEXT_INPUT = 0x23;
    public static final int MSG_SYSTEM_ACTION = 0x24;
    public static final int MSG_CLIPBOARD_SYNC = 0x30;
    public static final int MSG_FILE_LIST_REQ = 0x40;
    public static final int MSG_FILE_LIST_RESP = 0x41;
    public static final int MSG_FILE_TRANSFER_INIT = 0x42;
    public static final int MSG_FILE_TRANSFER_ACK = 0x43;
    public static final int MSG_FILE_TRANSFER_CHUNK = 0x44;
    public static final int MSG_FILE_TRANSFER_DONE = 0x45;
    public static final int MSG_FILE_OP_REQ = 0x46;
    public static final int MSG_FILE_OP_RESP = 0x47;

    private RcProto() {}

    public static final class ProtoException extends IOException {
        public ProtoException(String message) {
            super(message);
        }
    }

    public static final class FrameHeader {
        public final int version;
        public final int flags;
        public final int priority;
        public final int msgType;
        public final int seq;
        public final int payloadLen;

        public FrameHeader(int version, int flags, int priority, int msgType, int seq, int payloadLen) {
            this.version = version;
            this.flags = flags;
            this.priority = priority;
            this.msgType = msgType;
            this.seq = seq;
            this.payloadLen = payloadLen;
        }
    }

    public static final class Frame {
        public final int seq;
        public final int flags;
        public final Message message;

        public Frame(int seq, int flags, Message message) {
            this.seq = seq;
            this.flags = flags;
            this.message = message;
        }

        public Frame(int seq, Message message) {
            this(seq, 0, message);
        }
    }

    public abstract static class Message {
        public abstract int msgType();

        public abstract int priority();
    }

    public static final class HelloMsg extends Message {
        public final int protocolVersion;
        public final String deviceId;
        public final String deviceName;
        public final int platform;
        public final int roleFlags;
        public final int capabilities;
        public final int screenWidth;
        public final int screenHeight;
        public final int rotation;
        public final String certFingerprint;

        public HelloMsg(
                int protocolVersion,
                String deviceId,
                String deviceName,
                int platform,
                int roleFlags,
                int capabilities,
                int screenWidth,
                int screenHeight,
                int rotation,
                String certFingerprint) {
            this.protocolVersion = protocolVersion;
            this.deviceId = deviceId;
            this.deviceName = deviceName;
            this.platform = platform;
            this.roleFlags = roleFlags;
            this.capabilities = capabilities;
            this.screenWidth = screenWidth;
            this.screenHeight = screenHeight;
            this.rotation = rotation;
            this.certFingerprint = certFingerprint;
        }

        @Override
        public int msgType() {
            return MSG_HELLO;
        }

        @Override
        public int priority() {
            return PRIORITY_REALTIME_INPUT;
        }
    }

    public static final class AuthChallengeMsg extends Message {
        public final byte[] nonce; // 32 bytes
        public final boolean requirePin;

        public AuthChallengeMsg(byte[] nonce, boolean requirePin) {
            this.nonce = require32(nonce, "nonce");
            this.requirePin = requirePin;
        }

        @Override
        public int msgType() {
            return MSG_AUTH_CHALLENGE;
        }

        @Override
        public int priority() {
            return PRIORITY_REALTIME_INPUT;
        }
    }

    public static final class AuthResponseMsg extends Message {
        public final int authMode;
        public final byte[] hmacSha256; // 32 bytes
        public final String clientDeviceId;
        public final String clientName;

        public AuthResponseMsg(int authMode, byte[] hmacSha256, String clientDeviceId, String clientName) {
            this.authMode = authMode;
            this.hmacSha256 = require32(hmacSha256, "hmacSha256");
            this.clientDeviceId = clientDeviceId;
            this.clientName = clientName;
        }

        @Override
        public int msgType() {
            return MSG_AUTH_RESPONSE;
        }

        @Override
        public int priority() {
            return PRIORITY_REALTIME_INPUT;
        }
    }

    public static final class AuthResultMsg extends Message {
        public final boolean accepted;
        public final String reason;
        public final long sessionId;
        public final int grantedCapabilities;
        public final byte[] sessionToken; // 32 bytes

        public AuthResultMsg(
                boolean accepted,
                String reason,
                long sessionId,
                int grantedCapabilities,
                byte[] sessionToken) {
            this.accepted = accepted;
            this.reason = reason;
            this.sessionId = sessionId;
            this.grantedCapabilities = grantedCapabilities;
            this.sessionToken = require32(sessionToken, "sessionToken");
        }

        @Override
        public int msgType() {
            return MSG_AUTH_RESULT;
        }

        @Override
        public int priority() {
            return PRIORITY_REALTIME_INPUT;
        }
    }

    public static final class PingMsg extends Message {
        public final long clientTimestampUs;

        public PingMsg(long clientTimestampUs) {
            this.clientTimestampUs = clientTimestampUs;
        }

        @Override
        public int msgType() {
            return MSG_PING;
        }

        @Override
        public int priority() {
            return PRIORITY_REALTIME_INPUT;
        }
    }

    public static final class PongMsg extends Message {
        public final long clientTimestampUs;
        public final long serverTimestampUs;

        public PongMsg(long clientTimestampUs, long serverTimestampUs) {
            this.clientTimestampUs = clientTimestampUs;
            this.serverTimestampUs = serverTimestampUs;
        }

        @Override
        public int msgType() {
            return MSG_PONG;
        }

        @Override
        public int priority() {
            return PRIORITY_REALTIME_INPUT;
        }
    }

    public static final class StreamConfigMsg extends Message {
        public final int codec;
        public final int width;
        public final int height;
        public final int fps;
        public final int bitrateKbps;
        public final boolean audioEnabled;
        public final int rotationLock;

        public StreamConfigMsg(
                int codec,
                int width,
                int height,
                int fps,
                int bitrateKbps,
                boolean audioEnabled,
                int rotationLock) {
            this.codec = codec;
            this.width = width;
            this.height = height;
            this.fps = fps;
            this.bitrateKbps = bitrateKbps;
            this.audioEnabled = audioEnabled;
            this.rotationLock = rotationLock;
        }

        @Override
        public int msgType() {
            return MSG_STREAM_CONFIG;
        }

        @Override
        public int priority() {
            return PRIORITY_REALTIME_INPUT;
        }
    }

    public static final class RequestKeyframeMsg extends Message {
        public final int reason;

        public RequestKeyframeMsg(int reason) {
            this.reason = reason;
        }

        @Override
        public int msgType() {
            return MSG_REQUEST_KEYFRAME;
        }

        @Override
        public int priority() {
            return PRIORITY_REALTIME_INPUT;
        }
    }

    public static final class DeviceStateMsg extends Message {
        public final int width;
        public final int height;
        public final int rotation;
        public final boolean screenOn;
        public final int batteryPct;

        public DeviceStateMsg(int width, int height, int rotation, boolean screenOn, int batteryPct) {
            this.width = width;
            this.height = height;
            this.rotation = rotation;
            this.screenOn = screenOn;
            this.batteryPct = batteryPct;
        }

        @Override
        public int msgType() {
            return MSG_DEVICE_STATE;
        }

        @Override
        public int priority() {
            return PRIORITY_REALTIME_INPUT;
        }
    }

    public static final class DisconnectMsg extends Message {
        public final int code;
        public final String reason;

        public DisconnectMsg(int code, String reason) {
            this.code = code;
            this.reason = reason;
        }

        @Override
        public int msgType() {
            return MSG_DISCONNECT;
        }

        @Override
        public int priority() {
            return PRIORITY_REALTIME_INPUT;
        }
    }

    public static final class VideoFrameMsg extends Message {
        public final int codec;
        public final int frameFlags;
        public final long ptsUs;
        public final int width;
        public final int height;
        public final int rotation;
        public final byte[] data;

        public VideoFrameMsg(
                int codec,
                int frameFlags,
                long ptsUs,
                int width,
                int height,
                int rotation,
                byte[] data) {
            this.codec = codec;
            this.frameFlags = frameFlags;
            this.ptsUs = ptsUs;
            this.width = width;
            this.height = height;
            this.rotation = rotation;
            this.data = data;
        }

        public boolean isKeyframe() {
            return (frameFlags & VIDEO_FLAG_KEYFRAME) != 0;
        }

        public boolean isCodecConfig() {
            return (frameFlags & VIDEO_FLAG_CODEC_CONFIG) != 0;
        }

        @Override
        public int msgType() {
            return MSG_VIDEO_FRAME;
        }

        @Override
        public int priority() {
            return PRIORITY_VIDEO_STREAM;
        }
    }

    public static final class AudioFrameMsg extends Message {
        public final int codec;
        public final int sampleRate;
        public final int channels;
        public final long ptsUs;
        public final byte[] data;

        public AudioFrameMsg(int codec, int sampleRate, int channels, long ptsUs, byte[] data) {
            this.codec = codec;
            this.sampleRate = sampleRate;
            this.channels = channels;
            this.ptsUs = ptsUs;
            this.data = data;
        }

        @Override
        public int msgType() {
            return MSG_AUDIO_FRAME;
        }

        @Override
        public int priority() {
            return PRIORITY_REALTIME_AUDIO_CLIPBOARD;
        }
    }

    public static final class TouchEventMsg extends Message {
        public final int action;
        public final int pointerId;
        public final float xNorm;
        public final float yNorm;
        public final float pressure;
        public final int screenW;
        public final int screenH;

        public TouchEventMsg(
                int action,
                int pointerId,
                float xNorm,
                float yNorm,
                float pressure,
                int screenW,
                int screenH) {
            this.action = action;
            this.pointerId = pointerId;
            this.xNorm = xNorm;
            this.yNorm = yNorm;
            this.pressure = pressure;
            this.screenW = screenW;
            this.screenH = screenH;
        }

        @Override
        public int msgType() {
            return MSG_TOUCH_EVENT;
        }

        @Override
        public int priority() {
            return PRIORITY_REALTIME_INPUT;
        }
    }

    public static final class MouseEventMsg extends Message {
        public final int action;
        public final int button;
        public final float x;
        public final float y;
        public final int deltaX;
        public final int deltaY;

        public MouseEventMsg(int action, int button, float x, float y, int deltaX, int deltaY) {
            this.action = action;
            this.button = button;
            this.x = x;
            this.y = y;
            this.deltaX = deltaX;
            this.deltaY = deltaY;
        }

        @Override
        public int msgType() {
            return MSG_MOUSE_EVENT;
        }

        @Override
        public int priority() {
            return PRIORITY_REALTIME_INPUT;
        }
    }

    public static final class KeyEventMsg extends Message {
        public final int action;
        public final int keyCode;
        public final int modifiers;
        public final boolean repeat;

        public KeyEventMsg(int action, int keyCode, int modifiers, boolean repeat) {
            this.action = action;
            this.keyCode = keyCode;
            this.modifiers = modifiers;
            this.repeat = repeat;
        }

        @Override
        public int msgType() {
            return MSG_KEY_EVENT;
        }

        @Override
        public int priority() {
            return PRIORITY_REALTIME_INPUT;
        }
    }

    public static final class TextInputMsg extends Message {
        public final String text;

        public TextInputMsg(String text) {
            this.text = text;
        }

        @Override
        public int msgType() {
            return MSG_TEXT_INPUT;
        }

        @Override
        public int priority() {
            return PRIORITY_REALTIME_INPUT;
        }
    }

    public static final class SystemActionMsg extends Message {
        public final int action;

        public SystemActionMsg(int action) {
            this.action = action;
        }

        @Override
        public int msgType() {
            return MSG_SYSTEM_ACTION;
        }

        @Override
        public int priority() {
            return PRIORITY_REALTIME_INPUT;
        }
    }

    public static final class ClipboardSyncMsg extends Message {
        public final String originId;
        public final byte[] contentHash; // 32 bytes
        public final String text;

        public ClipboardSyncMsg(String originId, byte[] contentHash, String text) {
            this.originId = originId;
            this.contentHash = require32(contentHash, "contentHash");
            this.text = text;
        }

        public static ClipboardSyncMsg fromText(String originId, String text) {
            byte[] hash = sha256(text.getBytes(StandardCharsets.UTF_8));
            return new ClipboardSyncMsg(originId, hash, text);
        }

        @Override
        public int msgType() {
            return MSG_CLIPBOARD_SYNC;
        }

        @Override
        public int priority() {
            return PRIORITY_REALTIME_AUDIO_CLIPBOARD;
        }
    }

    public static final class FileEntry {
        public final String name;
        public final boolean isDir;
        public final long size;
        public final long modifiedMs;

        public FileEntry(String name, boolean isDir, long size, long modifiedMs) {
            this.name = name;
            this.isDir = isDir;
            this.size = size;
            this.modifiedMs = modifiedMs;
        }
    }

    public static final class FileListReqMsg extends Message {
        public final int reqId;
        public final String path;

        public FileListReqMsg(int reqId, String path) {
            this.reqId = reqId;
            this.path = path;
        }

        @Override
        public int msgType() {
            return MSG_FILE_LIST_REQ;
        }

        @Override
        public int priority() {
            return PRIORITY_BULK_FILE;
        }
    }

    public static final class FileListRespMsg extends Message {
        public final int reqId;
        public final boolean ok;
        public final String error;
        public final List<FileEntry> entries;

        public FileListRespMsg(int reqId, boolean ok, String error, List<FileEntry> entries) {
            this.reqId = reqId;
            this.ok = ok;
            this.error = error;
            this.entries = entries;
        }

        @Override
        public int msgType() {
            return MSG_FILE_LIST_RESP;
        }

        @Override
        public int priority() {
            return PRIORITY_BULK_FILE;
        }
    }

    public static final class FileTransferInitMsg extends Message {
        public final long transferId;
        public final int direction;
        public final String remotePath;
        public final long totalSize;
        public final long offset;
        public final byte[] sha256; // 32 bytes

        public FileTransferInitMsg(
                long transferId,
                int direction,
                String remotePath,
                long totalSize,
                long offset,
                byte[] sha256) {
            this.transferId = transferId;
            this.direction = direction;
            this.remotePath = remotePath;
            this.totalSize = totalSize;
            this.offset = offset;
            this.sha256 = require32(sha256, "sha256");
        }

        @Override
        public int msgType() {
            return MSG_FILE_TRANSFER_INIT;
        }

        @Override
        public int priority() {
            return PRIORITY_BULK_FILE;
        }
    }

    public static final class FileTransferAckMsg extends Message {
        public final long transferId;
        public final boolean accepted;
        public final long resumeOffset;
        public final String error;

        public FileTransferAckMsg(long transferId, boolean accepted, long resumeOffset, String error) {
            this.transferId = transferId;
            this.accepted = accepted;
            this.resumeOffset = resumeOffset;
            this.error = error;
        }

        @Override
        public int msgType() {
            return MSG_FILE_TRANSFER_ACK;
        }

        @Override
        public int priority() {
            return PRIORITY_BULK_FILE;
        }
    }

    public static final class FileTransferChunkMsg extends Message {
        public final long transferId;
        public final long offset;
        public final boolean isLast;
        public final byte[] data;

        public FileTransferChunkMsg(long transferId, long offset, boolean isLast, byte[] data) {
            this.transferId = transferId;
            this.offset = offset;
            this.isLast = isLast;
            this.data = data;
        }

        @Override
        public int msgType() {
            return MSG_FILE_TRANSFER_CHUNK;
        }

        @Override
        public int priority() {
            return PRIORITY_BULK_FILE;
        }
    }

    public static final class FileTransferDoneMsg extends Message {
        public final long transferId;
        public final boolean ok;
        public final byte[] sha256; // 32 bytes
        public final String error;

        public FileTransferDoneMsg(long transferId, boolean ok, byte[] sha256, String error) {
            this.transferId = transferId;
            this.ok = ok;
            this.sha256 = require32(sha256, "sha256");
            this.error = error;
        }

        @Override
        public int msgType() {
            return MSG_FILE_TRANSFER_DONE;
        }

        @Override
        public int priority() {
            return PRIORITY_BULK_FILE;
        }
    }

    public static final class FileOpReqMsg extends Message {
        public final int reqId;
        public final int op;
        public final String path;

        public FileOpReqMsg(int reqId, int op, String path) {
            this.reqId = reqId;
            this.op = op;
            this.path = path;
        }

        @Override
        public int msgType() {
            return MSG_FILE_OP_REQ;
        }

        @Override
        public int priority() {
            return PRIORITY_BULK_FILE;
        }
    }

    public static final class FileOpRespMsg extends Message {
        public final int reqId;
        public final boolean ok;
        public final String error;

        public FileOpRespMsg(int reqId, boolean ok, String error) {
            this.reqId = reqId;
            this.ok = ok;
            this.error = error;
        }

        @Override
        public int msgType() {
            return MSG_FILE_OP_RESP;
        }

        @Override
        public int priority() {
            return PRIORITY_BULK_FILE;
        }
    }

    // ==================== Codec ====================

    private static byte[] require32(byte[] arr, String field) {
        if (arr == null || arr.length != 32) {
            throw new IllegalArgumentException(field + " must be exactly 32 bytes");
        }
        return arr;
    }

    private static float validateFinite(float val, String field) throws ProtoException {
        if (Float.isNaN(val) || Float.isInfinite(val)) {
            throw new ProtoException("Invalid non-finite float for " + field);
        }
        return val;
    }

    private static float validateNorm(float val, String field) throws ProtoException {
        if (Float.isNaN(val) || Float.isInfinite(val)) {
            throw new ProtoException("Invalid non-finite normalized float for " + field);
        }
        if (val < 0.0f) return 0.0f;
        if (val > 1.0f) return 1.0f;
        return val;
    }

    private static void validateEnum(int value, int min, int max, String name) throws ProtoException {
        if (value < min || value > max) {
            throw new ProtoException("Invalid " + name + " enum value: " + value);
        }
    }

    private static final class Reader {
        private final byte[] buf;
        private int pos;

        Reader(byte[] buf, int offset, int length) {
            this.buf = buf;
            this.pos = offset;
            this.limit = offset + length;
        }

        private final int limit;

        int remaining() {
            return limit - pos;
        }

        void ensure(int n) throws ProtoException {
            if (n < 0 || remaining() < n) {
                throw new ProtoException("Unexpected EOF: needed " + n + ", remaining " + remaining());
            }
        }

        int u8() throws ProtoException {
            ensure(1);
            return buf[pos++] & 0xFF;
        }

        boolean bool() throws ProtoException {
            int b = u8();
            if (b == 0) return false;
            if (b == 1) return true;
            throw new ProtoException("Invalid bool byte: " + b);
        }

        int u16() throws ProtoException {
            ensure(2);
            int v = ((buf[pos] & 0xFF) << 8) | (buf[pos + 1] & 0xFF);
            pos += 2;
            return v;
        }

        int i32() throws ProtoException {
            ensure(4);
            int v = ((buf[pos] & 0xFF) << 24)
                    | ((buf[pos + 1] & 0xFF) << 16)
                    | ((buf[pos + 2] & 0xFF) << 8)
                    | (buf[pos + 3] & 0xFF);
            pos += 4;
            return v;
        }

        long u64() throws ProtoException {
            ensure(8);
            long v = ((long) (buf[pos] & 0xFF) << 56)
                    | ((long) (buf[pos + 1] & 0xFF) << 48)
                    | ((long) (buf[pos + 2] & 0xFF) << 40)
                    | ((long) (buf[pos + 3] & 0xFF) << 32)
                    | ((long) (buf[pos + 4] & 0xFF) << 24)
                    | ((long) (buf[pos + 5] & 0xFF) << 16)
                    | ((long) (buf[pos + 6] & 0xFF) << 8)
                    | ((long) (buf[pos + 7] & 0xFF));
            pos += 8;
            return v;
        }

        float f32() throws ProtoException {
            return Float.intBitsToFloat(i32());
        }

        byte[] array32() throws ProtoException {
            ensure(32);
            byte[] out = new byte[32];
            System.arraycopy(buf, pos, out, 0, 32);
            pos += 32;
            return out;
        }

        byte[] bytes() throws ProtoException {
            long lenLong = Integer.toUnsignedLong(i32());
            if (lenLong > MAX_PAYLOAD_LEN) {
                throw new ProtoException("Bytes length exceeds max: " + lenLong);
            }
            int len = (int) lenLong;
            ensure(len);
            byte[] out = new byte[len];
            System.arraycopy(buf, pos, out, 0, len);
            pos += len;
            return out;
        }

        String string() throws ProtoException {
            byte[] raw = bytes();
            return new String(raw, StandardCharsets.UTF_8);
        }

        void finish() throws ProtoException {
            if (remaining() != 0) {
                throw new ProtoException("Trailing bytes in payload: " + remaining());
            }
        }
    }

    private static void putBytes(DataOutputStream out, byte[] data) throws IOException {
        if (data.length > MAX_PAYLOAD_LEN) {
            throw new ProtoException("Payload bytes exceed max: " + data.length);
        }
        out.writeInt(data.length);
        out.write(data);
    }

    private static void putStr(DataOutputStream out, String s) throws IOException {
        putBytes(out, s.getBytes(StandardCharsets.UTF_8));
    }

    public static FrameHeader decodeHeader(byte[] hdr) throws ProtoException {
        if (hdr == null || hdr.length < FRAME_HEADER_LEN) {
            throw new ProtoException("Header too short");
        }
        if (hdr[0] != MAGIC_0 || hdr[1] != MAGIC_1) {
            throw new ProtoException("Invalid magic: " + (hdr[0] & 0xFF) + "," + (hdr[1] & 0xFF));
        }
        int version = hdr[2] & 0xFF;
        if (version != PROTOCOL_VERSION) {
            throw new ProtoException("Unsupported version: " + version);
        }
        int flags = hdr[3] & 0xFF;
        int priority = hdr[4] & 0xFF;
        validateEnum(priority, 0, 3, "Priority");
        int msgType = hdr[5] & 0xFF;
        int seq = ((hdr[6] & 0xFF) << 24)
                | ((hdr[7] & 0xFF) << 16)
                | ((hdr[8] & 0xFF) << 8)
                | (hdr[9] & 0xFF);
        long payloadLenLong = Integer.toUnsignedLong(
                ((hdr[10] & 0xFF) << 24)
                        | ((hdr[11] & 0xFF) << 16)
                        | ((hdr[12] & 0xFF) << 8)
                        | (hdr[13] & 0xFF));
        if (payloadLenLong > MAX_PAYLOAD_LEN) {
            throw new ProtoException("Payload too large: " + payloadLenLong);
        }
        return new FrameHeader(version, flags, priority, msgType, seq, (int) payloadLenLong);
    }

    public static byte[] encodePayload(Message msg) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        DataOutputStream out = new DataOutputStream(baos);
        if (msg instanceof HelloMsg) {
            HelloMsg m = (HelloMsg) msg;
            out.writeByte(m.protocolVersion);
            putStr(out, m.deviceId);
            putStr(out, m.deviceName);
            out.writeByte(m.platform);
            out.writeByte(m.roleFlags);
            out.writeInt(m.capabilities);
            out.writeInt(m.screenWidth);
            out.writeInt(m.screenHeight);
            out.writeShort(m.rotation);
            putStr(out, m.certFingerprint);
        } else if (msg instanceof AuthChallengeMsg) {
            AuthChallengeMsg m = (AuthChallengeMsg) msg;
            out.write(m.nonce);
            out.writeByte(m.requirePin ? 1 : 0);
        } else if (msg instanceof AuthResponseMsg) {
            AuthResponseMsg m = (AuthResponseMsg) msg;
            out.writeByte(m.authMode);
            out.write(m.hmacSha256);
            putStr(out, m.clientDeviceId);
            putStr(out, m.clientName);
        } else if (msg instanceof AuthResultMsg) {
            AuthResultMsg m = (AuthResultMsg) msg;
            out.writeByte(m.accepted ? 1 : 0);
            putStr(out, m.reason);
            out.writeLong(m.sessionId);
            out.writeInt(m.grantedCapabilities);
            out.write(m.sessionToken);
        } else if (msg instanceof PingMsg) {
            out.writeLong(((PingMsg) msg).clientTimestampUs);
        } else if (msg instanceof PongMsg) {
            PongMsg m = (PongMsg) msg;
            out.writeLong(m.clientTimestampUs);
            out.writeLong(m.serverTimestampUs);
        } else if (msg instanceof StreamConfigMsg) {
            StreamConfigMsg m = (StreamConfigMsg) msg;
            out.writeByte(m.codec);
            out.writeInt(m.width);
            out.writeInt(m.height);
            out.writeShort(m.fps);
            out.writeInt(m.bitrateKbps);
            out.writeByte(m.audioEnabled ? 1 : 0);
            out.writeByte(m.rotationLock);
        } else if (msg instanceof RequestKeyframeMsg) {
            out.writeByte(((RequestKeyframeMsg) msg).reason);
        } else if (msg instanceof DeviceStateMsg) {
            DeviceStateMsg m = (DeviceStateMsg) msg;
            out.writeInt(m.width);
            out.writeInt(m.height);
            out.writeShort(m.rotation);
            out.writeByte(m.screenOn ? 1 : 0);
            out.writeByte(m.batteryPct);
        } else if (msg instanceof DisconnectMsg) {
            DisconnectMsg m = (DisconnectMsg) msg;
            out.writeShort(m.code);
            putStr(out, m.reason);
        } else if (msg instanceof VideoFrameMsg) {
            VideoFrameMsg m = (VideoFrameMsg) msg;
            out.writeByte(m.codec);
            out.writeByte(m.frameFlags);
            out.writeLong(m.ptsUs);
            out.writeInt(m.width);
            out.writeInt(m.height);
            out.writeShort(m.rotation);
            putBytes(out, m.data);
        } else if (msg instanceof AudioFrameMsg) {
            AudioFrameMsg m = (AudioFrameMsg) msg;
            out.writeByte(m.codec);
            out.writeInt(m.sampleRate);
            out.writeByte(m.channels);
            out.writeLong(m.ptsUs);
            putBytes(out, m.data);
        } else if (msg instanceof TouchEventMsg) {
            TouchEventMsg m = (TouchEventMsg) msg;
            float x = validateNorm(m.xNorm, "TouchEvent.xNorm");
            float y = validateNorm(m.yNorm, "TouchEvent.yNorm");
            float p = validateNorm(m.pressure, "TouchEvent.pressure");
            out.writeByte(m.action);
            out.writeInt(m.pointerId);
            out.writeInt(Float.floatToRawIntBits(x));
            out.writeInt(Float.floatToRawIntBits(y));
            out.writeInt(Float.floatToRawIntBits(p));
            out.writeInt(m.screenW);
            out.writeInt(m.screenH);
        } else if (msg instanceof MouseEventMsg) {
            MouseEventMsg m = (MouseEventMsg) msg;
            float x = validateFinite(m.x, "MouseEvent.x");
            float y = validateFinite(m.y, "MouseEvent.y");
            out.writeByte(m.action);
            out.writeByte(m.button);
            out.writeInt(Float.floatToRawIntBits(x));
            out.writeInt(Float.floatToRawIntBits(y));
            out.writeInt(m.deltaX);
            out.writeInt(m.deltaY);
        } else if (msg instanceof KeyEventMsg) {
            KeyEventMsg m = (KeyEventMsg) msg;
            out.writeByte(m.action);
            out.writeInt(m.keyCode);
            out.writeShort(m.modifiers);
            out.writeByte(m.repeat ? 1 : 0);
        } else if (msg instanceof TextInputMsg) {
            putStr(out, ((TextInputMsg) msg).text);
        } else if (msg instanceof SystemActionMsg) {
            out.writeByte(((SystemActionMsg) msg).action);
        } else if (msg instanceof ClipboardSyncMsg) {
            ClipboardSyncMsg m = (ClipboardSyncMsg) msg;
            putStr(out, m.originId);
            out.write(m.contentHash);
            putStr(out, m.text);
        } else if (msg instanceof FileListReqMsg) {
            FileListReqMsg m = (FileListReqMsg) msg;
            out.writeInt(m.reqId);
            putStr(out, m.path);
        } else if (msg instanceof FileListRespMsg) {
            FileListRespMsg m = (FileListRespMsg) msg;
            out.writeInt(m.reqId);
            out.writeByte(m.ok ? 1 : 0);
            putStr(out, m.error);
            out.writeInt(m.entries.size());
            for (FileEntry e : m.entries) {
                putStr(out, e.name);
                out.writeByte(e.isDir ? 1 : 0);
                out.writeLong(e.size);
                out.writeLong(e.modifiedMs);
            }
        } else if (msg instanceof FileTransferInitMsg) {
            FileTransferInitMsg m = (FileTransferInitMsg) msg;
            out.writeLong(m.transferId);
            out.writeByte(m.direction);
            putStr(out, m.remotePath);
            out.writeLong(m.totalSize);
            out.writeLong(m.offset);
            out.write(m.sha256);
        } else if (msg instanceof FileTransferAckMsg) {
            FileTransferAckMsg m = (FileTransferAckMsg) msg;
            out.writeLong(m.transferId);
            out.writeByte(m.accepted ? 1 : 0);
            out.writeLong(m.resumeOffset);
            putStr(out, m.error);
        } else if (msg instanceof FileTransferChunkMsg) {
            FileTransferChunkMsg m = (FileTransferChunkMsg) msg;
            out.writeLong(m.transferId);
            out.writeLong(m.offset);
            out.writeByte(m.isLast ? 1 : 0);
            putBytes(out, m.data);
        } else if (msg instanceof FileTransferDoneMsg) {
            FileTransferDoneMsg m = (FileTransferDoneMsg) msg;
            out.writeLong(m.transferId);
            out.writeByte(m.ok ? 1 : 0);
            out.write(m.sha256);
            putStr(out, m.error);
        } else if (msg instanceof FileOpReqMsg) {
            FileOpReqMsg m = (FileOpReqMsg) msg;
            out.writeInt(m.reqId);
            out.writeByte(m.op);
            putStr(out, m.path);
        } else if (msg instanceof FileOpRespMsg) {
            FileOpRespMsg m = (FileOpRespMsg) msg;
            out.writeInt(m.reqId);
            out.writeByte(m.ok ? 1 : 0);
            putStr(out, m.error);
        } else {
            throw new ProtoException("Unsupported message class: " + msg.getClass().getName());
        }
        out.flush();
        return baos.toByteArray();
    }

    public static byte[] encodeFrame(Frame frame) throws IOException {
        byte[] payload = encodePayload(frame.message);
        if (payload.length > MAX_PAYLOAD_LEN) {
            throw new ProtoException("Payload exceeds max: " + payload.length);
        }
        byte[] out = new byte[FRAME_HEADER_LEN + payload.length];
        out[0] = MAGIC_0;
        out[1] = MAGIC_1;
        out[2] = (byte) PROTOCOL_VERSION;
        out[3] = (byte) (frame.flags & 0xFF);
        out[4] = (byte) (frame.message.priority() & 0xFF);
        out[5] = (byte) (frame.message.msgType() & 0xFF);
        out[6] = (byte) ((frame.seq >>> 24) & 0xFF);
        out[7] = (byte) ((frame.seq >>> 16) & 0xFF);
        out[8] = (byte) ((frame.seq >>> 8) & 0xFF);
        out[9] = (byte) (frame.seq & 0xFF);
        int len = payload.length;
        out[10] = (byte) ((len >>> 24) & 0xFF);
        out[11] = (byte) ((len >>> 16) & 0xFF);
        out[12] = (byte) ((len >>> 8) & 0xFF);
        out[13] = (byte) (len & 0xFF);
        System.arraycopy(payload, 0, out, FRAME_HEADER_LEN, payload.length);
        return out;
    }

    public static Frame decodeFrame(byte[] buf) throws ProtoException {
        if (buf == null || buf.length < FRAME_HEADER_LEN) {
            throw new ProtoException("Buffer shorter than header");
        }
        FrameHeader hdr = decodeHeader(buf);
        int expected = FRAME_HEADER_LEN + hdr.payloadLen;
        if (buf.length < expected) {
            throw new ProtoException("Truncated frame: expected " + expected + ", got " + buf.length);
        }
        if (buf.length > expected) {
            throw new ProtoException("Trailing bytes after frame: " + (buf.length - expected));
        }
        Message msg = decodePayload(hdr.msgType, buf, FRAME_HEADER_LEN, hdr.payloadLen);
        return new Frame(hdr.seq, hdr.flags, msg);
    }

    public static Frame readFrame(InputStream in) throws IOException {
        DataInputStream dis = (in instanceof DataInputStream) ? (DataInputStream) in : new DataInputStream(in);
        byte[] hdrBytes = new byte[FRAME_HEADER_LEN];
        dis.readFully(hdrBytes);
        FrameHeader hdr = decodeHeader(hdrBytes);
        byte[] payload = new byte[hdr.payloadLen];
        if (hdr.payloadLen > 0) {
            dis.readFully(payload);
        }
        Message msg = decodePayload(hdr.msgType, payload, 0, payload.length);
        return new Frame(hdr.seq, hdr.flags, msg);
    }

    public static Message decodePayload(int msgType, byte[] buf, int offset, int length) throws ProtoException {
        Reader r = new Reader(buf, offset, length);
        Message msg;
        switch (msgType) {
            case MSG_HELLO: {
                int pv = r.u8();
                String deviceId = r.string();
                String deviceName = r.string();
                int platform = r.u8();
                validateEnum(platform, 0, 4, "Platform");
                int roleFlags = r.u8();
                int caps = r.i32();
                int w = r.i32();
                int h = r.i32();
                int rot = r.u16();
                String fp = r.string();
                msg = new HelloMsg(pv, deviceId, deviceName, platform, roleFlags, caps, w, h, rot, fp);
                break;
            }
            case MSG_AUTH_CHALLENGE: {
                byte[] nonce = r.array32();
                boolean reqPin = r.bool();
                msg = new AuthChallengeMsg(nonce, reqPin);
                break;
            }
            case MSG_AUTH_RESPONSE: {
                int mode = r.u8();
                validateEnum(mode, 0, 2, "AuthMode");
                byte[] hmac = r.array32();
                String cid = r.string();
                String cname = r.string();
                msg = new AuthResponseMsg(mode, hmac, cid, cname);
                break;
            }
            case MSG_AUTH_RESULT: {
                boolean acc = r.bool();
                String reason = r.string();
                long sid = r.u64();
                int caps = r.i32();
                byte[] tok = r.array32();
                msg = new AuthResultMsg(acc, reason, sid, caps, tok);
                break;
            }
            case MSG_PING:
                msg = new PingMsg(r.u64());
                break;
            case MSG_PONG:
                msg = new PongMsg(r.u64(), r.u64());
                break;
            case MSG_STREAM_CONFIG: {
                int codec = r.u8();
                validateEnum(codec, 0, 1, "VideoCodec");
                int w = r.i32();
                int h = r.i32();
                int fps = r.u16();
                int br = r.i32();
                boolean audio = r.bool();
                int rotLock = r.u8();
                msg = new StreamConfigMsg(codec, w, h, fps, br, audio, rotLock);
                break;
            }
            case MSG_REQUEST_KEYFRAME:
                msg = new RequestKeyframeMsg(r.u8());
                break;
            case MSG_DEVICE_STATE:
                msg = new DeviceStateMsg(r.i32(), r.i32(), r.u16(), r.bool(), r.u8());
                break;
            case MSG_DISCONNECT:
                msg = new DisconnectMsg(r.u16(), r.string());
                break;
            case MSG_VIDEO_FRAME: {
                int codec = r.u8();
                validateEnum(codec, 0, 1, "VideoCodec");
                int flags = r.u8();
                long pts = r.u64();
                int w = r.i32();
                int h = r.i32();
                int rot = r.u16();
                byte[] data = r.bytes();
                msg = new VideoFrameMsg(codec, flags, pts, w, h, rot, data);
                break;
            }
            case MSG_AUDIO_FRAME: {
                int codec = r.u8();
                validateEnum(codec, 0, 2, "AudioCodec");
                int sr = r.i32();
                int ch = r.u8();
                long pts = r.u64();
                byte[] data = r.bytes();
                msg = new AudioFrameMsg(codec, sr, ch, pts, data);
                break;
            }
            case MSG_TOUCH_EVENT: {
                int action = r.u8();
                validateEnum(action, 0, 3, "TouchAction");
                int pid = r.i32();
                float x = validateNorm(r.f32(), "TouchEvent.xNorm");
                float y = validateNorm(r.f32(), "TouchEvent.yNorm");
                float p = validateNorm(r.f32(), "TouchEvent.pressure");
                int sw = r.i32();
                int sh = r.i32();
                msg = new TouchEventMsg(action, pid, x, y, p, sw, sh);
                break;
            }
            case MSG_MOUSE_EVENT: {
                int action = r.u8();
                validateEnum(action, 0, 4, "MouseAction");
                int button = r.u8();
                validateEnum(button, 0, 5, "MouseButton");
                float x = validateFinite(r.f32(), "MouseEvent.x");
                float y = validateFinite(r.f32(), "MouseEvent.y");
                int dx = r.i32();
                int dy = r.i32();
                msg = new MouseEventMsg(action, button, x, y, dx, dy);
                break;
            }
            case MSG_KEY_EVENT: {
                int action = r.u8();
                validateEnum(action, 0, 1, "KeyAction");
                int kc = r.i32();
                int mods = r.u16();
                boolean rep = r.bool();
                msg = new KeyEventMsg(action, kc, mods, rep);
                break;
            }
            case MSG_TEXT_INPUT:
                msg = new TextInputMsg(r.string());
                break;
            case MSG_SYSTEM_ACTION: {
                int action = r.u8();
                validateEnum(action, 0, 13, "SystemActionType");
                msg = new SystemActionMsg(action);
                break;
            }
            case MSG_CLIPBOARD_SYNC:
                msg = new ClipboardSyncMsg(r.string(), r.array32(), r.string());
                break;
            case MSG_FILE_LIST_REQ:
                msg = new FileListReqMsg(r.i32(), r.string());
                break;
            case MSG_FILE_LIST_RESP: {
                int reqId = r.i32();
                boolean ok = r.bool();
                String err = r.string();
                long countLong = Integer.toUnsignedLong(r.i32());
                if (countLong > r.remaining() / 21) {
                    throw new ProtoException("FileListResp entry count exceeds remaining payload: " + countLong);
                }
                int count = (int) countLong;
                List<FileEntry> entries = new ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    entries.add(new FileEntry(r.string(), r.bool(), r.u64(), r.u64()));
                }
                msg = new FileListRespMsg(reqId, ok, err, entries);
                break;
            }
            case MSG_FILE_TRANSFER_INIT: {
                long tid = r.u64();
                int dir = r.u8();
                validateEnum(dir, 0, 2, "FileDirection");
                String path = r.string();
                long total = r.u64();
                long off = r.u64();
                byte[] sha = r.array32();
                msg = new FileTransferInitMsg(tid, dir, path, total, off, sha);
                break;
            }
            case MSG_FILE_TRANSFER_ACK:
                msg = new FileTransferAckMsg(r.u64(), r.bool(), r.u64(), r.string());
                break;
            case MSG_FILE_TRANSFER_CHUNK:
                msg = new FileTransferChunkMsg(r.u64(), r.u64(), r.bool(), r.bytes());
                break;
            case MSG_FILE_TRANSFER_DONE:
                msg = new FileTransferDoneMsg(r.u64(), r.bool(), r.array32(), r.string());
                break;
            case MSG_FILE_OP_REQ: {
                int reqId = r.i32();
                int op = r.u8();
                validateEnum(op, 0, 2, "FileOpType");
                String path = r.string();
                msg = new FileOpReqMsg(reqId, op, path);
                break;
            }
            case MSG_FILE_OP_RESP:
                msg = new FileOpRespMsg(r.i32(), r.bool(), r.string());
                break;
            default:
                throw new ProtoException("Unknown message type: 0x" + Integer.toHexString(msgType));
        }
        r.finish();
        return msg;
    }

    // ==================== Crypto Helpers ====================

    public static byte[] sha256(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return md.digest(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static byte[] hmacSha256(byte[] key, byte[] message) {
        try {
            // In RFC 2104, an empty key is zero-padded to the 64-byte block size.
            // Java's SecretKeySpec rejects 0-length keys, so pass 64 zero bytes when empty.
            byte[] effectiveKey = (key == null || key.length == 0) ? new byte[64] : key;
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(effectiveKey, "HmacSHA256"));
            return mac.doFinal(message);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    public static boolean constantTimeEquals(byte[] a, byte[] b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a, b);
    }

    public static boolean isAllZero(byte[] arr) {
        if (arr == null) return true;
        for (byte b : arr) {
            if (b != 0) return false;
        }
        return true;
    }

    // ==================== USB HID -> Android KeyEvent.KEYCODE_* ====================

    /**
     * Maps USB HID Usage Page 0x07 key codes (matching crates/rc-proto/src/keycode.rs)
     * to Android android.view.KeyEvent.KEYCODE_* integer constants. Returns -1 if unmapped.
     */
    public static int hidToAndroidKeyCode(int hidCode) {
        if (hidCode >= 0x04 && hidCode <= 0x1D) {
            // A..Z -> KEYCODE_A (29) .. KEYCODE_Z (54)
            return 29 + (hidCode - 0x04);
        }
        if (hidCode >= 0x1E && hidCode <= 0x26) {
            // 1..9 -> KEYCODE_1 (8) .. KEYCODE_9 (16)
            return 8 + (hidCode - 0x1E);
        }
        if (hidCode >= 0x3A && hidCode <= 0x45) {
            // F1..F12 -> KEYCODE_F1 (131) .. KEYCODE_F12 (142)
            return 131 + (hidCode - 0x3A);
        }
        switch (hidCode) {
            case 0x27: return 7;   // KEYCODE_0
            case 0x28: return 66;  // KEYCODE_ENTER
            case 0x29: return 111; // KEYCODE_ESCAPE
            case 0x2A: return 67;  // KEYCODE_DEL (Backspace)
            case 0x2B: return 61;  // KEYCODE_TAB
            case 0x2C: return 62;  // KEYCODE_SPACE
            case 0x2D: return 69;  // KEYCODE_MINUS
            case 0x2E: return 70;  // KEYCODE_EQUALS
            case 0x2F: return 71;  // KEYCODE_LEFT_BRACKET
            case 0x30: return 72;  // KEYCODE_RIGHT_BRACKET
            case 0x31: return 73;  // KEYCODE_BACKSLASH
            case 0x33: return 74;  // KEYCODE_SEMICOLON
            case 0x34: return 75;  // KEYCODE_APOSTROPHE
            case 0x35: return 68;  // KEYCODE_GRAVE
            case 0x36: return 55;  // KEYCODE_COMMA
            case 0x37: return 56;  // KEYCODE_PERIOD
            case 0x38: return 76;  // KEYCODE_SLASH
            case 0x39: return 115; // KEYCODE_CAPS_LOCK
            case 0x4A: return 122; // KEYCODE_MOVE_HOME
            case 0x4B: return 92;  // KEYCODE_PAGE_UP
            case 0x4C: return 112; // KEYCODE_FORWARD_DEL
            case 0x4D: return 123; // KEYCODE_MOVE_END
            case 0x4E: return 93;  // KEYCODE_PAGE_DOWN
            case 0x4F: return 22;  // KEYCODE_DPAD_RIGHT
            case 0x50: return 21;  // KEYCODE_DPAD_LEFT
            case 0x51: return 20;  // KEYCODE_DPAD_DOWN
            case 0x52: return 19;  // KEYCODE_DPAD_UP
            case 0xE0: return 113; // KEYCODE_CTRL_LEFT
            case 0xE1: return 59;  // KEYCODE_SHIFT_LEFT
            case 0xE2: return 57;  // KEYCODE_ALT_LEFT
            case 0xE3: return 117; // KEYCODE_META_LEFT
            case 0xE4: return 114; // KEYCODE_CTRL_RIGHT
            case 0xE5: return 60;  // KEYCODE_SHIFT_RIGHT
            case 0xE6: return 58;  // KEYCODE_ALT_RIGHT
            case 0xE7: return 118; // KEYCODE_META_RIGHT
            default: return -1;
        }
    }
}
