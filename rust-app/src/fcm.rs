//! Zero-Knowledge E2EE Firebase Cloud Messaging (HTTP v1 API) broadcaster for SmartDoorCam.
//!
//! Security & Privacy guarantees:
//! - Strictly Data-Only (`data.sdcm = "SDCM1:..."`) with `android.priority = "HIGH"` and `ttl = "45s"`.
//! - NEVER sends a `notification` block, person name, role, snapshot URL, photo bytes, or event description.
//! - Byte-for-byte identical AES-256-GCM wire format (`SDCM1:` + AAD `"SDCM1:wake:v1"`) with Android `FcmPrivacyEngine.kt`.
//! - Uses isolated local `firebase-service-account.json` (never embedded in Android APK or Git) and caches
//!   RS256 OAuth2 access tokens (bounded by `expires_in`, invalidated & retried once on HTTP 401).
//! - Enforces `https_only(true)`, `redirect::Policy::none()`, and Windows/proxy CA root certs for TLS safety.
//! - Serializes secret/device disk writes via `persist_lock` with atomic `0600` temp files on Unix + DPAPI on Windows.
//! - Zeroizes temporary private key, family key, and JWT buffers before drop; NEVER derives `Debug` on secret structs
//!   or prints raw tokens/keys to stdout/stderr.

use crate::dpapi;
use crate::tuya::load_windows_root_certs_der;
use anyhow::{anyhow, Result};
use base64::engine::general_purpose::{STANDARD as B64_STD, URL_SAFE_NO_PAD as B64_URL};
use base64::Engine;
use chrono::Utc;
use ring::aead::{Aad, LessSafeKey, Nonce, UnboundKey, AES_256_GCM};
use ring::rand::{SecureRandom, SystemRandom};
use ring::signature::{RsaKeyPair, RSA_PKCS1_SHA256};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{compiler_fence, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::sync::{Mutex, RwLock};
use tokio::task::JoinSet;
use uuid::Uuid;

pub const WIRE_PREFIX: &str = "SDCM1:";
pub const KEY_BYTES_LEN: usize = 32;
pub const IV_BYTES_LEN: usize = 12;
pub const MAX_WIRE_BYTES: usize = 2048;
const AAD_BYTES: &[u8] = b"SDCM1:wake:v1";
const OAUTH_SCOPE_FCM: &str = "https://www.googleapis.com/auth/firebase.messaging";
const OAUTH_CACHE_MAX_SECS: u64 = 3000; // 50 minutes cap
const MAX_REGISTERED_DEVICES: usize = 16;

const ALLOWED_WAKE_EVENTS: &[&str] = &["ring", "motion", "door", "alert"];
const ALLOWED_WAKE_SOURCES: &[&str] = &["relay", "home_server", "test"];
const ALLOWED_DEVICE_ROLES: &[&str] = &["primary", "family_member", "home_server_client"];

/// Volatile memory wipe preventing dead-store elimination on sensitive key/token buffers.
fn zeroize_bytes(buf: &mut [u8]) {
    for b in buf.iter_mut() {
        unsafe { std::ptr::write_volatile(b, 0) };
    }
    compiler_fence(Ordering::SeqCst);
}

fn zeroize_string(s: &mut String) {
    // SAFETY: zeroing all bytes produces valid UTF-8 (all NULs) before dropping.
    unsafe { zeroize_bytes(s.as_bytes_mut()) };
    s.clear();
}

// Intentionally NO #[derive(Debug)] so private_key PEM can never be formatted into logs!
#[derive(Clone, Deserialize)]
struct FirebaseServiceAccountFile {
    project_id: String,
    client_email: String,
    private_key: String,
    #[serde(default = "default_token_uri")]
    token_uri: String,
}

fn default_token_uri() -> String {
    "https://oauth2.googleapis.com/token".to_string()
}

struct LoadedServiceAccount {
    project_id: String,
    client_email: String,
    token_uri: String,
    rsa_key: RsaKeyPair,
}

struct CachedOAuthToken {
    access_token: String,
    expires_at: Instant,
}

impl Drop for CachedOAuthToken {
    fn drop(&mut self) {
        zeroize_string(&mut self.access_token);
    }
}

// Intentionally NO #[derive(Debug)] so raw FCM device tokens can never be formatted into logs!
#[derive(Clone, Serialize, Deserialize)]
pub struct RegisteredFcmDevice {
    pub token: String,
    pub role: String,
    pub label: String,
    pub registered_at: i64,
}

#[derive(Debug, Clone, Serialize)]
pub struct FcmBroadcastSummary {
    pub ok: bool,
    pub attempted: usize,
    pub delivered: usize,
    pub pruned: usize,
    pub upstream_error: bool,
    pub message: String,
}

#[derive(Debug, Clone, Serialize)]
pub struct FcmStatusSnapshot {
    pub ok: bool,
    pub configured: bool,
    pub key_configured: bool,
    pub key_fingerprint: String,
    pub device_count: usize,
    pub relay_only: bool,
    pub roles_summary: HashMap<String, usize>,
}

/// Validates that an event ID is compact, safe ASCII and contains zero URLs or PII markers.
pub fn sanitize_event_id(raw: &str) -> Result<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > 96 {
        return Err(anyhow!("event_id must be 1..96 chars"));
    }
    let lower = trimmed.to_ascii_lowercase();
    if lower.contains("http://")
        || lower.contains("https://")
        || lower.contains("/media/")
        || lower.contains("data:image")
    {
        return Err(anyhow!("forbidden content in event_id"));
    }
    if !trimmed
        .chars()
        .all(|c| c.is_ascii_alphanumeric() || matches!(c, '_' | '.' | ':' | '-'))
    {
        return Err(anyhow!("invalid characters in event_id"));
    }
    Ok(trimmed.to_string())
}

