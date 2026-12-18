package com.lanremote.app.host

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import com.lanremote.app.LanRemoteApp
import com.lanremote.app.MainActivity
import com.lanremote.app.net.DiscoveryAdvertiser
import com.lanremote.app.net.LanUtils
import com.lanremote.app.net.PriorityConnection
import com.lanremote.app.net.ServerAuthPolicy
import com.lanremote.app.proto.Capabilities
import com.lanremote.app.proto.DiscoveryBeacon
import com.lanremote.app.proto.MouseAction
import com.lanremote.app.proto.MouseButton
import com.lanremote.app.proto.Platform
import com.lanremote.app.proto.RcMessage
import com.lanremote.app.proto.RcProtoConstants
import com.lanremote.app.proto.RoleFlags
import com.lanremote.app.proto.SystemActionType
import com.lanremote.app.proto.TouchAction
import com.lanremote.app.security.DeviceIdentity
import com.lanremote.app.security.RcSecurity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocket

data class ConnectedControllerInfo(
    val sessionId: Long,
    val deviceId: String,
    val deviceName: String,
    val platform: Platform
)

data class HostUiState(
    val isRunning: Boolean = false,
    val localIp: String = "127.0.0.1",
    val port: Int = RcProtoConstants.DEFAULT_TCP_PORT,
    val pin: String = "",
    val useTls: Boolean = true,
    val certFingerprint: String = "",
    val hasMediaProjection: Boolean = false,
    val connectedPeers: List<ConnectedControllerInfo> = emptyList(),
    val lastError: String? = null
)

/**
 * Foreground service hosting the TLS 1.3 (or plain TCP) LAN Remote server,
 * UDP discovery advertiser, H.264 MediaCodec encoder, AudioPlaybackCapture,
 * file service, clipboard sync, and input dispatcher.
 */
class HostService : Service() {

    private val running = AtomicBoolean(false)
    private val clients = CopyOnWriteArrayList<ClientHandle>()
    private val mainHandler = Handler(Looper.getMainLooper())

    private data class ClientHandle(
        val info: ConnectedControllerInfo,
        val conn: PriorityConnection
    )

    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var advertiser: DiscoveryAdvertiser? = null
    @Volatile
    private var mediaProjection: MediaProjection? = null
    @Volatile
    private var screenEncoder: ScreenEncoder? = null
    @Volatile
    private var audioCapture: AudioCapture? = null
    @Volatile
    private var fileHandler: HostFileHandler? = null

