package com.lanremote.agent;

import android.hardware.input.InputManager;
import android.os.IBinder;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * Privileged input injection via InputManagerGlobal (Android 14/15) / InputManager (Android 11-13),
 * plus system actions including true ScreenOff/ScreenOn via SurfaceControl.setDisplayPowerMode.
 */
public final class InputInjector {
    private static final int INJECT_INPUT_EVENT_MODE_ASYNC = 0;
    private static final int POWER_MODE_OFF = 0;
    private static final int POWER_MODE_NORMAL = 2;
    private static final int MAX_POINTERS = 10;

    private static final class PointerState {
        final int pointerId;
        float x;
        float y;
        float pressure;

        PointerState(int pointerId, float x, float y, float pressure) {
            this.pointerId = pointerId;
            this.x = x;
            this.y = y;
            this.pressure = pressure;
        }
    }

    private final ClipboardService clipboardService;
    private final Object touchLock = new Object();
    private final LinkedHashMap<Integer, PointerState> activePointers = new LinkedHashMap<>();

    private Object inputManagerInstance;
    private Method injectInputEventMethod;

    private volatile int displayWidth;
    private volatile int displayHeight;
    private long touchDownTimeMs = 0L;
    private long lastKeyDownTimeMs = 0L;
    private float mouseXNorm = 0.5f;
    private float mouseYNorm = 0.5f;
    private boolean mouseLeftDown = false;
    private int currentUserRotation = 0;

    public InputInjector(int displayWidth, int displayHeight, ClipboardService clipboardService) {
        this.displayWidth = Math.max(1, displayWidth);
        this.displayHeight = Math.max(1, displayHeight);
        this.clipboardService = clipboardService;
        initInputManager();
    }

    public void updateDisplaySize(int width, int height) {
        if (width > 0 && height > 0) {
            this.displayWidth = width;
            this.displayHeight = height;
        }
    }

    private void initInputManager() {
        // 1. Android 14/15: android.hardware.input.InputManagerGlobal.getInstance()
        try {
            Class<?> imgClass = Class.forName("android.hardware.input.InputManagerGlobal");
            Object inst = imgClass.getMethod("getInstance").invoke(null);
            if (inst != null) {
                Method m = imgClass.getMethod("injectInputEvent", InputEvent.class, int.class);
                inputManagerInstance = inst;
                injectInputEventMethod = m;
                AgentMain.log("InputInjector initialized via InputManagerGlobal");
                return;
            }
        } catch (Throwable t) {
            AgentMain.log("InputManagerGlobal unavailable (" + t.getMessage() + "), trying InputManager");
        }

        // 2. Android 11-13: android.hardware.input.InputManager.getInstance()
        try {
            Method getInst = InputManager.class.getMethod("getInstance");
            Object inst = getInst.invoke(null);
            if (inst != null) {
                Method m = InputManager.class.getMethod("injectInputEvent", InputEvent.class, int.class);
                inputManagerInstance = inst;
                injectInputEventMethod = m;
                AgentMain.log("InputInjector initialized via InputManager");
                return;
            }
        } catch (Throwable t) {
            AgentMain.log("InputManager.getInstance failed: " + t.getMessage());
        }
    }

    private boolean injectEvent(InputEvent event) {
        if (inputManagerInstance == null || injectInputEventMethod == null) {
            return false;
        }
        try {
            Object res = injectInputEventMethod.invoke(inputManagerInstance, event, INJECT_INPUT_EVENT_MODE_ASYNC);
            return Boolean.TRUE.equals(res);
        } catch (Throwable t) {
            Throwable root = (t.getCause() != null) ? t.getCause() : t;
            AgentMain.log("injectInputEvent failed: " + root.getClass().getSimpleName() + ": " + root.getMessage());
            return false;
        }
    }

