package com.lanremote.app.ui

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.Selection
import android.text.SpannableStringBuilder
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.lanremote.app.R
import com.lanremote.app.controller.ConnectionState
import com.lanremote.app.controller.ControllerSession
import com.lanremote.app.controller.ControllerTelemetry
import com.lanremote.app.controller.InputMode
import com.lanremote.app.proto.KeyCodeMap
import com.lanremote.app.proto.KeyModifiers
import com.lanremote.app.proto.MouseAction
import com.lanremote.app.proto.MouseButton
import com.lanremote.app.proto.Platform
import com.lanremote.app.proto.SystemActionType
import com.lanremote.app.proto.TouchAction
import com.lanremote.app.ui.theme.Amber400
import com.lanremote.app.ui.theme.Cyan400
import com.lanremote.app.ui.theme.Emerald500
import com.lanremote.app.ui.theme.Rose500
import kotlinx.coroutines.delay
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Shared mutable viewport transform updated by 2-finger pinch/pan gestures on the touch view
 * and read synchronously for exact inverse screen<->video coordinate mapping.
 */
private class ViewportTransformState {
    var containerW: Float = 1f
    var containerH: Float = 1f
    var fittedW: Float = 1f
    var fittedH: Float = 1f
    var zoomScale by mutableFloatStateOf(1f)
    var panX by mutableFloatStateOf(0f)
    var panY by mutableFloatStateOf(0f)

    fun updateBounds(cw: Float, ch: Float, fw: Float, fh: Float) {
        containerW = cw.coerceAtLeast(1f)
        containerH = ch.coerceAtLeast(1f)
        fittedW = fw.coerceAtLeast(1f)
        fittedH = fh.coerceAtLeast(1f)
        clampPan()
    }

    fun applyPinchAndPan(scaleFactor: Float, focusX: Float, focusY: Float, panDx: Float, panDy: Float) {
        val prevScale = zoomScale
        val nextScale = (prevScale * scaleFactor).coerceIn(1f, 4f)
        val actualFactor = nextScale / prevScale

        val cx = containerW * 0.5f
        val cy = containerH * 0.5f
        val focusOffsetX = focusX - cx - panX
        val focusOffsetY = focusY - cy - panY
        panX = panX - focusOffsetX * (actualFactor - 1f) + panDx
        panY = panY - focusOffsetY * (actualFactor - 1f) + panDy
        zoomScale = nextScale
        clampPan()
    }

    fun resetZoom() {
        zoomScale = 1f
        panX = 0f
        panY = 0f
    }

    /**
     * When zoomed in, smoothly pans the viewport so the tracked PC cursor never disappears off-screen
     * (standard ToDesk / Microsoft Remote Desktop follow-cursor behavior).
     */
    fun autoPanToKeepVisible(nx: Float, ny: Float) {
        if (zoomScale <= 1.02f) return
        val (sx, sy) = videoNormToScreen(nx, ny)
        val marginX = containerW * 0.14f
        val marginY = containerH * 0.16f
        if (sx < marginX) panX += (marginX - sx)
        else if (sx > containerW - marginX) panX -= (sx - (containerW - marginX))
        if (sy < marginY) panY += (marginY - sy)
        else if (sy > containerH - marginY) panY -= (sy - (containerH - marginY))
        clampPan()
    }

    private fun clampPan() {
        val maxPanX = ((fittedW * zoomScale - containerW).coerceAtLeast(0f)) * 0.5f
        val maxPanY = ((fittedH * zoomScale - containerH).coerceAtLeast(0f)) * 0.5f
        panX = panX.coerceIn(-maxPanX, maxPanX)
        panY = panY.coerceIn(-maxPanY, maxPanY)
    }

    fun screenToVideoNorm(touchX: Float, touchY: Float): Pair<Float, Float> {
        val scaledW = (fittedW * zoomScale).coerceAtLeast(1f)
        val scaledH = (fittedH * zoomScale).coerceAtLeast(1f)
        val left = containerW * 0.5f + panX - scaledW * 0.5f
        val top = containerH * 0.5f + panY - scaledH * 0.5f
        val nx = ((touchX - left) / scaledW).coerceIn(0f, 1f)
        val ny = ((touchY - top) / scaledH).coerceIn(0f, 1f)
        return nx to ny
    }

    fun videoNormToScreen(nx: Float, ny: Float): Pair<Float, Float> {
        val scaledW = (fittedW * zoomScale).coerceAtLeast(1f)
        val scaledH = (fittedH * zoomScale).coerceAtLeast(1f)
        val left = containerW * 0.5f + panX - scaledW * 0.5f
        val top = containerH * 0.5f + panY - scaledH * 0.5f
        return (left + nx.coerceIn(0f, 1f) * scaledW) to (top + ny.coerceIn(0f, 1f) * scaledH)
    }
}

/**
 * Zero-latency local virtual mouse pointer state synchronized with Windows via MOVE_ABS.
 * Draws only a subtle tactile halo/ripple (no competing double white arrow cursor) because
 * Windows Host now renders the exact live Windows cursor in the video stream.
 */
private class VirtualCursorState {
    var nx by mutableFloatStateOf(0.5f)
    var ny by mutableFloatStateOf(0.5f)
    var isDragging by mutableStateOf(false)
    var leftHoldLocked by mutableStateOf(false)
    var isPointerActive by mutableStateOf(false)
    var activeSeq by mutableLongStateOf(0L)
    var rippleActive by mutableStateOf(false)
    var rippleIsRight by mutableStateOf(false)
    var rippleSeq by mutableLongStateOf(0L)

    fun moveTo(newNx: Float, newNy: Float) {
        nx = newNx.coerceIn(0f, 1f)
        ny = newNy.coerceIn(0f, 1f)
        isPointerActive = true
        activeSeq += 1L
    }

    fun triggerClickFeedback(isRight: Boolean) {
        rippleIsRight = isRight
        rippleActive = true
        rippleSeq += 1L
    }
}

