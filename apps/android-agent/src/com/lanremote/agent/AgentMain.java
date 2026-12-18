package com.lanremote.agent;

import android.os.Build;
import android.os.Looper;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Privileged Android DEX daemon launched via ADB app_process:
 *   CLASSPATH=/data/local/tmp/android-agent.dex app_process / com.lanremote.agent.AgentMain --port 29878 --token <token>
 *
 * Persistent LAN mode:
 *   CLASSPATH=/data/local/tmp/android-agent.dex app_process / com.lanremote.agent.AgentMain --port 29878 --bind-all --discover --token <pin>
 */
public final class AgentMain {
    public static final String AGENT_VERSION = "1.0.0";
    private static final int DEFAULT_PORT = 29878;
    private static final int DEFAULT_DISCOVERY_PORT = 29876;
    private static final long DISCOVERY_INTERVAL_MS = 2_000L;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final AtomicLong SESSION_ID_GEN = new AtomicLong(1);
    private static final int MAX_TRUSTED_TOKENS = 64;

    private static final ConcurrentHashMap<String, byte[]> ISSUED_TOKENS = new ConcurrentHashMap<>();
    private static final AtomicReference<Socket> ACTIVE_SESSION_SOCKET = new AtomicReference<>(null);

    public static void log(String msg) {
        System.err.println("[lanremote-agent] " + msg);
    }

    public static void main(String[] args) {
        int port = DEFAULT_PORT;
        String token = "";
        boolean bindAll = false;
        boolean discover = false;
        int discoverPort = DEFAULT_DISCOVERY_PORT;
        boolean once = false;
        String deviceNameOverride = null;

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if ("--port".equals(arg) && i + 1 < args.length) {
                port = Integer.parseInt(args[++i]);
            } else if ("--token".equals(arg) && i + 1 < args.length) {
                token = args[++i];
            } else if ("--bind-all".equals(arg)) {
                bindAll = true;
            } else if ("--discover".equals(arg)) {
                discover = true;
            } else if ("--discover-port".equals(arg) && i + 1 < args.length) {
                discoverPort = Integer.parseInt(args[++i]);
                discover = true;
            } else if ("--once".equals(arg)) {
                once = true;
            } else if ("--device-name".equals(arg) && i + 1 < args.length) {
                deviceNameOverride = args[++i];
            }
        }

        final int finalPort = port;
        final String finalToken = token;
        final boolean finalBindAll = bindAll;
        final boolean finalDiscover = discover;
        final int finalDiscoverPort = discoverPort;
        final boolean finalOnce = once;
        final String finalDeviceName = buildDeviceName(deviceNameOverride);
        final String finalDeviceId = buildDeviceId(finalDeviceName);

        boolean hasLooper = prepareMainLooperSafely();
        AudioStreamer.initSystemContextOnMainThread();
        log("AgentMain v" + AGENT_VERSION + " starting on port=" + finalPort + " bindAll=" + finalBindAll);

        Thread serverThread = new Thread(
                () -> {
                    int exitCode = 0;
                    try {
                        runServer(
                                finalPort,
                                finalToken,
                                finalBindAll,
                                finalDiscover,
                                finalDiscoverPort,
                                finalOnce,
                                finalDeviceId,
                                finalDeviceName);
                    } catch (Throwable t) {
                        log("Fatal server error: " + t);
                        t.printStackTrace(System.err);
                        exitCode = 1;
                    } finally {
                        System.exit(exitCode);
                    }
                },
                "agent-server");
        serverThread.start();

