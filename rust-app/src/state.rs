use crate::config::{AppSettings, EnvConfig};
use crate::dpapi;
use crate::fcm::FcmDispatcher;
use crate::tls_cert::{load_or_create_lan_tls, LanTlsIdentity};
use crate::tuya::{DeviceSummary, TuyaClient};
use crate::video_crypto;
use crate::webrtc_mqtt::WebRtcSignalingManager;
use anyhow::Result;
use chrono::Local;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::{HashMap, VecDeque};
use std::fs;
use std::net::IpAddr;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tokio::sync::{broadcast, RwLock};
use uuid::Uuid;

pub struct RateLimiter {
    buckets: HashMap<(IpAddr, &'static str), VecDeque<Instant>>,
}

impl RateLimiter {
    pub fn new() -> Self {
        Self {
            buckets: HashMap::new(),
        }
    }

    pub fn check_and_record(&mut self, ip: IpAddr, scope: &'static str, max_hits: usize, window: Duration) -> bool {
        let now = Instant::now();
        let q = self.buckets.entry((ip, scope)).or_default();
        while let Some(&front) = q.front() {
            if now.duration_since(front) > window {
                q.pop_front();
            } else {
                break;
            }
        }
        if q.len() >= max_hits {
            return false;
        }
        q.push_back(now);
        true
    }

