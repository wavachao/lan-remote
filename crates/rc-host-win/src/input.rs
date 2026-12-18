//! Win32 `SendInput` input injector supporting Touch, Mouse (Abs/Rel/Buttons/Wheel),
//! HID KeyEvent, UTF-8 Unicode `TextInput`, and Windows `SystemAction`s.

use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};

use rc_proto::keycode::hid_to_win_vk;
use rc_proto::{
    KeyAction, KeyEventMsg, MouseAction, MouseButton, MouseEventMsg, SystemActionMsg,
    SystemActionType, TextInputMsg, TouchAction, TouchEventMsg, key_modifiers,
};
use tokio::sync::mpsc;
use tracing::{debug, trace, warn};
use windows::Win32::System::Shutdown::LockWorkStation;
use windows::Win32::UI::Input::KeyboardAndMouse::{
    INPUT, INPUT_0, INPUT_KEYBOARD, INPUT_MOUSE, KEYBD_EVENT_FLAGS, KEYBDINPUT,
    KEYEVENTF_EXTENDEDKEY, KEYEVENTF_KEYUP, KEYEVENTF_UNICODE, MOUSE_EVENT_FLAGS,
    MOUSEEVENTF_ABSOLUTE, MOUSEEVENTF_HWHEEL, MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP,
    MOUSEEVENTF_MIDDLEDOWN, MOUSEEVENTF_MIDDLEUP, MOUSEEVENTF_MOVE, MOUSEEVENTF_RIGHTDOWN,
    MOUSEEVENTF_RIGHTUP, MOUSEEVENTF_WHEEL, MOUSEEVENTF_XDOWN, MOUSEEVENTF_XUP, MOUSEINPUT,
    SendInput, VIRTUAL_KEY, VK_CONTROL, VK_D, VK_LCONTROL, VK_LEFT, VK_LMENU, VK_LSHIFT, VK_LWIN,
    VK_MENU, VK_RCONTROL, VK_RMENU, VK_RSHIFT, VK_RWIN, VK_SHIFT, VK_TAB, VK_VOLUME_DOWN,
    VK_VOLUME_UP,
};
use windows::Win32::UI::WindowsAndMessaging::{XBUTTON1, XBUTTON2};

use crate::error::HostError;

/// Unified input command passed to the dedicated `"win-input"` OS thread.
#[derive(Debug, Clone)]
pub enum InputCommand {
    Touch(TouchEventMsg),
    Mouse(MouseEventMsg),
    Key(KeyEventMsg),
    Text(TextInputMsg),
    SystemAction(SystemActionMsg),
}

/// Convert a normalized coordinate `[0.0, 1.0]` to Windows `MOUSEEVENTF_ABSOLUTE` range `[0, 65535]`.
/// Rejects `NaN` / `Inf` per security rules.
pub fn norm_to_abs_coord(v: f32) -> Result<i32, HostError> {
    if !v.is_finite() {
        return Err(HostError::Input(format!(
            "non-finite input coordinate rejected: {v}"
        )));
    }
    let clamped = v.clamp(0.0, 1.0);
    Ok((f64::from(clamped) * 65535.0).round() as i32)
}

fn make_mouse_input(dx: i32, dy: i32, mouse_data: u32, flags: MOUSE_EVENT_FLAGS) -> INPUT {
    INPUT {
        r#type: INPUT_MOUSE,
        Anonymous: INPUT_0 {
            mi: MOUSEINPUT {
                dx,
                dy,
                mouseData: mouse_data,
                dwFlags: flags,
                time: 0,
                dwExtraInfo: 0,
            },
        },
    }
}

fn make_vk_input(vk: u16, key_up: bool) -> INPUT {
    let mut flags = KEYBD_EVENT_FLAGS(0);
    if key_up {
        flags |= KEYEVENTF_KEYUP;
    }
    if is_extended_vk(vk) {
        flags |= KEYEVENTF_EXTENDEDKEY;
    }
    INPUT {
        r#type: INPUT_KEYBOARD,
        Anonymous: INPUT_0 {
            ki: KEYBDINPUT {
                wVk: VIRTUAL_KEY(vk),
                wScan: 0,
                dwFlags: flags,
                time: 0,
                dwExtraInfo: 0,
            },
        },
    }
}