    public void handleTouch(RcProto.TouchEventMsg msg) {
        synchronized (touchLock) {
            int w = (msg.screenW > 0) ? msg.screenW : displayWidth;
            int h = (msg.screenH > 0) ? msg.screenH : displayHeight;
            float px = clamp01(msg.xNorm) * w;
            float py = clamp01(msg.yNorm) * h;
            float pressure = (msg.pressure > 0.0f) ? clamp01(msg.pressure) : 1.0f;
            long now = SystemClock.uptimeMillis();

            switch (msg.action) {
                case RcProto.TOUCH_ACTION_DOWN: {
                    if (activePointers.size() >= MAX_POINTERS && !activePointers.containsKey(msg.pointerId)) {
                        return;
                    }
                    activePointers.put(msg.pointerId, new PointerState(msg.pointerId, px, py, pressure));
                    int idx = indexOfPointer(msg.pointerId);
                    int androidAction;
                    if (activePointers.size() == 1) {
                        touchDownTimeMs = now;
                        androidAction = MotionEvent.ACTION_DOWN;
                    } else {
                        androidAction = MotionEvent.ACTION_POINTER_DOWN
                                | (idx << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
                    }
                    dispatchTouchMotionEvent(touchDownTimeMs, now, androidAction);
                    break;
                }
                case RcProto.TOUCH_ACTION_MOVE: {
                    PointerState ps = activePointers.get(msg.pointerId);
                    if (ps == null) {
                        return;
                    }
                    ps.x = px;
                    ps.y = py;
                    ps.pressure = pressure;
                    dispatchTouchMotionEvent(touchDownTimeMs, now, MotionEvent.ACTION_MOVE);
                    break;
                }
                case RcProto.TOUCH_ACTION_UP: {
                    PointerState ps = activePointers.get(msg.pointerId);
                    if (ps == null) {
                        return;
                    }
                    ps.x = px;
                    ps.y = py;
                    ps.pressure = 0.0f;
                    int idx = indexOfPointer(msg.pointerId);
                    int androidAction = (activePointers.size() == 1)
                            ? MotionEvent.ACTION_UP
                            : (MotionEvent.ACTION_POINTER_UP
                                    | (idx << MotionEvent.ACTION_POINTER_INDEX_SHIFT));
                    dispatchTouchMotionEvent(touchDownTimeMs, now, androidAction);
                    activePointers.remove(msg.pointerId);
                    break;
                }
                case RcProto.TOUCH_ACTION_CANCEL: {
                    if (!activePointers.isEmpty()) {
                        dispatchTouchMotionEvent(touchDownTimeMs, now, MotionEvent.ACTION_CANCEL);
                        activePointers.clear();
                    }
                    break;
                }
                default:
                    break;
            }
        }
    }

    private int indexOfPointer(int pointerId) {
        int idx = 0;
        for (Integer id : activePointers.keySet()) {
            if (id == pointerId) {
                return idx;
            }
            idx++;
        }
        return 0;
    }

    private void dispatchTouchMotionEvent(long downTime, long eventTime, int action) {
        int count = activePointers.size();
        if (count == 0) {
            return;
        }
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[count];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[count];
        int i = 0;
        for (PointerState ps : activePointers.values()) {
            MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
            pp.id = ps.pointerId;
            pp.toolType = MotionEvent.TOOL_TYPE_FINGER;
            props[i] = pp;

            MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
            pc.x = ps.x;
            pc.y = ps.y;
            pc.pressure = ps.pressure;
            pc.size = 1.0f;
            coords[i] = pc;
            i++;
        }

        MotionEvent ev = MotionEvent.obtain(
                downTime,
                eventTime,
                action,
                count,
                props,
                coords,
                0,
                0,
                1.0f,
                1.0f,
                0,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0);
        try {
            injectEvent(ev);
        } finally {
            ev.recycle();
        }
    }

    public void handleMouse(RcProto.MouseEventMsg msg) {
        switch (msg.action) {
            case RcProto.MOUSE_ACTION_MOVE_ABS:
                mouseXNorm = clamp01(msg.x);
                mouseYNorm = clamp01(msg.y);
                if (mouseLeftDown) {
                    handleTouch(
                            new RcProto.TouchEventMsg(
                                    RcProto.TOUCH_ACTION_MOVE,
                                    0,
                                    mouseXNorm,
                                    mouseYNorm,
                                    1.0f,
                                    displayWidth,
                                    displayHeight));
                }
                break;
            case RcProto.MOUSE_ACTION_MOVE_REL:
                mouseXNorm = clamp01(mouseXNorm + msg.deltaX / (float) displayWidth);
                mouseYNorm = clamp01(mouseYNorm + msg.deltaY / (float) displayHeight);
                if (mouseLeftDown) {
                    handleTouch(
                            new RcProto.TouchEventMsg(
                                    RcProto.TOUCH_ACTION_MOVE,
                                    0,
                                    mouseXNorm,
                                    mouseYNorm,
                                    1.0f,
                                    displayWidth,
                                    displayHeight));
                }
                break;
            case RcProto.MOUSE_ACTION_BUTTON_DOWN:
                if (msg.x >= 0.0f && msg.x <= 1.0f && msg.y >= 0.0f && msg.y <= 1.0f) {
                    mouseXNorm = msg.x;
                    mouseYNorm = msg.y;
                }
                if (msg.button == RcProto.MOUSE_BUTTON_LEFT) {
                    mouseLeftDown = true;
                    handleTouch(
                            new RcProto.TouchEventMsg(
                                    RcProto.TOUCH_ACTION_DOWN,
                                    0,
                                    mouseXNorm,
                                    mouseYNorm,
                                    1.0f,
                                    displayWidth,
                                    displayHeight));
                } else if (msg.button == RcProto.MOUSE_BUTTON_RIGHT
                        || msg.button == RcProto.MOUSE_BUTTON_BACK) {
                    injectKeyClick(KeyEvent.KEYCODE_BACK);
                } else if (msg.button == RcProto.MOUSE_BUTTON_MIDDLE) {
                    injectKeyClick(KeyEvent.KEYCODE_HOME);
                } else if (msg.button == RcProto.MOUSE_BUTTON_FORWARD) {
                    injectKeyClick(KeyEvent.KEYCODE_FORWARD);
                }
                break;
            case RcProto.MOUSE_ACTION_BUTTON_UP:
                if (msg.x >= 0.0f && msg.x <= 1.0f && msg.y >= 0.0f && msg.y <= 1.0f) {
                    mouseXNorm = msg.x;
                    mouseYNorm = msg.y;
                }
                if (msg.button == RcProto.MOUSE_BUTTON_LEFT && mouseLeftDown) {
                    mouseLeftDown = false;
                    handleTouch(
                            new RcProto.TouchEventMsg(
                                    RcProto.TOUCH_ACTION_UP,
                                    0,
                                    mouseXNorm,
                                    mouseYNorm,
                                    0.0f,
                                    displayWidth,
                                    displayHeight));
                }
                break;
            case RcProto.MOUSE_ACTION_WHEEL:
                injectScroll(mouseXNorm * displayWidth, mouseYNorm * displayHeight, msg.deltaX, msg.deltaY);
                break;
            default:
                break;
        }
    }

    private void injectScroll(float px, float py, int deltaX, int deltaY) {
        long now = SystemClock.uptimeMillis();
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[1];
        props[0] = new MotionEvent.PointerProperties();
        props[0].id = 0;
        props[0].toolType = MotionEvent.TOOL_TYPE_MOUSE;

        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[1];
        coords[0] = new MotionEvent.PointerCoords();
        coords[0].x = px;
        coords[0].y = py;
        // Standard wheel delta is often multiples of 120 or +-1..3; normalize sensibly
        float vScroll = (Math.abs(deltaY) >= 60) ? (deltaY / 120.0f) : (float) deltaY;
        float hScroll = (Math.abs(deltaX) >= 60) ? (deltaX / 120.0f) : (float) deltaX;
        coords[0].setAxisValue(MotionEvent.AXIS_VSCROLL, vScroll);
        coords[0].setAxisValue(MotionEvent.AXIS_HSCROLL, hScroll);

        MotionEvent ev = MotionEvent.obtain(
                now,
                now,
                MotionEvent.ACTION_SCROLL,
                1,
                props,
                coords,
                0,
                0,
                1.0f,
                1.0f,
                0,
                0,
                InputDevice.SOURCE_MOUSE,
                0);
        try {
            injectEvent(ev);
        } finally {
            ev.recycle();
        }
    }

    public void handleKey(RcProto.KeyEventMsg msg) {
        int androidKeyCode = RcProto.hidToAndroidKeyCode(msg.keyCode);
        if (androidKeyCode < 0) {
            return;
        }
        int action = (msg.action == RcProto.KEY_ACTION_DOWN) ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP;
        int meta = mapModifiers(msg.modifiers);
        long now = SystemClock.uptimeMillis();
        if (action == KeyEvent.ACTION_DOWN && !msg.repeat) {
            lastKeyDownTimeMs = now;
        }
        long downTime = (lastKeyDownTimeMs > 0L) ? lastKeyDownTimeMs : now;
        int repeatCount = msg.repeat ? 1 : 0;

        KeyEvent ev = new KeyEvent(
                downTime,
                now,
                action,
                androidKeyCode,
                repeatCount,
                meta,
                KeyCharacterMap.VIRTUAL_KEYBOARD,
                0,
                0,
                InputDevice.SOURCE_KEYBOARD);
        injectEvent(ev);
    }

    public void handleTextInput(RcProto.TextInputMsg msg) {
        if (msg == null || msg.text == null || msg.text.isEmpty()) {
            return;
        }
        String text = msg.text;
        // Fast path: pure ASCII printable text injected directly via KeyCharacterMap with valid timestamps & source
        if (isPureAsciiPrintable(text) && text.length() <= 256) {
            try {
                KeyCharacterMap kcm = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);
                KeyEvent[] events = kcm.getEvents(text.toCharArray());
                if (events != null && events.length > 0) {
                    boolean allOk = true;
                    long baseNow = SystemClock.uptimeMillis();
                    for (int i = 0; i < events.length; i++) {
                        KeyEvent raw = events[i];
                        long ts = baseNow + (i * 2L);
                        KeyEvent fixed = new KeyEvent(
                                ts,
                                ts,
                                raw.getAction(),
                                raw.getKeyCode(),
                                raw.getRepeatCount(),
                                raw.getMetaState(),
                                KeyCharacterMap.VIRTUAL_KEYBOARD,
                                raw.getScanCode(),
                                raw.getFlags(),
                                InputDevice.SOURCE_KEYBOARD);
                        if (!injectEvent(fixed)) {
                            allOk = false;
                            break;
                        }
                    }
                    if (allOk) {
                        return;
                    }
                }
            } catch (Throwable t) {
                AgentMain.log("KeyCharacterMap text inject failed: " + t.getMessage());
            }
        }

        // Unicode / CJK / multi-line path: set Android clipboard via IClipboard + Ctrl+V paste
        if (clipboardService != null && clipboardService.setLocalClipboardSilent(text)) {
            try {
                Thread.sleep(40L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            if (injectCtrlV()) {
                return;
            }
            injectKeyClick(KeyEvent.KEYCODE_PASTE);
            return;
        }

        // Fallback: shell `input text` for ASCII if clipboard service unavailable
        if (isPureAsciiPrintable(text)) {
            try {
                String escaped = text.replace(" ", "%s");
                Runtime.getRuntime().exec(new String[] {"input", "text", escaped}).waitFor();
            } catch (Throwable t) {
                AgentMain.log("Fallback input text failed: " + t.getMessage());
            }
        }
    }

    private boolean injectCtrlV() {
        long now = SystemClock.uptimeMillis();
        int ctrlMeta = KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON;
        boolean ok = true;
        ok &= injectEvent(new KeyEvent(
                now,
                now,
                KeyEvent.ACTION_DOWN,
                KeyEvent.KEYCODE_CTRL_LEFT,
                0,
                ctrlMeta,
                KeyCharacterMap.VIRTUAL_KEYBOARD,
                0,
                0,
                InputDevice.SOURCE_KEYBOARD));
        ok &= injectEvent(new KeyEvent(
                now + 5,
                now + 5,
                KeyEvent.ACTION_DOWN,
                KeyEvent.KEYCODE_V,
                0,
                ctrlMeta,
                KeyCharacterMap.VIRTUAL_KEYBOARD,
                0,
                0,
                InputDevice.SOURCE_KEYBOARD));
        ok &= injectEvent(new KeyEvent(
                now + 5,
                now + 15,
                KeyEvent.ACTION_UP,
                KeyEvent.KEYCODE_V,
                0,
                ctrlMeta,
                KeyCharacterMap.VIRTUAL_KEYBOARD,
                0,
                0,
                InputDevice.SOURCE_KEYBOARD));
        ok &= injectEvent(new KeyEvent(
                now,
                now + 20,
                KeyEvent.ACTION_UP,
                KeyEvent.KEYCODE_CTRL_LEFT,
                0,
                0,
                KeyCharacterMap.VIRTUAL_KEYBOARD,
                0,
                0,
                InputDevice.SOURCE_KEYBOARD));
        return ok;
    }

    public void handleSystemAction(RcProto.SystemActionMsg msg) {
        switch (msg.action) {
            case RcProto.SYS_ACTION_HOME:
                injectKeyClick(KeyEvent.KEYCODE_HOME);
                break;
            case RcProto.SYS_ACTION_BACK:
                injectKeyClick(KeyEvent.KEYCODE_BACK);
                break;
            case RcProto.SYS_ACTION_RECENTS:
                injectKeyClick(KeyEvent.KEYCODE_APP_SWITCH);
                break;
            case RcProto.SYS_ACTION_POWER:
                injectKeyClick(KeyEvent.KEYCODE_POWER);
                break;
            case RcProto.SYS_ACTION_VOLUME_UP:
                injectKeyClick(KeyEvent.KEYCODE_VOLUME_UP);
                break;
            case RcProto.SYS_ACTION_VOLUME_DOWN:
                injectKeyClick(KeyEvent.KEYCODE_VOLUME_DOWN);
                break;
            case RcProto.SYS_ACTION_NOTIFICATIONS:
                expandNotifications();
                break;
            case RcProto.SYS_ACTION_SCREEN_OFF:
                setDisplayPowerMode(POWER_MODE_OFF);
                break;
            case RcProto.SYS_ACTION_SCREEN_ON:
                setDisplayPowerMode(POWER_MODE_NORMAL);
                break;
            case RcProto.SYS_ACTION_ROTATE:
                toggleRotation();
                break;
            case RcProto.SYS_ACTION_WAKE:
                injectKeyClick(KeyEvent.KEYCODE_WAKEUP);
                setDisplayPowerMode(POWER_MODE_NORMAL);
                break;
            default:
                AgentMain.log("Ignoring non-Android SystemAction: " + msg.action);
                break;
        }
    }

    public void injectKeyClick(int androidKeyCode) {
        long now = SystemClock.uptimeMillis();
        injectEvent(
                new KeyEvent(
                        now,
                        now,
                        KeyEvent.ACTION_DOWN,
                        androidKeyCode,
                        0,
                        0,
                        KeyCharacterMap.VIRTUAL_KEYBOARD,
                        0,
                        0,
                        InputDevice.SOURCE_KEYBOARD));
        injectEvent(
                new KeyEvent(
                        now,
                        now + 10,
                        KeyEvent.ACTION_UP,
                        androidKeyCode,
                        0,
                        0,
                        KeyCharacterMap.VIRTUAL_KEYBOARD,
                        0,
                        0,
                        InputDevice.SOURCE_KEYBOARD));
    }

    private void expandNotifications() {
        try {
            Class<?> smClass = Class.forName("android.os.ServiceManager");
            IBinder binder = (IBinder) smClass.getMethod("getService", String.class).invoke(null, "statusbar");
            if (binder != null) {
                Class<?> stub = Class.forName("com.android.internal.statusbar.IStatusBarService$Stub");
                Object sb = stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
                if (sb != null) {
                    sb.getClass().getMethod("expandNotificationsPanel").invoke(sb);
                    return;
                }
            }
        } catch (Throwable t) {
            AgentMain.log("IStatusBarService.expandNotificationsPanel failed: " + t.getMessage());
        }

        try {
            Runtime.getRuntime().exec(new String[] {"cmd", "statusbar", "expand-notifications"}).waitFor();
        } catch (Throwable t) {
            AgentMain.log("cmd statusbar expand-notifications failed: " + t.getMessage());
        }
    }

    /**
     * Sets physical display power mode (0 = OFF, 2 = NORMAL) using hidden SurfaceControl/DisplayControl APIs.
     * Supports Android 11-15 reflection paths and logs gracefully on emulators whose virtual display ignores it.
     */
    public boolean setDisplayPowerMode(int mode) {
        List<IBinder> tokens = getPhysicalDisplayTokens();
        if (tokens.isEmpty()) {
            AgentMain.log("setDisplayPowerMode(" + mode + "): no physical display tokens found (normal on some emulators)");
            return false;
        }
        try {
            Class<?> scClass = Class.forName("android.view.SurfaceControl");
            Method setPower = scClass.getMethod("setDisplayPowerMode", IBinder.class, int.class);
            for (IBinder token : tokens) {
                setPower.invoke(null, token, mode);
            }
            AgentMain.log("setDisplayPowerMode(" + mode + ") applied to " + tokens.size() + " display(s)");
            return true;
        } catch (Throwable t) {
            AgentMain.log("SurfaceControl.setDisplayPowerMode(" + mode + ") unsupported/failed: " + t.getMessage());
            return false;
        }
    }

    private static List<IBinder> getPhysicalDisplayTokens() {
        List<IBinder> tokens = new ArrayList<>();

        // 1. Android 14/15: com.android.server.display.DisplayControl
        try {
            Class<?> dcClass = Class.forName("com.android.server.display.DisplayControl");
            long[] ids = (long[]) dcClass.getMethod("getPhysicalDisplayIds").invoke(null);
            Method getToken = dcClass.getMethod("getPhysicalDisplayToken", long.class);
            if (ids != null) {
                for (long id : ids) {
                    IBinder tok = (IBinder) getToken.invoke(null, id);
                    if (tok != null) {
                        tokens.add(tok);
                    }
                }
            }
            if (!tokens.isEmpty()) {
                return tokens;
            }
        } catch (Throwable ignored) {
        }

        // 2. Android 10-13: SurfaceControl.getPhysicalDisplayIds / getPhysicalDisplayToken
        try {
            Class<?> scClass = Class.forName("android.view.SurfaceControl");
            long[] ids = (long[]) scClass.getMethod("getPhysicalDisplayIds").invoke(null);
            Method getToken = scClass.getMethod("getPhysicalDisplayToken", long.class);
            if (ids != null) {
                for (long id : ids) {
                    IBinder tok = (IBinder) getToken.invoke(null, id);
                    if (tok != null) {
                        tokens.add(tok);
                    }
                }
            }
            if (!tokens.isEmpty()) {
                return tokens;
            }
        } catch (Throwable ignored) {
        }

        // 3. SurfaceControl.getInternalDisplayToken()
        try {
            Class<?> scClass = Class.forName("android.view.SurfaceControl");
            IBinder tok = (IBinder) scClass.getMethod("getInternalDisplayToken").invoke(null);
            if (tok != null) {
                tokens.add(tok);
                return tokens;
            }
        } catch (Throwable ignored) {
        }

        // 4. Legacy: SurfaceControl.getBuiltInDisplay(0)
        try {
            Class<?> scClass = Class.forName("android.view.SurfaceControl");
            IBinder tok = (IBinder) scClass.getMethod("getBuiltInDisplay", int.class).invoke(null, 0);
            if (tok != null) {
                tokens.add(tok);
            }
        } catch (Throwable ignored) {
        }

        return tokens;
    }

    private void toggleRotation() {
        currentUserRotation = (currentUserRotation + 1) & 3;
        try {
            Runtime.getRuntime()
                    .exec(new String[] {"settings", "put", "system", "accelerometer_rotation", "0"})
                    .waitFor();
            Runtime.getRuntime()
                    .exec(new String[] {"settings", "put", "system", "user_rotation", String.valueOf(currentUserRotation)})
                    .waitFor();
        } catch (Throwable t) {
            AgentMain.log("toggleRotation failed: " + t.getMessage());
        }
    }

    private static int mapModifiers(int mods) {
        int meta = 0;
        if ((mods & RcProto.MOD_SHIFT) != 0) {
            meta |= KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON;
        }
        if ((mods & RcProto.MOD_CTRL) != 0) {
            meta |= KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON;
        }
        if ((mods & RcProto.MOD_ALT) != 0) {
            meta |= KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON;
        }
        if ((mods & RcProto.MOD_META) != 0) {
            meta |= KeyEvent.META_META_ON | KeyEvent.META_META_LEFT_ON;
        }
        return meta;
    }

    private static boolean isPureAsciiPrintable(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c > 0x7E) {
                return false;
            }
        }
        return true;
    }

    private static float clamp01(float v) {
        if (Float.isNaN(v) || v < 0.0f) return 0.0f;
        if (v > 1.0f) return 1.0f;
        return v;
    }
}