/// Maps an internal Rust `SecurityEvent.kind` to a strictly allowed Zero-Knowledge wake event kind.
/// Returns `None` for non-wake maintenance/scheduled events so phones are never spammed.
pub fn map_security_event_to_wake_kind(kind: &str) -> Option<&'static str> {
    match kind.trim().to_ascii_lowercase().as_str() {
        "doorbell_ring" | "doorbell" => Some("ring"),
        "motion" | "person_detected" | "vehicle" | "face_known" | "face_unknown" => Some("motion"),
        "door_open" | "door_close" => Some("door"),
        k if k.starts_with("suspicious") => Some("alert"),
        _ => None,
    }
}

/// Serializes the exact canonical zero-whitespace JSON matching Android `FcmPrivacyEngine.serializeCanonicalWakeJson`.
pub fn serialize_canonical_wake_json(ev: &str, ts_ms: i64, event_id: &str, src: &str) -> Result<String> {
    let clean_ev = ev.trim().to_ascii_lowercase();
    if !ALLOWED_WAKE_EVENTS.contains(&clean_ev.as_str()) {
        return Err(anyhow!("unsupported wake event kind"));
    }
    let clean_src = src.trim().to_ascii_lowercase();
    if !ALLOWED_WAKE_SOURCES.contains(&clean_src.as_str()) {
        return Err(anyhow!("unsupported wake source"));
    }
    if ts_ms <= 0 {
        return Err(anyhow!("timestamp must be positive"));
    }
    let clean_id = sanitize_event_id(event_id)?;
    let json = format!(
        r#"{{"v":1,"ev":"{}","ts":{},"id":"{}","src":"{}"}}"#,
        clean_ev, ts_ms, clean_id, clean_src
    );
    if json.len() > 1024 {
        return Err(anyhow!("wake plaintext exceeds 1024 bytes"));
    }
    Ok(json)
}

/// Encrypts a Zero-Knowledge wake payload into `SDCM1:<base64>` with an explicit 12-byte IV
/// (byte-for-byte identical to Android `FcmPrivacyEngine.encryptWakePayloadWithIv`).
pub fn encrypt_wake_payload_with_iv(
    ev: &str,
    ts_ms: i64,
    event_id: &str,
    src: &str,
    key32: &[u8; KEY_BYTES_LEN],
    iv12: &[u8; IV_BYTES_LEN],
) -> Result<String> {
    let plaintext = serialize_canonical_wake_json(ev, ts_ms, event_id, src)?;
    let unbound = UnboundKey::new(&AES_256_GCM, key32).map_err(|_| anyhow!("invalid AES-256 key"))?;
    let key = LessSafeKey::new(unbound);
    let mut in_out = plaintext.into_bytes();
    key.seal_in_place_append_tag(
        Nonce::assume_unique_for_key(*iv12),
        Aad::from(AAD_BYTES),
        &mut in_out,
    )
    .map_err(|_| anyhow!("AES-256-GCM encryption failed"))?;

    let mut combined = Vec::with_capacity(IV_BYTES_LEN + in_out.len());
    combined.extend_from_slice(iv12);
    combined.extend_from_slice(&in_out);
    let wire = format!("{}{}", WIRE_PREFIX, B64_STD.encode(&combined));
    if wire.len() >= MAX_WIRE_BYTES {
        return Err(anyhow!("wire payload exceeds 2048 bytes"));
    }
    Ok(wire)
}

/// Encrypts a Zero-Knowledge wake payload with a fresh CSPRNG 12-byte IV.
pub fn encrypt_wake_payload(
    ev: &str,
    ts_ms: i64,
    event_id: &str,
    src: &str,
    key32: &[u8; KEY_BYTES_LEN],
) -> Result<String> {
    let rng = SystemRandom::new();
    let mut iv = [0u8; IV_BYTES_LEN];
    rng.fill(&mut iv)
        .map_err(|_| anyhow!("CSPRNG failed generating FCM IV"))?;
    encrypt_wake_payload_with_iv(ev, ts_ms, event_id, src, key32, &iv)
}

#[cfg(test)]
pub fn decrypt_wake_payload(wire: &str, key32: &[u8; KEY_BYTES_LEN]) -> Result<Value> {
    let body = wire
        .trim()
        .strip_prefix(WIRE_PREFIX)
        .ok_or_else(|| anyhow!("missing SDCM1: prefix"))?;
    let raw = B64_STD.decode(body)?;
    if raw.len() < IV_BYTES_LEN + 16 + 2 {
        return Err(anyhow!("truncated SDCM1 envelope"));
    }
    let iv: [u8; IV_BYTES_LEN] = raw[..IV_BYTES_LEN].try_into()?;
    let mut ct = raw[IV_BYTES_LEN..].to_vec();
    let unbound = UnboundKey::new(&AES_256_GCM, key32).map_err(|_| anyhow!("invalid key"))?;
    let key = LessSafeKey::new(unbound);
    let plain = key
        .open_in_place(Nonce::assume_unique_for_key(iv), Aad::from(AAD_BYTES), &mut ct)
        .map_err(|_| anyhow!("GCM authentication failed"))?;
    let parsed: Value = serde_json::from_slice(plain)?;
    Ok(parsed)
}

