#![cfg_attr(test, allow(clippy::unwrap_used, clippy::expect_used, clippy::panic))]

pub mod commands;
pub mod media_ws;
pub mod native_dialog;
pub mod state;

use anyhow::{Context, Result};
use tracing::{error, info};

use crate::state::AppState;

fn init_tracing() {
    let env_filter = tracing_subscriber::EnvFilter::try_from_default_env()
        .unwrap_or_else(|_| tracing_subscriber::EnvFilter::new("info,rc_desktop=debug"));
    let _ = tracing_subscriber::fmt()
        .with_env_filter(env_filter)
        .with_target(true)
        .try_init();
}

/// Build and launch the Tauri v2 desktop application.
pub fn run() -> Result<()> {
    init_tracing();

    let app_state = tauri::async_runtime::block_on(AppState::initialize())
        .context("failed to initialize LAN Remote Control desktop state")?;

    info!(
        media_ws_port = app_state.media_ws_port,
        "launching LAN Remote Control Tauri v2 desktop application"
    );

    tauri::Builder::default()
        .manage(app_state)
        .invoke_handler(tauri::generate_handler![
            commands::list_discovered_devices,
            commands::list_adb_devices,
            commands::connect_adb_wireless,
            commands::get_media_ws_port,
            commands::connect_lan_device,
            commands::connect_adb_device,
            commands::disconnect_device,
            commands::list_sessions,
            commands::get_session_metrics,
            commands::update_stream_config,
            commands::request_keyframe,
            commands::send_touch,
            commands::send_mouse,
            commands::send_key,
            commands::send_text,
            commands::send_system_action,
            commands::broadcast_group_touch,
            commands::broadcast_group_key,
            commands::broadcast_group_text,
            commands::broadcast_group_system_action,
            commands::start_recording,
            commands::stop_recording,
            commands::take_snapshot,
            commands::send_clipboard,
            commands::list_remote_files,
            commands::create_remote_dir,
            commands::delete_remote_path,
            commands::upload_remote_file,
            commands::download_remote_file,
            commands::install_apk_adb,
            commands::install_apk_remote,
            commands::start_local_host,
            commands::stop_local_host,
            commands::get_local_host_status,
            commands::rotate_local_host_pin,
            commands::kick_local_host_client,
            commands::list_trusted_peers,
            commands::revoke_trusted_peer,
            commands::list_saved_devices,
            commands::upsert_saved_device,
            commands::delete_saved_device,
            commands::set_saved_device_auto_connect,
            commands::enable_adb_tcpip,
            commands::deploy_persistent_agent,
            commands::stop_persistent_agent,
            commands::provision_android_app,
            commands::pick_local_files,
            commands::pick_local_folder,
            commands::open_in_file_manager,
            commands::get_default_local_paths,
        ])
        .run(tauri::generate_context!())
        .map_err(|e| {
            error!(error = %e, "Tauri application exited with error");
            anyhow::anyhow!("Tauri runtime error: {e}")
        })
}
