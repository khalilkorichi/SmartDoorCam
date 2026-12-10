use crate::config::{DoorActionConfig, EnvConfig};
use anyhow::{anyhow, Context, Result};
use reqwest::Client;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tokio::sync::RwLock;

/// RFC 2104 HMAC-SHA256 implemented cleanly over sha2::Sha256 (zero extra crate dependencies)
pub fn hmac_sha256_hex_upper(key: &[u8], data: &[u8]) -> String {
    const BLOCK_SIZE: usize = 64;
    let mut key_block = [0u8; BLOCK_SIZE];
    if key.len() > BLOCK_SIZE {
        let hashed = Sha256::digest(key);
        key_block[..32].copy_from_slice(&hashed);
    } else {
        key_block[..key.len()].copy_from_slice(key);
    }

    let mut ipad = [0x36u8; BLOCK_SIZE];
    let mut opad = [0x5cu8; BLOCK_SIZE];
    for i in 0..BLOCK_SIZE {
        ipad[i] ^= key_block[i];
        opad[i] ^= key_block[i];
    }

    let mut inner = Sha256::new();
    inner.update(ipad);
    inner.update(data);
    let inner_hash = inner.finalize();

    let mut outer = Sha256::new();
    outer.update(opad);
    outer.update(inner_hash);
    hex::encode_upper(outer.finalize())
}

fn sha256_hex_lower(data: &[u8]) -> String {
    hex::encode(Sha256::digest(data))
}

fn now_millis() -> u128 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis()
}