fn make_unicode_inputs(text: &str) -> Vec<INPUT> {
    let mut out = Vec::with_capacity(text.len() * 2);
    for unit in text.encode_utf16() {
        out.push(INPUT {
            r#type: INPUT_KEYBOARD,
            Anonymous: INPUT_0 {
                ki: KEYBDINPUT {
                    wVk: VIRTUAL_KEY(0),
                    wScan: unit,
                    dwFlags: KEYEVENTF_UNICODE,
                    time: 0,
                    dwExtraInfo: 0,
                },
            },
        });
        out.push(INPUT {
            r#type: INPUT_KEYBOARD,
            Anonymous: INPUT_0 {
                ki: KEYBDINPUT {
                    wVk: VIRTUAL_KEY(0),
                    wScan: unit,
                    dwFlags: KEYEVENTF_UNICODE | KEYEVENTF_KEYUP,
                    time: 0,
                    dwExtraInfo: 0,
                },
            },
        });
    }
    out
}

fn is_extended_vk(vk: u16) -> bool {
    matches!(
        vk,
        0x21..=0x28 // PageUp, PageDown, End, Home, Left, Up, Right, Down
        | 0x2D..=0x2E // Insert, Delete
        | 0x5B..=0x5C // LWin, RWin
        | 0xA3 // RControl
        | 0xA5 // RMenu (Right Alt)
    )
}

/// Build Win32 `INPUT` events for a [`TouchEventMsg`] (touch-to-Windows cursor mapping).
/// Maps `[0.0, 1.0]` directly onto the captured primary monitor (without `MOUSEEVENTF_VIRTUALDESK`
/// so multi-monitor / virtual-display setups stay 1:1 aligned with DXGI Output 0).
pub fn build_touch_inputs(msg: &TouchEventMsg) -> Result<Vec<INPUT>, HostError> {
    let dx = norm_to_abs_coord(msg.x_norm)?;
    let dy = norm_to_abs_coord(msg.y_norm)?;
    let move_flags = MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE;

    let inputs = match msg.action {
        TouchAction::Down => vec![
            make_mouse_input(dx, dy, 0, move_flags),
            make_mouse_input(dx, dy, 0, MOUSEEVENTF_LEFTDOWN),
        ],
        TouchAction::Move => vec![make_mouse_input(dx, dy, 0, move_flags)],
        TouchAction::Up | TouchAction::Cancel => vec![
            make_mouse_input(dx, dy, 0, move_flags),
            make_mouse_input(dx, dy, 0, MOUSEEVENTF_LEFTUP),
        ],
    };
    Ok(inputs)
}

