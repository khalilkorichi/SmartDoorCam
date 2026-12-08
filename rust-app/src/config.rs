use crate::dpapi;
use anyhow::{Context, Result};
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::fs;
use std::path::{Path, PathBuf};

#[derive(Debug, Clone)]
pub struct EnvConfig {
    pub root_dir: PathBuf,
    pub tuya_endpoint: String,
    pub tuya_access_id: String,
    pub tuya_access_secret: String,
    pub tuya_uid: String,
    #[allow(dead_code)]
    pub tuya_owner_id: String,
    pub tuya_door_device_id: String,
    pub tuya_open_scene_id: String,
    pub server_port: u16,
    pub server_api_token: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DoorActionConfig {
    pub enabled: bool,
    pub device_id: String,
    pub dp_code: String,
    pub dp_value: serde_json::Value,
    pub fallback_scene_id: Option<String>,
    pub label: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SuspiciousRules {
    pub enabled: bool,
    pub loiter_seconds: u32,
    pub night_watch_enabled: bool,
    pub night_start: String, // "00:00"
    pub night_end: String,   // "05:30"
    pub repeated_visits_limit: u32,
    pub repeated_window_minutes: u32,
    pub tamper_dark_threshold: u8,
    pub auto_record_seconds: u32,
    pub pre_buffer_seconds: u32,
    pub face_match_threshold: f32,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RecordingSchedule {
    pub id: String,
    pub name: String,
    pub enabled: bool,
    /// "video" or "photo"
    pub mode: String,
    /// "HH:MM"
    pub start_time: String,
    /// "HH:MM"
    pub end_time: String,
    /// 0=Mon .. 6=Sun (or 0..6 matching chrono weekday num_days_from_monday)
    pub days: Vec<u8>,
    /// For photo mode: capture interval in seconds
    pub interval_seconds: u32,
    /// For video mode: max clip length in seconds
    pub clip_duration_seconds: u32,
    /// Auto-delete recordings older than this many days
    pub retention_days: u32,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AppSettings {
    pub door_open: DoorActionConfig,
    pub door_close: DoorActionConfig,
    /// Normalized [x, y] polygon coordinates (0.0..1.0) covering the Door area
    pub roi_polygon: Vec<[f32; 2]>,
    pub suspicious_rules: SuspiciousRules,
    pub schedules: Vec<RecordingSchedule>,
    pub stream_resolution: String, // "hd" or "sd"
    pub require_confirm_away: bool,
    /// Tuya background shadow poll interval in seconds (0 = disabled to save Tuya 100k/mo free quota!)
    #[serde(default)]
    pub tuya_poll_seconds: u32,
}

impl AppSettings {
    pub fn default_for(env: &EnvConfig) -> Self {
        Self {
            door_open: DoorActionConfig {
                enabled: true,
                device_id: env.tuya_door_device_id.clone(),
                dp_code: "accessory_lock".to_string(),
                dp_value: serde_json::Value::Bool(true),
                fallback_scene_id: if env.tuya_open_scene_id.is_empty() {
                    None
                } else {
                    Some(env.tuya_open_scene_id.clone())
                },
                label: "فتح الباب".to_string(),
            },
            door_close: DoorActionConfig {
                enabled: false,
                device_id: env.tuya_door_device_id.clone(),
                dp_code: "accessory_lock2".to_string(),
                dp_value: serde_json::Value::Bool(true),
                fallback_scene_id: None,
                label: "غلق الباب (جاهز للربط مستقبلاً)".to_string(),
            },
            roi_polygon: vec![[0.08, 0.08], [0.92, 0.08], [0.92, 0.92], [0.08, 0.92]],
            suspicious_rules: SuspiciousRules {
                enabled: true,
                loiter_seconds: 15,
                night_watch_enabled: true,
                night_start: "00:00".to_string(),
                night_end: "05:30".to_string(),
                repeated_visits_limit: 3,
                repeated_window_minutes: 60,
                tamper_dark_threshold: 16,
                auto_record_seconds: 20,
                pre_buffer_seconds: 12,
                face_match_threshold: 0.36,
            },
            schedules: vec![
                RecordingSchedule {
                    id: "night-watch-video".to_string(),
                    name: "تسجيل ليلي مجدول (فيديو)".to_string(),
                    enabled: false,
                    mode: "video".to_string(),
                    start_time: "23:00".to_string(),
                    end_time: "06:00".to_string(),
                    days: vec![0, 1, 2, 3, 4, 5, 6],
                    interval_seconds: 30,
                    clip_duration_seconds: 60,
                    retention_days: 14,
                },
                RecordingSchedule {
                    id: "day-snapshots".to_string(),
                    name: "التقاط صور دورية نهارية".to_string(),
                    enabled: false,
                    mode: "photo".to_string(),
                    start_time: "08:00".to_string(),
                    end_time: "20:00".to_string(),
                    days: vec![0, 1, 2, 3, 4, 5, 6],
                    interval_seconds: 60,
                    clip_duration_seconds: 30,
                    retention_days: 14,
                },
            ],
            stream_resolution: "hd".to_string(),
            require_confirm_away: true,
            tuya_poll_seconds: 0,
        }
    }

    pub fn load_or_create(path: &Path, env: &EnvConfig) -> Self {
        if let Ok(content) = dpapi::read_decrypted_string(path) {
            if let Ok(parsed) = serde_json::from_str::<AppSettings>(&content) {
                dpapi::migrate_file_if_plaintext(path);
                return parsed;
            }
        }
        let def = Self::default_for(env);
        let _ = def.save(path);
        def
    }

    pub fn save(&self, path: &Path) -> Result<()> {
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent)?;
        }
        let data = serde_json::to_string_pretty(self)?;
        dpapi::write_encrypted_file(path, data.as_bytes())?;
        Ok(())
    }
}

pub fn find_project_root() -> PathBuf {
    // Check explicit env var, CWD and parent directories, and exe ancestors (ZERO build-path leak!)
    let mut candidates = Vec::new();
    if let Ok(home) = std::env::var("SMARTDOORCAM_HOME") {
        if !home.trim().is_empty() {
            candidates.push(PathBuf::from(home));
        }
    }
    if let Ok(cwd) = std::env::current_dir() {
        candidates.push(cwd.clone());
        if let Some(p) = cwd.parent() {
            candidates.push(p.to_path_buf());
        }
    }
    if let Ok(exe) = std::env::current_exe() {
        let mut cur = exe.parent().map(|p| p.to_path_buf());
        for _ in 0..5 {
            if let Some(dir) = cur {
                candidates.push(dir.clone());
                cur = dir.parent().map(|p| p.to_path_buf());
            }
        }
    }
    for dir in &candidates {
        if dir.join("data").join(".tuya_secrets.dpapi").exists() || dir.join(".env").exists() {
            return dir.clone();
        }
    }
    for dir in candidates {
        if dir.join("data").exists() || dir.join("ai-worker").exists() {
            return dir;
        }
    }
    std::env::current_dir().unwrap_or_else(|_| PathBuf::from("."))
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
struct SealedTuyaSecrets {
    tuya_endpoint: String,
    tuya_access_id: String,
    tuya_access_secret: String,
    tuya_uid: String,
    tuya_owner_id: String,
    tuya_door_device_id: String,
    tuya_open_scene_id: String,
}

fn load_or_seal_tuya_secrets(root_dir: &Path, env_map: &HashMap<String, String>) -> SealedTuyaSecrets {
    let vault_path = root_dir.join("data").join(".tuya_secrets.dpapi");
    let mut vault: SealedTuyaSecrets = dpapi::read_decrypted_string(&vault_path)
        .ok()
        .and_then(|s| serde_json::from_str(&s).ok())
        .unwrap_or_default();

    let pick = |key: &str, cur: &str, fallback: &str| -> String {
        if let Ok(v) = std::env::var(key) {
            if !v.trim().is_empty() {
                return v.trim().to_string();
            }
        }
        if let Some(v) = env_map.get(key) {
            if !v.trim().is_empty() {
                return v.trim().to_string();
            }
        }
        if !cur.trim().is_empty() {
            cur.trim().to_string()
        } else {
            fallback.to_string()
        }
    };

    let merged = SealedTuyaSecrets {
        tuya_endpoint: pick("TUYA_ENDPOINT", &vault.tuya_endpoint, "https://openapi.tuyaeu.com"),
        tuya_access_id: pick("TUYA_ACCESS_ID", &vault.tuya_access_id, ""),
        tuya_access_secret: pick("TUYA_ACCESS_SECRET", &vault.tuya_access_secret, ""),
        tuya_uid: pick("TUYA_UID", &vault.tuya_uid, ""),
        tuya_owner_id: pick("TUYA_OWNER_ID", &vault.tuya_owner_id, ""),
        tuya_door_device_id: pick("TUYA_DOOR_DEVICE_ID", &vault.tuya_door_device_id, ""),
        tuya_open_scene_id: pick("TUYA_OPEN_SCENE_ID", &vault.tuya_open_scene_id, ""),
    };

    // Seal Tuya secrets into Windows DPAPI vault whenever configured
    if !merged.tuya_access_id.is_empty() && !merged.tuya_access_secret.is_empty() {
        let changed = merged.tuya_access_id != vault.tuya_access_id
            || merged.tuya_access_secret != vault.tuya_access_secret
            || merged.tuya_door_device_id != vault.tuya_door_device_id
            || !vault_path.exists();
        if changed {
            if let Ok(json_str) = serde_json::to_string(&merged) {
                if dpapi::write_encrypted_file(&vault_path, json_str.as_bytes()).is_ok() {
                    println!("[security] Tuya credentials sealed into DPAPI data/.tuya_secrets.dpapi");
                }
            }
        }
        vault = merged;
    } else {
        vault = merged;
    }
    vault
}

fn load_or_generate_api_token(root_dir: &Path, configured: &str) -> String {
    let data_dir = root_dir.join("data");
    let token_file = data_dir.join(".server_api_token");
    let trimmed = configured.trim();
    if trimmed.len() >= 16 && !trimmed.eq_ignore_ascii_case("smartdoorcam-local") {
        // Always persist configured token inside DPAPI vault as well
        let _ = dpapi::write_encrypted_file(&token_file, trimmed.as_bytes());
        return trimmed.to_string();
    }

    if let Ok(saved) = dpapi::read_decrypted_string(&token_file) {
        let clean = saved.trim();
        if clean.len() >= 16 && !clean.eq_ignore_ascii_case("smartdoorcam-local") {
            dpapi::migrate_file_if_plaintext(&token_file);
            return clean.to_string();
        }
    }

    // Generate cryptographically secure 256-bit (64 hex chars) token automatically and protect via Windows DPAPI
    let mut raw = [0u8; 32];
    let rng = ring::rand::SystemRandom::new();
    if ring::rand::SecureRandom::fill(&rng, &mut raw).is_err() {
        use rand::RngCore;
        rand::rng().fill_bytes(&mut raw);
    }
    let generated = hex::encode(raw);
    let _ = fs::create_dir_all(&data_dir);
    let _ = dpapi::write_encrypted_file(&token_file, generated.as_bytes());
    println!("[security] Auto-generated DPAPI-encrypted 256-bit API token in data/.server_api_token");
    generated
}

pub fn load_env_config() -> Result<EnvConfig> {
    let root_dir = find_project_root();
    let env_file = root_dir.join(".env");
    let mut map: HashMap<String, String> = HashMap::new();

    if env_file.exists() {
        let content = fs::read_to_string(&env_file)
            .with_context(|| format!("Failed reading {}", env_file.display()))?;
        for line in content.lines() {
            let trimmed = line.trim();
            if trimmed.is_empty() || trimmed.starts_with('#') {
                continue;
            }
            if let Some((k, v)) = trimmed.split_once('=') {
                map.insert(k.trim().to_string(), v.trim().to_string());
            }
        }
    }

    let get = |key: &str, default: &str| -> String {
        std::env::var(key)
            .ok()
            .or_else(|| map.get(key).cloned())
            .unwrap_or_else(|| default.to_string())
    };

    let secrets = load_or_seal_tuya_secrets(&root_dir, &map);
    let raw_token = get("SERVER_API_TOKEN", "");
    let server_api_token = load_or_generate_api_token(&root_dir, &raw_token);

    // If secrets are now safely verified in DPAPI vault, scrub plaintext secrets from .env automatically!
    let vault_path = root_dir.join("data").join(".tuya_secrets.dpapi");
    let token_path = root_dir.join("data").join(".server_api_token");
    if env_file.exists()
        && vault_path.is_file()
        && token_path.is_file()
        && !secrets.tuya_access_secret.is_empty()
        && (map.contains_key("TUYA_ACCESS_SECRET") || map.contains_key("SERVER_API_TOKEN"))
    {
        if let Ok(content) = fs::read_to_string(&env_file) {
            let scrubbed_keys = [
                "TUYA_ACCESS_ID",
                "TUYA_ACCESS_SECRET",
                "TUYA_UID",
                "TUYA_OWNER_ID",
                "SERVER_API_TOKEN",
            ];
            let mut out_lines = Vec::new();
            out_lines.push("# SmartDoorCam: Sensitive Tuya & API secrets have been sealed into Windows DPAPI (data/.tuya_secrets.dpapi & data/.server_api_token).".to_string());
            for line in content.lines() {
                let t = line.trim();
                if t.starts_with("# SmartDoorCam: Sensitive Tuya") {
                    continue;
                }
                if let Some((k, _)) = t.split_once('=') {
                    if scrubbed_keys.contains(&k.trim()) {
                        continue;
                    }
                }
                out_lines.push(line.to_string());
            }
            let _ = fs::write(&env_file, out_lines.join("\n") + "\n");
            println!("[security] Scrubbed plaintext secrets from .env (now stored exclusively in Windows DPAPI)");
        }
    }

    Ok(EnvConfig {
        root_dir,
        tuya_endpoint: secrets.tuya_endpoint,
        tuya_access_id: secrets.tuya_access_id,
        tuya_access_secret: secrets.tuya_access_secret,
        tuya_uid: secrets.tuya_uid,
        tuya_owner_id: secrets.tuya_owner_id,
        tuya_door_device_id: secrets.tuya_door_device_id,
        tuya_open_scene_id: secrets.tuya_open_scene_id,
        server_port: get("SERVER_PORT", "8787").parse().unwrap_or(8787),
        server_api_token,
    })
}