@Composable
fun RemoteControlScreen(
    session: ControllerSession,
    telemetry: ControllerTelemetry,
    onDisconnect: () -> Unit
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val density = LocalDensity.current

    var menuExpanded by remember { mutableStateOf(false) }
    var keyboardPanelOpen by remember { mutableStateOf(false) }
    var mousePadBarOpen by remember { mutableStateOf(false) }
    var showFileDialog by remember { mutableStateOf(false) }
    var newFolderDraft by remember { mutableStateOf("") }
    var userOverrodeOrientation by remember { mutableStateOf(false) }
    var isLandscapeLocked by remember { mutableStateOf(false) }
    var lastBackPressMs by remember { mutableLongStateOf(0L) }

    // Modifier toggles for PC keyboard shortcuts
    var ctrlSticky by remember { mutableStateOf(false) }
    var altSticky by remember { mutableStateOf(false) }
    var winSticky by remember { mutableStateOf(false) }

    val activeModifiers = (if (ctrlSticky) KeyModifiers.CTRL else 0) or
        (if (altSticky) KeyModifiers.ALT else 0) or
        (if (winSticky) KeyModifiers.META else 0)

    val viewportState = remember { ViewportTransformState() }
    val cursorState = remember { VirtualCursorState() }
    var imeBridgeRef by remember { mutableStateOf<NativeImeBridgeView?>(null) }
    var imePreviewText by remember { mutableStateOf("") }
    var activeTextureSurface by remember { mutableStateOf<Surface?>(null) }

    // Auto-clear click ripple after 200ms
    LaunchedEffect(cursorState.rippleSeq) {
        if (cursorState.rippleSeq > 0L) {
            delay(200L)
            cursorState.rippleActive = false
        }
    }

    // Fade tactile pointer ring after 700ms of inactivity so only the crisp real Windows cursor shows
    LaunchedEffect(cursorState.activeSeq) {
        if (cursorState.activeSeq > 0L) {
            delay(700L)
            if (!cursorState.isDragging && !cursorState.leftHoldLocked) {
                cursorState.isPointerActive = false
            }
        }
    }

    val imeBottomPx = WindowInsets.ime.getBottom(density)
    val imeVisible = imeBottomPx > 0

    // Draggable floating control pill offset (in px relative to top-end corner)
    var pillOffsetX by remember { mutableFloatStateOf(0f) }
    var pillOffsetY by remember { mutableFloatStateOf(with(density) { 48.dp.toPx() }) }

    val doubleBackMsg = stringResource(R.string.remote_double_back_exit)
    val clipboardSentMsg = stringResource(R.string.remote_clipboard_sent)
    val imePlaceholder = stringResource(R.string.remote_ime_placeholder)
    val toastPointerMode = stringResource(R.string.remote_toast_mode_pointer)
    val toastTouchMode = stringResource(R.string.remote_toast_mode_touch)

    fun showSystemKeyboard() {
        keyboardPanelOpen = true
        imeBridgeRef?.requestImeFocusAndShow()
    }

    fun hideSystemKeyboard() {
        imeBridgeRef?.hideIme()
        imeBridgeRef = null
        imePreviewText = ""
        keyboardPanelOpen = false
    }

    fun togglePcInputMode() {
        if (cursorState.leftHoldLocked) {
            cursorState.leftHoldLocked = false
            cursorState.isDragging = false
            session.sendMouse(MouseAction.BUTTON_UP, MouseButton.LEFT, cursorState.nx, cursorState.ny)
        }
        val next = if (telemetry.inputMode == InputMode.VIRTUAL_TRACKPAD) {
            InputMode.DIRECT_TOUCH
        } else {
            InputMode.VIRTUAL_TRACKPAD
        }
        session.setInputMode(next)
        Toast.makeText(
            context,
            if (next == InputMode.VIRTUAL_TRACKPAD) toastPointerMode else toastTouchMode,
            Toast.LENGTH_SHORT
        ).show()
    }

    // Immersive fullscreen lifecycle + restore orientation/bars cleanly on exit
    DisposableEffect(activity) {
        val window = activity?.window
        if (window != null) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            if (cursorState.leftHoldLocked || cursorState.isDragging) {
                session.sendMouse(MouseAction.BUTTON_UP, MouseButton.LEFT, cursorState.nx, cursorState.ny)
            }
            hideSystemKeyboard()
            session.attachSurface(null)
            activeTextureSurface?.release()
            activeTextureSurface = null
            if (window != null) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    // Auto-switch to landscape when controlling a landscape PC/display
    LaunchedEffect(telemetry.state, telemetry.peerPlatform, telemetry.width, telemetry.height) {
        if (telemetry.state != ConnectionState.CONNECTED || userOverrodeOrientation || activity == null) {
            return@LaunchedEffect
        }
        val isLandscapeTarget = telemetry.peerPlatform == Platform.WINDOWS ||
            (telemetry.width > 0 && telemetry.height > 0 && telemetry.width > telemetry.height)
        if (isLandscapeTarget && !isLandscapeLocked) {
            isLandscapeLocked = true
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else if (!isLandscapeTarget && telemetry.height > telemetry.width && isLandscapeLocked) {
            isLandscapeLocked = false
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    // Sync initial Windows cursor to center when connected
    LaunchedEffect(telemetry.state, telemetry.peerPlatform) {
        if (telemetry.state == ConnectionState.CONNECTED && telemetry.peerPlatform == Platform.WINDOWS) {
            cursorState.moveTo(0.5f, 0.5f)
            session.sendMouse(MouseAction.MOVE_ABS, MouseButton.NONE, 0.5f, 0.5f)
        }
    }

    // Reset zoom whenever remote resolution or orientation changes
    LaunchedEffect(telemetry.width, telemetry.height) {
        viewportState.resetZoom()
    }

    // Native Back gesture / button integration
    BackHandler(enabled = true) {
        when {
            showFileDialog -> showFileDialog = false
            menuExpanded -> menuExpanded = false
            keyboardPanelOpen || imeVisible -> hideSystemKeyboard()
            telemetry.state == ConnectionState.CONNECTED && telemetry.peerPlatform == Platform.ANDROID -> {
                session.sendSystemAction(SystemActionType.BACK)
            }
            else -> {
                val now = System.currentTimeMillis()
                if (now - lastBackPressMs < 2000L || telemetry.state != ConnectionState.CONNECTED) {
                    onDisconnect()
                } else {
                    lastBackPressMs = now
                    Toast.makeText(context, doubleBackMsg, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    val isWindows = telemetry.peerPlatform == Platform.WINDOWS
    val remoteW = when {
        telemetry.width > 0 -> telemetry.width.toFloat()
        isWindows -> 1920f
        else -> 1080f
    }
    val remoteH = when {
        telemetry.height > 0 -> telemetry.height.toFloat()
        isWindows -> 1080f
        else -> 2340f
    }
    val remoteAspect = (remoteW / remoteH).coerceIn(0.25f, 4.0f)

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        val containerW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val containerH = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        val containerAspect = containerW / containerH

        val fittedW: Float
        val fittedH: Float
        if (containerAspect > remoteAspect) {
            fittedH = containerH
            fittedW = containerH * remoteAspect
        } else {
            fittedW = containerW
            fittedH = containerW / remoteAspect
        }
        viewportState.updateBounds(containerW, containerH, fittedW, fittedH)

        val fittedWDp = with(density) { fittedW.toDp() }
        val fittedHDp = with(density) { fittedH.toDp() }

        // Aspect-ratio-exact hardware-accelerated TextureView inside zoom/pan layer
        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .size(fittedWDp, fittedHDp)
                .graphicsLayer {
                    scaleX = viewportState.zoomScale
                    scaleY = viewportState.zoomScale
                    translationX = viewportState.panX
                    translationY = viewportState.panY
                }
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    TextureView(ctx).apply {
                        isOpaque = true
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(
                                st: SurfaceTexture,
                                width: Int,
                                height: Int
                            ) {
                                activeTextureSurface?.release()
                                val surface = Surface(st)
                                activeTextureSurface = surface
                                session.attachSurface(surface)
                            }

                            override fun onSurfaceTextureSizeChanged(
                                st: SurfaceTexture,
                                width: Int,
                                height: Int
                            ) = Unit

                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                session.attachSurface(null)
                                activeTextureSurface?.release()
                                activeTextureSurface = null
                                return true
                            }

                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                        }
                    }
                }
            )
        }

        // Fullscreen native touch / gesture capture layer
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                val handler = RemoteTouchController(
                    session = session,
                    viewport = viewportState,
                    cursor = cursorState,
                    density = ctx.resources.displayMetrics.density
                )
                View(ctx).apply {
                    isClickable = true
                    isFocusable = false
                    setOnTouchListener { view, event ->
                        if (menuExpanded) {
                            menuExpanded = false
                            return@setOnTouchListener true
                        }
                        handler.onTouch(view, event, session.telemetry.value)
                        true
                    }
                }
            }
        )

        // Zero-latency subtle tactile ring / drag halo / click ripple (never duplicates the real Windows arrow)
        if (isWindows &&
            telemetry.state == ConnectionState.CONNECTED &&
            telemetry.framesRendered > 0L &&
            (cursorState.isPointerActive || cursorState.isDragging || cursorState.leftHoldLocked || cursorState.rippleActive)
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val (cx, cy) = viewportState.videoNormToScreen(cursorState.nx, cursorState.ny)
                val s = density.density

                if (cursorState.isDragging || cursorState.leftHoldLocked) {
                    drawCircle(
                        color = Cyan400.copy(alpha = 0.24f),
                        radius = 15f * s,
                        center = Offset(cx, cy)
                    )
                    drawCircle(
                        color = Cyan400,
                        radius = 15f * s,
                        center = Offset(cx, cy),
                        style = Stroke(width = 1.8f * s)
                    )
                } else if (cursorState.isPointerActive && telemetry.inputMode == InputMode.VIRTUAL_TRACKPAD) {
                    drawCircle(
                        color = Cyan400.copy(alpha = 0.55f),
                        radius = 5.5f * s,
                        center = Offset(cx, cy),
                        style = Stroke(width = 1.5f * s)
                    )
                }

                if (cursorState.rippleActive) {
                    val rippleColor = if (cursorState.rippleIsRight) Amber400 else Cyan400
                    drawCircle(
                        color = rippleColor.copy(alpha = 0.30f),
                        radius = 18f * s,
                        center = Offset(cx, cy)
                    )
                    drawCircle(
                        color = rippleColor,
                        radius = 18f * s,
                        center = Offset(cx, cy),
                        style = Stroke(width = 2f * s)
                    )
                }
            }
        }

        // Connection / Waiting overlay
        if (telemetry.state != ConnectionState.CONNECTED || telemetry.framesRendered == 0L) {
            Surface(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 24.dp),
                color = Color(0xE60B1222),
                border = BorderStroke(1.dp, Color(0x3394A3B8)),
                shape = RoundedCornerShape(20.dp)
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 28.dp, vertical = 22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (telemetry.state == ConnectionState.CONNECTING || telemetry.state == ConnectionState.CONNECTED) {
                        CircularProgressIndicator(
                            color = Cyan400,
                            strokeWidth = 2.5.dp,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                    val statusText = when (telemetry.state) {
                        ConnectionState.CONNECTING ->
                            stringResource(R.string.remote_connecting, telemetry.host, telemetry.port)
                        ConnectionState.CONNECTED ->
                            stringResource(
                                R.string.remote_waiting_video,
                                telemetry.peerDeviceName.ifBlank { telemetry.host }
                            )
                        ConnectionState.ERROR ->
                            stringResource(R.string.remote_error, telemetry.errorMessage ?: "Unknown")
                        else -> stringResource(R.string.remote_disconnected)
                    }
                    Text(
                        text = statusText,
                        color = if (telemetry.state == ConnectionState.ERROR) Rose500 else Color.White,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    if (telemetry.state == ConnectionState.ERROR || telemetry.state == ConnectionState.DISCONNECTED) {
                        Button(
                            onClick = onDisconnect,
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(stringResource(R.string.remote_back_to_devices))
                        }
                    }
                }
            }
        }

        // Optional Pro Virtual Mouse Buttons Mini-Bar (ToDesk / Sunlogin style quick drag + scroll + R-click)
        if (isWindows && mousePadBarOpen && !keyboardPanelOpen) {
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .navigationBarsPadding()
                    .padding(end = 14.dp, bottom = 14.dp),
                color = Color(0xCC0B1222),
                border = BorderStroke(1.dp, Color(0x4094A3B8)),
                shape = RoundedCornerShape(16.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    KeyBarChip(
                        label = stringResource(R.string.remote_drag_hold),
                        active = cursorState.leftHoldLocked
                    ) {
                        val next = !cursorState.leftHoldLocked
                        cursorState.leftHoldLocked = next
                        cursorState.isDragging = next
                        if (next) {
                            session.sendMouse(MouseAction.MOVE_ABS, MouseButton.NONE, cursorState.nx, cursorState.ny)
                            session.sendMouse(MouseAction.BUTTON_DOWN, MouseButton.LEFT, cursorState.nx, cursorState.ny)
                        } else {
                            session.sendMouse(MouseAction.BUTTON_UP, MouseButton.LEFT, cursorState.nx, cursorState.ny)
                        }
                    }
                    KeyBarChip(stringResource(R.string.remote_scroll_up), false) {
                        session.sendMouse(MouseAction.MOVE_ABS, MouseButton.NONE, cursorState.nx, cursorState.ny)
                        session.sendMouse(MouseAction.WHEEL, MouseButton.NONE, 0f, 0f, 0, 240)
                    }
                    KeyBarChip(stringResource(R.string.remote_scroll_down), false) {
                        session.sendMouse(MouseAction.MOVE_ABS, MouseButton.NONE, cursorState.nx, cursorState.ny)
                        session.sendMouse(MouseAction.WHEEL, MouseButton.NONE, 0f, 0f, 0, -240)
                    }
                    KeyBarChip(stringResource(R.string.remote_right_click), false) {
                        cursorState.triggerClickFeedback(isRight = true)
                        session.sendMouseClick(MouseButton.RIGHT, cursorState.nx, cursorState.ny)
                    }
                }
            }
        }

        // Ultra-compact single-row native IME dock (preserves screen visibility in landscape!)
        if (keyboardPanelOpen) {
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .imePadding()
                    .navigationBarsPadding(),
                color = Color(0xF50B1222),
                border = BorderStroke(0.5.dp, Color(0x4094A3B8))
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        color = Color(0xFF152038),
                        border = BorderStroke(1.dp, Cyan400.copy(alpha = 0.45f)),
                        shape = RoundedCornerShape(9.dp),
                        modifier = Modifier
                            .widthIn(min = 124.dp, max = 220.dp)
                            .weight(1f)
                            .height(34.dp)
                            .clickable { imeBridgeRef?.requestImeFocusAndShow() }
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 10.dp),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            AndroidView(
                                modifier = Modifier.fillMaxSize(),
                                factory = { ctx ->
                                    NativeImeBridgeView(
                                        context = ctx,
                                        onCommitText = { text ->
                                            val mods = activeModifiers
                                            if (isWindows && mods != 0 && text.length == 1) {
                                                val hid = KeyCodeMap.charToHid(text[0])
                                                if (hid != null) {
                                                    session.tapKey(hid, mods)
                                                    ctrlSticky = false
                                                    altSticky = false
                                                    winSticky = false
                                                    return@NativeImeBridgeView
                                                }
                                            }
                                            session.sendText(text)
                                        },
                                        onTapHidKey = { hid ->
                                            val mods = activeModifiers
                                            session.tapKey(hid, mods)
                                            if (mods != 0) {
                                                ctrlSticky = false
                                                altSticky = false
                                                winSticky = false
                                            }
                                        },
                                        onPreviewChange = { preview ->
                                            imePreviewText = preview
                                        }
                                    ).also { view ->
                                        imeBridgeRef = view
                                        view.requestImeFocusAndShow()
                                    }
                                },
                                update = { view ->
                                    view.activeModifiersProvider = { activeModifiers }
                                }
                            )
                            Text(
                                text = imePreviewText.ifEmpty { imePlaceholder },
                                color = if (imePreviewText.isNotEmpty()) Cyan400 else Color(0xFF94A3B8),
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    Row(
                        modifier = Modifier
                            .weight(if (isWindows) 1.5f else 0.7f)
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (isWindows) {
                            KeyBarChip("Ctrl", ctrlSticky) { ctrlSticky = !ctrlSticky }
                            KeyBarChip("Alt", altSticky) { altSticky = !altSticky }
                            KeyBarChip("Win", winSticky) { winSticky = !winSticky }
                            KeyBarChip("Ctrl+C", false) { session.tapKey(KeyCodeMap.Hid.KEY_C, KeyModifiers.CTRL) }
                            KeyBarChip("Ctrl+V", false) { session.tapKey(KeyCodeMap.Hid.KEY_V, KeyModifiers.CTRL) }
                            KeyBarChip("Ctrl+A", false) { session.tapKey(KeyCodeMap.Hid.KEY_A, KeyModifiers.CTRL) }
                            KeyBarChip("Ctrl+Z", false) { session.tapKey(KeyCodeMap.Hid.KEY_Z, KeyModifiers.CTRL) }
                            KeyBarChip("Esc", false) { session.tapKey(KeyCodeMap.Hid.ESCAPE, activeModifiers) }
                            KeyBarChip("Tab", false) { session.tapKey(KeyCodeMap.Hid.TAB, activeModifiers) }
                            KeyBarChip("←", false) { session.tapKey(KeyCodeMap.Hid.ARROW_LEFT, activeModifiers) }
                            KeyBarChip("↑", false) { session.tapKey(KeyCodeMap.Hid.ARROW_UP, activeModifiers) }
                            KeyBarChip("↓", false) { session.tapKey(KeyCodeMap.Hid.ARROW_DOWN, activeModifiers) }
                            KeyBarChip("→", false) { session.tapKey(KeyCodeMap.Hid.ARROW_RIGHT, activeModifiers) }
                            KeyBarChip("Del", false) { session.tapKey(KeyCodeMap.Hid.DELETE, activeModifiers) }
                        } else {
                            KeyBarChip(stringResource(R.string.remote_android_back), false) {
                                session.sendSystemAction(SystemActionType.BACK)
                            }
                            KeyBarChip("Enter", false) {
                                session.tapKey(KeyCodeMap.Hid.ENTER, 0)
                            }
                            KeyBarChip("⌫", false) {
                                session.tapKey(KeyCodeMap.Hid.BACKSPACE, 0)
                            }
                        }
                    }

                    KeyBarChip(
                        label = "✕",
                        active = true
                    ) {
                        hideSystemKeyboard()
                    }
                }
            }
        }

        // Draggable minimalist floating edge pill (PC: [● Mouse/Touch | Keyboard | Menu], Android: [● Keyboard | Menu])
        if (!menuExpanded) {
            val pillWidthPx = with(density) { (if (isWindows) 118.dp else 84.dp).toPx() }
            val pillHeightPx = with(density) { 40.dp.toPx() }
            val maxDragX = (containerW - pillWidthPx - with(density) { 16.dp.toPx() }).coerceAtLeast(0f)
            val maxDragY = (containerH - pillHeightPx - with(density) { 24.dp.toPx() }).coerceAtLeast(0f)
            val clampedX = pillOffsetX.coerceIn(-maxDragX, 0f)
            val clampedY = pillOffsetY.coerceIn(0f, maxDragY)

            Surface(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(end = 10.dp, top = 8.dp)
                    .offset { IntOffset(clampedX.roundToInt(), clampedY.roundToInt()) }
                    .pointerInput(containerW, containerH) {
                        detectDragGestures { change, dragAmount ->
                            change.consume()
                            pillOffsetX = (pillOffsetX + dragAmount.x).coerceIn(-maxDragX, 0f)
                            pillOffsetY = (pillOffsetY + dragAmount.y).coerceIn(0f, maxDragY)
                        }
                    },
                color = Color(0xB80B1222),
                border = BorderStroke(1.dp, Color(0x4594A3B8)),
                shape = RoundedCornerShape(999.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(
                                when (telemetry.state) {
                                    ConnectionState.CONNECTED -> Emerald500
                                    ConnectionState.CONNECTING -> Amber400
                                    else -> Rose500
                                }
                            )
                    )
                    if (isWindows) {
                        val isPointer = telemetry.inputMode == InputMode.VIRTUAL_TRACKPAD
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .clickable { togglePcInputMode() }
                                .padding(horizontal = 6.dp, vertical = 3.dp)
                        ) {
                            Icon(
                                imageVector = if (isPointer) AppIcons.MousePointer else AppIcons.Touch,
                                contentDescription = stringResource(
                                    if (isPointer) R.string.remote_mode_trackpad else R.string.remote_mode_direct
                                ),
                                tint = Cyan400,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .height(14.dp)
                                .background(Color(0x4094A3B8))
                        )
                    }
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .clickable {
                                if (keyboardPanelOpen) hideSystemKeyboard() else showSystemKeyboard()
                            }
                            .padding(horizontal = 6.dp, vertical = 3.dp)
                    ) {
                        Icon(
                            imageVector = AppIcons.Keyboard,
                            contentDescription = stringResource(R.string.remote_keyboard),
                            tint = if (keyboardPanelOpen) Cyan400 else Color.White.copy(alpha = 0.9f),
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .height(14.dp)
                            .background(Color(0x4094A3B8))
                    )
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .clickable { menuExpanded = true }
                            .padding(horizontal = 6.dp, vertical = 3.dp)
                    ) {
                        Icon(
                            imageVector = AppIcons.Sliders,
                            contentDescription = null,
                            tint = Color.White.copy(alpha = 0.9f),
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
        }

        // Dismiss backdrop + Sleek Collapsible Floating Control Panel
        AnimatedVisibility(
            visible = menuExpanded,
            enter = fadeIn() + scaleIn(initialScale = 0.94f),
            exit = fadeOut() + scaleOut(targetScale = 0.94f),
            modifier = Modifier.fillMaxSize()
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0x55000000))
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() }
                    ) { menuExpanded = false }
            ) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .padding(14.dp)
                        .widthIn(min = 280.dp, max = 370.dp)
                        .clickable(
                            indication = null,
                            interactionSource = remember { MutableInteractionSource() }
                        ) { /* consume clicks inside panel */ },
                    color = Color(0xF00B1222),
                    border = BorderStroke(1.dp, Color(0x3894A3B8)),
                    shape = RoundedCornerShape(22.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        // Header: Peer name + telemetry + Close
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(
                                                if (telemetry.state == ConnectionState.CONNECTED) Emerald500 else Amber400
                                            )
                                    )
                                    Text(
                                        text = telemetry.peerDeviceName.ifBlank { telemetry.host },
                                        color = Color.White,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Text(
                                    text = "${telemetry.fps} FPS · ${telemetry.rttMs} ms · ${telemetry.width}×${telemetry.height}",
                                    color = Cyan400,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                            IconButton(
                                onClick = { menuExpanded = false },
                                modifier = Modifier.size(30.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Close,
                                    contentDescription = stringResource(R.string.action_close),
                                    tint = Color(0xFF94A3B8),
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }

                        // Native gesture guide
                        Text(
                            text = when {
                                !isWindows -> stringResource(R.string.remote_gesture_hint_android)
                                telemetry.inputMode == InputMode.VIRTUAL_TRACKPAD ->
                                    stringResource(R.string.remote_gesture_hint_trackpad)
                                else -> stringResource(R.string.remote_gesture_hint_pc)
                            },
                            color = Color(0xFF94A3B8),
                            fontSize = 11.sp,
                            lineHeight = 15.sp
                        )

                        // 4 primary quick tiles
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            ControlTile(
                                icon = AppIcons.Keyboard,
                                label = stringResource(R.string.remote_keyboard),
                                active = keyboardPanelOpen || imeVisible,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    menuExpanded = false
                                    showSystemKeyboard()
                                }
                            )
                            ControlTile(
                                icon = if (telemetry.audioMuted) AppIcons.VolumeOff else AppIcons.VolumeOn,
                                label = stringResource(
                                    if (telemetry.audioMuted) R.string.remote_audio_muted else R.string.remote_audio_on
                                ),
                                active = !telemetry.audioMuted,
                                modifier = Modifier.weight(1f),
                                onClick = { session.setAudioMuted(!telemetry.audioMuted) }
                            )
                            ControlTile(
                                icon = AppIcons.Rotate,
                                label = stringResource(R.string.remote_rotate),
                                active = isLandscapeLocked,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    userOverrodeOrientation = true
                                    isLandscapeLocked = !isLandscapeLocked
                                    activity?.requestedOrientation = if (isLandscapeLocked) {
                                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                                    } else {
                                        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                                    }
                                }
                            )
                            if (isWindows) {
                                val isPointer = telemetry.inputMode == InputMode.VIRTUAL_TRACKPAD
                                ControlTile(
                                    icon = if (isPointer) AppIcons.MousePointer else AppIcons.Touch,
                                    label = stringResource(
                                        if (isPointer) R.string.remote_mode_trackpad else R.string.remote_mode_direct
                                    ),
                                    active = true,
                                    modifier = Modifier.weight(1f),
                                    onClick = { togglePcInputMode() }
                                )
                            } else {
                                ControlTile(
                                    icon = AppIcons.Folder,
                                    label = stringResource(R.string.remote_files),
                                    active = false,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        menuExpanded = false
                                        session.listDir(telemetry.currentRemotePath)
                                        showFileDialog = true
                                    }
                                )
                            }
                        }

                        // Zoom reset pill if zoomed in
                        if (viewportState.zoomScale > 1.05f) {
                            val zoomLabel = String.format("%.1fx", viewportState.zoomScale)
                            OutlinedButton(
                                onClick = { viewportState.resetZoom() },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(vertical = 6.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.remote_zoom_reset, zoomLabel),
                                    color = Cyan400,
                                    fontSize = 12.sp
                                )
                            }
                        }

                        HorizontalDivider(color = Color(0x2694A3B8))

                        // Target-specific extra actions strip (scrollable, compact)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            if (isWindows) {
                                KeyBarChip(
                                    label = stringResource(R.string.remote_mouse_pad_bar),
                                    active = mousePadBarOpen
                                ) {
                                    mousePadBarOpen = !mousePadBarOpen
                                    menuExpanded = false
                                }
                                KeyBarChip(stringResource(R.string.remote_right_click), false) {
                                    cursorState.triggerClickFeedback(isRight = true)
                                    session.sendMouseClick(MouseButton.RIGHT, cursorState.nx, cursorState.ny)
                                    menuExpanded = false
                                }
                                KeyBarChip(stringResource(R.string.remote_show_desktop), false) {
                                    session.sendSystemAction(SystemActionType.WIN_SHOW_DESKTOP)
                                    menuExpanded = false
                                }
                                KeyBarChip(stringResource(R.string.remote_task_view), false) {
                                    session.sendSystemAction(SystemActionType.WIN_TASK_VIEW)
                                    menuExpanded = false
                                }
                                KeyBarChip("Esc", false) {
                                    session.tapKey(KeyCodeMap.Hid.ESCAPE, activeModifiers)
                                }
                                KeyBarChip("Ctrl", ctrlSticky) { ctrlSticky = !ctrlSticky }
                                KeyBarChip("Alt", altSticky) { altSticky = !altSticky }
                                KeyBarChip(stringResource(R.string.remote_files), false) {
                                    menuExpanded = false
                                    session.listDir(telemetry.currentRemotePath)
                                    showFileDialog = true
                                }
                            } else {
                                KeyBarChip(stringResource(R.string.remote_android_back), false) {
                                    session.sendSystemAction(SystemActionType.BACK)
                                }
                                KeyBarChip(stringResource(R.string.remote_android_home), false) {
                                    session.sendSystemAction(SystemActionType.HOME)
                                    menuExpanded = false
                                }
                                KeyBarChip(stringResource(R.string.remote_android_recents), false) {
                                    session.sendSystemAction(SystemActionType.RECENTS)
                                    menuExpanded = false
                                }
                                KeyBarChip(stringResource(R.string.remote_android_vol_up), false) {
                                    session.sendSystemAction(SystemActionType.VOLUME_UP)
                                }
                                KeyBarChip(stringResource(R.string.remote_android_vol_down), false) {
                                    session.sendSystemAction(SystemActionType.VOLUME_DOWN)
                                }
                                KeyBarChip(stringResource(R.string.remote_android_power), false) {
                                    session.sendSystemAction(SystemActionType.POWER)
                                }
                                KeyBarChip(stringResource(R.string.remote_android_screen_off), false) {
                                    session.sendSystemAction(SystemActionType.SCREEN_OFF)
                                }
                            }
                            KeyBarChip(stringResource(R.string.remote_clipboard), false) {
                                session.sendClipboardFromLocal()
                                Toast.makeText(context, clipboardSentMsg, Toast.LENGTH_SHORT).show()
                            }
                        }

                        // Disconnect button
                        Button(
                            onClick = {
                                menuExpanded = false
                                onDisconnect()
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Rose500,
                                contentColor = Color.White
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(40.dp),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(
                                imageVector = AppIcons.PowerOff,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.remote_disconnect),
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.sp
                            )
                        }
                    }
                }
            }
        }
    }

    // Remote File Browser Dialog
    if (showFileDialog) {
        AlertDialog(
            onDismissRequest = { showFileDialog = false },
            title = {
                Column {
                    Text(stringResource(R.string.remote_files_title), fontWeight = FontWeight.Bold)
                    Text(
                        text = telemetry.currentRemotePath,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = Cyan400,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                val parent = telemetry.currentRemotePath.trimEnd('/')
                                    .substringBeforeLast('/', "")
                                    .ifEmpty { "/" }
                                session.listDir(parent)
                            }
                        ) {
                            Text(stringResource(R.string.remote_files_up))
                        }
                        OutlinedButton(
                            onClick = { session.listDir(telemetry.currentRemotePath) }
                        ) {
                            Text(stringResource(R.string.remote_files_refresh))
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = newFolderDraft,
                            onValueChange = { newFolderDraft = it },
                            label = { Text(stringResource(R.string.remote_files_new_folder)) },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            onClick = {
                                val name = newFolderDraft.trim()
                                if (name.isNotEmpty()) {
                                    val base = telemetry.currentRemotePath.trimEnd('/')
                                    val path = if (base.isEmpty() || base == "/") name else "$base/$name"
                                    session.makeDir(path)
                                    newFolderDraft = ""
                                }
                            }
                        ) {
                            Text(stringResource(R.string.remote_files_create))
                        }
                    }

                    telemetry.fileStatusMessage?.let { status ->
                        Text(
                            text = status,
                            style = MaterialTheme.typography.labelSmall,
                            color = Amber400
                        )
                    }

                    if (telemetry.remoteFiles.isEmpty()) {
                        Text(
                            text = stringResource(R.string.remote_files_empty),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 12.dp)
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 260.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            items(telemetry.remoteFiles) { entry ->
                                val base = telemetry.currentRemotePath.trimEnd('/')
                                val fullPath = if (base.isEmpty() || base == "/") entry.name else "$base/${entry.name}"
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant)
                                        .clickable {
                                            if (entry.isDir) {
                                                session.listDir(fullPath)
                                            } else {
                                                val dlDir = File(
                                                    context.getExternalFilesDir(null) ?: context.filesDir,
                                                    "downloads"
                                                )
                                                session.downloadFile(fullPath, dlDir)
                                            }
                                        }
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = if (entry.isDir) "[DIR] ${entry.name}" else entry.name,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = if (entry.isDir) FontWeight.Bold else FontWeight.Normal,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (!entry.isDir) {
                                            Text(
                                                text = formatFileSize(entry.size),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                    Text(
                                        text = stringResource(
                                            if (entry.isDir) R.string.remote_files_open else R.string.remote_files_download
                                        ),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Cyan400
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showFileDialog = false }) {
                    Text(stringResource(R.string.action_close))
                }
            }
        )
    }
}

