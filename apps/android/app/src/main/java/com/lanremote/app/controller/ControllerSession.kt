package com.lanremote.app.controller

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import com.lanremote.app.LanRemoteApp
import com.lanremote.app.net.ClientAuth
import com.lanremote.app.net.PriorityConnection
import com.lanremote.app.proto.Capabilities
import com.lanremote.app.proto.FileDirection
import com.lanremote.app.proto.FileEntry
import com.lanremote.app.proto.FileOpType
import com.lanremote.app.proto.KeyAction
import com.lanremote.app.proto.MouseAction
import com.lanremote.app.proto.MouseButton
import com.lanremote.app.proto.Platform
import com.lanremote.app.proto.RcMessage
import com.lanremote.app.proto.RcProtoConstants
import com.lanremote.app.proto.RoleFlags
import com.lanremote.app.proto.SystemActionType
import com.lanremote.app.proto.TouchAction
import com.lanremote.app.proto.VideoCodec
import com.lanremote.app.security.RcSecurity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

enum class ConnectionState {
    IDLE,
    CONNECTING,
    CONNECTED,
    DISCONNECTED,
    ERROR
}

enum class InputMode {
    DIRECT_TOUCH,
    VIRTUAL_TRACKPAD
}

data class ControllerTelemetry(
    val state: ConnectionState = ConnectionState.IDLE,
    val host: String = "",
    val port: Int = RcProtoConstants.DEFAULT_TCP_PORT,
    val peerDeviceId: String = "",
    val peerDeviceName: String = "",
    val peerPlatform: Platform = Platform.UNKNOWN,
    val peerFingerprint: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val fps: Int = 0,
    val rttMs: Long = 0,
    val framesReceived: Long = 0,
    val framesRendered: Long = 0,
    val audioMuted: Boolean = false,
    val inputMode: InputMode = InputMode.DIRECT_TOUCH,
    val errorMessage: String? = null,
    val currentRemotePath: String = "/",
    val remoteFiles: List<FileEntry> = emptyList(),
    val fileStatusMessage: String? = null
)

/**
 * Full Controller session connecting to Windows Host, Android App Host, or Android Privileged Agent.
 */
class ControllerSession(private val context: Context) : Closeable {
    companion object {
        private const val TAG = "RC_APP"
    }

    private val _telemetry = MutableStateFlow(ControllerTelemetry())
    val telemetry: StateFlow<ControllerTelemetry> = _telemetry.asStateFlow()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val reqIdGen = AtomicInteger(1)
    private val transferIdGen = AtomicLong(1L)
    private val framesRecvCounter = AtomicLong(0L)
    private val fpsWindowFrames = AtomicInteger(0)
    @Volatile
    private var fpsWindowStartMs = System.currentTimeMillis()

    @Volatile
    private var connection: PriorityConnection? = null
    private var readerThread: Thread? = null
    private var pingThread: Thread? = null

    private var lastClipboardHash: ByteArray? = null
    private var clipboardListener: ClipboardManager.OnPrimaryClipChangedListener? = null

    private data class ActiveDownload(
        val localFile: File,
        val out: FileOutputStream,
        val digest: MessageDigest
    )

    private data class PendingUpload(
        val localFile: File,
        val remotePath: String,
        val sha256: ByteArray
    )

    private val activeDownloads = ConcurrentHashMap<Long, ActiveDownload>()
    private val pendingUploads = ConcurrentHashMap<Long, PendingUpload>()

    private val videoDecoder = VideoDecoder(
        onRenderedFrame = { count, w, h ->
            updateTelemetry {
                it.copy(
                    framesRendered = count,
                    width = if (w > 0) w else it.width,
                    height = if (h > 0) h else it.height
                )
            }
        },
        onRequestKeyframe = {
            requestKeyframe()
        }
    )

    private val audioPlayer = AudioPlayer()

    fun attachSurface(surface: Surface?) {
        videoDecoder.attachSurface(surface)
    }

    fun setInputMode(mode: InputMode) {
        updateTelemetry { it.copy(inputMode = mode) }
    }

    fun setAudioMuted(muted: Boolean) {
        audioPlayer.setMuted(muted)
        updateTelemetry { it.copy(audioMuted = muted) }
    }