/// Builds the exact Zero-Knowledge FCM HTTP v1 request JSON (strictly Data-Only, ZERO `notification` field!).
pub fn build_fcm_v1_request_body(device_token: &str, wire_sdcm: &str) -> Value {
    json!({
        "message": {
            "token": device_token,
            "data": {
                "sdcm": wire_sdcm
            },
            "android": {
                "priority": "HIGH",
                "ttl": "45s"
            }
        }
    })
}

/// Short non-reversible 8-hex-char SHA-256 fingerprint matching Android `FcmPrivacyEngine.keyFingerprintShort`.
pub fn key_fingerprint_short(key32: &[u8; KEY_BYTES_LEN]) -> String {
    let hash = Sha256::digest(key32);
    format!(
        "{:02X}{:02X}{:02X}{:02X}",
        hash[0], hash[1], hash[2], hash[3]
    )
}

/// Decodes a Base64 (standard or URL-safe) 32-byte family key string and zeroizes intermediate buffers.
pub fn decode_key_base64(encoded: &str) -> Result<[u8; KEY_BYTES_LEN]> {
    let clean = encoded.trim();
    if clean.is_empty() {
        return Err(anyhow!("empty key"));
    }
    let normalized = clean.replace('-', "+").replace('_', "/");
    let pad = (4 - (normalized.len() % 4)) % 4;
    let mut padded = format!("{}{}", normalized, "=".repeat(pad));
    let mut raw = B64_STD.decode(&padded)?;
    zeroize_string(&mut padded);
    if raw.len() != KEY_BYTES_LEN {
        zeroize_bytes(&mut raw);
        return Err(anyhow!("family key must be exactly 32 bytes"));
    }
    let mut out = [0u8; KEY_BYTES_LEN];
    out.copy_from_slice(&raw);
    zeroize_bytes(&mut raw);
    Ok(out)
}

/// Inspects an FCM HTTP v1 error response body and returns `(error_code, should_prune_token)`.
/// Never prunes on generic HTTP 404 (e.g., wrong project_id or proxy 404); requires explicit FCM `UNREGISTERED`
/// or explicit invalid-registration-token `INVALID_ARGUMENT` confirmation.
fn classify_fcm_error(status: u16, err_text: &str) -> (String, bool) {
    let parsed: Value = serde_json::from_str(err_text).unwrap_or(Value::Null);
    let mut fcm_code = String::new();
    if let Some(details) = parsed["error"]["details"].as_array() {
        for d in details {
            if let Some(ec) = d["errorCode"].as_str() {
                fcm_code = ec.to_string();
                break;
            }
        }
    }
    if fcm_code.is_empty() {
        if let Some(st) = parsed["error"]["status"].as_str() {
            fcm_code = st.to_string();
        }
    }
    let msg_lower = parsed["error"]["message"]
        .as_str()
        .unwrap_or("")
        .to_ascii_lowercase();
    let is_unregistered = fcm_code == "UNREGISTERED"
        || (status == 404 && err_text.contains("\"UNREGISTERED\""));
    let is_bad_token = status == 400
        && fcm_code == "INVALID_ARGUMENT"
        && (msg_lower.contains("registration token") || msg_lower.contains("not a valid fcm"));
    (fcm_code, is_unregistered || is_bad_token)
}

fn decode_pkcs8_pem(pem: &str) -> Result<Vec<u8>> {
    let mut b64 = String::with_capacity(pem.len());
    for line in pem.lines() {
        let l = line.trim();
        if l.is_empty() || l.starts_with("-----BEGIN ") || l.starts_with("-----END ") {
            continue;
        }
        b64.push_str(l);
    }
    if b64.is_empty() {
        return Err(anyhow!("empty PEM private key"));
    }
    let res = B64_STD.decode(&b64);
    zeroize_string(&mut b64);
    Ok(res?)
}

fn is_allowed_google_token_uri(uri: &str) -> bool {
    let u = uri.trim();
    u == "https://oauth2.googleapis.com/token"
        || u == "https://www.googleapis.com/oauth2/v4/token"
}

fn is_valid_project_id(project_id: &str) -> bool {
    let p = project_id.trim();
    !p.is_empty()
        && p.len() <= 64
        && p.chars()
            .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '-')
}

fn build_hardened_google_http_client() -> reqwest::Client {
    let mut builder = reqwest::Client::builder()
        .timeout(Duration::from_secs(12))
        .https_only(true)
        .redirect(reqwest::redirect::Policy::none());
    for der in load_windows_root_certs_der() {
        if let Ok(cert) = reqwest::Certificate::from_der(&der) {
            builder = builder.add_root_certificate(cert);
        }
    }
    for env_key in ["SSL_CERT_FILE", "REQUESTS_CA_BUNDLE"] {
        if let Ok(path) = std::env::var(env_key) {
            if let Ok(pem) = fs::read(&path) {
                if let Ok(certs) = reqwest::Certificate::from_pem_bundle(&pem) {
                    for cert in certs {
                        builder = builder.add_root_certificate(cert);
                    }
                } else if let Ok(cert) = reqwest::Certificate::from_pem(&pem) {
                    builder = builder.add_root_certificate(cert);
                }
            }
        }
    }
    builder.build().unwrap_or_else(|_| {
        reqwest::Client::builder()
            .timeout(Duration::from_secs(12))
            .connect_timeout(Duration::from_secs(6))
            .https_only(true)
            .redirect(reqwest::redirect::Policy::none())
            .build()
            .expect("hardened reqwest client")
    })
}