@Composable
private fun ControlTile(
    icon: ImageVector,
    label: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val bg = if (active) Cyan400.copy(alpha = 0.22f) else Color(0xFF172238)
    val tint = if (active) Cyan400 else Color(0xFFE2E8F0)
    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick),
        color = bg,
        border = BorderStroke(
            width = 1.dp,
            color = if (active) Cyan400.copy(alpha = 0.55f) else Color(0x2294A3B8)
        ),
        shape = RoundedCornerShape(14.dp)
    ) {
        Column(
            modifier = Modifier.padding(vertical = 10.dp, horizontal = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(19.dp)
            )
            Text(
                text = label,
                color = tint,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun KeyBarChip(
    label: String,
    active: Boolean,
    onClick: () -> Unit
) {
    val bg = if (active) Cyan400 else Color(0xFF1A2540)
    val fg = if (active) Color(0xFF060912) else Color.White
    Surface(
        color = bg,
        shape = RoundedCornerShape(9.dp),
        modifier = Modifier
            .clip(RoundedCornerShape(9.dp))
            .clickable(onClick = onClick)
    ) {
        Text(
            text = label,
            color = fg,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
        )
    }
}

/**
 * Professional pure-View + BaseInputConnection IME bridge (RealVNC / Termux / Moonlight standard):
 * - NEVER subclasses EditText and NEVER calls setText() or restartInput()!
 * - Maintains a continuous rolling shadow SpannableStringBuilder so Sogou / vivo / Baidu / Gboard
 *   retain full composing state, next-word predictions, and smooth continuous Pinyin typing with zero stutter.
 * - Handles commitText, finishComposingText, deleteSurroundingText, deleteSurroundingTextInCodePoints,
 *   and KEYCODE_DEL cleanly (even when shadow buffer is empty so pre-existing remote text deletes smoothly).
 */
private class NativeImeBridgeView(
    context: Context,
    private val onCommitText: (String) -> Unit,
    private val onTapHidKey: (Int) -> Unit,
    private val onPreviewChange: (String) -> Unit
) : View(context) {

    var activeModifiersProvider: () -> Int = { 0 }

    private val shadowEditable = SpannableStringBuilder()
    private val mainHandler = Handler(Looper.getMainLooper())

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        Selection.setSelection(shadowEditable, 0)
    }

    override fun onCheckIsTextEditor(): Boolean = true

    fun requestImeFocusAndShow() {
        fun doShow() {
            if (!isAttachedToWindow) return
            requestFocus()
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
            (context as? Activity)?.window?.let { win ->
                WindowInsetsControllerCompat(win, this).show(WindowInsetsCompat.Type.ime())
            }
        }
        post { doShow() }
        postDelayed({ if (isAttachedToWindow && hasFocus()) doShow() }, 150L)
    }

    fun hideIme() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(windowToken, 0)
        (context as? Activity)?.window?.let { win ->
            WindowInsetsControllerCompat(win, this).hide(WindowInsetsCompat.Type.ime())
        }
        clearFocus()
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_ACTION_SEND
        val sel = Selection.getSelectionEnd(shadowEditable).coerceIn(0, shadowEditable.length)
        outAttrs.initialSelStart = sel
        outAttrs.initialSelEnd = sel
        return RemoteImeInputConnection()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (handleHardwareKeyDown(event)) return true
        return super.onKeyDown(keyCode, event)
    }

    private fun updatePreview() {
        val compStart = BaseInputConnection.getComposingSpanStart(shadowEditable)
        val compEnd = BaseInputConnection.getComposingSpanEnd(shadowEditable)
        val preview = if (compStart >= 0 && compEnd > compStart && compEnd <= shadowEditable.length) {
            shadowEditable.subSequence(compStart, compEnd).toString()
        } else {
            val tail = shadowEditable.toString()
            if (tail.length > 20) "…${tail.takeLast(18)}" else tail
        }
        mainHandler.post { onPreviewChange(preview) }
    }

    private fun trimShadowIfNeeded() {
        val compStart = BaseInputConnection.getComposingSpanStart(shadowEditable)
        if (compStart >= 0 || shadowEditable.length <= 96) return
        val drop = shadowEditable.length - 48
        shadowEditable.delete(0, drop)
        val newSel = Selection.getSelectionEnd(shadowEditable).coerceIn(0, shadowEditable.length)
        Selection.setSelection(shadowEditable, newSel)
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.updateSelection(this, newSel, newSel, -1, -1)
    }

    private fun emitCommittedString(str: String) {
        if (str.isEmpty()) return
        if (str == "\n") {
            onTapHidKey(KeyCodeMap.Hid.ENTER)
        } else {
            onCommitText(str)
        }
    }

    private fun handleHardwareKeyDown(event: KeyEvent): Boolean {
        val code = event.keyCode
        when (code) {
            KeyEvent.KEYCODE_DEL -> {
                val compStart = BaseInputConnection.getComposingSpanStart(shadowEditable)
                if (compStart >= 0) return false
                onTapHidKey(KeyCodeMap.Hid.BACKSPACE)
                val end = Selection.getSelectionEnd(shadowEditable).coerceIn(0, shadowEditable.length)
                if (end > 0) {
                    shadowEditable.delete(end - 1, end)
                    Selection.setSelection(shadowEditable, end - 1)
                }
                updatePreview()
                return true
            }
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                onTapHidKey(KeyCodeMap.Hid.ENTER)
                return true
            }
            KeyEvent.KEYCODE_FORWARD_DEL -> {
                onTapHidKey(KeyCodeMap.Hid.DELETE)
                return true
            }
        }
        val mods = activeModifiersProvider()
        val hid = KeyCodeMap.androidKeyCodeToHid(code)
        if (hid != null && (mods != 0 || code == KeyEvent.KEYCODE_TAB || code == KeyEvent.KEYCODE_ESCAPE)) {
            onTapHidKey(hid)
            return true
        }
        return false
    }

    private inner class RemoteImeInputConnection : BaseInputConnection(this@NativeImeBridgeView, true) {
        override fun getEditable(): Editable = shadowEditable

        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            val ok = super.setComposingText(text, newCursorPosition)
            updatePreview()
            return ok
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            val str = text?.toString().orEmpty()
            val ok = super.commitText(text, newCursorPosition)
            if (str.isNotEmpty()) {
                emitCommittedString(str)
            }
            trimShadowIfNeeded()
            updatePreview()
            return ok
        }

        override fun finishComposingText(): Boolean {
            val compStart = BaseInputConnection.getComposingSpanStart(shadowEditable)
            val compEnd = BaseInputConnection.getComposingSpanEnd(shadowEditable)
            val uncommitted = if (compStart >= 0 && compEnd > compStart && compEnd <= shadowEditable.length) {
                shadowEditable.subSequence(compStart, compEnd).toString()
            } else {
                ""
            }
            val ok = super.finishComposingText()
            if (uncommitted.isNotEmpty()) {
                emitCommittedString(uncommitted)
            }
            trimShadowIfNeeded()
            updatePreview()
            return ok
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            val compStart = BaseInputConnection.getComposingSpanStart(shadowEditable)
            val compEnd = BaseInputConnection.getComposingSpanEnd(shadowEditable)
            if (compStart >= 0 && compEnd > compStart) {
                val ok = super.deleteSurroundingText(beforeLength, afterLength)
                updatePreview()
                return ok
            }
            if (beforeLength > 0) {
                repeat(beforeLength.coerceAtMost(8)) {
                    onTapHidKey(KeyCodeMap.Hid.BACKSPACE)
                }
            }
            if (afterLength > 0) {
                repeat(afterLength.coerceAtMost(8)) {
                    onTapHidKey(KeyCodeMap.Hid.DELETE)
                }
            }
            super.deleteSurroundingText(beforeLength, afterLength)
            updatePreview()
            return true
        }

        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
            return deleteSurroundingText(beforeLength, afterLength)
        }

        override fun performEditorAction(editorAction: Int): Boolean {
            finishComposingText()
            onTapHidKey(KeyCodeMap.Hid.ENTER)
            return true
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                    finishComposingText()
                    onTapHidKey(KeyCodeMap.Hid.ENTER)
                    return true
                }
                if (handleHardwareKeyDown(event)) {
                    return true
                }
            }
            return super.sendKeyEvent(event)
        }
    }
}