/// Build Win32 `INPUT` events for a [`MouseEventMsg`].
pub fn build_mouse_inputs(msg: &MouseEventMsg) -> Result<Vec<INPUT>, HostError> {
    match msg.action {
        MouseAction::MoveAbs => {
            let dx = norm_to_abs_coord(msg.x)?;
            let dy = norm_to_abs_coord(msg.y)?;
            Ok(vec![make_mouse_input(
                dx,
                dy,
                0,
                MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE,
            )])
        }
        MouseAction::MoveRel => Ok(vec![make_mouse_input(
            msg.delta_x,
            msg.delta_y,
            0,
            MOUSEEVENTF_MOVE,
        )]),
        MouseAction::ButtonDown => {
            let (flags, data) = match msg.button {
                MouseButton::Left => (MOUSEEVENTF_LEFTDOWN, 0),
                MouseButton::Right => (MOUSEEVENTF_RIGHTDOWN, 0),
                MouseButton::Middle => (MOUSEEVENTF_MIDDLEDOWN, 0),
                MouseButton::Back => (MOUSEEVENTF_XDOWN, u32::from(XBUTTON1)),
                MouseButton::Forward => (MOUSEEVENTF_XDOWN, u32::from(XBUTTON2)),
                MouseButton::None => return Ok(Vec::new()),
            };
            Ok(vec![make_mouse_input(0, 0, data, flags)])
        }
        MouseAction::ButtonUp => {
            let (flags, data) = match msg.button {
                MouseButton::Left => (MOUSEEVENTF_LEFTUP, 0),
                MouseButton::Right => (MOUSEEVENTF_RIGHTUP, 0),
                MouseButton::Middle => (MOUSEEVENTF_MIDDLEUP, 0),
                MouseButton::Back => (MOUSEEVENTF_XUP, u32::from(XBUTTON1)),
                MouseButton::Forward => (MOUSEEVENTF_XUP, u32::from(XBUTTON2)),
                MouseButton::None => return Ok(Vec::new()),
            };
            Ok(vec![make_mouse_input(0, 0, data, flags)])
        }
        MouseAction::Wheel => {
            let mut out = Vec::with_capacity(2);
            if msg.delta_y != 0 {
                out.push(make_mouse_input(
                    0,
                    0,
                    msg.delta_y as u32,
                    MOUSEEVENTF_WHEEL,
                ));
            }
            if msg.delta_x != 0 {
                out.push(make_mouse_input(
                    0,
                    0,
                    msg.delta_x as u32,
                    MOUSEEVENTF_HWHEEL,
                ));
            }
            Ok(out)
        }
    }
}

fn modifier_vks_for(modifiers: u16, primary_vk: u16) -> Vec<u16> {
    let mut vks = Vec::with_capacity(4);
    if (modifiers & key_modifiers::CTRL) != 0
        && primary_vk != VK_LCONTROL.0
        && primary_vk != VK_RCONTROL.0
        && primary_vk != VK_CONTROL.0
    {
        vks.push(VK_LCONTROL.0);
    }
    if (modifiers & key_modifiers::ALT) != 0
        && primary_vk != VK_LMENU.0
        && primary_vk != VK_RMENU.0
        && primary_vk != VK_MENU.0
    {
        vks.push(VK_LMENU.0);
    }
    if (modifiers & key_modifiers::SHIFT) != 0
        && primary_vk != VK_LSHIFT.0
        && primary_vk != VK_RSHIFT.0
        && primary_vk != VK_SHIFT.0
    {
        vks.push(VK_LSHIFT.0);
    }
    if (modifiers & key_modifiers::META) != 0 && primary_vk != VK_LWIN.0 && primary_vk != VK_RWIN.0
    {
        vks.push(VK_LWIN.0);
    }
    vks
}

/// Build Win32 `INPUT` events for a [`KeyEventMsg`], honoring modifier bitflags (`Ctrl`/`Alt`/`Shift`/`Win`).
pub fn build_key_inputs(msg: &KeyEventMsg) -> Vec<INPUT> {
    let Some(vk) = hid_to_win_vk(msg.key_code) else {
        trace!(hid_code = msg.key_code, "ignoring unmapped HID key code");
        return Vec::new();
    };
    let mods = modifier_vks_for(msg.modifiers, vk);
    if mods.is_empty() {
        return vec![make_vk_input(vk, msg.action == KeyAction::Up)];
    }
    let mut out = Vec::with_capacity(mods.len() + 1);
    if msg.action == KeyAction::Down {
        for m in mods {
            out.push(make_vk_input(m, false));
        }
        out.push(make_vk_input(vk, false));
    } else {
        out.push(make_vk_input(vk, true));
        for m in mods.into_iter().rev() {
            out.push(make_vk_input(m, true));
        }
    }
    out
}

/// Build Win32 `INPUT` events for UTF-8 Unicode [`TextInputMsg`].
pub fn build_text_inputs(msg: &TextInputMsg) -> Vec<INPUT> {
    make_unicode_inputs(&msg.text)
}