fn load_service_account(root_dir: &Path, data_dir: &Path) -> Option<LoadedServiceAccount> {
    let candidates: Vec<PathBuf> = {
        let mut v = Vec::new();
        if let Ok(env_path) = std::env::var("SDC_FCM_SERVICE_ACCOUNT_PATH") {
            let trimmed = env_path.trim();
            if !trimmed.is_empty() {
                v.push(PathBuf::from(trimmed));
            }
        }
        v.push(data_dir.join("firebase-service-account.json"));
        v.push(root_dir.join("firebase-service-account.json"));
        v.push(root_dir.join("rust-app").join("firebase-service-account.json"));
        if let Ok(cwd) = std::env::current_dir() {
            v.push(cwd.join("firebase-service-account.json"));
        }
        v
    };

    let path = candidates.into_iter().find(|p| p.is_file())?;

    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        if let Ok(meta) = fs::metadata(&path) {
            if (meta.permissions().mode() & 0o077) != 0 {
                eprintln!("[fcm] Security warning: service account file is group/world-readable; run chmod 600");
            }
        }
    }

    let mut raw = match fs::read_to_string(&path) {
        Ok(s) => s,
        Err(_) => {
            eprintln!("[fcm] Unable to read service account file");
            return None;
        }
    };
    let mut parsed: FirebaseServiceAccountFile = match serde_json::from_str(&raw) {
        Ok(v) => v,
        Err(_) => {
            zeroize_string(&mut raw);
            eprintln!("[fcm] Invalid Firebase service account JSON format");
            return None;
        }
    };
    zeroize_string(&mut raw);

    if !is_valid_project_id(&parsed.project_id)
        || parsed.client_email.trim().is_empty()
        || !is_allowed_google_token_uri(&parsed.token_uri)
    {
        zeroize_string(&mut parsed.private_key);
        eprintln!("[fcm] Rejected invalid Firebase service account metadata");
        return None;
    }
    let mut der = match decode_pkcs8_pem(&parsed.private_key) {
        Ok(d) => d,
        Err(_) => {
            zeroize_string(&mut parsed.private_key);
            eprintln!("[fcm] Failed to decode Firebase service account PEM key");
            return None;
        }
    };
    zeroize_string(&mut parsed.private_key);

    let rsa_res = RsaKeyPair::from_pkcs8(&der);
    zeroize_bytes(&mut der);
    let rsa_key = match rsa_res {
        Ok(k) => k,
        Err(_) => {
            eprintln!("[fcm] Invalid PKCS#8 RSA key in Firebase service account");
            return None;
        }
    };
    println!(
        "[fcm] Firebase HTTP v1 service account loaded (project={})",
        parsed.project_id.trim()
    );
    Some(LoadedServiceAccount {
        project_id: parsed.project_id.trim().to_string(),
        client_email: parsed.client_email.trim().to_string(),
        token_uri: parsed.token_uri.trim().to_string(),
        rsa_key,
    })
}

fn load_e2ee_family_key(data_dir: &Path) -> Option<[u8; KEY_BYTES_LEN]> {
    // Persisted rotated key file takes precedence over initial env seed so API key rotation survives restart!
    let key_path = data_dir.join("fcm_e2ee_key.bin");
    if key_path.is_file() {
        if let Ok(mut raw) = dpapi::read_decrypted_file(&key_path) {
            if raw.len() == KEY_BYTES_LEN {
                let mut out = [0u8; KEY_BYTES_LEN];
                out.copy_from_slice(&raw);
                zeroize_bytes(&mut raw);
                return Some(out);
            }
            zeroize_bytes(&mut raw);
        }
    }
    if let Ok(env_b64) = std::env::var("SDC_FCM_E2EE_KEY_B64") {
        if let Ok(key) = decode_key_base64(&env_b64) {
            return Some(key);
        }
    }
    None
}

fn persist_e2ee_family_key(data_dir: &Path, key32: &[u8; KEY_BYTES_LEN]) -> Result<()> {
    let key_path = data_dir.join("fcm_e2ee_key.bin");
    dpapi::write_encrypted_file(&key_path, key32)
}

fn load_devices_file(path: &Path) -> Vec<RegisteredFcmDevice> {
    let parsed = dpapi::read_decrypted_string(path)
        .ok()
        .and_then(|s| serde_json::from_str::<Vec<RegisteredFcmDevice>>(&s).ok())
        .unwrap_or_default();
    dpapi::migrate_file_if_plaintext(path);
    parsed
}

fn save_devices_file(path: &Path, devices: &[RegisteredFcmDevice]) -> Result<()> {
    let mut json = serde_json::to_string_pretty(devices)?;
    let res = dpapi::write_encrypted_file(path, json.as_bytes());
    zeroize_string(&mut json);
    res
}