/**
 * Commercial-grade (ToDesk / Microsoft Remote Desktop / Sunlogin style) touch & pointer engine:
 *
 * - Android Target: 100% native multi-touch pass-through mapped to aspect-correct video rect.
 *
 * - Windows PC — Pointer Mode (VIRTUAL_TRACKPAD, default):
 *     * 1-finger Swipe -> Nonlinear accelerated virtual cursor movement (MOVE_ABS) + zoom auto-pan
 *     * 1-finger Tap -> Left Click at cursor; Double-Tap -> Double Click
 *     * 1-finger Long-Press (380ms + haptic):
 *         - Lift without moving -> Right Click at cursor
 *         - Move after haptic -> Left-Button Drag (window move / scrollbar / text select)
 *     * Double-Tap & Hold + Swipe -> Left-Button Drag
 *     * 2-finger Tap -> Fast Right Click at cursor
 *     * 2-finger Parallel Swipe -> Smooth vertical & horizontal Mouse Wheel Scroll
 *     * 2-finger Pinch -> Smooth 1x..4x Viewport Zoom & Pan
 *
 * - Windows PC — Touch Mode (DIRECT_TOUCH):
 *     * 1-finger Tap / Double-Tap -> Move cursor to finger + Left Click / Double Click
 *     * 1-finger Long-Press (380ms + haptic) -> Move cursor to finger + Right Click
 *     * 1-finger Swipe -> Move cursor to finger + Left-Button Drag
 *     * 2-finger Parallel Swipe -> Mouse Wheel Scroll at finger midpoint
 *     * 2-finger Pinch -> Smooth 1x..4x Viewport Zoom & Pan
 */