    fun connect(
        host: String,
        port: Int,
        pin: String,
        useTls: Boolean = true,
        expectedFingerprint: String? = null,
        adbToken: String? = null
    ) {
        disconnect()
        running.set(true)
        framesRecvCounter.set(0)
        fpsWindowFrames.set(0)
        fpsWindowStartMs = System.currentTimeMillis()

        updateTelemetry {
            ControllerTelemetry(
                state = ConnectionState.CONNECTING,
                host = host,
                port = port
            )
        }

        readerThread = Thread({
            runSessionLoop(host, port, pin, useTls, expectedFingerprint, adbToken)
        }, "rc-controller-session").apply {
            isDaemon = true
            start()
        }
    }

    private fun runSessionLoop(
        host: String,
        port: Int,
        pin: String,
        useTls: Boolean,
        expectedFingerprint: String?,
        adbToken: String?
    ) {
        val app = context.applicationContext as LanRemoteApp
        try {
            val (socket, peerFp) = if (useTls) {
                RcSecurity.connectTls(host, port, expectedFingerprint)
            } else {
                val plain = Socket().apply {
                    tcpNoDelay = true
                    connect(InetSocketAddress(host, port), 10_000)
                }
                plain to ""
            }

            val conn = PriorityConnection(socket, peerFp)
            connection = conn

            val dm = context.resources.displayMetrics
            val localHello = RcMessage.Hello(
                protocolVersion = RcProtoConstants.PROTOCOL_VERSION,
                deviceId = app.deviceId,
                deviceName = app.deviceName,
                platform = Platform.ANDROID,
                roleFlags = RoleFlags.HOST or RoleFlags.CONTROLLER,
                capabilities = Capabilities.ALL_ANDROID_APP_HOST,
                screenWidth = dm.widthPixels,
                screenHeight = dm.heightPixels,
                rotation = 0,
                certFingerprint = app.identity.fingerprint
            )

            val savedToken = if (adbToken.isNullOrEmpty() && pin.isEmpty()) {
                val match = app.connectionHistoryStore.findMatch(null, host, port)
                val peer = match?.let { app.trustedPeerStore.get(it.id) }
                peer?.sessionTokenBytes()
            } else {
                null
            }

            val auth: ClientAuth = when {
                !adbToken.isNullOrEmpty() -> ClientAuth.AdbToken(adbToken)
                pin.isNotEmpty() -> ClientAuth.Pin(pin)
                savedToken != null -> ClientAuth.SessionToken(savedToken)
                else -> ClientAuth.Pin("")
            }

            val outcome = conn.clientHandshake(localHello, auth)
            if (useTls && peerFp.isNotEmpty()) {
                app.trustedPeerStore.verifyFingerprint(outcome.peerHello.deviceId, peerFp)
                app.trustedPeerStore.trustPeer(
                    deviceId = outcome.peerHello.deviceId,
                    deviceName = outcome.peerHello.deviceName,
                    fingerprint = peerFp,
                    sessionToken = outcome.authResult.sessionToken
                )
            }

            val resolvedFp = peerFp.ifEmpty { outcome.peerHello.certFingerprint }
            app.connectionHistoryStore.recordConnection(
                peerDeviceId = outcome.peerHello.deviceId,
                peerDeviceName = outcome.peerHello.deviceName,
                host = host,
                port = port,
                pin = pin,
                useTls = useTls,
                platform = outcome.peerHello.platform,
                fingerprint = resolvedFp
            )

            // Default to professional Pointer (Trackpad) mode on Windows PC (like ToDesk / Microsoft RD)
            // so 1-finger swipe moves the cursor smoothly without finger occlusion, and native Direct Touch on Android.
            val defaultMode = if (outcome.peerHello.platform == Platform.WINDOWS) {
                InputMode.VIRTUAL_TRACKPAD
            } else {
                InputMode.DIRECT_TOUCH
            }

            updateTelemetry {
                it.copy(
                    state = ConnectionState.CONNECTED,
                    peerDeviceId = outcome.peerHello.deviceId,
                    peerDeviceName = outcome.peerHello.deviceName,
                    peerPlatform = outcome.peerHello.platform,
                    peerFingerprint = resolvedFp,
                    width = outcome.peerHello.screenWidth,
                    height = outcome.peerHello.screenHeight,
                    inputMode = defaultMode,
                    errorMessage = null
                )
            }

            startAutoClipboardSync()

            Log.i(
                TAG,
                "RC_APP: CONNECTED host=$host port=$port peer=${outcome.peerHello.deviceId} " +
                    "name=${outcome.peerHello.deviceName} platform=${outcome.peerHello.platform}"
            )

            // Request highest-quality 1080p60 12Mbps H.264 stream (1920x1080 for landscape/Windows, 1080x1920 for portrait Android)
            val isPortraitPeer = outcome.peerHello.screenHeight > outcome.peerHello.screenWidth &&
                outcome.peerHello.platform != Platform.WINDOWS
            val reqWidth = if (isPortraitPeer) 1080 else 1920
            val reqHeight = if (isPortraitPeer) 1920 else 1080
            conn.send(
                RcMessage.StreamConfig(
                    codec = VideoCodec.H264,
                    width = reqWidth,
                    height = reqHeight,
                    fps = 60,
                    bitrateKbps = 12000,
                    audioEnabled = true,
                    rotationLock = 0
                )
            )
            conn.send(RcMessage.RequestKeyframe(0))

            startPingLoop(conn)

            while (running.get() && !conn.isClosed) {
                val frame = conn.readFrame()
                handleIncoming(conn, frame.message)
            }
            if (running.get()) {
                updateTelemetry { it.copy(state = ConnectionState.DISCONNECTED) }
            }
        } catch (t: Throwable) {
            if (running.get()) {
                Log.e(TAG, "RC_APP: CONTROLLER_ERROR ${t.message}", t)
                updateTelemetry {
                    it.copy(
                        state = ConnectionState.ERROR,
                        errorMessage = t.message ?: "Connection failed"
                    )
                }
            }
        } finally {
            running.set(false)
            stopAutoClipboardSync()
            pingThread?.interrupt()
            connection?.close()
            connection = null
            cleanupTransfers()
        }
    }

