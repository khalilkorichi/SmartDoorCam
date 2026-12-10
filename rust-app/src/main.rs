mod config;
mod dpapi;
mod fcm;
mod server;
mod state;
mod tls_cert;
mod tuya;
mod video_crypto;
mod webrtc_mqtt;

use crate::config::load_env_config;
use crate::state::{start_background_tasks, AppState};
use std::net::TcpStream;
use std::process::{Child, Command, Stdio};
use std::sync::Arc;
#[cfg(feature = "gui")]
use std::io::Write;
#[cfg(feature = "gui")]
use std::time::Instant;
use std::time::Duration;
#[cfg(feature = "gui")]
use tao::dpi::LogicalSize;
#[cfg(feature = "gui")]
use tao::event::{Event, WindowEvent};
#[cfg(feature = "gui")]
use tao::event_loop::{ControlFlow, EventLoopBuilder};
#[cfg(feature = "gui")]
use tao::window::WindowBuilder;
#[cfg(feature = "gui")]
use wry::{WebContext, WebViewBuilder};

#[cfg(feature = "gui")]
#[derive(Debug, Clone, Copy)]
enum UserEvent {
    RevealWindow,
    ServerReady,
}

#[cfg(feature = "gui")]
fn persistent_webview_data_dir() -> std::path::PathBuf {
    if let Ok(local_app) = std::env::var("LOCALAPPDATA") {
        if !local_app.trim().is_empty() {
            return std::path::PathBuf::from(local_app)
                .join("SmartDoorCam")
                .join("WebView2");
        }
    }
    std::env::temp_dir().join("SmartDoorCamWebView2")
}

#[cfg(feature = "gui")]
fn read_saved_theme_dark(root_dir: &std::path::Path) -> bool {
    std::fs::read_to_string(root_dir.join("data").join("ui_theme.txt"))
        .map(|s| s.trim().eq_ignore_ascii_case("dark"))
        .unwrap_or(false)
}

#[cfg(windows)]
use std::os::windows::process::CommandExt;

fn spawn_ai_worker(root_dir: &std::path::Path, internal_token: &str) -> Option<Child> {
    let script = root_dir.join("ai-worker").join("vision_worker.py");
    if !script.exists() {
        eprintln!("[ai] vision_worker.py not found at {}", script.display());
        return None;
    }
    let mut cmd = Command::new("python");
    cmd.arg(&script)
        .current_dir(root_dir)
        .env("SDC_AI_INTERNAL_TOKEN", internal_token)
        .stdout(Stdio::inherit())
        .stderr(Stdio::inherit());
    #[cfg(windows)]
    {
        // CREATE_NO_WINDOW so background AI worker never opens an extra console window
        cmd.creation_flags(0x0800_0000);
    }
    match cmd.spawn() {
        Ok(child) => {
            println!("[ai] Started vision_worker.py (PID {})", child.id());
            Some(child)
        }
        Err(e) => {
            eprintln!("[ai] Could not spawn Python vision worker: {}", e);
            None
        }
    }
}

/// Spawns `smart-door-cam.exe --headless` as an independent detached background daemon so that
/// closing the Windows GUI window NEVER stops the Rust server, AI worker, or Android live stream!
#[cfg(feature = "gui")]
fn ensure_background_server_running(port: u16, root_dir: &std::path::Path) -> bool {
    if TcpStream::connect_timeout(&([127, 0, 0, 1], port).into(), Duration::from_millis(250)).is_ok() {
        return true;
    }
    let Ok(exe) = std::env::current_exe() else {
        return false;
    };
    let mut cmd = Command::new(exe);
    cmd.arg("--headless")
        .current_dir(root_dir)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());
    #[cfg(windows)]
    {
        // DETACHED_PROCESS | CREATE_NO_WINDOW | CREATE_NEW_PROCESS_GROUP
        cmd.creation_flags(0x0000_0008 | 0x0800_0000 | 0x0000_0200);
    }
    if let Err(e) = cmd.spawn() {
        eprintln!("[app] Failed to spawn detached background server: {}", e);
        return false;
    }
    let deadline = Instant::now() + Duration::from_secs(6);
    while Instant::now() < deadline {
        if TcpStream::connect_timeout(&([127, 0, 0, 1], port).into(), Duration::from_millis(200)).is_ok() {
            println!("[app] Detached background server is online on port {}", port);
            return true;
        }
        std::thread::sleep(Duration::from_millis(150));
    }
    false
}

/// Synchronously notifies the local server that the Windows GUI client closed its session
/// (authenticated with Bearer token — loopback no longer bypasses auth!).
#[cfg(feature = "gui")]
fn notify_windows_session_closed(port: u16, api_token: &str) {
    let body = r#"{"client_id":"windows"}"#;
    let req = format!(
        "POST /api/webrtc/stop HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nOrigin: http://127.0.0.1:{}\r\nAuthorization: Bearer {}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
        port,
        port,
        api_token,
        body.len(),
        body
    );
    if let Ok(mut s) =
        TcpStream::connect_timeout(&([127, 0, 0, 1], port).into(), Duration::from_millis(350))
    {
        let _ = s.set_write_timeout(Some(Duration::from_millis(350)));
        let _ = s.write_all(req.as_bytes());
        let _ = s.flush();
    }
}

