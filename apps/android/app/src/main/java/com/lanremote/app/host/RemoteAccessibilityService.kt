package com.lanremote.app.host

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.lanremote.app.proto.KeyAction
import com.lanremote.app.proto.KeyModifiers
import com.lanremote.app.proto.RcMessage
import com.lanremote.app.proto.SystemActionType
import com.lanremote.app.proto.TouchAction
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.hypot

/**
 * AccessibilityService for injecting touch gestures, system navigation actions,
 * and UTF-8 text input when this Android device acts as a Host.
 */
class RemoteAccessibilityService : AccessibilityService() {

    private data class ActiveStroke(
        val points: MutableList<Pair<Float, Float>>,
        val startTimeMs: Long
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val activeStrokes = ConcurrentHashMap<Int, ActiveStroke>()
    @Volatile
    private var lastTapX: Float = -1f
    @Volatile
    private var lastTapY: Float = -1f

    // Short-lived shadow state preventing stale AccessibilityNodeInfo cache from dropping
    // or reversing characters during fast consecutive typing or rapid Backspace presses.
    private var shadowWindowId: Int = -1
    private val shadowBounds = Rect()
    private var shadowText: String = ""
    private var shadowCursor: Int = 0
    private var shadowUpdatedAtMs: Long = 0L

    private fun clearTextShadow() {
        shadowWindowId = -1
        shadowBounds.setEmpty()
        shadowText = ""
        shadowCursor = 0
        shadowUpdatedAtMs = 0L
    }

    private fun resolveEditableState(node: AccessibilityNodeInfo): Pair<String, IntRange> {
        runCatching { node.refresh() }
        val liveText = readActualEditableText(node)
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val now = System.currentTimeMillis()
        val sameNode = node.windowId == shadowWindowId &&
            bounds == shadowBounds &&
            now - shadowUpdatedAtMs < 650L

        if (sameNode && liveText != shadowText) {
            // Accessibility node cache hasn't caught up with our previous ACTION_SET_TEXT yet;
            // use our authoritative shadow text & cursor so rapid keystrokes never overwrite each other.
            val c = shadowCursor.coerceIn(0, shadowText.length)
            return shadowText to (c..c)
        }

        val selStart = node.textSelectionStart
        val selEnd = node.textSelectionEnd
        val range = if (selStart in 0..liveText.length && selEnd in selStart..liveText.length) {
            selStart..selEnd
        } else if (sameNode) {
            val c = shadowCursor.coerceIn(0, liveText.length)
            c..c
        } else {
            liveText.length..liveText.length
        }
        return liveText to range
    }

    private fun recordTextShadow(node: AccessibilityNodeInfo, text: String, cursor: Int) {
        shadowWindowId = node.windowId
        node.getBoundsInScreen(shadowBounds)
        shadowText = text
        shadowCursor = cursor.coerceIn(0, text.length)
        shadowUpdatedAtMs = System.currentTimeMillis()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isConnected.value = true
        applySoftKeyboardMode(remoteControlActive.get())
        Log.i(TAG, "RC_APP: ACCESSIBILITY_CONNECTED")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        applySoftKeyboardMode(false)
        super.onDestroy()
        if (instance === this) {
            instance = null
        }
        _isConnected.value = false
        activeStrokes.clear()
    }

    fun applySoftKeyboardMode(hideLocalIme: Boolean) {
        mainHandler.post {
            runCatching {
                val targetMode = if (hideLocalIme) SHOW_MODE_HIDDEN else SHOW_MODE_AUTO
                softKeyboardController.showMode = targetMode
                Log.i(TAG, "RC_APP: A11Y_SOFT_KEYBOARD_MODE hidden=$hideLocalIme actual=${softKeyboardController.showMode}")
            }.onFailure { t ->
                Log.w(TAG, "RC_APP: Failed to update softKeyboardController mode: ${t.message}")
            }
        }
    }

    fun injectTouch(msg: RcMessage.TouchEvent) {
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels.coerceAtLeast(1)
        val screenH = dm.heightPixels.coerceAtLeast(1)
        val px = (msg.xNorm.coerceIn(0f, 1f) * (screenW - 1)).coerceIn(0f, (screenW - 1).toFloat())
        val py = (msg.yNorm.coerceIn(0f, 1f) * (screenH - 1)).coerceIn(0f, (screenH - 1).toFloat())

        when (msg.action) {
            TouchAction.DOWN -> {
                lastTapX = px
                lastTapY = py
                mainHandler.post { clearTextShadow() }
                activeStrokes[msg.pointerId] = ActiveStroke(
                    points = mutableListOf(px to py),
                    startTimeMs = System.currentTimeMillis()
                )
            }
            TouchAction.MOVE -> {
                val stroke = activeStrokes[msg.pointerId] ?: return
                val last = stroke.points.lastOrNull()
                if (last == null || hypot((px - last.first).toDouble(), (py - last.second).toDouble()) >= 3.0) {
                    if (stroke.points.size < 128) {
                        stroke.points.add(px to py)
                    }
                }
            }
            TouchAction.UP -> {
                val stroke = activeStrokes.remove(msg.pointerId)
                if (stroke == null) {
                    dispatchTap(px, py, 40L)
                    return
                }
                stroke.points.add(px to py)
                val elapsed = (System.currentTimeMillis() - stroke.startTimeMs).coerceIn(30L, 1200L)
                val start = stroke.points.first()
                val dist = hypot((px - start.first).toDouble(), (py - start.second).toDouble())
                if (dist < 16.0) {
                    dispatchTap(start.first, start.second, elapsed.coerceAtMost(600L))
                } else {
                    dispatchPath(stroke.points, elapsed.coerceIn(60L, 1200L))
                }
            }
            TouchAction.CANCEL -> {
                activeStrokes.remove(msg.pointerId)
            }
        }
    }

    fun dispatchTap(x: Float, y: Float, durationMs: Long = 40L) {
        mainHandler.post {
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceAtLeast(10L))
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            dispatchGesture(gesture, null, null)
        }
    }