        if (hasLooper) {
            Looper.loop();
        } else {
            try {
                serverThread.join();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @SuppressWarnings("deprecation")
    private static boolean prepareMainLooperSafely() {
        try {
            Looper.prepareMainLooper();
            return true;
        } catch (Throwable t) {
            log("Looper.prepareMainLooper skipped: " + t.getMessage());
            return false;
        }
    }

    private static String buildDeviceName(String override) {
        if (override != null && !override.trim().isEmpty()) {
            return override.trim();
        }
        String mfg = Build.MANUFACTURER != null ? Build.MANUFACTURER.trim() : "Android";
        String model = Build.MODEL != null ? Build.MODEL.trim() : "Device";
        if (model.toLowerCase().startsWith(mfg.toLowerCase())) {
            return model;
        }
        return mfg + " " + model;
    }

    private static String buildDeviceId(String deviceName) {
        byte[] hash = RcProto.sha256(
                (deviceName + ":" + Build.FINGERPRINT).getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder("android-agent-");
        for (int i = 0; i < 6; i++) {
            sb.append(String.format("%02x", hash[i] & 0xFF));
        }
        return sb.toString();
    }

    private static void runServer(
            int port,
            String token,
            boolean bindAll,
            boolean discover,
            int discoverPort,
            boolean once,
            String deviceId,
            String deviceName)
            throws IOException {
        InetAddress bindAddr = bindAll
                ? InetAddress.getByName("0.0.0.0")
                : InetAddress.getByName("127.0.0.1");

        AtomicBoolean discoveryRunning = new AtomicBoolean(discover);
        Thread discoveryThread = null;
        if (discover) {
            byte[] beaconPayload = encodeDiscoveryBeacon(deviceId, deviceName, port);
            discoveryThread = new Thread(
                    () -> runDiscoveryAdvertiser(beaconPayload, discoverPort, discoveryRunning),
                    "agent-discovery");
            discoveryThread.setDaemon(true);
            discoveryThread.start();
        }

        try (ServerSocket server = new ServerSocket(port, 8, bindAddr)) {
            server.setReuseAddress(true);
            log(
                    "Listening on "
                            + bindAddr.getHostAddress()
                            + ":"
                            + port
                            + " (deviceId="
                            + deviceId
                            + ", deviceName="
                            + deviceName
                            + ", discover="
                            + discover
                            + ", tokenConfigured="
                            + (!token.isEmpty())
                            + ")");
            // Marker line on stdout for ADB launchers watching readiness
            System.out.println("LANREMOTE_AGENT_READY port=" + port + " deviceId=" + deviceId);
            System.out.flush();

            while (true) {
                Socket client = server.accept();
                if (once) {
                    try {
                        handleClient(client, token, deviceId, deviceName);
                    } catch (Throwable t) {
                        log("Client session ended with error: " + t.getMessage());
                    } finally {
                        closeQuietly(client);
                    }
                    break;
                } else {
                    Thread clientThread = new Thread(
                            () -> {
                                try {
                                    handleClient(client, token, deviceId, deviceName);
                                } catch (Throwable t) {
                                    log("Client session ended with error: " + t.getMessage());
                                } finally {
                                    ACTIVE_SESSION_SOCKET.compareAndSet(client, null);
                                    closeQuietly(client);
                                }
                            },
                            "agent-client-" + client.getRemoteSocketAddress());
                    clientThread.setDaemon(true);
                    clientThread.start();
                }
            }
        } finally {
            discoveryRunning.set(false);
            if (discoveryThread != null) {
                discoveryThread.interrupt();
            }
        }
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static byte[] encodeDiscoveryBeacon(String deviceId, String deviceName, int tcpPort) {
        int roleFlags = RcProto.ROLE_HOST | RcProto.ROLE_PRIVILEGED_AGENT;
        String json = "{"
                + "\"device_id\":\"" + escapeJson(deviceId) + "\","
                + "\"device_name\":\"" + escapeJson(deviceName) + "\","
                + "\"platform\":\"android\","
                + "\"role_flags\":" + roleFlags + ","
                + "\"tcp_port\":" + tcpPort + ","
                + "\"capabilities\":" + RcProto.CAP_ALL_ANDROID_AGENT_HOST + ","
                + "\"cert_fingerprint\":\"\""
                + "}";
        byte[] jsonBytes = json.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[4 + jsonBytes.length];
        out[0] = 'R';
        out[1] = 'C';
        out[2] = 'D';
        out[3] = '1';
        System.arraycopy(jsonBytes, 0, out, 4, jsonBytes.length);
        return out;
    }

    private static String escapeJson(String input) {
        if (input == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                    break;
            }
        }
        return sb.toString();
    }

    private static void runDiscoveryAdvertiser(
            byte[] payload, int discoverPort, AtomicBoolean running) {
        DatagramSocket sock = null;
        try {
            sock = new DatagramSocket(null);
            sock.setReuseAddress(true);
            sock.setBroadcast(true);
            sock.bind(new InetSocketAddress(0));
            log("UDP LAN discovery advertiser started on port " + discoverPort);
            while (running.get()) {
                Set<InetAddress> targets = collectBroadcastAddresses();
                for (InetAddress addr : targets) {
                    try {
                        DatagramPacket pkt = new DatagramPacket(payload, payload.length, addr, discoverPort);
                        sock.send(pkt);
                    } catch (IOException ignored) {
                    }
                }
                try {
                    Thread.sleep(DISCOVERY_INTERVAL_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } catch (Throwable t) {
            log("UDP discovery advertiser stopped: " + t.getMessage());
        } finally {
            if (sock != null) {
                sock.close();
            }
        }
    }

    private static Set<InetAddress> collectBroadcastAddresses() {
        Set<InetAddress> targets = new LinkedHashSet<>();
        try {
            java.util.Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces != null) {
                while (ifaces.hasMoreElements()) {
                    NetworkInterface iface = ifaces.nextElement();
                    try {
                        if (!iface.isUp() || iface.isLoopback()) {
                            continue;
                        }
                        for (InterfaceAddress ia : iface.getInterfaceAddresses()) {
                            InetAddress bcast = ia.getBroadcast();
                            if (bcast != null) {
                                targets.add(bcast);
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            targets.add(InetAddress.getByName("255.255.255.255"));
        } catch (Throwable ignored) {
        }
        return targets;
    }

    private static void handleClient(
            Socket socket, String token, String deviceId, String deviceName) throws IOException {
        socket.setTcpNoDelay(true);
        socket.setKeepAlive(true);
        socket.setSoTimeout(15_000);
        log("Client connected from " + socket.getRemoteSocketAddress());

        BufferedInputStream in = new BufferedInputStream(socket.getInputStream(), 64 * 1024);
        BufferedOutputStream out = new BufferedOutputStream(socket.getOutputStream(), 64 * 1024);

        AtomicInteger seqGen = new AtomicInteger(1);
        ScreenStreamer.DisplayInfo display = ScreenStreamer.queryDisplayInfo();

        // 1. Immediately send Hello
        RcProto.HelloMsg hostHello = new RcProto.HelloMsg(
                RcProto.PROTOCOL_VERSION,
                deviceId,
                deviceName,
                RcProto.PLATFORM_ANDROID,
                RcProto.ROLE_HOST | RcProto.ROLE_PRIVILEGED_AGENT,
                RcProto.CAP_ALL_ANDROID_AGENT_HOST,
                display.width,
                display.height,
                display.rotationDeg,
                "");
        writeSyncFrame(out, seqGen.getAndIncrement(), hostHello);

        // 2. Read peer Hello
        RcProto.Frame helloFrame = RcProto.readFrame(in);
        if (!(helloFrame.message instanceof RcProto.HelloMsg)) {
            throw new RcProto.ProtoException("Expected Hello first, got 0x"
                    + Integer.toHexString(helloFrame.message.msgType()));
        }
        RcProto.HelloMsg peerHello = (RcProto.HelloMsg) helloFrame.message;
        if (peerHello.protocolVersion != RcProto.PROTOCOL_VERSION) {
            writeSyncFrame(
                    out,
                    seqGen.getAndIncrement(),
                    new RcProto.DisconnectMsg(1, "Unsupported protocol version: " + peerHello.protocolVersion));
            return;
        }
        log("Peer Hello: deviceId=" + peerHello.deviceId + " name=" + peerHello.deviceName);

        // 3. Send AuthChallenge
        byte[] nonce = new byte[32];
        RANDOM.nextBytes(nonce);
        writeSyncFrame(out, seqGen.getAndIncrement(), new RcProto.AuthChallengeMsg(nonce, !token.isEmpty()));

        // 4. Read and verify AuthResponse
        RcProto.Frame authFrame = RcProto.readFrame(in);
        if (!(authFrame.message instanceof RcProto.AuthResponseMsg)) {
            throw new RcProto.ProtoException("Expected AuthResponse, got 0x"
                    + Integer.toHexString(authFrame.message.msgType()));
        }
        RcProto.AuthResponseMsg authResp = (RcProto.AuthResponseMsg) authFrame.message;
        boolean authed = verifyAuth(authResp, token, nonce);
        if (!authed) {
            log("Auth rejected for client=" + authResp.clientDeviceId + " mode=" + authResp.authMode);
            writeSyncFrame(
                    out,
                    seqGen.getAndIncrement(),
                    new RcProto.AuthResultMsg(false, "Invalid credentials", 0L, 0, new byte[32]));
            return;
        }

        long sessionId = SESSION_ID_GEN.getAndIncrement();
        byte[] sessionToken = new byte[32];
        RANDOM.nextBytes(sessionToken);
        if (ISSUED_TOKENS.size() >= MAX_TRUSTED_TOKENS) {
            ISSUED_TOKENS.clear();
        }
        ISSUED_TOKENS.put(authResp.clientDeviceId, sessionToken);

        // Replace any stale/previous active session cleanly once the new client is authenticated.
        Socket previous = ACTIVE_SESSION_SOCKET.getAndSet(socket);
        if (previous != null && previous != socket) {
            log("Closing previous active session for new authenticated client=" + authResp.clientDeviceId);
            closeQuietly(previous);
        }
        socket.setSoTimeout(0);

        writeSyncFrame(
                out,
                seqGen.getAndIncrement(),
                new RcProto.AuthResultMsg(
                        true, "OK", sessionId, RcProto.CAP_ALL_ANDROID_AGENT_HOST, sessionToken));
        log("Auth accepted: sessionId=" + sessionId + " client=" + authResp.clientDeviceId);

        // 5. Start 4-level priority writer and subsystems
        final ScreenStreamer[] streamerRef = new ScreenStreamer[1];
        PriorityWriter writer = new PriorityWriter(out, seqGen, () -> {
            ScreenStreamer s = streamerRef[0];
            if (s != null) {
                s.requestKeyframe();
            }
        });
        writer.start();

        ScreenStreamer screenStreamer = new ScreenStreamer(writer::enqueue);
        streamerRef[0] = screenStreamer;
        AudioStreamer audioStreamer = new AudioStreamer(writer::enqueue);
        ClipboardService clipboardService = new ClipboardService(deviceId, writer::enqueue);
        InputInjector inputInjector = new InputInjector(display.width, display.height, clipboardService);
        FileService fileService = new FileService(writer::enqueueBlocking);

        clipboardService.start();

        // Send initial DeviceState
        writer.enqueue(
                new RcProto.DeviceStateMsg(
                        display.width, display.height, display.rotationDeg, true, 100));

        try {
            while (!writer.isFailed()) {
                RcProto.Frame frame;
                try {
                    frame = RcProto.readFrame(in);
                } catch (EOFException eof) {
                    log("Client disconnected (EOF)");
                    break;
                }
                RcProto.Message msg = frame.message;
                switch (msg.msgType()) {
                    case RcProto.MSG_PING: {
                        RcProto.PingMsg ping = (RcProto.PingMsg) msg;
                        long serverUs = System.nanoTime() / 1000L;
                        writer.enqueue(new RcProto.PongMsg(ping.clientTimestampUs, serverUs));
                        break;
                    }
                    case RcProto.MSG_STREAM_CONFIG: {
                        RcProto.StreamConfigMsg cfg = (RcProto.StreamConfigMsg) msg;
                        ScreenStreamer.DisplayInfo cur = ScreenStreamer.queryDisplayInfo();
                        inputInjector.updateDisplaySize(cur.width, cur.height);
                        screenStreamer.start(cfg);
                        if (cfg.audioEnabled) {
                            audioStreamer.start();
                        } else {
                            audioStreamer.stop();
                        }
                        break;
                    }
                    case RcProto.MSG_REQUEST_KEYFRAME:
                        screenStreamer.requestKeyframe();
                        break;
                    case RcProto.MSG_TOUCH_EVENT:
                        inputInjector.handleTouch((RcProto.TouchEventMsg) msg);
                        break;
                    case RcProto.MSG_MOUSE_EVENT:
                        inputInjector.handleMouse((RcProto.MouseEventMsg) msg);
                        break;
                    case RcProto.MSG_KEY_EVENT:
                        inputInjector.handleKey((RcProto.KeyEventMsg) msg);
                        break;
                    case RcProto.MSG_TEXT_INPUT:
                        inputInjector.handleTextInput((RcProto.TextInputMsg) msg);
                        break;
                    case RcProto.MSG_SYSTEM_ACTION:
                        inputInjector.handleSystemAction((RcProto.SystemActionMsg) msg);
                        break;
                    case RcProto.MSG_CLIPBOARD_SYNC:
                        clipboardService.handleRemoteSync((RcProto.ClipboardSyncMsg) msg);
                        break;
                    case RcProto.MSG_FILE_LIST_REQ:
                        fileService.handleFileListReq((RcProto.FileListReqMsg) msg);
                        break;
                    case RcProto.MSG_FILE_OP_REQ:
                        fileService.handleFileOpReq((RcProto.FileOpReqMsg) msg);
                        break;
                    case RcProto.MSG_FILE_TRANSFER_INIT:
                        fileService.handleFileTransferInit((RcProto.FileTransferInitMsg) msg);
                        break;
                    case RcProto.MSG_FILE_TRANSFER_CHUNK:
                        fileService.handleFileTransferChunk((RcProto.FileTransferChunkMsg) msg);
                        break;
                    case RcProto.MSG_DISCONNECT: {
                        RcProto.DisconnectMsg d = (RcProto.DisconnectMsg) msg;
                        log("Peer requested Disconnect (code=" + d.code + ", reason=" + d.reason + ")");
                        return;
                    }
                    default:
                        break;
                }
            }
        } finally {
            screenStreamer.stop();
            audioStreamer.stop();
            clipboardService.stop();
            fileService.close();
            writer.stop();
            log("Session " + sessionId + " cleaned up");
        }
    }

    private static boolean verifyAuth(RcProto.AuthResponseMsg resp, String token, byte[] nonce) {
        if (resp.authMode == RcProto.AUTH_MODE_SESSION_TOKEN) {
            byte[] prev = ISSUED_TOKENS.get(resp.clientDeviceId);
            if (prev != null) {
                byte[] expected = RcProto.hmacSha256(prev, nonce);
                if (RcProto.constantTimeEquals(expected, resp.hmacSha256)) {
                    return true;
                }
            }
            for (byte[] candidate : ISSUED_TOKENS.values()) {
                byte[] expected = RcProto.hmacSha256(candidate, nonce);
                if (RcProto.constantTimeEquals(expected, resp.hmacSha256)) {
                    return true;
                }
            }
            return false;
        }

        byte[] keyBytes = token.getBytes(StandardCharsets.UTF_8);
        byte[] expected = RcProto.hmacSha256(keyBytes, nonce);
        if (RcProto.constantTimeEquals(expected, resp.hmacSha256)) {
            return true;
        }
        // If no token was configured on CLI, also allow ADB mode with empty key
        if (token.isEmpty() && resp.authMode == RcProto.AUTH_MODE_ADB_TOKEN) {
            byte[] emptyExpected = RcProto.hmacSha256(new byte[0], nonce);
            return RcProto.constantTimeEquals(emptyExpected, resp.hmacSha256);
        }
        return false;
    }

    private static void writeSyncFrame(OutputStream out, int seq, RcProto.Message msg) throws IOException {
        byte[] encoded = RcProto.encodeFrame(new RcProto.Frame(seq, msg));
        out.write(encoded);
        out.flush();
    }

    /**
     * 4-level priority outbound scheduler (P0 > P1 > P2 with P-frame drop > P3).
     * Guarantees interactive control & telemetry (P0) are never blocked by bulk files (P3)
     * and video congestion drops non-keyframes instead of stalling TCP.
     */
    private static final class PriorityWriter {
        private static final int CAP_P0 = 256;
        private static final int CAP_P1 = 128;
        private static final int CAP_P2 = 32;
        private static final int CAP_P3 = 64;

        private final OutputStream out;
        private final AtomicInteger seqGen;
        private final Runnable onVideoCongestion;

        private final Object lock = new Object();
        private final ArrayDeque<RcProto.Message> q0 = new ArrayDeque<>(CAP_P0);
        private final ArrayDeque<RcProto.Message> q1 = new ArrayDeque<>(CAP_P1);
        private final ArrayDeque<RcProto.Message> q2 = new ArrayDeque<>(CAP_P2);
        private final ArrayDeque<RcProto.Message> q3 = new ArrayDeque<>(CAP_P3);

        private final AtomicBoolean running = new AtomicBoolean(false);
        private final AtomicBoolean failed = new AtomicBoolean(false);
        private boolean congestionKeyframePending = false;
        private Thread writerThread;

        PriorityWriter(OutputStream out, AtomicInteger seqGen, Runnable onVideoCongestion) {
            this.out = out;
            this.seqGen = seqGen;
            this.onVideoCongestion = onVideoCongestion;
        }

        void start() {
            running.set(true);
            writerThread = new Thread(this::writeLoop, "priority-writer");
            writerThread.setDaemon(true);
            writerThread.start();
        }

        boolean isFailed() {
            return failed.get();
        }

        void enqueue(RcProto.Message msg) {
            if (!running.get() || failed.get()) {
                return;
            }
            boolean triggerKeyframe = false;
            synchronized (lock) {
                switch (msg.priority()) {
                    case RcProto.PRIORITY_REALTIME_INPUT:
                        if (q0.size() < CAP_P0) {
                            q0.addLast(msg);
                        }
                        break;
                    case RcProto.PRIORITY_REALTIME_AUDIO_CLIPBOARD:
                        if (q1.size() >= CAP_P1 && msg instanceof RcProto.AudioFrameMsg) {
                            q1.pollFirst();
                        }
                        if (q1.size() < CAP_P1) {
                            q1.addLast(msg);
                        }
                        break;
                    case RcProto.PRIORITY_VIDEO_STREAM:
                        if (msg instanceof RcProto.VideoFrameMsg) {
                            RcProto.VideoFrameMsg vf = (RcProto.VideoFrameMsg) msg;
                            if (vf.isCodecConfig() || vf.isKeyframe()) {
                                if (q2.size() >= CAP_P2) {
                                    dropQueuedPFrames();
                                }
                                if (q2.size() < CAP_P2) {
                                    q2.addLast(vf);
                                    if (vf.isKeyframe()) {
                                        congestionKeyframePending = false;
                                    }
                                }
                            } else {
                                if (q2.size() >= CAP_P2) {
                                    // Drop P-frame on congestion and request an IDR sync frame
                                    if (!congestionKeyframePending) {
                                        congestionKeyframePending = true;
                                        triggerKeyframe = true;
                                    }
                                } else {
                                    q2.addLast(vf);
                                }
                            }
                        } else if (q2.size() < CAP_P2) {
                            q2.addLast(msg);
                        }
                        break;
                    default:
                        if (q3.size() < CAP_P3) {
                            q3.addLast(msg);
                        }
                        break;
                }
                lock.notifyAll();
            }
            if (triggerKeyframe && onVideoCongestion != null) {
                onVideoCongestion.run();
            }
        }

        /** Backpressure-aware enqueue for bulk P3 file chunks so downloads pace cleanly. */
        void enqueueBlocking(RcProto.Message msg) {
            if (!running.get() || failed.get()) {
                return;
            }
            if (msg.priority() != RcProto.PRIORITY_BULK_FILE) {
                enqueue(msg);
                return;
            }
            synchronized (lock) {
                while (running.get() && !failed.get() && q3.size() >= CAP_P3) {
                    try {
                        lock.wait(100);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                if (running.get() && !failed.get()) {
                    q3.addLast(msg);
                    lock.notifyAll();
                }
            }
        }

        private void dropQueuedPFrames() {
            Iterator<RcProto.Message> it = q2.iterator();
            while (it.hasNext()) {
                RcProto.Message m = it.next();
                if (m instanceof RcProto.VideoFrameMsg) {
                    RcProto.VideoFrameMsg vf = (RcProto.VideoFrameMsg) m;
                    if (!vf.isCodecConfig() && !vf.isKeyframe()) {
                        it.remove();
                    }
                }
            }
        }

        private void writeLoop() {
            while (running.get()) {
                RcProto.Message next;
                boolean queueEmptyAfter;
                synchronized (lock) {
                    while (running.get()
                            && q0.isEmpty()
                            && q1.isEmpty()
                            && q2.isEmpty()
                            && q3.isEmpty()) {
                        try {
                            lock.wait(250);
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                    if (!running.get()) {
                        break;
                    }
                    if (!q0.isEmpty()) {
                        next = q0.pollFirst();
                    } else if (!q1.isEmpty()) {
                        next = q1.pollFirst();
                    } else if (!q2.isEmpty()) {
                        next = q2.pollFirst();
                    } else {
                        next = q3.pollFirst();
                        lock.notifyAll(); // Wake P3 producer waiting for space
                    }
                    queueEmptyAfter = q0.isEmpty() && q1.isEmpty() && q2.isEmpty() && q3.isEmpty();
                }

                if (next == null) {
                    continue;
                }
                try {
                    byte[] encoded = RcProto.encodeFrame(new RcProto.Frame(seqGen.getAndIncrement(), next));
                    out.write(encoded);
                    if (queueEmptyAfter || next.priority() <= RcProto.PRIORITY_VIDEO_STREAM) {
                        out.flush();
                    }
                } catch (IOException e) {
                    failed.set(true);
                    synchronized (lock) {
                        lock.notifyAll();
                    }
                    break;
                }
            }
        }

        void stop() {
            running.set(false);
            synchronized (lock) {
                lock.notifyAll();
            }
            if (writerThread != null) {
                writerThread.interrupt();
                try {
                    writerThread.join(1000);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                writerThread = null;
            }
        }
    }
}