pub struct FcmDispatcher {
    data_dir: PathBuf,
    relay_only: bool,
    account: Option<LoadedServiceAccount>,
    family_key: RwLock<Option<[u8; KEY_BYTES_LEN]>>,
    devices: RwLock<Vec<RegisteredFcmDevice>>,
    persist_lock: Mutex<()>,
    oauth_cache: Mutex<Option<CachedOAuthToken>>,
    http: reqwest::Client,
}

impl Drop for FcmDispatcher {
    fn drop(&mut self) {
        if let Ok(mut guard) = self.family_key.try_write() {
            if let Some(ref mut k) = *guard {
                zeroize_bytes(k);
            }
        }
    }
}

impl FcmDispatcher {
    pub fn init(root_dir: &Path, data_dir: &Path, relay_only: bool) -> Arc<Self> {
        let account = load_service_account(root_dir, data_dir);
        let family_key = load_e2ee_family_key(data_dir);
        let devices = load_devices_file(&data_dir.join("fcm_devices.json"));
        let http = build_hardened_google_http_client();

        if let Some(ref k) = family_key {
            println!(
                "[fcm] Family E2EE key ready (fingerprint={}) | registered_devices={}",
                key_fingerprint_short(k),
                devices.len()
            );
        } else {
            println!(
                "[fcm] Family E2EE key not configured yet (set SDC_FCM_E2EE_KEY_B64 or POST /api/fcm/key) | registered_devices={}",
                devices.len()
            );
        }

        Arc::new(Self {
            data_dir: data_dir.to_path_buf(),
            relay_only,
            account,
            family_key: RwLock::new(family_key),
            devices: RwLock::new(devices),
            persist_lock: Mutex::new(()),
            oauth_cache: Mutex::new(None),
            http,
        })
    }

    pub async fn status(&self) -> FcmStatusSnapshot {
        let key_guard = self.family_key.read().await;
        let devices_guard = self.devices.read().await;
        let mut roles_summary: HashMap<String, usize> = HashMap::new();
        for d in devices_guard.iter() {
            *roles_summary.entry(d.role.clone()).or_insert(0) += 1;
        }
        FcmStatusSnapshot {
            ok: true,
            configured: self.account.is_some(),
            key_configured: key_guard.is_some(),
            key_fingerprint: key_guard.as_ref().map(key_fingerprint_short).unwrap_or_default(),
            device_count: devices_guard.len(),
            relay_only: self.relay_only,
            roles_summary,
        }
    }

    pub async fn set_family_key_b64(&self, key_b64: &str) -> Result<String> {
        let mut key32 = decode_key_base64(key_b64)?;
        let fp = key_fingerprint_short(&key32);
        // Serialize disk persist + RAM swap under persist_lock to prevent disk/RAM split-brain!
        let _persist_guard = self.persist_lock.lock().await;
        let data_dir = self.data_dir.clone();
        let mut key_for_disk = key32;
        let write_res = tokio::task::spawn_blocking(move || {
            let r = persist_e2ee_family_key(&data_dir, &key_for_disk);
            zeroize_bytes(&mut key_for_disk);
            r
        })
        .await;
        match write_res {
            Ok(Ok(())) => {
                let mut guard = self.family_key.write().await;
                if let Some(ref mut old) = *guard {
                    zeroize_bytes(old);
                }
                *guard = Some(key32);
                zeroize_bytes(&mut key32);
                Ok(fp)
            }
            Ok(Err(e)) => {
                zeroize_bytes(&mut key32);
                Err(e)
            }
            Err(e) => {
                zeroize_bytes(&mut key32);
                Err(anyhow!("key persist task failed: {}", e))
            }
        }
    }

    pub async fn register_device(&self, token: &str, role: &str, label: &str) -> Result<usize> {
        let clean_tok = token.trim();
        if clean_tok.len() < 20
            || clean_tok.len() > 512
            || !clean_tok.bytes().all(|b| b.is_ascii_graphic())
        {
            return Err(anyhow!("invalid FCM device token"));
        }
        let clean_role = role.trim().to_ascii_lowercase();
        let normalized_role = if ALLOWED_DEVICE_ROLES.contains(&clean_role.as_str()) {
            clean_role
        } else {
            "family_member".to_string()
        };
        let clean_label: String = label
            .trim()
            .chars()
            .filter(|c| !c.is_control())
            .take(48)
            .collect();
        let now_sec = Utc::now().timestamp();

        let _persist_guard = self.persist_lock.lock().await;
        let mut candidate = self.devices.read().await.clone();
        if let Some(existing) = candidate.iter_mut().find(|d| d.token == clean_tok) {
            existing.role = normalized_role;
            existing.label = clean_label;
            existing.registered_at = now_sec;
        } else {
            candidate.push(RegisteredFcmDevice {
                token: clean_tok.to_string(),
                role: normalized_role,
                label: clean_label,
                registered_at: now_sec,
            });
            while candidate.len() > MAX_REGISTERED_DEVICES {
                // Prefer evicting oldest non-primary device so the primary family phone is never dropped first
                let evict_idx = candidate
                    .iter()
                    .enumerate()
                    .filter(|(_, d)| d.role != "primary")
                    .min_by_key(|(_, d)| d.registered_at)
                    .or_else(|| candidate.iter().enumerate().min_by_key(|(_, d)| d.registered_at))
                    .map(|(idx, _)| idx)
                    .unwrap_or(0);
                candidate.remove(evict_idx);
            }
        }
        let path = self.data_dir.join("fcm_devices.json");
        let to_save = candidate.clone();
        let count = candidate.len();
        tokio::task::spawn_blocking(move || save_devices_file(&path, &to_save)).await??;
        *self.devices.write().await = candidate;
        Ok(count)
    }