fn main() -> anyhow::Result<()> {
    // Install Ring crypto provider for Rustls (required by rustls 0.23)
    let _ = rustls::crypto::ring::default_provider().install_default();

    let env = load_env_config()?;
    let port = env.server_port;
    let root_dir = env.root_dir.clone();
    #[cfg(feature = "gui")]
    let api_token_for_close = env.server_api_token.clone();
    let relay_only = std::env::args().any(|a| a == "--fcm-relay-only")
        || std::env::var("SDC_FCM_RELAY_ONLY")
            .map(|v| matches!(v.trim().to_ascii_lowercase().as_str(), "1" | "true" | "yes"))
            .unwrap_or(false);
    let headless = !cfg!(feature = "gui")
        || relay_only
        || std::env::args().any(|a| a == "--headless" || a == "--server-only");

    // Ensure WebView2 never proxies local loopback traffic to 127.0.0.1
    std::env::set_var("NO_PROXY", "127.0.0.1,localhost");
    std::env::set_var("no_proxy", "127.0.0.1,localhost");

    if headless {
        if TcpStream::connect_timeout(&([127, 0, 0, 1], port).into(), Duration::from_millis(250)).is_ok() {
            println!("[app] SmartDoorCam background server already running on port {}", port);
            return Ok(());
        }
        let state = AppState::init_with_options(env, relay_only)?;
        let _ai_child = if relay_only {
            println!("[app] Lightweight 24/7 FCM Relay mode active (--fcm-relay-only): AI worker & WebView2 disabled");
            None
        } else {
            spawn_ai_worker(&root_dir, &state.ai_worker_token)
        };
        let state_bg = Arc::clone(&state);
        println!(
            "[app] Running in {} mode on https://{}:{}",
            if relay_only { "lightweight FCM relay" } else { "headless background server" },
            state.lan_ip,
            port
        );
        let rt = tokio::runtime::Builder::new_multi_thread()
            .enable_all()
            .build()?;
        rt.block_on(async move {
            start_background_tasks(state_bg.clone());
            if let Err(e) = server::run_http_server(state_bg).await {
                eprintln!("[server] Fatal error: {}", e);
            }
        });
        return Ok(());
    }

    // GUI mode: start detached background server IN PARALLEL with Window & WebView2 creation (ZERO 6s startup stall!)
    #[cfg(feature = "gui")]
    {
    let event_loop = EventLoopBuilder::<UserEvent>::with_user_event().build();
    let reveal_proxy = event_loop.create_proxy();
    let fallback_proxy = event_loop.create_proxy();
    let server_proxy = event_loop.create_proxy();

    let already_up = TcpStream::connect_timeout(&([127, 0, 0, 1], port).into(), Duration::from_millis(80)).is_ok();
    if !already_up {
        let root_bg = root_dir.clone();
        std::thread::spawn(move || {
            let _ = ensure_background_server_running(port, &root_bg);
            let _ = server_proxy.send_event(UserEvent::ServerReady);
        });
    }

    let is_dark_theme = read_saved_theme_dark(&root_dir);
    let bg_rgba = if is_dark_theme { (11, 14, 20, 255) } else { (244, 245, 247, 255) };

    // Start hidden until WebView2 paints Frame 1 with matching light/dark background color (ZERO flash!)
    let window = WindowBuilder::new()
        .with_title("كاميرا الباب الذكية — SmartDoorCam v1.5")
        .with_inner_size(LogicalSize::new(1360.0, 860.0))
        .with_min_inner_size(LogicalSize::new(980.0, 660.0))
        .with_visible(false)
        .build(&event_loop)?;

    let web_data_dir = persistent_webview_data_dir();
    let _ = std::fs::create_dir_all(&web_data_dir);
    let mut web_context = WebContext::new(Some(web_data_dir));

    let url = format!("http://127.0.0.1:{}/?v=1.5", port);
    let theme_root = root_dir.clone();
    let mut builder = WebViewBuilder::new_with_web_context(&mut web_context)
        .with_background_color(bg_rgba)
        .with_ipc_handler(move |msg| {
            let body = msg.body();
            if body == "ui_ready" {
                let _ = reveal_proxy.send_event(UserEvent::RevealWindow);
            } else if let Some(mode) = body.strip_prefix("theme:") {
                let clean = if mode == "dark" { "dark" } else { "light" };
                let _ = std::fs::create_dir_all(theme_root.join("data"));
                let _ = std::fs::write(theme_root.join("data").join("ui_theme.txt"), clean);
            }
        })
        .with_devtools(cfg!(debug_assertions));
    if already_up {
        builder = builder.with_url(&url);
    }
    let webview = builder.build(&window)?;
    println!("[gui] WebView2 initialized (already_up={}, dark={})", already_up, is_dark_theme);

    // Safety fallback: always reveal window cleanly
    std::thread::spawn(move || {
        std::thread::sleep(Duration::from_millis(if already_up { 500 } else { 1800 }));
        let _ = fallback_proxy.send_event(UserEvent::RevealWindow);
    });

    let mut revealed = false;
    let url_nav = url.clone();
    event_loop.run(move |event, _, control_flow| {
        *control_flow = ControlFlow::Wait;
        match event {
            Event::UserEvent(UserEvent::ServerReady) => {
                let _ = webview.load_url(&url_nav);
            }
            Event::UserEvent(UserEvent::RevealWindow) => {
                if !revealed {
                    revealed = true;
                    window.set_visible(true);
                    window.set_focus();
                    println!("[gui] Native Windows window revealed on first paint");
                }
            }
            Event::WindowEvent {
                event: WindowEvent::CloseRequested,
                ..
            } => {
                notify_windows_session_closed(port, &api_token_for_close);
                *control_flow = ControlFlow::Exit;
            }
            _ => {}
        }
    });
    }
    #[cfg(not(feature = "gui"))]
    {
        Ok(())
    }
}