    private fun dispatchPath(points: List<Pair<Float, Float>>, durationMs: Long) {
        if (points.isEmpty()) return
        mainHandler.post {
            val path = Path()
            path.moveTo(points[0].first, points[0].second)
            for (i in 1 until points.size) {
                path.lineTo(points[i].first, points[i].second)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceAtLeast(20L))
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            dispatchGesture(gesture, null, null)
        }
    }

    fun injectSystemAction(action: SystemActionType): Boolean {
        return when (action) {
            SystemActionType.HOME -> performGlobalAction(GLOBAL_ACTION_HOME)
            SystemActionType.BACK -> performGlobalAction(GLOBAL_ACTION_BACK)
            SystemActionType.RECENTS -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            SystemActionType.NOTIFICATIONS -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            SystemActionType.POWER -> performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
            SystemActionType.SCREEN_OFF, SystemActionType.WIN_LOCK -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                } else {
                    false
                }
            }
            else -> false
        }
    }

    fun injectKeyEvent(msg: RcMessage.KeyEvent) {
        if (msg.action != KeyAction.DOWN) return
        val hasCtrl = (msg.modifiers and KeyModifiers.CTRL) != 0
        val hasShift = (msg.modifiers and KeyModifiers.SHIFT) != 0

        if (hasCtrl) {
            when (msg.keyCode) {
                0x04 -> { // Ctrl+A
                    mainHandler.post { selectAllFocused() }
                    return
                }
                0x06 -> { // Ctrl+C
                    mainHandler.post { findFocusedEditable()?.performAction(AccessibilityNodeInfo.ACTION_COPY) }
                    return
                }
                0x1B -> { // Ctrl+X
                    mainHandler.post { findFocusedEditable()?.performAction(AccessibilityNodeInfo.ACTION_CUT) }
                    return
                }
                0x19 -> { // Ctrl+V
                    mainHandler.post { findFocusedEditable()?.performAction(AccessibilityNodeInfo.ACTION_PASTE) }
                    return
                }
            }
        }

        when (msg.keyCode) {
            0x29 -> performGlobalAction(GLOBAL_ACTION_BACK) // Escape
            0x2A -> mainHandler.post { deleteBackwardInFocused() } // Backspace
            0x4C -> mainHandler.post { deleteForwardInFocused() } // Delete
            0x28 -> mainHandler.post { submitOrNewlineInFocused() } // Enter
            0x2B -> injectText("\t") // Tab
            0x50 -> mainHandler.post { moveCursorInFocused(-1) } // ArrowLeft
            0x4F -> mainHandler.post { moveCursorInFocused(1) } // ArrowRight
            0x4A -> mainHandler.post { moveCursorToEdgeInFocused(toEnd = false) } // Home
            0x4D -> mainHandler.post { moveCursorToEdgeInFocused(toEnd = true) } // End
            else -> {
                val ch = hidToPrintableChar(msg.keyCode, hasShift)
                if (ch != null) {
                    injectText(ch.toString())
                }
            }
        }
    }

    fun injectText(text: String) {
        if (text.isEmpty()) return
        mainHandler.post {
            val focused = findFocusedEditable()
            Log.i(
                TAG,
                "RC_APP: A11Y_INJECT_TEXT len=${text.length} found=${focused != null} " +
                    "cls=${focused?.className} editable=${focused?.isEditable} pwd=${focused?.isPassword}"
            )
            if (focused != null) {
                if (!focused.isFocused) {
                    focused.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                }
                val supportsSetText = supportsAction(focused, AccessibilityNodeInfo.ACTION_SET_TEXT)
                val preferPaste = focused.isPassword ||
                    !supportsSetText ||
                    isWebViewOrCustomEditor(focused)

                if (preferPaste) {
                    val pasted = pasteViaClipboard(focused, text)
                    if (pasted || !supportsSetText) {
                        return@post
                    }
                }

                val (current, sel) = resolveEditableState(focused)
                val selStart = sel.first
                val selEnd = sel.last
                val nextText = current.substring(0, selStart) + text + current.substring(selEnd)
                val nextCursor = selStart + text.length
                val args = Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        nextText
                    )
                }
                val ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                if (ok) {
                    recordTextShadow(focused, nextText, nextCursor)
                    if (nextCursor < nextText.length) {
                        scheduleCursorPositionAfterRecompose(focused, nextText, nextCursor)
                    }
                } else {
                    Log.w(TAG, "RC_APP: ACTION_SET_TEXT returned false, falling back to clipboard paste")
                    clearTextShadow()
                    pasteViaClipboard(focused, text)
                }
            } else {
                Log.w(TAG, "RC_APP: A11Y_INJECT_TEXT no editable node found; copied to clipboard")
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("lan-remote", text))
            }
        }
    }

    private fun supportsAction(node: AccessibilityNodeInfo, actionId: Int): Boolean {
        return node.actionList?.any { it.id == actionId } == true
    }

    private fun isEditableCandidate(node: AccessibilityNodeInfo): Boolean {
        if (!node.isVisibleToUser || !node.isEnabled) return false
        if (node.isEditable) return true
        if (supportsAction(node, AccessibilityNodeInfo.ACTION_SET_TEXT)) return true
        val cls = node.className?.toString().orEmpty()
        return cls.contains("EditText", ignoreCase = true) ||
            cls.contains("AutoComplete", ignoreCase = true)
    }

    private fun isWebViewOrCustomEditor(node: AccessibilityNodeInfo): Boolean {
        val cls = node.className?.toString().orEmpty()
        if (cls.contains("WebView", ignoreCase = true)) return true
        val pkg = node.packageName?.toString().orEmpty()
        return pkg.contains("chrome", ignoreCase = true) ||
            pkg.contains("webview", ignoreCase = true) ||
            pkg.contains("browser", ignoreCase = true)
    }

    private fun findFocusedEditable(): AccessibilityNodeInfo? {
        // 1. Direct system input focus (and its subtree if a container holds focus)
        val direct = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (direct != null) {
            if (isEditableCandidate(direct)) return direct
            findEditableInTree(direct, requireFocused = true)?.let { return it }
            findEditableInTree(direct, requireFocused = false)?.let { return it }
        }

        // 2. Active application window focused editable node
        rootInActiveWindow?.let { root ->
            findEditableInTree(root, requireFocused = true)?.let { return it }
        }

        // 3. Scan all interactive application windows (critical when IME window or overlays are visible)
        val appRoots = collectApplicationRoots()
        for (root in appRoots) {
            findEditableInTree(root, requireFocused = true)?.let { return it }
        }

        // 4. Fallback: editable node containing last tapped coordinates
        val tx = lastTapX.toInt()
        val ty = lastTapY.toInt()
        if (tx >= 0 && ty >= 0) {
            for (root in appRoots) {
                findEditableAtPoint(root, tx, ty)?.let { return it }
            }
        }

        // 5. Last resort: visible editable node in the focused application window (prefer bottom-most, e.g. chat input)
        for (root in appRoots) {
            val all = ArrayList<AccessibilityNodeInfo>()
            collectEditableNodes(root, all, maxCount = 24)
            if (all.isNotEmpty()) {
                return all.last()
            }
        }
        return null
    }

    private fun collectApplicationRoots(): List<AccessibilityNodeInfo> {
        val result = ArrayList<AccessibilityNodeInfo>()
        val seenRoots = HashSet<Int>()
        runCatching {
            val winList = windows ?: emptyList()
            val sorted = winList
                .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                .sortedWith(compareByDescending<AccessibilityWindowInfo> { it.isFocused }.thenByDescending { it.isActive })
            for (w in sorted) {
                val r = w.root ?: continue
                val id = System.identityHashCode(r)
                if (seenRoots.add(id)) {
                    result.add(r)
                }
            }
        }
        rootInActiveWindow?.let { r ->
            val id = System.identityHashCode(r)
            if (seenRoots.add(id)) {
                result.add(r)
            }
        }
        return result
    }

    private fun findEditableInTree(root: AccessibilityNodeInfo, requireFocused: Boolean): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 400) {
            val node = queue.removeFirst()
            visited++
            if (isEditableCandidate(node) && (!requireFocused || node.isFocused)) {
                return node
            }
            val count = node.childCount
            for (i in 0 until count) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    private fun findEditableAtPoint(root: AccessibilityNodeInfo, x: Int, y: Int): AccessibilityNodeInfo? {
        val bounds = Rect()
        val matches = ArrayList<AccessibilityNodeInfo>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 400) {
            val node = queue.removeFirst()
            visited++
            if (isEditableCandidate(node)) {
                node.getBoundsInScreen(bounds)
                if (bounds.contains(x, y)) {
                    matches.add(node)
                }
            }
            val count = node.childCount
            for (i in 0 until count) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        // Prefer smallest bounding box (most specific editable view)
        return matches.minByOrNull { n ->
            val r = Rect()
            n.getBoundsInScreen(r)
            r.width().toLong() * r.height().toLong()
        }
    }

    private fun collectEditableNodes(
        root: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>,
        maxCount: Int
    ) {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 400 && out.size < maxCount) {
            val node = queue.removeFirst()
            visited++
            if (isEditableCandidate(node)) {
                out.add(node)
            }
            val count = node.childCount
            for (i in 0 until count) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
    }

    private fun readActualEditableText(node: AccessibilityNodeInfo): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText) {
            return ""
        }
        val txt = node.text?.toString().orEmpty()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val hint = node.hintText?.toString()
            if (!hint.isNullOrEmpty() && txt == hint && node.textSelectionStart <= 0 && node.textSelectionEnd <= 0) {
                return ""
            }
        }
        return txt
    }

    private fun setCursorPosition(node: AccessibilityNodeInfo, pos: Int) {
        val selArgs = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, pos)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, pos)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
    }

    /**
     * Never invoke ACTION_SET_SELECTION synchronously right after ACTION_SET_TEXT:
     * Jetpack Compose TextFields schedule recomposition for the next frame, so an immediate
     * ACTION_SET_SELECTION calls onValueChange() with the OLD pre-edit text and reverts the edit!
     * Only apply cursor positioning asynchronously when editing in the middle of text.
     */
    private fun scheduleCursorPositionAfterRecompose(
        node: AccessibilityNodeInfo,
        expectedText: String,
        pos: Int
    ) {
        mainHandler.postDelayed({
            val liveNode = findFocusedEditable() ?: node
            runCatching { liveNode.refresh() }
            val liveText = readActualEditableText(liveNode)
            if (liveText == expectedText) {
                setCursorPosition(liveNode, pos.coerceIn(0, liveText.length))
            }
        }, 45L)
    }

    private fun selectAllFocused() {
        val focused = findFocusedEditable() ?: return
        val current = readActualEditableText(focused)
        val selArgs = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, current.length)
        }
        focused.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
    }

    private fun moveCursorInFocused(delta: Int) {
        val focused = findFocusedEditable() ?: return
        val current = readActualEditableText(focused)
        val cur = focused.textSelectionEnd.takeIf { it in 0..current.length } ?: current.length
        val next = (cur + delta).coerceIn(0, current.length)
        setCursorPosition(focused, next)
    }

    private fun moveCursorToEdgeInFocused(toEnd: Boolean) {
        val focused = findFocusedEditable() ?: return
        val current = readActualEditableText(focused)
        setCursorPosition(focused, if (toEnd) current.length else 0)
    }

    private fun deleteBackwardInFocused() {
        val focused = findFocusedEditable() ?: return
        if (!focused.isFocused) {
            focused.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        }
        val (current, sel) = resolveEditableState(focused)
        if (current.isEmpty()) return
        val selStart = sel.first
        val selEnd = sel.last
        val nextText: String
        val nextCursor: Int
        if (selEnd > selStart) {
            nextText = current.substring(0, selStart) + current.substring(selEnd)
            nextCursor = selStart
        } else if (selStart > 0) {
            nextText = current.substring(0, selStart - 1) + current.substring(selStart)
            nextCursor = selStart - 1
        } else {
            return
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, nextText)
        }
        val ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        Log.i(TAG, "RC_APP: A11Y_BACKSPACE ok=$ok prevLen=${current.length} nextLen=${nextText.length} cursor=$nextCursor")
        if (ok) {
            recordTextShadow(focused, nextText, nextCursor)
            if (nextCursor < nextText.length) {
                scheduleCursorPositionAfterRecompose(focused, nextText, nextCursor)
            }
        } else if (selStart > 0) {
            // Fallback for WebView / custom editors that reject ACTION_SET_TEXT
            val selArgs = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, if (selEnd > selStart) selStart else selStart - 1)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, if (selEnd > selStart) selEnd else selStart)
            }
            if (focused.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)) {
                focused.performAction(AccessibilityNodeInfo.ACTION_CUT)
                clearTextShadow()
            }
        }
    }

    private fun deleteForwardInFocused() {
        val focused = findFocusedEditable() ?: return
        if (!focused.isFocused) {
            focused.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        }
        val (current, sel) = resolveEditableState(focused)
        if (current.isEmpty()) return
        val selStart = sel.first
        val selEnd = sel.last
        val nextText: String
        val nextCursor: Int
        if (selEnd > selStart) {
            nextText = current.substring(0, selStart) + current.substring(selEnd)
            nextCursor = selStart
        } else if (selStart < current.length) {
            nextText = current.substring(0, selStart) + current.substring(selStart + 1)
            nextCursor = selStart
        } else {
            return
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, nextText)
        }
        if (focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            recordTextShadow(focused, nextText, nextCursor)
            if (nextCursor < nextText.length) {
                scheduleCursorPositionAfterRecompose(focused, nextText, nextCursor)
            }
        }
    }

    private fun submitOrNewlineInFocused() {
        val focused = findFocusedEditable() ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val acted = focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            if (acted) return
        }
        injectText("\n")
    }

    private fun pasteViaClipboard(node: AccessibilityNodeInfo, text: String): Boolean {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        cm.setPrimaryClip(ClipData.newPlainText("lan-remote", text))
        val pasted = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        if (!pasted) {
            mainHandler.postDelayed({
                val retryNode = findFocusedEditable() ?: node
                if (!retryNode.isFocused) {
                    retryNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                }
                val retryOk = retryNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                Log.i(TAG, "RC_APP: A11Y_PASTE_RETRY ok=$retryOk")
            }, 35L)
        }
        return pasted
    }

    private fun hidToPrintableChar(hid: Int, shift: Boolean): Char? {
        if (hid in 0x04..0x1D) {
            val base = if (shift) 'A' else 'a'
            return (base.code + (hid - 0x04)).toChar()
        }
        if (hid in 0x1E..0x26) {
            val normal = "123456789"[hid - 0x1E]
            val shifted = "!@#$%^&*("[hid - 0x1E]
            return if (shift) shifted else normal
        }
        return when (hid) {
            0x27 -> if (shift) ')' else '0'
            0x2C -> ' '
            0x2D -> if (shift) '_' else '-'
            0x2E -> if (shift) '+' else '='
            0x2F -> if (shift) '{' else '['
            0x30 -> if (shift) '}' else ']'
            0x31 -> if (shift) '|' else '\\'
            0x33 -> if (shift) ':' else ';'
            0x34 -> if (shift) '"' else '\''
            0x35 -> if (shift) '~' else '`'
            0x36 -> if (shift) '<' else ','
            0x37 -> if (shift) '>' else '.'
            0x38 -> if (shift) '?' else '/'
            else -> null
        }
    }

    companion object {
        private const val TAG = "RC_APP"

        @Volatile
        var instance: RemoteAccessibilityService? = null
            private set

        private val remoteControlActive = java.util.concurrent.atomic.AtomicBoolean(false)

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        /**
         * Suppresses the controlled Android phone's on-screen soft keyboard while a remote
         * controller is connected (eliminating MIUI/OriginOS black FLAG_SECURE IME boxes),
         * and restores SHOW_MODE_AUTO automatically when all remote controllers disconnect.
         */
        fun setRemoteControlActive(active: Boolean) {
            val changed = remoteControlActive.getAndSet(active) != active
            val svc = instance ?: return
            if (changed || active) {
                svc.applySoftKeyboardMode(active)
            }
        }
    }
}