private class RemoteTouchController(
    private val session: ControllerSession,
    private val viewport: ViewportTransformState,
    private val cursor: VirtualCursorState,
    private val density: Float
) {
    private enum class GestureState {
        IDLE,
        PENDING_DOWN,
        MOVING_POINTER,
        LONG_PRESS_ARMED,
        DRAGGING_LEFT,
        TWO_FINGER_UNDECIDED,
        TWO_FINGER_SCROLL,
        TWO_FINGER_PINCH
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val touchSlopPx = 9f * density
    private val doubleTapDragSlopPx = 18f * density
    private val doubleTapSlopPx = 46f * density
    private val pinchThresholdPx = 28f * density
    private val twoFingerScrollThresholdPx = 12f * density
    private val longPressTimeoutMs = 380L
    private val doubleTapWindowMs = 300L
    private val moveThrottleMs = 15L

    private var state = GestureState.IDLE
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var lastMoveTimeMs = 0L
    private var lastMoveSentMs = 0L
    private var downTimeMs = 0L

    private var lastTapTimeMs = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var isDoubleTapCandidate = false

    // Two-finger vector-classified state
    private var twoFingerDownTimeMs = 0L
    private var down0X = 0f
    private var down0Y = 0f
    private var down1X = 0f
    private var down1Y = 0f
    private var initialPinchSpan = 0f
    private var prevPinchSpan = 0f
    private var initialMidX = 0f
    private var initialMidY = 0f
    private var prevMidX = 0f
    private var prevMidY = 0f
    private var scrollAccumX = 0f
    private var scrollAccumY = 0f
    private var scrollAxisLock = 0 // 0 = unlocked, 1 = vertical, 2 = horizontal

    private var longPressRunnable: Runnable? = null

    fun onTouch(view: View, event: MotionEvent, telemetry: ControllerTelemetry) {
        if (telemetry.peerPlatform != Platform.WINDOWS) {
            handleNativeAndroidTouch(event)
            return
        }
        val pointerMode = telemetry.inputMode == InputMode.VIRTUAL_TRACKPAD
        handleWindowsEvent(view, event, pointerMode)
    }

    private fun cancelLongPress() {
        longPressRunnable?.let { mainHandler.removeCallbacks(it) }
        longPressRunnable = null
    }

    private fun handleWindowsEvent(view: View, event: MotionEvent, pointerMode: Boolean) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelLongPress()
                downX = event.x
                downY = event.y
                lastX = event.x
                lastY = event.y
                val now = System.currentTimeMillis()
                downTimeMs = now
                lastMoveTimeMs = now

                val sinceLastTap = now - lastTapTimeMs
                val distFromLastTap = hypot((event.x - lastTapX).toDouble(), (event.y - lastTapY).toDouble())
                isDoubleTapCandidate = sinceLastTap in 1..doubleTapWindowMs && distFromLastTap <= doubleTapSlopPx
                state = GestureState.PENDING_DOWN

                if (!isDoubleTapCandidate && !cursor.leftHoldLocked) {
                    val runnable = Runnable {
                        if (state == GestureState.PENDING_DOWN) {
                            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            if (pointerMode) {
                                // Armed: lift without moving => Right Click; drag after haptic => Left Drag!
                                state = GestureState.LONG_PRESS_ARMED
                            } else {
                                // Touch Mode: immediate Right Click at touched point
                                val (nx, ny) = viewport.screenToVideoNorm(downX, downY)
                                cursor.moveTo(nx, ny)
                                cursor.triggerClickFeedback(isRight = true)
                                session.sendMouseClick(MouseButton.RIGHT, nx, ny)
                                state = GestureState.LONG_PRESS_ARMED
                            }
                        }
                    }
                    longPressRunnable = runnable
                    mainHandler.postDelayed(runnable, longPressTimeoutMs)
                }
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                cancelLongPress()
                if (state == GestureState.DRAGGING_LEFT && !cursor.leftHoldLocked) {
                    cursor.isDragging = false
                    session.sendMouse(MouseAction.BUTTON_UP, MouseButton.LEFT, cursor.nx, cursor.ny)
                }
                if (event.pointerCount >= 2) {
                    state = GestureState.TWO_FINGER_UNDECIDED
                    twoFingerDownTimeMs = System.currentTimeMillis()
                    down0X = event.getX(0)
                    down0Y = event.getY(0)
                    down1X = event.getX(1)
                    down1Y = event.getY(1)
                    initialPinchSpan = pointerSpan(event)
                    prevPinchSpan = initialPinchSpan
                    initialMidX = (down0X + down1X) * 0.5f
                    initialMidY = (down0Y + down1Y) * 0.5f
                    prevMidX = initialMidX
                    prevMidY = initialMidY
                    scrollAccumX = 0f
                    scrollAccumY = 0f
                    scrollAxisLock = 0
                }
            }

            MotionEvent.ACTION_MOVE -> {
                // Vector-classified 2-finger gesture: reliably separates parallel Scroll from opposite-direction Pinch
                if (state == GestureState.TWO_FINGER_UNDECIDED ||
                    state == GestureState.TWO_FINGER_SCROLL ||
                    state == GestureState.TWO_FINGER_PINCH
                ) {
                    if (event.pointerCount < 2) return
                    val curSpan = pointerSpan(event)
                    val curMidX = (event.getX(0) + event.getX(1)) * 0.5f
                    val curMidY = (event.getY(0) + event.getY(1)) * 0.5f
                    val spanDelta = abs(curSpan - initialPinchSpan)
                    val midDist = hypot((curMidX - initialMidX).toDouble(), (curMidY - initialMidY).toDouble()).toFloat()

                    if (state == GestureState.TWO_FINGER_UNDECIDED) {
                        val v0x = event.getX(0) - down0X
                        val v0y = event.getY(0) - down0Y
                        val v1x = event.getX(1) - down1X
                        val v1y = event.getY(1) - down1Y
                        val dot = v0x * v1x + v0y * v1y

                        if (midDist > twoFingerScrollThresholdPx && dot > 0f && spanDelta < midDist * 0.8f) {
                            state = GestureState.TWO_FINGER_SCROLL
                            if (!pointerMode) {
                                val (nx, ny) = viewport.screenToVideoNorm(initialMidX, initialMidY)
                                cursor.moveTo(nx, ny)
                            }
                            session.sendMouse(MouseAction.MOVE_ABS, MouseButton.NONE, cursor.nx, cursor.ny)
                            scrollAxisLock = if (abs(curMidY - initialMidY) >= abs(curMidX - initialMidX) * 0.85f) 1 else 2
                        } else if (spanDelta > pinchThresholdPx && spanDelta > midDist * 0.85f) {
                            state = GestureState.TWO_FINGER_PINCH
                        }
                    }

                    when (state) {
                        GestureState.TWO_FINGER_PINCH -> {
                            val scaleFactor = if (prevPinchSpan > 12f && curSpan > 12f) {
                                (curSpan / prevPinchSpan).coerceIn(0.8f, 1.25f)
                            } else {
                                1f
                            }
                            viewport.applyPinchAndPan(
                                scaleFactor = scaleFactor,
                                focusX = curMidX,
                                focusY = curMidY,
                                panDx = curMidX - prevMidX,
                                panDy = curMidY - prevMidY
                            )
                        }
                        GestureState.TWO_FINGER_SCROLL -> {
                            val dx = curMidX - prevMidX
                            val dy = curMidY - prevMidY
                            // Emit clean 60-unit detents so every Win32, Electron, and browser window scrolls reliably
                            val wheelPerDp = 5.0f
                            val detent = 60
                            if (scrollAxisLock == 1) {
                                scrollAccumY += (dy / density) * wheelPerDp
                                while (abs(scrollAccumY) >= detent) {
                                    val step = if (scrollAccumY > 0f) detent else -detent
                                    scrollAccumY -= step
                                    session.sendMouse(MouseAction.WHEEL, MouseButton.NONE, 0f, 0f, 0, step)
                                }
                            } else {
                                scrollAccumX += (-dx / density) * wheelPerDp
                                while (abs(scrollAccumX) >= detent) {
                                    val step = if (scrollAccumX > 0f) detent else -detent
                                    scrollAccumX -= step
                                    session.sendMouse(MouseAction.WHEEL, MouseButton.NONE, 0f, 0f, step, 0)
                                }
                            }
                        }
                        else -> Unit
                    }

                    prevPinchSpan = curSpan
                    prevMidX = curMidX
                    prevMidY = curMidY
                    return
                }

                // Single-finger movement
                val now = System.currentTimeMillis()
                val dtMs = (now - lastMoveTimeMs).coerceIn(1L, 64L)
                val dx = event.x - lastX
                val dy = event.y - lastY
                lastX = event.x
                lastY = event.y
                lastMoveTimeMs = now
                val totalDist = hypot((event.x - downX).toDouble(), (event.y - downY).toDouble())

                if (pointerMode) {
                    val activeSlop = if (isDoubleTapCandidate) doubleTapDragSlopPx else touchSlopPx
                    if (state == GestureState.PENDING_DOWN && totalDist > activeSlop) {
                        cancelLongPress()
                        if (isDoubleTapCandidate || cursor.leftHoldLocked) {
                            state = GestureState.DRAGGING_LEFT
                            cursor.isDragging = true
                            if (!cursor.leftHoldLocked) {
                                session.sendMouse(MouseAction.MOVE_ABS, MouseButton.NONE, cursor.nx, cursor.ny)
                                session.sendMouse(MouseAction.BUTTON_DOWN, MouseButton.LEFT, cursor.nx, cursor.ny)
                            }
                        } else {
                            state = GestureState.MOVING_POINTER
                        }
                    } else if (state == GestureState.LONG_PRESS_ARMED && totalDist > touchSlopPx) {
                        state = GestureState.DRAGGING_LEFT
                        cursor.isDragging = true
                        session.sendMouse(MouseAction.MOVE_ABS, MouseButton.NONE, cursor.nx, cursor.ny)
                        session.sendMouse(MouseAction.BUTTON_DOWN, MouseButton.LEFT, cursor.nx, cursor.ny)
                    }

                    if (state == GestureState.MOVING_POINTER || state == GestureState.DRAGGING_LEFT) {
                        applyAcceleratedPointerMove(dx, dy, dtMs, now)
                    }
                } else {
                    if (state == GestureState.LONG_PRESS_ARMED) return
                    val activeSlop = if (isDoubleTapCandidate) doubleTapDragSlopPx else touchSlopPx
                    if (state == GestureState.PENDING_DOWN && totalDist > activeSlop) {
                        cancelLongPress()
                        val (startNx, startNy) = viewport.screenToVideoNorm(downX, downY)
                        val (curNx, curNy) = viewport.screenToVideoNorm(event.x, event.y)
                        state = GestureState.DRAGGING_LEFT
                        cursor.isDragging = true
                        cursor.moveTo(curNx, curNy)
                        if (!cursor.leftHoldLocked) {
                            session.sendMouse(MouseAction.MOVE_ABS, MouseButton.NONE, startNx, startNy)
                            session.sendMouse(MouseAction.BUTTON_DOWN, MouseButton.LEFT, startNx, startNy)
                        }
                        session.sendMouse(MouseAction.MOVE_ABS, MouseButton.NONE, curNx, curNy)
                        lastMoveSentMs = now
                    } else if (state == GestureState.DRAGGING_LEFT) {
                        val (curNx, curNy) = viewport.screenToVideoNorm(event.x, event.y)
                        cursor.moveTo(curNx, curNy)
                        if (now - lastMoveSentMs >= moveThrottleMs) {
                            session.sendMouse(MouseAction.MOVE_ABS, MouseButton.NONE, curNx, curNy)
                            lastMoveSentMs = now
                        }
                    }
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (state == GestureState.TWO_FINGER_UNDECIDED && event.pointerCount == 2) {
                    val elapsed = System.currentTimeMillis() - twoFingerDownTimeMs
                    if (elapsed < 320L) {
                        if (!pointerMode) {
                            val (nx, ny) = viewport.screenToVideoNorm(initialMidX, initialMidY)
                            cursor.moveTo(nx, ny)
                        }
                        cursor.triggerClickFeedback(isRight = true)
                        session.sendMouseClick(MouseButton.RIGHT, cursor.nx, cursor.ny)
                    }
                    // Consume remaining finger lift without triggering click
                    state = GestureState.TWO_FINGER_PINCH
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                cancelLongPress()
                when (state) {
                    GestureState.PENDING_DOWN -> {
                        if (!pointerMode) {
                            val (nx, ny) = viewport.screenToVideoNorm(event.x, event.y)
                            cursor.moveTo(nx, ny)
                        }
                        cursor.triggerClickFeedback(isRight = false)
                        session.sendMouseClick(MouseButton.LEFT, cursor.nx, cursor.ny)
                        lastTapTimeMs = System.currentTimeMillis()
                        lastTapX = event.x
                        lastTapY = event.y
                    }
                    GestureState.LONG_PRESS_ARMED -> {
                        if (pointerMode) {
                            // Lifted without dragging after long-press haptic => Right Click!
                            cursor.triggerClickFeedback(isRight = true)
                            session.sendMouseClick(MouseButton.RIGHT, cursor.nx, cursor.ny)
                        }
                    }
                    GestureState.MOVING_POINTER -> {
                        // Flush final exact cursor position on finger lift
                        session.sendMouse(MouseAction.MOVE_ABS, MouseButton.NONE, cursor.nx, cursor.ny)
                    }
                    GestureState.DRAGGING_LEFT -> {
                        session.sendMouse(MouseAction.MOVE_ABS, MouseButton.NONE, cursor.nx, cursor.ny)
                        if (!cursor.leftHoldLocked) {
                            cursor.isDragging = false
                            session.sendMouse(MouseAction.BUTTON_UP, MouseButton.LEFT, cursor.nx, cursor.ny)
                        }
                    }
                    else -> Unit
                }
                state = GestureState.IDLE
            }
        }
    }

    /**
     * MacBook/ToDesk-style nonlinear pointer acceleration curve with 60Hz packet coalescing
     * so 120Hz phones glide smoothly without flooding Win32 SendInput.
     */
    private fun applyAcceleratedPointerMove(dxPx: Float, dyPx: Float, dtMs: Long, nowMs: Long) {
        val distDp = hypot(dxPx.toDouble(), dyPx.toDouble()).toFloat() / density
        val speedDpPerMs = distDp / dtMs.toFloat()
        val gain = when {
            speedDpPerMs < 0.18f -> 0.85f
            speedDpPerMs < 1.2f -> 0.85f + ((speedDpPerMs - 0.18f) / 1.02f) * 1.25f
            else -> (2.1f + (speedDpPerMs - 1.2f) * 0.65f).coerceAtMost(2.9f)
        }
        val denomW = (viewport.fittedW * viewport.zoomScale).coerceAtLeast(1f)
        val denomH = (viewport.fittedH * viewport.zoomScale).coerceAtLeast(1f)
        val nextNx = (cursor.nx + (dxPx * gain) / denomW).coerceIn(0f, 1f)
        val nextNy = (cursor.ny + (dyPx * gain) / denomH).coerceIn(0f, 1f)
        cursor.moveTo(nextNx, nextNy)
        viewport.autoPanToKeepVisible(nextNx, nextNy)
        if (nowMs - lastMoveSentMs >= moveThrottleMs) {
            session.sendMouse(MouseAction.MOVE_ABS, MouseButton.NONE, nextNx, nextNy)
            lastMoveSentMs = nowMs
        }
    }

    private fun handleNativeAndroidTouch(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val idx = event.actionIndex
                val pid = event.getPointerId(idx)
                val (nx, ny) = viewport.screenToVideoNorm(event.getX(idx), event.getY(idx))
                session.sendTouch(
                    TouchAction.DOWN,
                    pid,
                    nx,
                    ny,
                    event.getPressure(idx).coerceIn(0f, 1f)
                )
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    val pid = event.getPointerId(i)
                    val (nx, ny) = viewport.screenToVideoNorm(event.getX(i), event.getY(i))
                    session.sendTouch(
                        TouchAction.MOVE,
                        pid,
                        nx,
                        ny,
                        event.getPressure(i).coerceIn(0f, 1f)
                    )
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val idx = event.actionIndex
                val pid = event.getPointerId(idx)
                val (nx, ny) = viewport.screenToVideoNorm(event.getX(idx), event.getY(idx))
                session.sendTouch(TouchAction.UP, pid, nx, ny, 0f)
            }
            MotionEvent.ACTION_CANCEL -> {
                for (i in 0 until event.pointerCount) {
                    val pid = event.getPointerId(i)
                    val (nx, ny) = viewport.screenToVideoNorm(event.getX(i), event.getY(i))
                    session.sendTouch(TouchAction.CANCEL, pid, nx, ny, 0f)
                }
            }
        }
    }

    private fun pointerSpan(event: MotionEvent): Float {
        if (event.pointerCount < 2) return 0f
        return hypot(
            (event.getX(1) - event.getX(0)).toDouble(),
            (event.getY(1) - event.getY(0)).toDouble()
        ).toFloat()
    }
}

private fun formatFileSize(bytes: Long): String = when {
    bytes >= 1024L * 1024L * 1024L -> String.format("%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0))
    bytes >= 1024L * 1024L -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> String.format("%.1f KB", bytes / 1024.0)
    else -> "$bytes B"
}