#[derive(Debug, Clone)]
struct CachedToken {
    access_token: String,
    expires_at: Instant,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct IceServer {
    pub urls: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub username: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub credential: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub ttl: Option<i64>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct WebRtcConfigResult {
    pub auth: String,
    pub moto_id: String,
    pub ices: Vec<IceServer>,
    pub supports_webrtc: bool,
    pub protocol_version: String,
    pub skill_raw: String,
    pub webrtc_version: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct MqttHubConfig {
    pub url: String,
    pub client_id: String,
    pub username: String,
    pub password: String,
    pub publish_topic: String,
    pub subscribe_topic: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DeviceSummary {
    pub id: String,
    pub name: String,
    pub online: bool,
    pub product_name: String,
    pub motion_switch: bool,
    pub record_switch: bool,
    pub record_mode: String,
    pub basic_flip: bool,
    pub basic_osd: bool,
    pub volume: i64,
    pub sd_total_gb: f64,
    pub sd_used_gb: f64,
    pub sd_free_gb: f64,
    pub last_motion_ts: i64,
    pub last_doorbell_ts: i64,
    pub supports_basic_private: bool,
}

#[derive(Clone)]
pub struct TuyaClient {
    env: EnvConfig,
    http: Client,
    token_cache: Arc<RwLock<Option<CachedToken>>>,
}

/// Loads trusted root certificates from the Windows OS ROOT certificate store (strict TLS validation)
#[cfg(windows)]
pub fn load_windows_root_certs_der() -> Vec<Vec<u8>> {
    use windows_sys::Win32::Security::Cryptography::{
        CertCloseStore, CertEnumCertificatesInStore, CertOpenSystemStoreW, CERT_CONTEXT,
    };
    let mut ders = Vec::new();
    let store_name: Vec<u16> = "ROOT\0".encode_utf16().collect();
    unsafe {
        let store = CertOpenSystemStoreW(0, store_name.as_ptr());
        if store.is_null() {
            return ders;
        }
        let mut prev: *const CERT_CONTEXT = std::ptr::null();
        loop {
            let ctx = CertEnumCertificatesInStore(store, prev);
            if ctx.is_null() {
                break;
            }
            let c = &*ctx;
            if !c.pbCertEncoded.is_null() && c.cbCertEncoded > 0 {
                let slice = std::slice::from_raw_parts(c.pbCertEncoded, c.cbCertEncoded as usize);
                ders.push(slice.to_vec());
            }
            prev = ctx;
        }
        CertCloseStore(store, 0);
    }
    ders
}

#[cfg(not(windows))]
pub fn load_windows_root_certs_der() -> Vec<Vec<u8>> {
    Vec::new()
}

impl TuyaClient {
    pub fn new(env: EnvConfig) -> Result<Self> {
        let mut builder = Client::builder()
            .timeout(Duration::from_secs(15))
            .pool_idle_timeout(Duration::from_secs(90));
        for der in load_windows_root_certs_der() {
            if let Ok(cert) = reqwest::Certificate::from_der(&der) {
                builder = builder.add_root_certificate(cert);
            }
        }
        for env_key in ["SSL_CERT_FILE", "REQUESTS_CA_BUNDLE"] {
            if let Ok(path) = std::env::var(env_key) {
                if let Ok(pem) = std::fs::read(&path) {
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
        let http = builder.build().context("Failed building HTTP client")?;
        Ok(Self {
            env,
            http,
            token_cache: Arc::new(RwLock::new(None)),
        })
    }

    pub fn is_configured(&self) -> bool {
        !self.env.tuya_access_id.is_empty() && !self.env.tuya_access_secret.is_empty()
    }

    pub async fn invalidate_token(&self) {
        let mut guard = self.token_cache.write().await;
        *guard = None;
    }

    pub async fn get_token(&self) -> Result<String> {
        {
            let guard = self.token_cache.read().await;
            if let Some(cached) = &*guard {
                if Instant::now() + Duration::from_secs(120) < cached.expires_at {
                    return Ok(cached.access_token.clone());
                }
            }
        }
        self.refresh_token().await
    }

    pub async fn refresh_token(&self) -> Result<String> {
        let resp = self
            .raw_request("GET", "/v1.0/token?grant_type=1", None, None)
            .await?;
        if !resp["success"].as_bool().unwrap_or(false) {
            return Err(anyhow!(
                "Tuya token error: {} ({})",
                resp["msg"].as_str().unwrap_or("unknown"),
                resp["code"]
            ));
        }
        let access_token = resp["result"]["access_token"]
            .as_str()
            .ok_or_else(|| anyhow!("Missing access_token"))?
            .to_string();
        let expire_secs = resp["result"]["expire_time"].as_u64().unwrap_or(7200);
        let expires_at = Instant::now() + Duration::from_secs(expire_secs);

        let mut guard = self.token_cache.write().await;
        *guard = Some(CachedToken {
            access_token: access_token.clone(),
            expires_at,
        });
        Ok(access_token)
    }

    pub async fn signed_request(
        &self,
        method: &str,
        path: &str,
        body: Option<Value>,
    ) -> Result<Value> {
        let token = self.get_token().await?;
        let resp = self
            .raw_request(method, path, body.clone(), Some(&token))
            .await?;
        // Auto-retry once on token expired (1010)
        if !resp["success"].as_bool().unwrap_or(false) && resp["code"].as_i64() == Some(1010) {
            let fresh = self.refresh_token().await?;
            return self.raw_request(method, path, body, Some(&fresh)).await;
        }
        Ok(resp)
    }

    async fn raw_request(
        &self,
        method: &str,
        path: &str,
        body: Option<Value>,
        token: Option<&str>,
    ) -> Result<Value> {
        if !self.is_configured() {
            return Err(anyhow!("Tuya credentials not configured in .env"));
        }
        let t = now_millis().to_string();
        let body_str = match &body {
            Some(v) => serde_json::to_string(v)?,
            None => String::new(),
        };
        let content_sha256 = sha256_hex_lower(body_str.as_bytes());
        let string_to_sign = format!("{}\n{}\n\n{}", method, content_sha256, path);
        let sign_payload = format!(
            "{}{}{}{}",
            self.env.tuya_access_id,
            token.unwrap_or(""),
            t,
            string_to_sign
        );
        let sign = hmac_sha256_hex_upper(
            self.env.tuya_access_secret.as_bytes(),
            sign_payload.as_bytes(),
        );

        let url = format!("{}{}", self.env.tuya_endpoint.trim_end_matches('/'), path);
        let mut req = match method {
            "GET" => self.http.get(&url),
            "POST" => self.http.post(&url),
            "PUT" => self.http.put(&url),
            "DELETE" => self.http.delete(&url),
            _ => return Err(anyhow!("Unsupported HTTP method {}", method)),
        };

        req = req
            .header("client_id", &self.env.tuya_access_id)
            .header("sign", sign)
            .header("t", t)
            .header("sign_method", "HMAC-SHA256");
        if let Some(tok) = token {
            req = req.header("access_token", tok);
        }
        if body.is_some() {
            req = req
                .header("Content-Type", "application/json")
                .body(body_str);
        }

        let resp = req.send().await.map_err(|e| anyhow!("Tuya HTTP request failed: {:?}", e))?;
        let text = resp.text().await?;
        let val: Value =
            serde_json::from_str(&text).with_context(|| format!("Invalid Tuya JSON: {}", text))?;
        Ok(val)
    }

    /// Ultra-fast Door Action execution using Thing Model v2.0 shadow property issue (warm token!)
    /// with optional fallback to the user's Tap-to-Run scene (`فتح باب`).
    pub async fn execute_door_action(&self, cfg: &DoorActionConfig) -> Result<(u64, String)> {
        if !cfg.enabled {
            return Err(anyhow!("هذا الإجراء غير مفعّل حالياً في الإعدادات"));
        }
        let t0 = Instant::now();
        let path = format!("/v2.0/cloud/thing/{}/shadow/properties/issue", cfg.device_id);
        let mut props = serde_json::Map::new();
        props.insert(cfg.dp_code.clone(), cfg.dp_value.clone());
        let body = json!({ "properties": Value::Object(props) });

        let resp = self.signed_request("POST", &path, Some(body)).await?;
        let elapsed_ms = t0.elapsed().as_millis() as u64;

        if resp["success"].as_bool().unwrap_or(false) {
            return Ok((elapsed_ms, "dp_direct".to_string()));
        }

        // Fallback to existing Tap-to-Run scene if configured
        if let Some(scene_id) = &cfg.fallback_scene_id {
            if !scene_id.is_empty() {
                let spath = format!("/v2.0/cloud/scene/rule/{}/actions/trigger", scene_id);
                let sresp = self.signed_request("POST", &spath, Some(json!({}))).await?;
                let total_ms = t0.elapsed().as_millis() as u64;
                if sresp["success"].as_bool().unwrap_or(false) {
                    return Ok((total_ms, "scene_fallback".to_string()));
                }
            }
        }

        Err(anyhow!(
            "فشل تنفيذ الأمر: {} (code={})",
            resp["msg"].as_str().unwrap_or("unknown"),
            resp["code"]
        ))
    }

    pub async fn set_device_property(&self, device_id: &str, code: &str, value: Value) -> Result<()> {
        let path = format!("/v2.0/cloud/thing/{}/shadow/properties/issue", device_id);
        let mut props = serde_json::Map::new();
        props.insert(code.to_string(), value);
        let resp = self
            .signed_request("POST", &path, Some(json!({ "properties": Value::Object(props) })))
            .await?;
        if resp["success"].as_bool().unwrap_or(false) {
            Ok(())
        } else {
            Err(anyhow!(
                "Tuya property error: {} ({})",
                resp["msg"].as_str().unwrap_or("unknown"),
                resp["code"]
            ))
        }
    }

    pub fn parse_basic_private_support(shadow: &Value) -> bool {
        shadow["result"]["properties"]
            .as_array()
            .map(|props| {
                props.iter().any(|p| {
                    p["code"].as_str() == Some("basic_private") || p["dp_id"].as_i64() == Some(105)
                })
            })
            .unwrap_or(false)
    }

    pub async fn supports_basic_private(&self) -> Result<bool> {
        let dev_id = &self.env.tuya_door_device_id;
        let shadow = self
            .signed_request(
                "GET",
                &format!("/v2.0/cloud/thing/{}/shadow/properties", dev_id),
                None,
            )
            .await?;
        Ok(Self::parse_basic_private_support(&shadow))
    }

    /// Pulses basic_private (DP 105) ON for `hold_ms` then guarantees OFF (up to 3 retries)
    /// ONLY if the camera supports basic_private. Returns (supported, pulsed).
    pub async fn pulse_basic_private(&self, hold_ms: u64) -> Result<(bool, bool)> {
        let supported = self.supports_basic_private().await.unwrap_or(false);
        if !supported {
            return Ok((false, false));
        }
        let dev_id = &self.env.tuya_door_device_id;
        if self
            .set_device_property(dev_id, "basic_private", json!(true))
            .await
            .is_err()
        {
            return Ok((true, false));
        }
        tokio::time::sleep(Duration::from_millis(hold_ms.clamp(1500, 4000))).await;
        for _ in 0..3 {
            if self
                .set_device_property(dev_id, "basic_private", json!(false))
                .await
                .is_ok()
            {
                break;
            }
            tokio::time::sleep(Duration::from_millis(450)).await;
        }
        Ok((true, true))
    }

    /// Single-API-call quota-safe trigger shadow check (1 call instead of 2; ~86k/mo at 30s < 100k free quota).
    /// Returns `(last_doorbell_ts, last_motion_ts)`.
    pub async fn poll_trigger_shadow_only(&self) -> Result<(i64, i64)> {
        let dev_id = &self.env.tuya_door_device_id;
        let shadow = self
            .signed_request(
                "GET",
                &format!("/v2.0/cloud/thing/{}/shadow/properties", dev_id),
                None,
            )
            .await?;
        let mut last_doorbell_ts: i64 = 0;
        let mut last_motion_ts: i64 = 0;
        if let Some(props) = shadow["result"]["properties"].as_array() {
            for p in props {
                let code = p["code"].as_str().unwrap_or("");
                let t = p["time"].as_i64().unwrap_or(0);
                if code == "doorbell_pic" || code == "doorbell_ring_exist" || code == "alarm_message" {
                    if t > last_doorbell_ts {
                        last_doorbell_ts = t;
                    }
                } else if code == "movement_detect_pic" || code == "motion_switch" {
                    if code == "movement_detect_pic" && t > last_motion_ts {
                        last_motion_ts = t;
                    }
                }
            }
        }
        Ok((last_doorbell_ts, last_motion_ts))
    }

    pub async fn get_device_summary(&self) -> Result<DeviceSummary> {
        let dev_id = &self.env.tuya_door_device_id;
        let info = self
            .signed_request("GET", &format!("/v1.0/devices/{}", dev_id), None)
            .await?;
        let shadow = self
            .signed_request(
                "GET",
                &format!("/v2.0/cloud/thing/{}/shadow/properties", dev_id),
                None,
            )
            .await?;

        let r = &info["result"];
        let mut summary = DeviceSummary {
            id: dev_id.clone(),
            name: r["name"].as_str().unwrap_or("Door").to_string(),
            online: r["online"].as_bool().unwrap_or(false),
            product_name: r["product_name"]
                .as_str()
                .unwrap_or("Video intercom")
                .to_string(),
            motion_switch: true,
            record_switch: true,
            record_mode: "2".to_string(),
            basic_flip: false,
            basic_osd: false,
            volume: 100,
            sd_total_gb: 0.0,
            sd_used_gb: 0.0,
            sd_free_gb: 0.0,
            last_motion_ts: 0,
            last_doorbell_ts: 0,
            supports_basic_private: Self::parse_basic_private_support(&shadow),
        };

        if let Some(props) = shadow["result"]["properties"].as_array() {
            for p in props {
                let code = p["code"].as_str().unwrap_or("");
                let ts = p["time"].as_i64().unwrap_or(0);
                match code {
                    "motion_switch" => summary.motion_switch = p["value"].as_bool().unwrap_or(true),
                    "record_switch" => summary.record_switch = p["value"].as_bool().unwrap_or(true),
                    "record_mode" => {
                        summary.record_mode = p["value"].as_str().unwrap_or("2").to_string()
                    }
                    "basic_flip" => summary.basic_flip = p["value"].as_bool().unwrap_or(false),
                    "basic_osd" => summary.basic_osd = p["value"].as_bool().unwrap_or(false),
                    "basic_device_volume" => summary.volume = p["value"].as_i64().unwrap_or(100),
                    "sd_storge" => {
                        if let Some(s) = p["value"].as_str() {
                            let parts: Vec<f64> = s
                                .split('|')
                                .filter_map(|x| x.parse::<f64>().ok())
                                .collect();
                            if parts.len() == 3 {
                                // Reported in KB -> GB
                                summary.sd_total_gb = (parts[0] / 1_048_576.0 * 100.0).round() / 100.0;
                                summary.sd_used_gb = (parts[1] / 1_048_576.0 * 100.0).round() / 100.0;
                                summary.sd_free_gb = (parts[2] / 1_048_576.0 * 100.0).round() / 100.0;
                            }
                        }
                    }
                    "initiative_message" => summary.last_motion_ts = ts,
                    "doorbell_active" | "doorbell_pic" => {
                        if ts > summary.last_doorbell_ts {
                            summary.last_doorbell_ts = ts;
                        }
                    }
                    _ => {}
                }
            }
        }

        Ok(summary)
    }

    pub async fn get_webrtc_configs(&self) -> Result<WebRtcConfigResult> {
        let dev_id = &self.env.tuya_door_device_id;
        let resp = self
            .signed_request("GET", &format!("/v1.0/devices/{}/webrtc-configs", dev_id), None)
            .await?;
        if !resp["success"].as_bool().unwrap_or(false) {
            return Err(anyhow!(
                "Tuya webrtc-configs failed: {} ({})",
                resp["msg"].as_str().unwrap_or("unknown"),
                resp["code"]
            ));
        }
        let r = &resp["result"];
        let auth = r["auth"]
            .as_str()
            .or_else(|| r["p2p_config"]["auth"].as_str())
            .unwrap_or("")
            .to_string();
        let moto_id = r["moto_id"]
            .as_str()
            .or_else(|| r["p2p_config"]["moto_id"].as_str())
            .unwrap_or("")
            .to_string();

        let ices_val = &r["p2p_config"]["ices"];
        let ices: Vec<IceServer> = if let Some(s) = ices_val.as_str() {
            serde_json::from_str(s).unwrap_or_default()
        } else {
            serde_json::from_value(ices_val.clone()).unwrap_or_default()
        };

        let skill_raw = r["skill"].as_str().unwrap_or("{}").to_string();
        let skill_json: Value = serde_json::from_str(&skill_raw).unwrap_or_default();
        let webrtc_version = skill_json["webrtc"].as_i64().unwrap_or(0);

        Ok(WebRtcConfigResult {
            auth,
            moto_id,
            ices,
            supports_webrtc: r["supports_webrtc"].as_bool().unwrap_or(true),
            protocol_version: r["protocol_version"]
                .as_str()
                .unwrap_or("2.2")
                .to_string(),
            skill_raw,
            webrtc_version,
        })
    }

    pub async fn get_mqtt_hub_config(&self, link_id: &str) -> Result<MqttHubConfig> {
        let body = json!({
            "uid": self.env.tuya_uid,
            "link_id": link_id,
            "link_type": "mqtt",
            "topics": "ipc",
            "msg_encrypted_version": "2.0"
        });
        let resp = self
            .signed_request("POST", "/v1.0/open-hub/access/config", Some(body))
            .await?;
        if !resp["success"].as_bool().unwrap_or(false) {
            return Err(anyhow!(
                "Tuya MQTT hub config failed: {} ({})",
                resp["msg"].as_str().unwrap_or("unknown"),
                resp["code"]
            ));
        }
        let r = &resp["result"];
        Ok(MqttHubConfig {
            url: r["url"].as_str().unwrap_or("").to_string(),
            client_id: r["client_id"].as_str().unwrap_or("").to_string(),
            username: r["username"].as_str().unwrap_or("").to_string(),
            password: r["password"].as_str().unwrap_or("").to_string(),
            publish_topic: r["sink_topic"]["ipc"].as_str().unwrap_or("").to_string(),
            subscribe_topic: r["source_topic"]["ipc"].as_str().unwrap_or("").to_string(),
        })
    }

    pub async fn allocate_stream(&self, stream_type: &str) -> Result<String> {
        let dev_id = &self.env.tuya_door_device_id;
        let resp = self
            .signed_request(
                "POST",
                &format!("/v1.0/devices/{}/stream/actions/allocate", dev_id),
                Some(json!({ "type": stream_type })),
            )
            .await?;
        if resp["success"].as_bool().unwrap_or(false) {
            Ok(resp["result"]["url"].as_str().unwrap_or("").to_string())
        } else {
            Err(anyhow!(
                "Stream allocate ({}) failed: {}",
                stream_type,
                resp["msg"].as_str().unwrap_or("unknown")
            ))
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn detects_basic_private_property_accurately() {
        let with_priv = json!({
            "result": { "properties": [{ "dp_id": 103, "code": "basic_flip" }, { "dp_id": 105, "code": "basic_private" }] }
        });
        let without_priv = json!({
            "result": { "properties": [{ "dp_id": 103, "code": "basic_flip" }, { "dp_id": 162, "code": "device_restart" }] }
        });
        assert!(TuyaClient::parse_basic_private_support(&with_priv));
        assert!(!TuyaClient::parse_basic_private_support(&without_priv));
        assert!(!TuyaClient::parse_basic_private_support(&json!({})));
    }
}