    private fun startPingLoop(conn: PriorityConnection) {
        pingThread = Thread({
            while (running.get() && !conn.isClosed) {
                runCatching {
                    conn.send(RcMessage.Ping(PriorityConnection.nowMicros()))
                }
                try {
                    Thread.sleep(2000L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "rc-controller-ping").apply {
            isDaemon = true
            start()
        }
    }

    private fun handleIncoming(conn: PriorityConnection, msg: RcMessage) {
        when (msg) {
            is RcMessage.VideoFrame -> {
                val total = framesRecvCounter.incrementAndGet()
                val winCount = fpsWindowFrames.incrementAndGet()
                val now = System.currentTimeMillis()
                val elapsed = now - fpsWindowStartMs
                if (elapsed >= 1000L) {
                    val fps = ((winCount * 1000L) / elapsed).toInt()
                    fpsWindowFrames.set(0)
                    fpsWindowStartMs = now
                    updateTelemetry {
                        it.copy(
                            fps = fps,
                            framesReceived = total,
                            width = if (msg.width > 0) msg.width else it.width,
                            height = if (msg.height > 0) msg.height else it.height
                        )
                    }
                } else if (total == 1L) {
                    updateTelemetry {
                        it.copy(
                            framesReceived = total,
                            width = if (msg.width > 0) msg.width else it.width,
                            height = if (msg.height > 0) msg.height else it.height
                        )
                    }
                }
                videoDecoder.decode(msg)
            }
            is RcMessage.AudioFrame -> {
                audioPlayer.play(msg)
            }
            is RcMessage.Pong -> {
                val rttUs = (PriorityConnection.nowMicros() - msg.clientTimestampUs).coerceAtLeast(0L)
                conn.stats.lastRttUs.set(rttUs)
                updateTelemetry { it.copy(rttMs = rttUs / 1000L) }
            }
            is RcMessage.Ping -> {
                conn.send(RcMessage.Pong(msg.clientTimestampUs, PriorityConnection.nowMicros()))
            }
            is RcMessage.DeviceState -> {
                updateTelemetry {
                    it.copy(
                        width = if (msg.width > 0) msg.width else it.width,
                        height = if (msg.height > 0) msg.height else it.height
                    )
                }
            }
            is RcMessage.ClipboardSync -> {
                val app = context.applicationContext as LanRemoteApp
                if (msg.originId != app.deviceId) {
                    applyRemoteClipboard(msg)
                }
            }
            is RcMessage.FileListResp -> {
                updateTelemetry {
                    it.copy(
                        remoteFiles = if (msg.ok) msg.entries else it.remoteFiles,
                        fileStatusMessage = if (msg.ok) null else msg.error
                    )
                }
            }
            is RcMessage.FileOpResp -> {
                updateTelemetry {
                    it.copy(fileStatusMessage = if (msg.ok) "Operation succeeded" else msg.error)
                }
                if (msg.ok) {
                    listDir(_telemetry.value.currentRemotePath)
                }
            }
            is RcMessage.FileTransferAck -> {
                val pending = pendingUploads.remove(msg.transferId)
                if (pending != null) {
                    if (msg.accepted) {
                        Thread({ streamUpload(conn, msg.transferId, pending, msg.resumeOffset) }, "rc-ctrl-ul").apply {
                            isDaemon = true
                            start()
                        }
                    } else {
                        updateTelemetry { it.copy(fileStatusMessage = "Upload rejected: ${msg.error}") }
                    }
                } else if (!msg.accepted) {
                    activeDownloads.remove(msg.transferId)?.let { runCatching { it.out.close() } }
                    updateTelemetry { it.copy(fileStatusMessage = "Download rejected: ${msg.error}") }
                }
            }
            is RcMessage.FileTransferChunk -> {
                val dl = activeDownloads[msg.transferId] ?: return
                try {
                    dl.out.write(msg.data)
                    dl.digest.update(msg.data)
                    if (msg.isLast) {
                        dl.out.flush()
                        dl.out.close()
                        activeDownloads.remove(msg.transferId)
                        updateTelemetry { it.copy(fileStatusMessage = "Saved to ${dl.localFile.name}") }
                    }
                } catch (t: Throwable) {
                    activeDownloads.remove(msg.transferId)
                    runCatching { dl.out.close() }
                    updateTelemetry { it.copy(fileStatusMessage = "Download error: ${t.message}") }
                }
            }
            is RcMessage.FileTransferDone -> {
                activeDownloads.remove(msg.transferId)?.let { runCatching { it.out.close() } }
                updateTelemetry {
                    it.copy(
                        fileStatusMessage = if (msg.ok) {
                            "Transfer completed"
                        } else {
                            "Transfer failed: ${msg.error}"
                        }
                    )
                }
                if (msg.ok) {
                    listDir(_telemetry.value.currentRemotePath)
                }
            }
            is RcMessage.Disconnect -> {
                updateTelemetry {
                    it.copy(state = ConnectionState.DISCONNECTED, errorMessage = msg.reason)
                }
                conn.close()
            }
            else -> Unit
        }
    }

    private fun applyRemoteClipboard(msg: RcMessage.ClipboardSync) {
        if (lastClipboardHash != null && MessageDigest.isEqual(lastClipboardHash, msg.contentHash)) {
            return
        }
        lastClipboardHash = msg.contentHash
        mainHandler.post {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@post
            cm.setPrimaryClip(ClipData.newPlainText("lan-remote", msg.text))
        }
    }

    fun sendTouch(action: TouchAction, pointerId: Int, xNorm: Float, yNorm: Float, pressure: Float = 1f) {
        val t = _telemetry.value
        sendAsync(
            RcMessage.TouchEvent(
                action = action,
                pointerId = pointerId,
                xNorm = xNorm.coerceIn(0f, 1f),
                yNorm = yNorm.coerceIn(0f, 1f),
                pressure = pressure.coerceIn(0f, 1f),
                screenW = t.width.coerceAtLeast(1),
                screenH = t.height.coerceAtLeast(1)
            )
        )
    }

    fun sendMouse(
        action: MouseAction,
        button: MouseButton = MouseButton.NONE,
        x: Float = 0f,
        y: Float = 0f,
        deltaX: Int = 0,
        deltaY: Int = 0
    ) {
        sendAsync(RcMessage.MouseEvent(action, button, x, y, deltaX, deltaY))
    }

    fun sendMouseClick(button: MouseButton, xNorm: Float? = null, yNorm: Float? = null) {
        if (xNorm != null && yNorm != null) {
            sendMouse(MouseAction.MOVE_ABS, MouseButton.NONE, xNorm.coerceIn(0f, 1f), yNorm.coerceIn(0f, 1f))
        }
        val x = xNorm?.coerceIn(0f, 1f) ?: 0f
        val y = yNorm?.coerceIn(0f, 1f) ?: 0f
        sendMouse(MouseAction.BUTTON_DOWN, button, x, y)
        sendMouse(MouseAction.BUTTON_UP, button, x, y)
    }

    fun sendMouseDoubleClick(xNorm: Float? = null, yNorm: Float? = null) {
        sendMouseClick(MouseButton.LEFT, xNorm, yNorm)
        sendMouseClick(MouseButton.LEFT, xNorm, yNorm)
    }

    private fun startAutoClipboardSync() {
        mainHandler.post {
            stopAutoClipboardSyncOnMain()
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@post
            val listener = ClipboardManager.OnPrimaryClipChangedListener {
                if (!running.get()) return@OnPrimaryClipChangedListener
                val clip = cm.primaryClip ?: return@OnPrimaryClipChangedListener
                if (clip.itemCount <= 0) return@OnPrimaryClipChangedListener
                val text = clip.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                if (text.isEmpty()) return@OnPrimaryClipChangedListener
                val app = context.applicationContext as LanRemoteApp
                val msg = RcMessage.ClipboardSync.fromText(app.deviceId, text)
                if (lastClipboardHash != null && MessageDigest.isEqual(lastClipboardHash, msg.contentHash)) {
                    return@OnPrimaryClipChangedListener
                }
                lastClipboardHash = msg.contentHash
                sendAsync(msg)
            }
            clipboardListener = listener
            runCatching { cm.addPrimaryClipChangedListener(listener) }
        }
    }

    private fun stopAutoClipboardSync() {
        mainHandler.post { stopAutoClipboardSyncOnMain() }
    }

    private fun stopAutoClipboardSyncOnMain() {
        val listener = clipboardListener ?: return
        clipboardListener = null
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        runCatching { cm.removePrimaryClipChangedListener(listener) }
    }

    fun sendKey(action: KeyAction, hidKeyCode: Int, modifiers: Int = 0, repeat: Boolean = false) {
        sendAsync(RcMessage.KeyEvent(action, hidKeyCode, modifiers, repeat))
    }

    fun tapKey(hidKeyCode: Int, modifiers: Int = 0) {
        sendKey(KeyAction.DOWN, hidKeyCode, modifiers, false)
        sendKey(KeyAction.UP, hidKeyCode, modifiers, false)
    }

    fun sendText(text: String) {
        if (text.isEmpty()) return
        sendAsync(RcMessage.TextInput(text))
    }

    fun sendSystemAction(action: SystemActionType) {
        sendAsync(RcMessage.SystemAction(action))
    }

    fun sendClipboardFromLocal() {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = cm.primaryClip ?: return
        if (clip.itemCount <= 0) return
        val text = clip.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
        if (text.isNotEmpty()) {
            sendClipboard(text)
        }
    }

    fun sendClipboard(text: String) {
        val app = context.applicationContext as LanRemoteApp
        val msg = RcMessage.ClipboardSync.fromText(app.deviceId, text)
        lastClipboardHash = msg.contentHash
        sendAsync(msg)
    }

    fun requestKeyframe() {
        sendAsync(RcMessage.RequestKeyframe(0))
    }

    fun listDir(path: String) {
        val normalized = path.ifBlank { "/" }
        updateTelemetry { it.copy(currentRemotePath = normalized, fileStatusMessage = "Loading...") }
        sendAsync(RcMessage.FileListReq(reqIdGen.incrementAndGet(), normalized))
    }

    fun makeDir(path: String) {
        sendAsync(RcMessage.FileOpReq(reqIdGen.incrementAndGet(), FileOpType.MK_DIR, path))
    }

    fun deleteRemotePath(path: String) {
        sendAsync(RcMessage.FileOpReq(reqIdGen.incrementAndGet(), FileOpType.DELETE, path))
    }

    fun uploadFile(localFile: File, remotePath: String) {
        if (!localFile.isFile) {
            updateTelemetry { it.copy(fileStatusMessage = "Local file not found") }
            return
        }
        Thread({
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                FileInputStream(localFile).use { fis ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val r = fis.read(buf)
                        if (r <= 0) break
                        digest.update(buf, 0, r)
                    }
                }
                val sha = digest.digest()
                val tid = transferIdGen.incrementAndGet()
                pendingUploads[tid] = PendingUpload(localFile, remotePath, sha)
                updateTelemetry { it.copy(fileStatusMessage = "Uploading ${localFile.name}...") }
                connection?.send(
                    RcMessage.FileTransferInit(
                        transferId = tid,
                        direction = FileDirection.UPLOAD,
                        remotePath = remotePath,
                        totalSize = localFile.length(),
                        offset = 0L,
                        sha256 = sha
                    )
                )
            } catch (t: Throwable) {
                updateTelemetry { it.copy(fileStatusMessage = "Upload error: ${t.message}") }
            }
        }, "rc-ctrl-ul-init").apply {
            isDaemon = true
            start()
        }
    }

    fun downloadFile(remotePath: String, localDir: File) {
        val fileName = remotePath.trimEnd('/').substringAfterLast('/').ifBlank { "download.bin" }
        localDir.mkdirs()
        val dest = File(localDir, fileName)
        val tid = transferIdGen.incrementAndGet()
        try {
            activeDownloads[tid] = ActiveDownload(
                localFile = dest,
                out = FileOutputStream(dest),
                digest = MessageDigest.getInstance("SHA-256")
            )
            updateTelemetry { it.copy(fileStatusMessage = "Downloading $fileName...") }
            sendAsync(
                RcMessage.FileTransferInit(
                    transferId = tid,
                    direction = FileDirection.DOWNLOAD,
                    remotePath = remotePath,
                    totalSize = 0L,
                    offset = 0L,
                    sha256 = ByteArray(32)
                )
            )
        } catch (t: Throwable) {
            updateTelemetry { it.copy(fileStatusMessage = "Download init error: ${t.message}") }
        }
    }

    private fun streamUpload(
        conn: PriorityConnection,
        transferId: Long,
        upload: PendingUpload,
        startOffset: Long
    ) {
        try {
            val total = upload.localFile.length()
            FileInputStream(upload.localFile).use { fis ->
                if (startOffset > 0) fis.skip(startOffset)
                val buf = ByteArray(RcProtoConstants.FILE_CHUNK_SIZE)
                var offset = startOffset
                while (!conn.isClosed) {
                    val read = fis.read(buf)
                    if (read < 0) {
                        if (offset == startOffset) {
                            conn.send(RcMessage.FileTransferChunk(transferId, offset, true, ByteArray(0)))
                        }
                        break
                    }
                    val nextOffset = offset + read
                    val isLast = nextOffset >= total
                    conn.send(RcMessage.FileTransferChunk(transferId, offset, isLast, buf.copyOf(read)))
                    offset = nextOffset
                    if (isLast) break
                }
            }
        } catch (t: Throwable) {
            updateTelemetry { it.copy(fileStatusMessage = "Upload stream error: ${t.message}") }
        }
    }

    private fun sendAsync(msg: RcMessage) {
        val conn = connection ?: return
        runCatching { conn.send(msg) }
    }

    private fun updateTelemetry(transform: (ControllerTelemetry) -> ControllerTelemetry) {
        _telemetry.value = transform(_telemetry.value)
    }

    private fun cleanupTransfers() {
        for ((_, dl) in activeDownloads) {
            runCatching { dl.out.close() }
        }
        activeDownloads.clear()
        pendingUploads.clear()
    }

    fun disconnect() {
        running.set(false)
        stopAutoClipboardSync()
        pingThread?.interrupt()
        pingThread = null
        connection?.let { c ->
            runCatching { c.trySend(RcMessage.Disconnect(0, "user disconnect")) }
            c.close()
        }
        connection = null
        readerThread?.interrupt()
        readerThread = null
        cleanupTransfers()
        updateTelemetry { it.copy(state = ConnectionState.DISCONNECTED) }
    }

    override fun close() {
        disconnect()
        videoDecoder.close()
        audioPlayer.close()
    }
}