    pub async fn unregister_device(&self, token: &str) -> Result<bool> {
        let clean_tok = token.trim();
        if clean_tok.is_empty() {
            return Ok(false);
        }
        let _persist_guard = self.persist_lock.lock().await;
        let mut candidate = self.devices.read().await.clone();
        let before = candidate.len();
        candidate.retain(|d| d.token != clean_tok);
        if candidate.len() != before {
            let path = self.data_dir.join("fcm_devices.json");
            let to_save = candidate.clone();
            tokio::task::spawn_blocking(move || save_devices_file(&path, &to_save)).await??;
            *self.devices.write().await = candidate;
            Ok(true)
        } else {
            Ok(false)
        }
    }

    /// Fire-and-forget Zero-Knowledge wake dispatch triggered on security/doorbell events.
    pub fn spawn_event_wake(self: &Arc<Self>, security_kind: &str, event_id: &str, unix_ts: i64) {
        let Some(wake_kind) = map_security_event_to_wake_kind(security_kind) else {
            return;
        };
        if self.account.is_none() {
            return;
        }
        let this = Arc::clone(self);
        let ev_kind = wake_kind.to_string();
        let ev_id = if event_id.trim().is_empty() {
            format!("evt_{}", Uuid::new_v4().simple())
        } else {
            event_id.trim().to_string()
        };
        // Normalize seconds vs milliseconds cleanly
        let ts_ms = if unix_ts >= 1_000_000_000_000 {
            unix_ts
        } else if unix_ts > 0 {
            unix_ts.saturating_mul(1000)
        } else {
            Utc::now().timestamp_millis()
        };
        let src = if self.relay_only { "relay" } else { "home_server" }.to_string();

        tokio::spawn(async move {
            let summary = this.broadcast_wake(&ev_kind, ts_ms, &ev_id, &src).await;
            if summary.attempted > 0 && summary.delivered == 0 {
                eprintln!(
                    "[fcm] Wake delivery failed (ev={}, attempted={}, pruned={})",
                    ev_kind, summary.attempted, summary.pruned
                );
            }
        });
    }

    /// Sends a safe test wake (`ev="ring", src="test"`) to all registered family phones in parallel.
    pub async fn send_test_wake(&self) -> FcmBroadcastSummary {
        let now_ms = Utc::now().timestamp_millis();
        let ev_id = format!("test_{}", now_ms);
        self.broadcast_wake("ring", now_ms, &ev_id, "test").await
    }