    private var acceptThread: Thread? = null
    private var currentPort: Int = RcProtoConstants.DEFAULT_TCP_PORT
    private var currentPin: String = ""
    private var currentUseTls: Boolean = true
    private var lastClipboardHash: ByteArray? = null
    private var clipboardListener: ClipboardManager.OnPrimaryClipChangedListener? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopHost()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_ATTACH_PROJECTION -> {
                val resultCode = intent.getIntExtra(EXTRA_PROJECTION_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_PROJECTION_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_PROJECTION_DATA)
                }
                if (resultCode == Activity.RESULT_OK && resultData != null) {
                    attachProjection(resultCode, resultData)
                }
                return START_STICKY
            }
            else -> {
                val port = intent?.getIntExtra(EXTRA_PORT, RcProtoConstants.DEFAULT_TCP_PORT)
                    ?: RcProtoConstants.DEFAULT_TCP_PORT
                val pin = intent?.getStringExtra(EXTRA_PIN)?.takeIf { it.isNotBlank() }
                    ?: RcSecurity.generatePin()
                val useTls = intent?.getBooleanExtra(EXTRA_USE_TLS, true) ?: true
                val projCode = intent?.getIntExtra(EXTRA_PROJECTION_RESULT_CODE, Activity.RESULT_CANCELED)
                    ?: Activity.RESULT_CANCELED
                val projData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent?.getParcelableExtra(EXTRA_PROJECTION_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent?.getParcelableExtra(EXTRA_PROJECTION_DATA)
                }
                startHost(port, pin, useTls, projCode, projData)
                return START_STICKY
            }
        }
    }

    private fun startForegroundCompat(hasProjection: Boolean, text: String) {
        createNotificationChannel()
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("LAN Remote Host Active")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val fgsType = if (hasProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
            startForeground(NOTIFICATION_ID, notification, fgsType)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "LAN Remote Host",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
    }

    private fun startHost(
        port: Int,
        pin: String,
        useTls: Boolean,
        projResultCode: Int,
        projResultData: Intent?
    ) {
        if (running.get()) {
            stopHost()
        }

        val hasProj = projResultCode == Activity.RESULT_OK && projResultData != null
        startForegroundCompat(hasProj, "Listening on port $port | PIN: $pin")

        val app = application as LanRemoteApp
        val identity = app.identity
        currentPort = port
        currentPin = pin
        currentUseTls = useTls

        val rootDir = File(getExternalFilesDir(null) ?: filesDir, "shared").apply {
            mkdirs()
            val readme = File(this, "README.txt")
            if (!readme.exists()) {
                readme.writeText("LAN Remote Android Host shared directory.\n")
            }
        }
        fileHandler = HostFileHandler(
            rootDir = rootDir,
            externalRoot = Environment.getExternalStorageDirectory()
        )

        if (projResultCode == Activity.RESULT_OK && projResultData != null) {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = mpm.getMediaProjection(projResultCode, projResultData)
        }

        try {
            val server = if (useTls) {
                RcSecurity.createTlsServerSocket(identity, port)
            } else {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(port))
                }
            }
            serverSocket = server
            running.set(true)

            val localIp = LanUtils.getLocalIpv4Address()
            val beacon = DiscoveryBeacon(
                deviceId = app.deviceId,
                deviceName = app.deviceName,
                platform = "android",
                roleFlags = RoleFlags.HOST or RoleFlags.CONTROLLER,
                tcpPort = port,
                capabilities = Capabilities.ALL_ANDROID_APP_HOST,
                certFingerprint = identity.fingerprint
            )
            advertiser = DiscoveryAdvertiser(beacon)

            startClipboardObserver(app.deviceId)
            restartMediaPipelines(1080, 1920, 60, 12000)

            _state.value = HostUiState(
                isRunning = true,
                localIp = localIp,
                port = port,
                pin = pin,
                useTls = useTls,
                certFingerprint = identity.fingerprint,
                hasMediaProjection = mediaProjection != null,
                connectedPeers = emptyList(),
                lastError = null
            )

            Log.i(
                TAG,
                "RC_APP: HOST_STARTED port=$port tls=$useTls ip=$localIp fp=${identity.fingerprint}"
            )

            acceptThread = Thread({ runAcceptLoop(server, identity) }, "rc-host-accept").apply {
                isDaemon = true
                start()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start HostService: ${t.message}", t)
            _state.value = _state.value.copy(isRunning = false, lastError = t.message)
            stopHost()
        }
    }

    private fun attachProjection(resultCode: Int, resultData: Intent) {
        try {
            startForegroundCompat(true, "Screen sharing on port $currentPort | PIN: $currentPin")
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            runCatching { mediaProjection?.stop() }
            mediaProjection = mpm.getMediaProjection(resultCode, resultData)
            if (running.get()) {
                restartMediaPipelines(1080, 1920, 60, 12000)
                _state.value = _state.value.copy(
                    hasMediaProjection = mediaProjection != null,
                    lastError = if (mediaProjection != null) null else _state.value.lastError
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to attach MediaProjection: ${t.message}", t)
            mediaProjection = null
            _state.value = _state.value.copy(
                hasMediaProjection = false,
                lastError = "MediaProjection error: ${t.message}"
            )
        }
    }

    private fun computeTargetDimensions(reqWidth: Int, reqHeight: Int, hasProjection: Boolean): Pair<Int, Int> {
        val dm = resources.displayMetrics
        val (rawW, rawH) = if (hasProjection && dm.widthPixels > 0 && dm.heightPixels > 0) {
            // Preserve the device's real screen aspect ratio fitted within the requested max dimension.
            val maxLongEdge = maxOf(reqWidth, reqHeight).takeIf { it > 0 }?.coerceIn(480, 1920) ?: 1920
            val srcLong = maxOf(dm.widthPixels, dm.heightPixels).toFloat()
            val scale = (maxLongEdge / srcLong).coerceAtMost(1f)
            Pair(
                (dm.widthPixels * scale).toInt().coerceAtLeast(320),
                (dm.heightPixels * scale).toInt().coerceAtLeast(320)
            )
        } else {
            val fw = if (reqWidth > 0) reqWidth else dm.widthPixels.coerceAtMost(1080)
            val fh = if (reqHeight > 0) reqHeight else dm.heightPixels.coerceAtMost(1920)
            Pair(fw, fh)
        }
        return Pair(
            ScreenEncoder.align16(rawW.coerceIn(320, 1920)),
            ScreenEncoder.align16(rawH.coerceIn(320, 1920))
        )
    }

    private fun handleProjectionStoppedBySystem() {
        Thread({
            synchronized(this@HostService) {
                if (!running.get()) return@synchronized
                Log.w(TAG, "RC_APP: Clearing revoked MediaProjection and switching to fallback canvas")
                mediaProjection = null
                audioCapture?.close()
                audioCapture = null
                screenEncoder = null
                _state.value = _state.value.copy(
                    hasMediaProjection = false,
                    lastError = "屏幕录制权限已失效，请在手机端重新授权"
                )
                startFallbackEncoderOnly(1080, 1920, 30, 4000)
            }
        }, "rc-host-proj-stop").apply {
            isDaemon = true
            start()
        }
    }

    private fun createEncoder(w: Int, h: Int, fps: Int, bitrateKbps: Int, proj: MediaProjection?): ScreenEncoder {
        val dm = resources.displayMetrics
        return ScreenEncoder(
            rawWidth = w,
            rawHeight = h,
            densityDpi = dm.densityDpi,
            fps = fps.coerceIn(10, 60),
            bitrateKbps = bitrateKbps.coerceIn(500, 12_000),
            mediaProjection = proj,
            statusLabel = { "PIN: $currentPin | Peers: ${clients.size}" },
            onFrame = { videoFrame ->
                for (client in clients) {
                    if (client.conn.isClosed) continue
                    if (client.conn.stats.takeKeyframeNeeded()) {
                        screenEncoder?.requestKeyFrame()
                    }
                    client.conn.trySend(videoFrame)
                }
            },
            onProjectionStopped = if (proj != null) {
                { handleProjectionStoppedBySystem() }
            } else {
                null
            }
        )
    }

    @Synchronized
    private fun startFallbackEncoderOnly(reqWidth: Int, reqHeight: Int, reqFps: Int, reqBitrateKbps: Int) {
        screenEncoder?.close()
        screenEncoder = null
        val (w, h) = computeTargetDimensions(reqWidth, reqHeight, hasProjection = false)
        val fallback = createEncoder(w, h, reqFps, reqBitrateKbps, proj = null)
        runCatching {
            fallback.start()
            screenEncoder = fallback
            broadcastDeviceState(fallback.width, fallback.height)
        }.onFailure { t ->
            Log.e(TAG, "Fallback ScreenEncoder start failed: ${t.message}", t)
        }
    }

    @Synchronized
    private fun restartMediaPipelines(reqWidth: Int, reqHeight: Int, reqFps: Int, reqBitrateKbps: Int) {
        screenEncoder?.close()
        screenEncoder = null
        audioCapture?.close()
        audioCapture = null

        val proj = mediaProjection
        val (w, h) = computeTargetDimensions(reqWidth, reqHeight, hasProjection = proj != null)
        val encoder = createEncoder(w, h, reqFps, reqBitrateKbps, proj)

        var startError: String? = null
        val started = runCatching {
            encoder.start()
            screenEncoder = encoder
        }.onFailure { t ->
            startError = t.message
            Log.e(TAG, "ScreenEncoder start failed: ${t.message}", t)
        }.isSuccess

        if (!started && proj != null) {
            // MediaProjection token is invalid/revoked (e.g. Android 14+ single-use restriction):
            // clear stale projection state and fall back cleanly instead of leaving clients on black screen.
            mediaProjection = null
            _state.value = _state.value.copy(
                hasMediaProjection = false,
                lastError = "录屏启动失败，请重新授权屏幕录制: ${tOrDefault(startError)}"
            )
            startFallbackEncoderOnly(reqWidth, reqHeight, 30, 4000)
            return
        }

        if (started) {
            broadcastDeviceState(encoder.width, encoder.height)
        }

        if (mediaProjection != null) {
            val audio = AudioCapture(
                context = this,
                mediaProjection = mediaProjection,
                onAudioFrame = { audioFrame ->
                    for (client in clients) {
                        client.conn.trySend(audioFrame)
                    }
                }
            )
            audio.start()
            audioCapture = audio
        }
    }

    private fun tOrDefault(msg: String?): String = msg?.takeIf { it.isNotBlank() } ?: "MediaProjection 不可用"

    @Synchronized
    private fun applyStreamConfig(conn: PriorityConnection, msg: RcMessage.StreamConfig) {
        val proj = mediaProjection
        val (targetW, targetH) = computeTargetDimensions(
            reqWidth = if (msg.width > 0) msg.width else 1080,
            reqHeight = if (msg.height > 0) msg.height else 1920,
            hasProjection = proj != null
        )
        val targetFps = (if (msg.fps > 0) msg.fps else 60).coerceIn(10, 60)
        val targetBitrate = (if (msg.bitrateKbps > 0) msg.bitrateKbps else 12_000).coerceIn(500, 12_000)

        val enc = screenEncoder
        if (enc != null && enc.isRunning) {
            if (enc.width == targetW &&
                enc.height == targetH &&
                enc.fps == targetFps &&
                enc.bitrateKbps == targetBitrate
            ) {
                enc.getCachedCodecConfig()?.let { csd -> conn.trySend(csd) }
                enc.getCachedLastKeyframe()?.let { idr -> conn.trySend(idr) }
                enc.requestKeyFrame()
            } else if (enc.usesMediaProjection) {
                // Reuse the existing VirtualDisplay in-place (Android 14-17+ forbids calling createVirtualDisplay twice)
                if (enc.reconfigure(targetW, targetH, targetFps, targetBitrate)) {
                    broadcastDeviceState(enc.width, enc.height)
                } else {
                    enc.getCachedCodecConfig()?.let { csd -> conn.trySend(csd) }
                    enc.getCachedLastKeyframe()?.let { idr -> conn.trySend(idr) }
                    enc.requestKeyFrame()
                }
            } else {
                startFallbackEncoderOnly(targetW, targetH, targetFps, targetBitrate)
            }
        } else {
            restartMediaPipelines(targetW, targetH, targetFps, targetBitrate)
        }

        // Only toggle audio when requested state differs; never tear down an already-working AudioPlaybackCapture
        if (!msg.audioEnabled && audioCapture != null) {
            audioCapture?.close()
            audioCapture = null
        } else if (msg.audioEnabled && audioCapture == null && mediaProjection != null) {
            val audio = AudioCapture(
                context = this,
                mediaProjection = mediaProjection,
                onAudioFrame = { audioFrame ->
                    for (client in clients) {
                        client.conn.trySend(audioFrame)
                    }
                }
            )
            audio.start()
            audioCapture = audio
        }
    }

    private fun broadcastDeviceState(width: Int, height: Int) {
        val stateMsg = RcMessage.DeviceState(
            width = width,
            height = height,
            rotation = 0,
            screenOn = true,
            batteryPct = 100
        )
        for (client in clients) {
            runCatching { client.conn.send(stateMsg) }
        }
    }

    private fun runAcceptLoop(server: ServerSocket, identity: DeviceIdentity) {
        while (running.get()) {
            val sock = try {
                server.accept()
            } catch (_: Throwable) {
                if (!running.get()) break
                continue
            }
            Thread({ handleClientSocket(sock, identity) }, "rc-host-client").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handleClientSocket(sock: java.net.Socket, identity: DeviceIdentity) {
        val app = application as LanRemoteApp
        var handle: ClientHandle? = null
        try {
            sock.tcpNoDelay = true
            if (sock is SSLSocket) {
                sock.startHandshake()
            }
            val conn = PriorityConnection(sock)
            val dm = resources.displayMetrics
            val localHello = RcMessage.Hello(
                protocolVersion = RcProtoConstants.PROTOCOL_VERSION,
                deviceId = app.deviceId,
                deviceName = app.deviceName,
                platform = Platform.ANDROID,
                roleFlags = RoleFlags.HOST or RoleFlags.CONTROLLER,
                capabilities = Capabilities.ALL_ANDROID_APP_HOST,
                screenWidth = screenEncoder?.width ?: dm.widthPixels,
                screenHeight = screenEncoder?.height ?: dm.heightPixels,
                rotation = 0,
                certFingerprint = identity.fingerprint
            )
            val policy = ServerAuthPolicy(
                currentPin = currentPin,
                trustedTokens = app.trustedPeerStore.allSessionTokens(),
                grantedCapabilities = Capabilities.ALL_ANDROID_APP_HOST
            )
            val outcome = conn.serverHandshake(localHello, policy)
            app.trustedPeerStore.trustPeer(
                deviceId = outcome.clientHello.deviceId,
                deviceName = outcome.clientHello.deviceName,
                fingerprint = outcome.clientHello.certFingerprint,
                sessionToken = outcome.issuedSessionToken
            )

            val info = ConnectedControllerInfo(
                sessionId = outcome.sessionId,
                deviceId = outcome.clientHello.deviceId,
                deviceName = outcome.clientHello.deviceName,
                platform = outcome.clientHello.platform
            )
            // Evict any stale/zombie session from the same controller deviceId so it cannot stall streaming
            val stale = clients.filter { it.info.deviceId == info.deviceId }
            for (old in stale) {
                clients.remove(old)
                runCatching { old.conn.close() }
            }

            handle = ClientHandle(info, conn)
            clients.add(handle)
            publishPeers()
            RemoteAccessibilityService.setRemoteControlActive(true)

            Log.i(TAG, "RC_APP: HOST_CLIENT_CONNECTED peer=${info.deviceId} name=${info.deviceName}")
            screenEncoder?.getCachedCodecConfig()?.let { csd ->
                conn.trySend(csd)
            }
            screenEncoder?.getCachedLastKeyframe()?.let { idr ->
                conn.trySend(idr)
            }
            screenEncoder?.requestKeyFrame()

            conn.send(
                RcMessage.DeviceState(
                    width = screenEncoder?.width ?: dm.widthPixels,
                    height = screenEncoder?.height ?: dm.heightPixels,
                    rotation = 0,
                    screenOn = true,
                    batteryPct = 100
                )
            )

            while (running.get() && !conn.isClosed) {
                val frame = conn.readFrame()
                dispatchIncoming(conn, frame.message)
            }
        } catch (t: Throwable) {
            Log.i(TAG, "Host client session ended: ${t.message}")
        } finally {
            handle?.let {
                clients.remove(it)
                it.conn.close()
                publishPeers()
                RemoteAccessibilityService.setRemoteControlActive(clients.isNotEmpty())
            }
            runCatching { sock.close() }
        }
    }

    private fun dispatchIncoming(conn: PriorityConnection, msg: RcMessage) {
        when (msg) {
            is RcMessage.Ping -> {
                conn.send(RcMessage.Pong(msg.clientTimestampUs, PriorityConnection.nowMicros()))
            }
            is RcMessage.StreamConfig -> {
                applyStreamConfig(conn, msg)
            }
            is RcMessage.RequestKeyframe -> {
                screenEncoder?.getCachedCodecConfig()?.let { csd ->
                    conn.trySend(csd)
                }
                screenEncoder?.getCachedLastKeyframe()?.let { idr ->
                    conn.trySend(idr)
                }
                screenEncoder?.requestKeyFrame()
            }
            is RcMessage.TouchEvent -> {
                RemoteAccessibilityService.instance?.injectTouch(msg)
            }
            is RcMessage.MouseEvent -> {
                val acc = RemoteAccessibilityService.instance
                if (acc != null && msg.button == MouseButton.LEFT) {
                    val action = when (msg.action) {
                        MouseAction.BUTTON_DOWN -> TouchAction.DOWN
                        MouseAction.BUTTON_UP -> TouchAction.UP
                        MouseAction.MOVE_ABS -> TouchAction.MOVE
                        else -> null
                    }
                    if (action != null) {
                        val dm = resources.displayMetrics
                        acc.injectTouch(
                            RcMessage.TouchEvent(
                                action = action,
                                pointerId = 0,
                                xNorm = msg.x.coerceIn(0f, 1f),
                                yNorm = msg.y.coerceIn(0f, 1f),
                                pressure = 1.0f,
                                screenW = dm.widthPixels,
                                screenH = dm.heightPixels
                            )
                        )
                    }
                }
            }
            is RcMessage.KeyEvent -> {
                RemoteAccessibilityService.instance?.injectKeyEvent(msg)
            }
            is RcMessage.TextInput -> {
                RemoteAccessibilityService.instance?.injectText(msg.text)
            }
            is RcMessage.SystemAction -> {
                when (msg.action) {
                    SystemActionType.VOLUME_UP -> {
                        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                        am?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                    }
                    SystemActionType.VOLUME_DOWN -> {
                        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                        am?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                    }
                    else -> {
                        RemoteAccessibilityService.instance?.injectSystemAction(msg.action)
                    }
                }
            }
            is RcMessage.ClipboardSync -> {
                val app = application as LanRemoteApp
                if (msg.originId != app.deviceId) {
                    applyRemoteClipboard(msg)
                }
            }
            is RcMessage.FileListReq -> fileHandler?.handleListReq(conn, msg)
            is RcMessage.FileOpReq -> fileHandler?.handleFileOp(conn, msg)
            is RcMessage.FileTransferInit -> fileHandler?.handleTransferInit(conn, msg)
            is RcMessage.FileTransferChunk -> fileHandler?.handleTransferChunk(conn, msg)
            is RcMessage.Disconnect -> conn.close()
            else -> Unit
        }
    }

    private fun startClipboardObserver(localDeviceId: String) {
        mainHandler.post {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@post
            val listener = ClipboardManager.OnPrimaryClipChangedListener {
                val clip = cm.primaryClip ?: return@OnPrimaryClipChangedListener
                if (clip.itemCount <= 0) return@OnPrimaryClipChangedListener
                val text = clip.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
                if (text.isEmpty()) return@OnPrimaryClipChangedListener
                val hash = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
                if (lastClipboardHash != null && MessageDigest.isEqual(lastClipboardHash, hash)) {
                    return@OnPrimaryClipChangedListener
                }
                lastClipboardHash = hash
                val sync = RcMessage.ClipboardSync(localDeviceId, hash, text)
                for (c in clients) {
                    c.conn.trySend(sync)
                }
            }
            clipboardListener = listener
            cm.addPrimaryClipChangedListener(listener)
        }
    }

    private fun applyRemoteClipboard(msg: RcMessage.ClipboardSync) {
        if (lastClipboardHash != null && MessageDigest.isEqual(lastClipboardHash, msg.contentHash)) {
            return
        }
        lastClipboardHash = msg.contentHash
        mainHandler.post {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@post
            cm.setPrimaryClip(ClipData.newPlainText("lan-remote", msg.text))
        }
    }

    private fun publishPeers() {
        _state.value = _state.value.copy(connectedPeers = clients.map { it.info })
    }

    private fun stopHost() {
        running.set(false)
        clipboardListener?.let { listener ->
            mainHandler.post {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.removePrimaryClipChangedListener(listener)
            }
        }
        clipboardListener = null

        advertiser?.close()
        advertiser = null

        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null

        for (c in clients) {
            c.conn.close()
        }
        clients.clear()
        RemoteAccessibilityService.setRemoteControlActive(false)

        audioCapture?.close()
        audioCapture = null

        screenEncoder?.close()
        screenEncoder = null

        runCatching { mediaProjection?.stop() }
        mediaProjection = null

        fileHandler?.close()
        fileHandler = null

        _state.value = _state.value.copy(
            isRunning = false,
            hasMediaProjection = false,
            connectedPeers = emptyList()
        )
        Log.i(TAG, "RC_APP: HOST_STOPPED")
    }

    override fun onDestroy() {
        stopHost()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "RC_APP"
        private const val CHANNEL_ID = "lan_remote_host"
        private const val NOTIFICATION_ID = 29877

        const val ACTION_START = "com.lanremote.app.action.HOST_START"
        const val ACTION_STOP = "com.lanremote.app.action.HOST_STOP"
        const val ACTION_ATTACH_PROJECTION = "com.lanremote.app.action.ATTACH_PROJECTION"

        const val EXTRA_PORT = "port"
        const val EXTRA_PIN = "pin"
        const val EXTRA_USE_TLS = "use_tls"
        const val EXTRA_PROJECTION_RESULT_CODE = "projection_result_code"
        const val EXTRA_PROJECTION_DATA = "projection_data"

        private val _state = MutableStateFlow(HostUiState())
        val state: StateFlow<HostUiState> = _state.asStateFlow()

        fun startIntent(
            context: Context,
            port: Int = RcProtoConstants.DEFAULT_TCP_PORT,
            pin: String = RcSecurity.generatePin(),
            useTls: Boolean = true,
            projectionResultCode: Int = Activity.RESULT_CANCELED,
            projectionData: Intent? = null
        ): Intent = Intent(context, HostService::class.java).apply {
            action = ACTION_START
            putExtra(EXTRA_PORT, port)
            putExtra(EXTRA_PIN, pin)
            putExtra(EXTRA_USE_TLS, useTls)
            putExtra(EXTRA_PROJECTION_RESULT_CODE, projectionResultCode)
            if (projectionData != null) {
                putExtra(EXTRA_PROJECTION_DATA, projectionData)
            }
        }

        fun stopIntent(context: Context): Intent = Intent(context, HostService::class.java).apply {
            action = ACTION_STOP
        }

        fun attachProjectionIntent(context: Context, resultCode: Int, data: Intent): Intent =
            Intent(context, HostService::class.java).apply {
                action = ACTION_ATTACH_PROJECTION
                putExtra(EXTRA_PROJECTION_RESULT_CODE, resultCode)
                putExtra(EXTRA_PROJECTION_DATA, data)
            }
    }
}