    pub fn is_blocked(&mut self, ip: IpAddr, scope: &'static str, max_hits: usize, window: Duration) -> bool {
        let now = Instant::now();
        let Some(q) = self.buckets.get_mut(&(ip, scope)) else {
            return false;
        };
        while let Some(&front) = q.front() {
            if now.duration_since(front) > window {
                q.pop_front();
            } else {
                break;
            }
        }
        q.len() >= max_hits
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SecurityEvent {
    pub id: String,
    pub timestamp: String,
    pub unix_ts: i64,
    /// "door_open" | "door_close" | "face_known" | "face_unknown" | "suspicious_loitering" | "suspicious_night" | "suspicious_repeated" | "suspicious_tamper" | "doorbell_ring" | "motion" | "scheduled_video" | "scheduled_photo" | "manual_record"
    pub kind: String,
    /// "info" | "warning" | "critical"
    pub severity: String,
    pub title: String,
    pub details: String,
    pub person_name: Option<String>,
    pub snapshot_url: Option<String>,
    pub video_url: Option<String>,
    pub latency_ms: Option<u64>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct FaceProfile {
    pub id: String,
    pub name: String,
    pub role: String, // "عائلة" | "موثوق" | "ضيف" | "جار" | "توصيل / خدمات" | custom
    pub created_at: String,
    pub image_url: String,
    pub image_file: String,
    pub sample_count: u32,
    #[serde(default)]
    pub updated_at: i64,
    #[serde(default)]
    pub deleted: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub embedding: Option<Vec<f32>>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub extra_embeddings: Vec<Vec<f32>>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub sample_qualities: Vec<f32>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RecordingItem {
    pub filename: String,
    pub folder: String, // "recordings" or "snapshots"
    pub kind: String,   // "video" or "photo"
    pub url: String,
    pub size_bytes: u64,
    pub modified_at: String,
    pub modified_unix: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LiveDetectionOverlay {
    pub updated_at: i64,
    pub faces: Vec<Value>,
    pub motion_in_roi: bool,
    pub loiter_elapsed_sec: f32,
    pub suspicious_active: bool,
    pub suspicious_reason: String,
    pub recording_active: bool,
    pub ai_online: bool,
}

impl Default for LiveDetectionOverlay {
    fn default() -> Self {
        Self {
            updated_at: 0,
            faces: vec![],
            motion_in_roi: false,
            loiter_elapsed_sec: 0.0,
            suspicious_active: false,
            suspicious_reason: String::new(),
            recording_active: false,
            ai_online: false,
        }
    }
}

pub struct AppState {
    pub env: EnvConfig,
    pub tuya: TuyaClient,
    pub webrtc: WebRtcSignalingManager,
    pub settings: RwLock<AppSettings>,
    pub events: RwLock<Vec<SecurityEvent>>,
    pub faces: RwLock<Vec<FaceProfile>>,
    pub device_summary: RwLock<Option<DeviceSummary>>,
    pub latest_frame: RwLock<Option<Vec<u8>>>,
    pub latest_overlay: RwLock<LiveDetectionOverlay>,
    pub frame_tx: broadcast::Sender<Arc<Vec<u8>>>,
    pub sse_tx: broadcast::Sender<String>,
    pub ai_http: reqwest::Client,
    pub ai_worker_token: String,
    pub tls: LanTlsIdentity,
    pub video_dek: [u8; 32],
    pub rate_limiter: Mutex<RateLimiter>,
    pub lan_ip: String,
    pub data_dir: PathBuf,
    pub recordings_dir: PathBuf,
    pub snapshots_dir: PathBuf,
    pub faces_dir: PathBuf,
    pub fcm: Arc<FcmDispatcher>,
    pub relay_only: bool,
}

impl AppState {
    #[allow(dead_code)]
    pub fn init(env: EnvConfig) -> Result<Arc<Self>> {
        Self::init_with_options(env, false)
    }

    pub fn init_with_options(env: EnvConfig, relay_only: bool) -> Result<Arc<Self>> {
        let data_dir = env.root_dir.join("data");
        let recordings_dir = env.root_dir.join("recordings");
        let snapshots_dir = env.root_dir.join("snapshots");
        let faces_dir = env.root_dir.join("faces_db");

        fs::create_dir_all(&data_dir)?;
        fs::create_dir_all(&recordings_dir)?;
        fs::create_dir_all(&snapshots_dir)?;
        fs::create_dir_all(&faces_dir)?;

        let settings = AppSettings::load_or_create(&data_dir.join("settings.json"), &env);
        let events = load_json_vec::<SecurityEvent>(&data_dir.join("events.json"));
        let faces = load_json_vec::<FaceProfile>(&data_dir.join("faces.json"));

        // One-time transparent DPAPI migration of any existing legacy plaintext face/snapshot images
        migrate_dir_if_plaintext(&faces_dir);
        migrate_dir_if_plaintext(&snapshots_dir);

        // Per-boot random 256-bit internal token shared strictly via child env with vision_worker.py
        let ai_worker_token = {
            let mut raw = [0u8; 32];
            let rng = ring::rand::SystemRandom::new();
            let _ = ring::rand::SecureRandom::fill(&rng, &mut raw);
            hex::encode(raw)
        };

        let mut ai_headers = reqwest::header::HeaderMap::new();
        if let Ok(hv) = reqwest::header::HeaderValue::from_str(&ai_worker_token) {
            ai_headers.insert("x-sdc-internal-token", hv);
        }

        let tuya = TuyaClient::new(env.clone())?;
        let webrtc = WebRtcSignalingManager::new();
        let (frame_tx, _) = broadcast::channel(16);
        let (sse_tx, _) = broadcast::channel(64);
        let ai_http = reqwest::Client::builder()
            .no_proxy()
            .default_headers(ai_headers)
            .timeout(std::time::Duration::from_secs(4))
            .build()?;

        let lan_ip = detect_lan_ip().unwrap_or_else(|| "127.0.0.1".to_string());
        let tls = load_or_create_lan_tls(&data_dir, &lan_ip)?;
        let video_dek = video_crypto::load_or_create_video_dek(&data_dir)?;
        println!(
            "[security] LAN TLS 1.3 ready (SHA-256 fingerprint: {}...)",
            &tls.cert_sha256_hex[..16.min(tls.cert_sha256_hex.len())]
        );

        let fcm = FcmDispatcher::init(&env.root_dir, &data_dir, relay_only);

        Ok(Arc::new(Self {
            env,
            tuya,
            webrtc,
            settings: RwLock::new(settings),
            events: RwLock::new(events),
            faces: RwLock::new(faces),
            device_summary: RwLock::new(None),
            latest_frame: RwLock::new(None),
            latest_overlay: RwLock::new(LiveDetectionOverlay::default()),
            frame_tx,
            sse_tx,
            ai_http,
            ai_worker_token,
            tls,
            video_dek,
            rate_limiter: Mutex::new(RateLimiter::new()),
            lan_ip,
            data_dir,
            recordings_dir,
            snapshots_dir,
            faces_dir,
            fcm,
            relay_only,
        }))
    }

    pub async fn save_settings(&self, new_settings: AppSettings) -> Result<()> {
        let p = self.data_dir.join("settings.json");
        let s_clone = new_settings.clone();
        tokio::task::spawn_blocking(move || s_clone.save(&p)).await??;
        *self.settings.write().await = new_settings.clone();
        // Notify AI worker of updated settings (skip in lightweight --fcm-relay-only mode!)
        if !self.relay_only {
            let _ = self
                .ai_http
                .post("http://127.0.0.1:8788/config")
                .json(&new_settings)
                .send()
                .await;
        }
        self.broadcast_sse("config_updated", json!({"ok": true}));
        Ok(())
    }

    pub async fn push_event(&self, mut evt: SecurityEvent) -> SecurityEvent {
        if evt.id.is_empty() {
            evt.id = Uuid::new_v4().to_string();
        }
        if evt.timestamp.is_empty() {
            evt.timestamp = Local::now().format("%Y-%m-%d %H:%M:%S").to_string();
        }
        if evt.unix_ts == 0 {
            evt.unix_ts = Local::now().timestamp();
        }
        let snapshot_to_save = {
            let mut list = self.events.write().await;
            list.insert(0, evt.clone());
            if list.len() > 300 {
                list.truncate(300);
            }
            list.clone()
        };
        let p = self.data_dir.join("events.json");
        let _ = tokio::task::spawn_blocking(move || save_json_vec(&p, &snapshot_to_save)).await;
        self.broadcast_sse("event", serde_json::to_value(&evt).unwrap_or_default());
        // Zero-Knowledge E2EE FCM wake fan-out (strictly kind + event_id + unix_ts — ZERO PII/photos/names!)
        self.fcm.spawn_event_wake(&evt.kind, &evt.id, evt.unix_ts);
        evt
    }

    pub async fn delete_event(&self, id: &str) -> bool {
        let maybe_list = {
            let mut list = self.events.write().await;
            let before = list.len();
            list.retain(|e| e.id != id);
            if list.len() != before {
                Some(list.clone())
            } else {
                None
            }
        };
        if let Some(updated) = maybe_list {
            let p = self.data_dir.join("events.json");
            let _ = tokio::task::spawn_blocking(move || save_json_vec(&p, &updated)).await;
            true
        } else {
            false
        }
    }

    pub async fn save_faces_list(&self) {
        let list = self.faces.read().await.clone();
        let p = self.data_dir.join("faces.json");
        let _ = tokio::task::spawn_blocking(move || save_json_vec(&p, &list)).await;
    }

    pub fn broadcast_sse(&self, event_type: &str, payload: Value) {
        let msg = json!({
            "type": event_type,
            "data": payload
        })
        .to_string();
        let _ = self.sse_tx.send(msg);
    }

    pub async fn list_recordings_async(&self) -> Vec<RecordingItem> {
        let rec_dir = self.recordings_dir.clone();
        let snap_dir = self.snapshots_dir.clone();
        tokio::task::spawn_blocking(move || list_recordings_sync(&rec_dir, &snap_dir))
            .await
            .unwrap_or_default()
    }

    pub async fn delete_recording_async(&self, folder: &str, filename: &str) -> bool {
        if filename.is_empty()
            || filename.contains("..")
            || filename.contains('/')
            || filename.contains('\\')
            || filename.starts_with('.')
        {
            return false;
        }
        let target = match folder {
            "recordings" => self.recordings_dir.join(filename),
            "snapshots" => self.snapshots_dir.join(filename),
            _ => return false,
        };
        tokio::task::spawn_blocking(move || target.is_file() && fs::remove_file(&target).is_ok())
            .await
            .unwrap_or(false)
    }

    pub fn encrypt_unsealed_recordings_bg(self: &Arc<Self>) {
        let rec_dir = self.recordings_dir.clone();
        let dek = self.video_dek;
        tokio::task::spawn_blocking(move || {
            if let Ok(entries) = fs::read_dir(&rec_dir) {
                for entry in entries.flatten() {
                    let p = entry.path();
                    if !p.is_file() {
                        continue;
                    }
                    let Some(name) = p.file_name().and_then(|s| s.to_str()) else {
                        continue;
                    };
                    if name.starts_with('.') {
                        continue;
                    }
                    let lower = name.to_lowercase();
                    if (lower.ends_with(".mp4") || lower.ends_with(".webm"))
                        && !video_crypto::is_sdcv1_file(&p)
                    {
                        let _ = video_crypto::encrypt_file_in_place(&dek, &p);
                    }
                }
            }
        });
    }
}

fn list_recordings_sync(recordings_dir: &PathBuf, snapshots_dir: &PathBuf) -> Vec<RecordingItem> {
    let mut items = Vec::new();
    for (dir, folder) in [
        (recordings_dir, "recordings"),
        (snapshots_dir, "snapshots"),
    ] {
        if let Ok(entries) = fs::read_dir(dir) {
            for entry in entries.flatten() {
                let path = entry.path();
                if !path.is_file() {
                    continue;
                }
                let Some(fname) = path.file_name().and_then(|s| s.to_str()) else {
                    continue;
                };
                if fname.starts_with('.') {
                    continue;
                }
                let lower = fname.to_lowercase();
                let kind = if lower.ends_with(".mp4") || lower.ends_with(".webm") {
                    "video"
                } else if lower.ends_with(".jpg")
                    || lower.ends_with(".jpeg")
                    || lower.ends_with(".png")
                {
                    "photo"
                } else {
                    continue;
                };
                let meta = entry.metadata().ok();
                let size_bytes = if kind == "video" {
                    video_crypto::read_sdcv1_plain_len(&path)
                } else {
                    meta.as_ref().map(|m| m.len()).unwrap_or(0)
                };
                if kind == "video" && size_bytes < 1024 {
                    continue;
                }
                let modified_unix = meta
                    .and_then(|m| m.modified().ok())
                    .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                    .map(|d| d.as_secs() as i64)
                    .unwrap_or(0);
                let dt = chrono::DateTime::from_timestamp(modified_unix, 0)
                    .map(|d| {
                        d.with_timezone(&Local)
                            .format("%Y-%m-%d %H:%M:%S")
                            .to_string()
                    })
                    .unwrap_or_default();

                items.push(RecordingItem {
                    filename: fname.to_string(),
                    folder: folder.to_string(),
                    kind: kind.to_string(),
                    url: format!("/media/{}/{}", folder, fname),
                    size_bytes,
                    modified_at: dt,
                    modified_unix,
                });
            }
        }
    }
    items.sort_by(|a, b| b.modified_unix.cmp(&a.modified_unix));
    items.truncate(200);
    items
}

fn migrate_dir_if_plaintext(dir: &PathBuf) {
    if let Ok(entries) = fs::read_dir(dir) {
        for entry in entries.flatten() {
            let p = entry.path();
            if let Some(name) = p.file_name().and_then(|s| s.to_str()) {
                if !name.starts_with('.') {
                    dpapi::migrate_file_if_plaintext(&p);
                }
            }
        }
    }
}

fn load_json_vec<T: for<'de> Deserialize<'de>>(path: &PathBuf) -> Vec<T> {
    let parsed = dpapi::read_decrypted_string(path)
        .ok()
        .and_then(|s| serde_json::from_str::<Vec<T>>(&s).ok())
        .unwrap_or_default();
    dpapi::migrate_file_if_plaintext(path);
    parsed
}

fn save_json_vec<T: Serialize>(path: &PathBuf, list: &[T]) -> Result<()> {
    let data = serde_json::to_string_pretty(list)?;
    dpapi::write_encrypted_file(path, data.as_bytes())?;
    Ok(())
}

fn detect_lan_ip() -> Option<String> {
    // UDP socket connect trick to determine primary outbound LAN interface IP without sending packets
    let sock = std::net::UdpSocket::bind("0.0.0.0:0").ok()?;
    sock.connect("1.1.1.1:80").ok()?;
    let addr = sock.local_addr().ok()?;
    Some(addr.ip().to_string())
}

/// Spawns background warm-token refresher & Tuya doorbell/motion shadow poller
pub fn start_background_tasks(state: Arc<AppState>) {
    // 0. Seal any legacy plaintext recordings into SDCV1 asynchronously at startup (skip in lightweight relay-only mode)
    if !state.relay_only {
        state.encrypt_unsealed_recordings_bg();
    }

    // 1. Warm token refresher (keeps Tuya OpenAPI token hot so Door Open is sub-second!)
    let s1 = state.clone();
    tokio::spawn(async move {
        let mut interval = tokio::time::interval(std::time::Duration::from_secs(5400));
        loop {
            interval.tick().await;
            if s1.tuya.is_configured() {
                if let Err(e) = s1.tuya.refresh_token().await {
                    eprintln!("[tuya] token refresh warning: {}", e);
                }
            }
        }
    });

    // 2. Quota-Safe Telemetry & Doorbell Watcher (1 initial fetch, then obeys configurable tuya_poll_seconds; 0 = off!)
    let s2 = state.clone();
    tokio::spawn(async move {
        let mut last_doorbell_ts: i64 = 0;
        let mut last_motion_ts: i64 = 0;
        let mut first_run = true;
        loop {
            let configured_poll = s2.settings.read().await.tuya_poll_seconds;
            // In lightweight relay-only mode, default to quota-safe 30s single-call shadow polling (~86k calls/mo < 100k free tier!)
            let poll_sec = if s2.relay_only && configured_poll == 0 {
                30
            } else {
                configured_poll
            };
            if !first_run && poll_sec == 0 {
                tokio::time::sleep(std::time::Duration::from_secs(15)).await;
                continue;
            }
            if !s2.tuya.is_configured() {
                tokio::time::sleep(std::time::Duration::from_secs(15)).await;
                continue;
            }
            if s2.relay_only {
                // Quota-safe 1-API-call trigger shadow check (never calls /v1.0/devices/{id}!)
                if let Ok((db_ts, mot_ts)) = s2.tuya.poll_trigger_shadow_only().await {
                    if first_run {
                        last_doorbell_ts = db_ts;
                        last_motion_ts = mot_ts;
                        first_run = false;
                    } else {
                        if db_ts > last_doorbell_ts {
                            last_doorbell_ts = db_ts;
                            s2.push_event(SecurityEvent {
                                id: format!("db_{}", db_ts),
                                timestamp: String::new(),
                                unix_ts: 0,
                                kind: "doorbell_ring".to_string(),
                                severity: "info".to_string(),
                                title: "رنين جرس الباب".to_string(),
                                details: "ضغط على جرس الباب".to_string(),
                                person_name: None,
                                snapshot_url: None,
                                video_url: None,
                                latency_ms: None,
                            })
                            .await;
                        }
                        if mot_ts > last_motion_ts {
                            last_motion_ts = mot_ts;
                            s2.push_event(SecurityEvent {
                                id: format!("mot_{}", mot_ts),
                                timestamp: String::new(),
                                unix_ts: 0,
                                kind: "motion".to_string(),
                                severity: "info".to_string(),
                                title: "حركة أمام الباب".to_string(),
                                details: "تم رصد حركة قرب الباب".to_string(),
                                person_name: None,
                                snapshot_url: None,
                                video_url: None,
                                latency_ms: None,
                            })
                            .await;
                        }
                    }
                }
            } else if let Ok(summary) = s2.tuya.get_device_summary().await {
                if first_run {
                    last_doorbell_ts = summary.last_doorbell_ts;
                    last_motion_ts = summary.last_motion_ts;
                    first_run = false;
                } else {
                    if summary.last_doorbell_ts > last_doorbell_ts {
                        last_doorbell_ts = summary.last_doorbell_ts;
                        let snap = save_current_frame_snapshot(&s2, "doorbell").await;
                        s2.push_event(SecurityEvent {
                            id: String::new(),
                            timestamp: String::new(),
                            unix_ts: 0,
                            kind: "doorbell_ring".to_string(),
                            severity: "critical".to_string(),
                            title: "رنين جرس الباب!".to_string(),
                            details: "شخص ما يضغط على جرس الباب الآن".to_string(),
                            person_name: None,
                            snapshot_url: snap,
                            video_url: None,
                            latency_ms: None,
                        })
                        .await;
                    }
                    if summary.last_motion_ts > last_motion_ts {
                        last_motion_ts = summary.last_motion_ts;
                        let snap = save_current_frame_snapshot(&s2, "motion").await;
                        s2.push_event(SecurityEvent {
                            id: String::new(),
                            timestamp: String::new(),
                            unix_ts: 0,
                            kind: "motion".to_string(),
                            severity: "info".to_string(),
                            title: "حركة أمام الباب (Tuya)".to_string(),
                            details: "مستشعر الكاميرا رصد حركة قرب الباب".to_string(),
                            person_name: None,
                            snapshot_url: snap,
                            video_url: None,
                            latency_ms: None,
                        })
                        .await;
                    }
                }
                *s2.device_summary.write().await = Some(summary.clone());
                s2.broadcast_sse(
                    "telemetry",
                    serde_json::to_value(&summary).unwrap_or_default(),
                );
            }
            let sleep_sec = if poll_sec == 0 { 15 } else { poll_sec.max(15) as u64 };
            tokio::time::sleep(std::time::Duration::from_secs(sleep_sec)).await;
        }
    });
}

pub async fn save_current_frame_snapshot(state: &AppState, prefix: &str) -> Option<String> {
    let bytes = state.latest_frame.read().await.clone()?;
    let fname = format!(
        "{}_{}.jpg",
        prefix,
        Local::now().format("%Y%m%d_%H%M%S")
    );
    let path = state.snapshots_dir.join(&fname);
    let ok = tokio::task::spawn_blocking(move || dpapi::write_encrypted_file(&path, &bytes).is_ok())
        .await
        .unwrap_or(false);
    if ok {
        Some(format!("/media/snapshots/{}", fname))
    } else {
        None
    }
}