    /// Encrypts a single `SDCM1:` wake packet and sends it via FCM HTTP v1 in parallel to all registered devices.
    pub async fn broadcast_wake(
        &self,
        ev: &str,
        ts_ms: i64,
        event_id: &str,
        src: &str,
    ) -> FcmBroadcastSummary {
        let Some(account) = &self.account else {
            return FcmBroadcastSummary {
                ok: false,
                attempted: 0,
                delivered: 0,
                pruned: 0,
                upstream_error: false,
                message: "ملف اعتماد خدمة الإشعارات غير موجود على الخادم".to_string(),
            };
        };
        let mut key32 = match *self.family_key.read().await {
            Some(k) => k,
            None => {
                return FcmBroadcastSummary {
                    ok: false,
                    attempted: 0,
                    delivered: 0,
                    pruned: 0,
                    upstream_error: false,
                    message: "المفتاح العائلي للتشفير غير مهيأ على الخادم".to_string(),
                };
            }
        };
        let targets: Vec<String> = self
            .devices
            .read()
            .await
            .iter()
            .map(|d| d.token.clone())
            .collect();
        if targets.is_empty() {
            zeroize_bytes(&mut key32);
            return FcmBroadcastSummary {
                ok: false,
                attempted: 0,
                delivered: 0,
                pruned: 0,
                upstream_error: false,
                message: "لا توجد هواتف مسجلة للإشعارات الفورية بعد".to_string(),
            };
        }

        let wire_res = encrypt_wake_payload(ev, ts_ms, event_id, src, &key32);
        zeroize_bytes(&mut key32);
        let wire_sdcm = match wire_res {
            Ok(w) => w,
            Err(_) => {
                return FcmBroadcastSummary {
                    ok: false,
                    attempted: 0,
                    delivered: 0,
                    pruned: 0,
                    upstream_error: false,
                    message: "تعذر تشفير إشارة الإيقاظ".to_string(),
                };
            }
        };

        let endpoint = format!(
            "https://fcm.googleapis.com/v1/projects/{}/messages:send",
            account.project_id
        );

        let attempted = targets.len();
        let mut remaining = targets;
        let mut delivered = 0usize;
        let mut dead_tokens: Vec<String> = Vec::new();
        let mut retried_auth = false;

        loop {
            let mut access_token = match self.get_oauth_access_token(account).await {
                Ok(t) => t,
                Err(e) => {
                    eprintln!("[fcm] OAuth2 token acquisition failed: {}", e);
                    return FcmBroadcastSummary {
                        ok: delivered > 0,
                        attempted,
                        delivered,
                        pruned: 0,
                        upstream_error: true,
                        message: "تعذر مصادقة خادم الإشعارات".to_string(),
                    };
                }
            };

            let mut join_set = JoinSet::new();
            for tok in remaining.drain(..) {
                let client = self.http.clone();
                let url = endpoint.clone();
                let mut bearer = access_token.clone();
                let wire = wire_sdcm.clone();
                join_set.spawn(async move {
                    let body = build_fcm_v1_request_body(&tok, &wire);
                    let resp = client
                        .post(&url)
                        .bearer_auth(&bearer)
                        .json(&body)
                        .send()
                        .await;
                    zeroize_string(&mut bearer);
                    match resp {
                        Ok(r) if r.status().is_success() => (tok, 200u16, String::new(), false),
                        Ok(r) => {
                            let status = r.status().as_u16();
                            let err_text = r.text().await.unwrap_or_default();
                            let (err_code, should_prune) = classify_fcm_error(status, &err_text);
                            (tok, status, err_code, should_prune)
                        }
                        Err(_) => (tok, 0u16, "NETWORK_ERR".to_string(), false),
                    }
                });
            }
            zeroize_string(&mut access_token);

            let mut unauthorized_tokens: Vec<String> = Vec::new();
            while let Some(res) = join_set.join_next().await {
                if let Ok((tok, status, err_code, prune)) = res {
                    if status == 200 {
                        delivered += 1;
                    } else if status == 401 {
                        unauthorized_tokens.push(tok);
                    } else if prune {
                        dead_tokens.push(tok);
                    } else {
                        eprintln!(
                            "[fcm] Delivery non-2xx (status={}, code={})",
                            status,
                            if err_code.is_empty() { "UNKNOWN" } else { &err_code }
                        );
                    }
                }
            }

            if !unauthorized_tokens.is_empty() && !retried_auth {
                retried_auth = true;
                *self.oauth_cache.lock().await = None;
                remaining = unauthorized_tokens;
                continue;
            }
            break;
        }

        let mut pruned = 0usize;
        if !dead_tokens.is_empty() {
            let _persist_guard = self.persist_lock.lock().await;
            let maybe_updated = {
                let mut list = self.devices.write().await;
                let before = list.len();
                list.retain(|d| !dead_tokens.iter().any(|dead| dead == &d.token));
                pruned = before.saturating_sub(list.len());
                if pruned > 0 {
                    Some(list.clone())
                } else {
                    None
                }
            };
            if let Some(updated) = maybe_updated {
                let path = self.data_dir.join("fcm_devices.json");
                let _ = tokio::task::spawn_blocking(move || save_devices_file(&path, &updated)).await;
            }
        }

        FcmBroadcastSummary {
            ok: delivered > 0,
            attempted,
            delivered,
            pruned,
            upstream_error: delivered == 0,
            message: if delivered > 0 {
                format!("تم إرسال الإيقاظ المشفّر إلى {} من {} جهاز", delivered, attempted)
            } else {
                "تعذر توصيل إشارة الإيقاظ إلى الأجهزة المسجلة".to_string()
            },
        }
    }