/// Build Win32 `INPUT` events for a [`SystemActionMsg`].
/// Returns `(inputs, should_lock_workstation)`.
pub fn build_system_action_inputs(msg: &SystemActionMsg) -> (Vec<INPUT>, bool) {
    let inputs = match msg.action {
        SystemActionType::WinShowDesktop => vec![
            make_vk_input(VK_LWIN.0, false),
            make_vk_input(VK_D.0, false),
            make_vk_input(VK_D.0, true),
            make_vk_input(VK_LWIN.0, true),
        ],
        SystemActionType::WinTaskView => vec![
            make_vk_input(VK_LWIN.0, false),
            make_vk_input(VK_TAB.0, false),
            make_vk_input(VK_TAB.0, true),
            make_vk_input(VK_LWIN.0, true),
        ],
        SystemActionType::WinLock => return (Vec::new(), true),
        SystemActionType::VolumeUp => vec![
            make_vk_input(VK_VOLUME_UP.0, false),
            make_vk_input(VK_VOLUME_UP.0, true),
        ],
        SystemActionType::VolumeDown => vec![
            make_vk_input(VK_VOLUME_DOWN.0, false),
            make_vk_input(VK_VOLUME_DOWN.0, true),
        ],
        SystemActionType::Home => vec![
            make_vk_input(VK_LWIN.0, false),
            make_vk_input(VK_LWIN.0, true),
        ],
        SystemActionType::Back => vec![
            make_vk_input(VK_MENU.0, false),
            make_vk_input(VK_LEFT.0, false),
            make_vk_input(VK_LEFT.0, true),
            make_vk_input(VK_MENU.0, true),
        ],
        SystemActionType::Recents => vec![
            make_vk_input(VK_MENU.0, false),
            make_vk_input(VK_TAB.0, false),
            make_vk_input(VK_TAB.0, true),
            make_vk_input(VK_MENU.0, true),
        ],
        SystemActionType::Wake => vec![make_mouse_input(0, 0, 0, MOUSEEVENTF_MOVE)],
        SystemActionType::Power
        | SystemActionType::Notifications
        | SystemActionType::ScreenOff
        | SystemActionType::ScreenOn
        | SystemActionType::Rotate => {
            trace!(action = ?msg.action, "system action is no-op on Windows host");
            Vec::new()
        }
    };
    (inputs, false)
}

/// Win32 input injector supporting real `SendInput` and safe `dry_run` mode for tests.
#[derive(Debug)]
pub struct InputInjector {
    dry_run: bool,
    dispatched_events: Arc<AtomicU64>,
}

impl InputInjector {
    pub fn new(dry_run: bool) -> Self {
        Self {
            dry_run,
            dispatched_events: Arc::new(AtomicU64::new(0)),
        }
    }

    pub fn is_dry_run(&self) -> bool {
        self.dry_run
    }

    pub fn dispatched_count(&self) -> u64 {
        self.dispatched_events.load(Ordering::Relaxed)
    }

    pub fn inject(&self, cmd: &InputCommand) -> Result<usize, HostError> {
        match cmd {
            InputCommand::Touch(m) => {
                let inputs = build_touch_inputs(m)?;
                self.send_inputs(&inputs)
            }
            InputCommand::Mouse(m) => {
                let inputs = build_mouse_inputs(m)?;
                self.send_inputs(&inputs)
            }
            InputCommand::Key(m) => {
                let inputs = build_key_inputs(m);
                self.send_inputs(&inputs)
            }
            InputCommand::Text(m) => {
                let inputs = build_text_inputs(m);
                self.send_inputs(&inputs)
            }
            InputCommand::SystemAction(m) => {
                let (inputs, lock_ws) = build_system_action_inputs(m);
                if lock_ws {
                    self.dispatched_events.fetch_add(1, Ordering::Relaxed);
                    if !self.dry_run {
                        // SAFETY: `LockWorkStation` takes no parameters and safely locks desktop.
                        unsafe { LockWorkStation() }.map_err(|e| {
                            HostError::Input(format!("LockWorkStation failed: {e}"))
                        })?;
                    }
                    return Ok(1);
                }
                self.send_inputs(&inputs)
            }
        }
    }

