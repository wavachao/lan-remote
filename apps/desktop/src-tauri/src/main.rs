// Prevents an extra console window on Windows in release builds.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

fn main() {
    if let Err(err) = rc_desktop_lib::run() {
        eprintln!("LAN Remote Control desktop startup failed: {err:#}");
        std::process::exit(1);
    }
}