    async fn get_oauth_access_token(&self, account: &LoadedServiceAccount) -> Result<String> {
        let mut guard = self.oauth_cache.lock().await;
        if let Some(ref cached) = *guard {
            if Instant::now() < cached.expires_at {
                return Ok(cached.access_token.clone());
            }
        }

        let now = Utc::now().timestamp();
        let header_json = r#"{"alg":"RS256","typ":"JWT"}"#;
        let claims_json = json!({
            "iss": account.client_email,
            "scope": OAUTH_SCOPE_FCM,
            "aud": account.token_uri,
            "iat": now,
            "exp": now + 3600
        })
        .to_string();
        let signing_input = format!(
            "{}.{}",
            B64_URL.encode(header_json.as_bytes()),
            B64_URL.encode(claims_json.as_bytes())
        );

        let rng = SystemRandom::new();
        let mut signature = vec![0u8; account.rsa_key.public().modulus_len()];
        account
            .rsa_key
            .sign(&RSA_PKCS1_SHA256, &rng, signing_input.as_bytes(), &mut signature)
            .map_err(|_| anyhow!("RS256 JWT signing failed"))?;
        let mut jwt = format!("{}.{}", signing_input, B64_URL.encode(&signature));
        zeroize_bytes(&mut signature);

        let resp_res = self
            .http
            .post(&account.token_uri)
            .form(&[
                ("grant_type", "urn:ietf:params:oauth:grant-type:jwt-bearer"),
                ("assertion", jwt.as_str()),
            ])
            .send()
            .await;
        zeroize_string(&mut jwt);
        let resp = resp_res?;

        if !resp.status().is_success() {
            return Err(anyhow!("OAuth2 token endpoint HTTP {}", resp.status().as_u16()));
        }
        let body: Value = resp.json().await?;
        let token = body["access_token"]
            .as_str()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .ok_or_else(|| anyhow!("missing access_token in OAuth2 response"))?
            .to_string();
        let ttl_secs = body["expires_in"]
            .as_u64()
            .map(|e| e.saturating_sub(300).clamp(60, OAUTH_CACHE_MAX_SECS))
            .unwrap_or(OAUTH_CACHE_MAX_SECS);

        *guard = Some(CachedOAuthToken {
            access_token: token.clone(),
            expires_at: Instant::now() + Duration::from_secs(ttl_secs),
        });
        Ok(token)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cross_platform_sdcm1_vector_matches_kotlin_and_openssl_byte_for_byte() {
        let mut fixed_key = [0u8; 32];
        for (i, b) in fixed_key.iter_mut().enumerate() {
            *b = (i + 1) as u8;
        }
        let mut fixed_iv = [0u8; 12];
        for (i, b) in fixed_iv.iter_mut().enumerate() {
            *b = (0xA0 + i) as u8;
        }

        let wire = encrypt_wake_payload_with_iv(
            "ring",
            1_765_324_800_000,
            "evt_cross_001",
            "relay",
            &fixed_key,
            &fixed_iv,
        )
        .expect("encrypt cross-platform vector");

        // Exact pinned literal verified identically in Android FcmPrivacyEngineTest.kt & OpenSSL!
        let expected = "SDCM1:oKGio6SlpqeoqaqrwvNLRMeEdiYaeIBR0/dJ6jD1nDssG0K+FmzjyGF87A0B4an43/6SXUlU+rvDQDp4esQft7/EzuV5xq/SsURkSpZg0YHCSjXTp1C+Zmv95t7r6PiR8MXUkj4=";
        assert_eq!(wire, expected);

        let dec = decrypt_wake_payload(&wire, &fixed_key).expect("decrypt vector");
        assert_eq!(dec["v"], 1);
        assert_eq!(dec["ev"], "ring");
        assert_eq!(dec["ts"], 1_765_324_800_000_i64);
        assert_eq!(dec["id"], "evt_cross_001");
        assert_eq!(dec["src"], "relay");
    }

    #[test]
    fn fcm_v1_payload_is_strictly_data_only_with_zero_notification_or_pii() {
        let key = [0x42u8; 32];
        let wire = encrypt_wake_payload("motion", 1_765_324_900_000, "evt_99", "home_server", &key)
            .expect("encrypt wake");
        assert!(wire.starts_with("SDCM1:"));
        assert!(wire.len() < MAX_WIRE_BYTES);

        let body = build_fcm_v1_request_body("tok_dummy_12345678901234567890", &wire);
        assert!(body["message"].get("notification").is_none());
        assert_eq!(body["message"]["android"]["priority"], "HIGH");
        assert_eq!(body["message"]["android"]["ttl"], "45s");
        let data_obj = body["message"]["data"].as_object().expect("data object");
        assert_eq!(data_obj.len(), 1);
        assert!(data_obj.contains_key("sdcm"));
        let serialized = body.to_string();
        assert!(!serialized.contains("snapshot"));
        assert!(!serialized.contains("person"));
        assert!(!serialized.contains("notification"));
    }

    #[test]
    fn privacy_guards_and_error_pruning_classifier_enforce_strict_safety() {
        let key = [0x33u8; 32];
        assert!(encrypt_wake_payload("ring", 1000, "https://evil.test/a.jpg", "relay", &key).is_err());
        assert!(encrypt_wake_payload("ring", 1000, "/media/snapshots/a.jpg", "relay", &key).is_err());
        assert!(encrypt_wake_payload("ring", 1000, "أحمد علي", "relay", &key).is_err());
        assert!(encrypt_wake_payload("face_known", 1000, "evt_1", "relay", &key).is_err());
        assert!(encrypt_wake_payload("ring", 1000, "evt_1", "unknown_src", &key).is_err());

        // Event mapping covers doorbell/motion/door/suspicious and skips maintenance kinds
        assert_eq!(map_security_event_to_wake_kind("doorbell_ring"), Some("ring"));
        assert_eq!(map_security_event_to_wake_kind("face_known"), Some("motion"));
        assert_eq!(map_security_event_to_wake_kind("door_open"), Some("door"));
        assert_eq!(map_security_event_to_wake_kind("suspicious_night"), Some("alert"));
        assert_eq!(map_security_event_to_wake_kind("device_restart"), None);
        assert_eq!(map_security_event_to_wake_kind("scheduled_photo"), None);

        // Generic 404 (e.g., typoed project_id or proxy 404) MUST NOT prune all family devices!
        let (_, prune_generic_404) = classify_fcm_error(404, r#"{"error":{"code":404,"message":"Not Found"}}"#);
        assert!(!prune_generic_404);
        // Authentic FCM UNREGISTERED 404 MUST prune
        let (code_unreg, prune_unreg) = classify_fcm_error(
            404,
            r#"{"error":{"code":404,"status":"NOT_FOUND","details":[{"errorCode":"UNREGISTERED"}]}}"#,
        );
        assert_eq!(code_unreg, "UNREGISTERED");
        assert!(prune_unreg);
    }

    #[test]
    fn key_fingerprint_and_base64_decode_match_android_format() {
        let mut key = [0u8; 32];
        for (i, b) in key.iter_mut().enumerate() {
            *b = (i + 1) as u8;
        }
        let b64 = B64_STD.encode(key);
        let decoded = decode_key_base64(&b64).expect("decode 32B key");
        assert_eq!(decoded, key);
        assert_eq!(key_fingerprint_short(&decoded).len(), 8);
        assert!(decode_key_base64("short").is_err());
    }
}