    fn send_inputs(&self, inputs: &[INPUT]) -> Result<usize, HostError> {
        if inputs.is_empty() {
            return Ok(0);
        }
        self.dispatched_events
            .fetch_add(inputs.len() as u64, Ordering::Relaxed);
        if self.dry_run {
            return Ok(inputs.len());
        }
        // SAFETY: `inputs` is a valid contiguous slice of `INPUT` structs with exact struct size.
        let sent = unsafe { SendInput(inputs, std::mem::size_of::<INPUT>() as i32) };
        if sent == 0 {
            warn!(
                attempted = inputs.len(),
                "Win32 SendInput returned 0 (possibly blocked by UIPI/UAC desktop)"
            );
        }
        Ok(sent as usize)
    }
}

/// Dedicated OS thread (`"win-input"`) preserving strict FIFO input order without blocking Tokio.
pub struct InputWorker {
    tx: Option<mpsc::Sender<InputCommand>>,
    dispatched: Arc<AtomicU64>,
    join_handle: Option<std::thread::JoinHandle<()>>,
}

impl InputWorker {
    pub fn spawn(dry_run: bool) -> Result<Self, HostError> {
        let (tx, mut rx) = mpsc::channel::<InputCommand>(256);
        let injector = InputInjector::new(dry_run);
        let dispatched = Arc::clone(&injector.dispatched_events);

        let join_handle = std::thread::Builder::new()
            .name("win-input".to_string())
            .spawn(move || {
                while let Some(cmd) = rx.blocking_recv() {
                    if let Err(e) = injector.inject(&cmd) {
                        warn!(error = %e, "failed to inject input command");
                    }
                }
                debug!("win-input OS thread exiting");
            })
            .map_err(|e| HostError::Input(format!("failed to spawn win-input thread: {e}")))?;

        Ok(Self {
            tx: Some(tx),
            dispatched,
            join_handle: Some(join_handle),
        })
    }

    pub fn try_enqueue(&self, cmd: InputCommand) {
        if let Some(tx) = &self.tx
            && let Err(e) = tx.try_send(cmd)
        {
            warn!(error = %e, "input queue full or closed; dropping input command");
        }
    }

    pub fn dispatched_count(&self) -> u64 {
        self.dispatched.load(Ordering::Relaxed)
    }

    pub fn stop(mut self) {
        self.tx.take();
        if let Some(handle) = self.join_handle.take() {
            let _ = handle.join();
        }
    }
}

impl Drop for InputWorker {
    fn drop(&mut self) {
        self.tx.take();
        if let Some(handle) = self.join_handle.take() {
            let _ = handle.join();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use rc_proto::keycode::hid;

    #[test]
    fn norm_coords_clamp_and_reject_nan() {
        assert_eq!(norm_to_abs_coord(0.0).unwrap(), 0);
        assert_eq!(norm_to_abs_coord(1.0).unwrap(), 65535);
        assert_eq!(norm_to_abs_coord(0.5).unwrap(), 32768);
        assert_eq!(norm_to_abs_coord(-0.5).unwrap(), 0);
        assert_eq!(norm_to_abs_coord(2.0).unwrap(), 65535);
        assert!(norm_to_abs_coord(f32::NAN).is_err());
        assert!(norm_to_abs_coord(f32::INFINITY).is_err());
    }

    #[test]
    fn unicode_text_generates_utf16_down_and_up_pairs() {
        let msg = TextInputMsg {
            text: "你好A😀".to_string(),
        };
        let utf16_len = msg.text.encode_utf16().count();
        assert_eq!(utf16_len, 5); // 2 CJK + 1 ASCII + 2 surrogate pair
        let inputs = build_text_inputs(&msg);
        assert_eq!(inputs.len(), utf16_len * 2);
        // SAFETY: Reading keyboard union field created with `INPUT_KEYBOARD`.
        unsafe {
            assert_eq!(inputs[0].Anonymous.ki.wScan, '你' as u16);
            assert_eq!(inputs[0].Anonymous.ki.dwFlags, KEYEVENTF_UNICODE);
            assert_eq!(
                inputs[1].Anonymous.ki.dwFlags,
                KEYEVENTF_UNICODE | KEYEVENTF_KEYUP
            );
        }
    }

    #[test]
    fn dry_run_injector_validates_all_input_types() {
        let inj = InputInjector::new(true);

        assert_eq!(
            inj.inject(&InputCommand::Touch(TouchEventMsg {
                action: TouchAction::Down,
                pointer_id: 0,
                x_norm: 0.25,
                y_norm: 0.75,
                pressure: 1.0,
                screen_w: 1920,
                screen_h: 1080,
            }))
            .unwrap(),
            2
        );
        assert_eq!(
            inj.inject(&InputCommand::Mouse(MouseEventMsg {
                action: MouseAction::MoveRel,
                button: MouseButton::None,
                x: 0.0,
                y: 0.0,
                delta_x: 15,
                delta_y: -10,
            }))
            .unwrap(),
            1
        );
        assert_eq!(
            inj.inject(&InputCommand::Mouse(MouseEventMsg {
                action: MouseAction::Wheel,
                button: MouseButton::None,
                x: 0.0,
                y: 0.0,
                delta_x: -60,
                delta_y: 120,
            }))
            .unwrap(),
            2
        );
        assert_eq!(
            inj.inject(&InputCommand::Key(KeyEventMsg {
                action: KeyAction::Down,
                key_code: hid::KEY_A,
                modifiers: 0,
                repeat: false,
            }))
            .unwrap(),
            1
        );
        assert_eq!(
            inj.inject(&InputCommand::Text(TextInputMsg {
                text: "测试".to_string(),
            }))
            .unwrap(),
            4
        );
        assert_eq!(
            inj.inject(&InputCommand::SystemAction(SystemActionMsg {
                action: SystemActionType::WinShowDesktop,
            }))
            .unwrap(),
            4
        );
        assert_eq!(
            inj.inject(&InputCommand::SystemAction(SystemActionMsg {
                action: SystemActionType::WinLock,
            }))
            .unwrap(),
            1
        );
        assert_eq!(inj.dispatched_count(), 15);
    }

    #[test]
    fn move_abs_targets_primary_monitor_and_key_modifiers_wrap_combo() {
        let abs = build_mouse_inputs(&MouseEventMsg {
            action: MouseAction::MoveAbs,
            button: MouseButton::None,
            x: 0.5,
            y: 0.5,
            delta_x: 0,
            delta_y: 0,
        })
        .unwrap();
        assert_eq!(abs.len(), 1);
        // SAFETY: `abs[0]` was constructed as `INPUT_MOUSE`.
        unsafe {
            let flags = abs[0].Anonymous.mi.dwFlags;
            assert!(flags.contains(MOUSEEVENTF_MOVE));
            assert!(flags.contains(MOUSEEVENTF_ABSOLUTE));
        }

        let down = build_key_inputs(&KeyEventMsg {
            action: KeyAction::Down,
            key_code: hid::KEY_A,
            modifiers: key_modifiers::CTRL,
            repeat: false,
        });
        assert_eq!(down.len(), 2);
        // SAFETY: `down` contains `INPUT_KEYBOARD` entries.
        unsafe {
            assert_eq!(down[0].Anonymous.ki.wVk, VK_LCONTROL);
            assert_eq!(down[1].Anonymous.ki.wVk, VIRTUAL_KEY(b'A' as u16));
        }

        let up = build_key_inputs(&KeyEventMsg {
            action: KeyAction::Up,
            key_code: hid::KEY_A,
            modifiers: key_modifiers::CTRL,
            repeat: false,
        });
        assert_eq!(up.len(), 2);
        // SAFETY: `up` contains `INPUT_KEYBOARD` entries.
        unsafe {
            assert_eq!(up[0].Anonymous.ki.wVk, VIRTUAL_KEY(b'A' as u16));
            assert_eq!(up[1].Anonymous.ki.wVk, VK_LCONTROL);
        }
    }
}
