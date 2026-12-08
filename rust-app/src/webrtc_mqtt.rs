use crate::tuya::TuyaClient;
use anyhow::{anyhow, Context, Result};
use rand::Rng;
use rustls::{ClientConfig, RootCertStore};
use rustls_pki_types::ServerName;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::{HashMap, VecDeque};
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;
use tokio::sync::{mpsc, oneshot, Mutex};
use tokio_rustls::TlsConnector;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct WebRtcSessionStartResponse {
    pub session_id: String,
    pub answer_sdp: String,
    pub candidates: Vec<String>,
}

enum SessionCmd {
    Candidate(String),
    Speaker(bool),
    Resolution(u8),
    Disconnect,
    /// Closes local MQTT connection without sending Tuya `protocol: 302 disconnect`
    /// so the camera's shared H.264 encoder keeps feeding other active clients (e.g. Android)!
    SilentClose,
}

struct ActiveSession {
    client_id: String,
    cmd_tx: mpsc::Sender<SessionCmd>,
    candidates_rx: Arc<Mutex<Vec<String>>>,
    camera_disconnected: Arc<Mutex<bool>>,
    close_reason: Arc<Mutex<Option<i64>>>,
}

/// Strict P2P protection guard so clients can NEVER hammer or jam the camera's embedded P2P slots (-114/-19).
struct SessionGuard {
    last_start_by_client: HashMap<String, Instant>,
    recent_starts: VecDeque<Instant>,
    recent_camera_disconnects: VecDeque<Instant>,
    cooldown_until: Option<Instant>,
}

impl SessionGuard {
    fn new() -> Self {
        Self {
            last_start_by_client: HashMap::new(),
            recent_starts: VecDeque::new(),
            recent_camera_disconnects: VecDeque::new(),
            cooldown_until: None,
        }
    }

    fn prune(&mut self, now: Instant) {
        while let Some(&t) = self.recent_starts.front() {
            if now.duration_since(t) > Duration::from_secs(60) {
                self.recent_starts.pop_front();
            } else {
                break;
            }
        }
        while let Some(&t) = self.recent_camera_disconnects.front() {
            if now.duration_since(t) > Duration::from_secs(90) {
                self.recent_camera_disconnects.pop_front();
            } else {
                break;
            }
        }
        if let Some(until) = self.cooldown_until {
            if now >= until {
                self.cooldown_until = None;
            }
        }
    }

    fn check_and_record_start(&mut self, client_id: &str) -> Result<()> {
        let now = Instant::now();
        self.prune(now);

        if let Some(until) = self.cooldown_until {
            let rem = until.saturating_duration_since(now).as_secs().max(1);
            return Err(anyhow!(
                "حماية جلسات الكاميرا مفعّلة: انتظر {} ثانية قبل إعادة المحاولة",
                rem
            ));
        }

        if let Some(&last) = self.last_start_by_client.get(client_id) {
            let min_gap = Duration::from_millis(3500);
            if now.duration_since(last) < min_gap {
                let rem = (min_gap - now.duration_since(last)).as_secs().max(1);
                return Err(anyhow!(
                    "يرجى الانتظار {} ثانية بين كل محاولة اتصال لحماية الكاميرا",
                    rem
                ));
            }
        }

        // Strict cap: max 5 new WebRTC offers per 60 seconds across all clients (supports Windows + Android)
        if self.recent_starts.len() >= 5 {
            let oldest = *self.recent_starts.front().unwrap();
            let rem = Duration::from_secs(60)
                .saturating_sub(now.duration_since(oldest))
                .as_secs()
                .max(3);
            return Err(anyhow!(
                "تم تجاوز حد المحاولات المسموح لحماية الكاميرا — انتظر {} ثانية",
                rem
            ));
        }

        self.last_start_by_client.insert(client_id.to_string(), now);
        self.recent_starts.push_back(now);
        Ok(())
    }

    fn record_camera_disconnect(&mut self) {
        let now = Instant::now();
        self.prune(now);
        self.recent_camera_disconnects.push_back(now);
        // Circuit breaker: 3 explicit camera disconnects within 90s -> enforce 25s protective cooldown
        if self.recent_camera_disconnects.len() >= 3 {
            self.cooldown_until = Some(now + Duration::from_secs(25));
            self.recent_camera_disconnects.clear();
            eprintln!("[webrtc] P2P circuit breaker tripped: enforcing 25s cooldown to protect camera slots");
        }
    }
}

#[derive(Clone)]
pub struct WebRtcSignalingManager {
    sessions: Arc<Mutex<HashMap<String, ActiveSession>>>,
    connect_lock: Arc<Mutex<()>>,
    guard: Arc<Mutex<SessionGuard>>,
}

impl WebRtcSignalingManager {
    pub fn new() -> Self {
        Self {
            sessions: Arc::new(Mutex::new(HashMap::new())),
            connect_lock: Arc::new(Mutex::new(())),
            guard: Arc::new(Mutex::new(SessionGuard::new())),
        }
    }

    pub async fn start_session(
        &self,
        tuya: &TuyaClient,
        device_id: &str,
        offer_sdp: &str,
        resolution: &str,
        client_id: &str,
    ) -> Result<WebRtcSessionStartResponse> {
        let cid = if client_id.trim().is_empty() {
            "default"
        } else {
            client_id.trim()
        };

        // Serialize session startups so concurrent requests don't race on MQTT/camera
        let _serial = self.connect_lock.lock().await;

        // Enforce P2P rate-limit & circuit breaker BEFORE touching Tuya MQTT
        {
            let mut g = self.guard.lock().await;
            g.check_and_record_start(cid)?;
        }

        // Prune dead sessions first, then close ONLY previous sessions of THIS SAME client_id
        // so Windows and Android can stream simultaneously without killing each other!
        self.prune_dead_sessions().await;
        let had_same_client = self.stop_client_sessions(cid).await;
        if had_same_client {
            tokio::time::sleep(Duration::from_millis(700)).await;
        }

        // Protect camera P2P memory: cap simultaneous live sessions to 2 (e.g., Windows + Android)
        let active_count = self.sessions.lock().await.len();
        if active_count >= 2 {
            return Err(anyhow!(
                "يوجد بالفعل اتصالان نشطان بالكاميرا — استخدم الخيار الثانوي «مشترك عبر الكمبيوتر» لتجنب إرهاق الكاميرا"
            ));
        }

        // Strictly 1 attempt per request (NO hidden silent retries)
        self.start_session_once(tuya, device_id, offer_sdp, resolution, cid)
            .await
    }

    async fn start_session_once(
        &self,
        tuya: &TuyaClient,
        device_id: &str,
        offer_sdp: &str,
        resolution: &str,
        client_id: &str,
    ) -> Result<WebRtcSessionStartResponse> {
        let t_start = Instant::now();

        let wrtc_cfg = tuya.get_webrtc_configs().await?;
        // Stable per-client link_id prevents Tuya's MQTT hub from piling up ghost sessions on reconnects
        let clean_cid: String = client_id
            .chars()
            .filter(|c| c.is_ascii_alphanumeric())
            .take(6)
            .collect();
        let link_id = format!(
            "sdcw{}",
            if clean_cid.is_empty() { "main" } else { clean_cid.as_str() }
        );
        let hub_cfg = tuya.get_mqtt_hub_config(&link_id).await?;

        let publish_topic = hub_cfg
            .publish_topic
            .replace("moto_id", &wrtc_cfg.moto_id)
            .replace("{device_id}", device_id);
        let subscribe_topic = hub_cfg.subscribe_topic.clone();
        let from_uid = subscribe_topic
            .split('/')
            .nth(3)
            .unwrap_or(&hub_cfg.client_id)
            .to_string();

        let session_id = rand_alnum(6);

        // Parse broker host:port from ssl://m1.tuyaeu.com:8883
        let addr_str = hub_cfg
            .url
            .trim_start_matches("ssl://")
            .trim_start_matches("tls://")
            .trim_start_matches("tcp://");
        let (host, port) = addr_str
            .rsplit_once(':')
            .ok_or_else(|| anyhow!("Invalid MQTT URL: {}", hub_cfg.url))?;
        let port: u16 = port.parse().context("Invalid MQTT port")?;

        let mut root_store = RootCertStore::empty();
        root_store.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
        for der in crate::tuya::load_windows_root_certs_der() {
            let _ = root_store.add(rustls_pki_types::CertificateDer::from(der));
        }
        let tls_cfg = ClientConfig::builder()
            .with_root_certificates(root_store)
            .with_no_client_auth();
        let connector = TlsConnector::from(Arc::new(tls_cfg));

        let tcp = tokio::time::timeout(Duration::from_secs(10), TcpStream::connect((host, port)))
            .await
            .context("MQTT TCP connect timeout")??;
        let server_name = ServerName::try_from(host.to_string())
            .map_err(|_| anyhow!("Invalid TLS server name {}", host))?;
        let mut tls = tokio::time::timeout(
            Duration::from_secs(10),
            connector.connect(server_name, tcp),
        )
        .await
        .context("MQTT TLS handshake timeout")??;

        // 1. MQTT CONNECT
        let connect_pkt = build_mqtt_connect(
            &hub_cfg.client_id,
            &hub_cfg.username,
            &hub_cfg.password,
            60,
        );
        tls.write_all(&connect_pkt).await?;
        tls.flush().await?;

        // Wait for CONNACK (type 2)
        let (pkt_type, _, payload) =
            tokio::time::timeout(Duration::from_secs(8), read_mqtt_packet(&mut tls))
                .await
                .context("MQTT CONNACK timeout")??;
        if pkt_type != 2 || payload.len() < 2 || payload[1] != 0 {
            return Err(anyhow!(
                "MQTT CONNACK rejected (type={}, rc={:?})",
                pkt_type,
                payload.get(1)
            ));
        }

        // 2. MQTT SUBSCRIBE to subscribe_topic
        let sub_pkt = build_mqtt_subscribe(1, &subscribe_topic, 1);
        tls.write_all(&sub_pkt).await?;
        tls.flush().await?;

        // Wait for SUBACK (type 9)
        loop {
            let (pt, _, _) =
                tokio::time::timeout(Duration::from_secs(8), read_mqtt_packet(&mut tls))
                    .await
                    .context("MQTT SUBACK timeout")??;
            if pt == 9 {
                break;
            }
        }

        // 3. Publish Tuya WebRTC Offer (protocol 302)
        // Always open offer on stream_type=1 (avoids close_reason=93 / close_reason=100 on Video Intercom firmware);
        // HD 720p stream is woken via protocol 312 resolution cmdValue=0 after DTLS connects.
        let _ = resolution;
        let stream_type = 1;
        let offer_msg = build_tuya_envelope(
            "offer",
            302,
            &from_uid,
            device_id,
            &session_id,
            &wrtc_cfg.moto_id,
            json!({
                "mode": "webrtc",
                "sdp": offer_sdp,
                "stream_type": stream_type,
                "auth": wrtc_cfg.auth,
                "datachannel_enable": false,
                "token": wrtc_cfg.ices
            }),
        );
        let pub_pkt = build_mqtt_publish(&publish_topic, offer_msg.as_bytes(), 2);
        tls.write_all(&pub_pkt).await?;
        tls.flush().await?;

        let (cmd_tx, mut cmd_rx) = mpsc::channel::<SessionCmd>(64);
        let candidates_buf = Arc::new(Mutex::new(Vec::<String>::new()));
        let camera_disc_flag = Arc::new(Mutex::new(false));
        let close_reason_slot = Arc::new(Mutex::new(None::<i64>));
        let (answer_tx, answer_rx) = oneshot::channel::<Result<String>>();

        let candidates_bg = candidates_buf.clone();
        let disc_bg = camera_disc_flag.clone();
        let reason_bg = close_reason_slot.clone();
        let guard_bg = self.guard.clone();
        let sess_id_bg = session_id.clone();
        let from_bg = from_uid.clone();
        let dev_bg = device_id.to_string();
        let moto_bg = wrtc_cfg.moto_id.clone();
        let pub_topic_bg = publish_topic.clone();

        tokio::spawn(async move {
            let mut answer_tx = Some(answer_tx);
            let mut pkt_id: u16 = 10;
            let mut ping_interval = tokio::time::interval(Duration::from_secs(20));
            ping_interval.tick().await;

            loop {
                tokio::select! {
                    pkt_res = read_mqtt_packet(&mut tls) => {
                        match pkt_res {
                            Ok((3, flags, payload)) => {
                                if let Some((_topic, msg_bytes, pub_pid)) = parse_mqtt_publish(flags, &payload) {
                                    if let Some(pid) = pub_pid {
                                        let ack = [0x40u8, 0x02, (pid >> 8) as u8, (pid & 0xff) as u8];
                                        let _ = tls.write_all(&ack).await;
                                    }
                                    if let Ok(v) = serde_json::from_slice::<Value>(msg_bytes) {
                                        let sid = v["data"]["header"]["sessionid"].as_str().unwrap_or("");
                                        if sid == sess_id_bg {
                                            let mtype = v["data"]["header"]["type"].as_str().unwrap_or("");
                                            match mtype {
                                                "answer" => {
                                                    if let Some(sdp) = v["data"]["msg"]["sdp"].as_str() {
                                                        if let Some(tx) = answer_tx.take() {
                                                            let _ = tx.send(Ok(sdp.to_string()));
                                                        }
                                                    }
                                                }
                                                "candidate" => {
                                                    if let Some(raw_c) = v["data"]["msg"]["candidate"].as_str() {
                                                        let clean = raw_c
                                                            .trim_start_matches("a=")
                                                            .trim_end_matches("\r\n")
                                                            .trim_end_matches('\n')
                                                            .to_string();
                                                        if !clean.is_empty() {
                                                            candidates_bg.lock().await.push(clean);
                                                        }
                                                    }
                                                }
                                                "disconnect" => {
                                                    let cr = v["data"]["msg"]["close_reason"].as_i64();
                                                    eprintln!(
                                                        "[webrtc] camera sent disconnect for session {} close_reason={:?}",
                                                        sess_id_bg, cr
                                                    );
                                                    *disc_bg.lock().await = true;
                                                    *reason_bg.lock().await = cr;
                                                    guard_bg.lock().await.record_camera_disconnect();
                                                    if let Some(tx) = answer_tx.take() {
                                                        let _ = tx.send(Err(anyhow!("أغلقت الكاميرا الجلسة (code={:?})", cr)));
                                                    }
                                                    break;
                                                }
                                                _ => {}
                                            }
                                        }
                                    }
                                }
                            }
                            Ok((13, _, _)) => {} // PINGRESP
                            Ok((4, _, _)) => {}  // PUBACK
                            Ok(_) => {}
                            Err(_) => {
                                if let Some(tx) = answer_tx.take() {
                                    *disc_bg.lock().await = true;
                                    let _ = tx.send(Err(anyhow!("انقطع اتصال MQTT قبل استلام الرد")));
                                }
                                break;
                            }
                        }
                    }
                    Some(cmd) = cmd_rx.recv() => {
                        pkt_id = pkt_id.wrapping_add(1).max(10);
                        match cmd {
                            SessionCmd::Candidate(raw_cand) => {
                                // Match tuya/webrtc-demo-go & go2rtc: NO trailing \r\n, allow "" for end-of-candidates
                                let clean = raw_cand
                                    .trim_end_matches("\r\n")
                                    .trim_end_matches('\n')
                                    .to_string();
                                let env = build_tuya_envelope(
                                    "candidate", 302, &from_bg, &dev_bg, &sess_id_bg, &moto_bg,
                                    json!({"mode": "webrtc", "candidate": clean})
                                );
                                let p = build_mqtt_publish(&pub_topic_bg, env.as_bytes(), pkt_id);
                                let _ = tls.write_all(&p).await;
                                let _ = tls.flush().await;
                            }
                            SessionCmd::Speaker(on) => {
                                let env = build_tuya_envelope(
                                    "speaker", 312, &from_bg, &dev_bg, &sess_id_bg, &moto_bg,
                                    json!({"mode": "webrtc", "cmdValue": if on { 1 } else { 0 }})
                                );
                                let p = build_mqtt_publish(&pub_topic_bg, env.as_bytes(), pkt_id);
                                let _ = tls.write_all(&p).await;
                                let _ = tls.flush().await;
                            }
                            SessionCmd::Resolution(val) => {
                                let env = build_tuya_envelope(
                                    "resolution", 312, &from_bg, &dev_bg, &sess_id_bg, &moto_bg,
                                    json!({"mode": "webrtc", "cmdValue": val})
                                );
                                let p = build_mqtt_publish(&pub_topic_bg, env.as_bytes(), pkt_id);
                                let _ = tls.write_all(&p).await;
                                let _ = tls.flush().await;
                            }
                            SessionCmd::Disconnect => {
                                let env = build_tuya_envelope(
                                    "disconnect", 302, &from_bg, &dev_bg, &sess_id_bg, &moto_bg,
                                    json!({"mode": "webrtc"})
                                );
                                let p = build_mqtt_publish(&pub_topic_bg, env.as_bytes(), pkt_id);
                                let _ = tls.write_all(&p).await;
                                let _ = tls.write_all(&[0xE0u8, 0x00]).await;
                                let _ = tls.flush().await;
                                *disc_bg.lock().await = true;
                                break;
                            }
                            SessionCmd::SilentClose => {
                                // Close only our MQTT signaling socket without sending Tuya `disconnect`
                                // so other concurrent clients keep receiving camera H.264 video uninterrupted.
                                let _ = tls.write_all(&[0xE0u8, 0x00]).await;
                                let _ = tls.flush().await;
                                *disc_bg.lock().await = true;
                                break;
                            }
                        }
                    }
                    _ = ping_interval.tick() => {
                        if tls.write_all(&[0xC0u8, 0x00]).await.is_err() {
                            break;
                        }
                        let _ = tls.flush().await;
                    }
                }
            }
        });

        let answer_sdp = tokio::time::timeout(Duration::from_secs(10), answer_rx)
            .await
            .context("تأخر رد الكاميرا على WebRTC — تأكد من إغلاق البث في تطبيق Tuya الرسمي")??
            ?;

        // Compact SDP summary log for protocol verification
        let summary_lines: Vec<&str> = answer_sdp
            .lines()
            .filter(|l| {
                l.starts_with("m=")
                    || l.starts_with("a=group:")
                    || l.starts_with("a=mid:")
                    || l.starts_with("a=setup:")
                    || l.starts_with("a=ice-")
                    || l.starts_with("a=send")
                    || l.starts_with("a=recv")
            })
            .collect();
        println!(
            "[webrtc] session {} (client={}) answered in {}ms (res={}) sdp_summary={:?}",
            session_id,
            client_id,
            t_start.elapsed().as_millis(),
            resolution,
            summary_lines
        );

        // Give camera 250ms to emit initial ICE candidates along with answer
        tokio::time::sleep(Duration::from_millis(250)).await;
        let initial_candidates = {
            let mut lock = candidates_buf.lock().await;
            std::mem::take(&mut *lock)
        };
        println!(
            "[webrtc] session {} (client={}) initial camera candidates={}",
            session_id,
            client_id,
            initial_candidates.len()
        );

        self.sessions.lock().await.insert(
            session_id.clone(),
            ActiveSession {
                client_id: client_id.to_string(),
                cmd_tx,
                candidates_rx: candidates_buf,
                camera_disconnected: camera_disc_flag,
                close_reason: close_reason_slot,
            },
        );

        Ok(WebRtcSessionStartResponse {
            session_id,
            answer_sdp,
            candidates: initial_candidates,
        })
    }

    pub async fn send_candidate(&self, session_id: &str, candidate: String) -> Result<()> {
        let tx = {
            let guard = self.sessions.lock().await;
            guard.get(session_id).map(|s| s.cmd_tx.clone())
        };
        if let Some(tx) = tx {
            let _ = tx.send(SessionCmd::Candidate(candidate)).await;
        }
        Ok(())
    }

    pub async fn send_candidates_batch(&self, session_id: &str, candidates: Vec<String>) -> Result<()> {
        let tx = {
            let guard = self.sessions.lock().await;
            guard.get(session_id).map(|s| s.cmd_tx.clone())
        };
        if let Some(tx) = tx {
            for cand in candidates {
                let _ = tx.send(SessionCmd::Candidate(cand)).await;
            }
        }
        Ok(())
    }

    pub async fn poll_candidates(&self, session_id: &str) -> (Vec<String>, bool, Option<i64>) {
        let found = {
            let guard = self.sessions.lock().await;
            guard.get(session_id).map(|s| {
                (
                    s.candidates_rx.clone(),
                    s.camera_disconnected.clone(),
                    s.close_reason.clone(),
                )
            })
        };
        if let Some((buf, disc, cr)) = found {
            let cands = std::mem::take(&mut *buf.lock().await);
            let is_disc = *disc.lock().await;
            let reason = *cr.lock().await;
            (cands, is_disc, reason)
        } else {
            (vec![], false, None)
        }
    }

    pub async fn set_speaker(&self, session_id: &str, on: bool) -> Result<()> {
        let tx = {
            let guard = self.sessions.lock().await;
            guard.get(session_id).map(|s| s.cmd_tx.clone())
        };
        if let Some(tx) = tx {
            let _ = tx.send(SessionCmd::Speaker(on)).await;
        }
        Ok(())
    }

    pub async fn set_resolution(&self, session_id: &str, hd: bool) -> Result<()> {
        let tx = {
            let guard = self.sessions.lock().await;
            guard.get(session_id).map(|s| s.cmd_tx.clone())
        };
        if let Some(tx) = tx {
            let _ = tx.send(SessionCmd::Resolution(if hd { 0 } else { 1 })).await;
        }
        Ok(())
    }

    pub async fn stop_session_with_mode(&self, session_id: &str, force_disconnect: bool) {
        self.prune_dead_sessions().await;
        let (removed, others_remain) = {
            let mut guard = self.sessions.lock().await;
            let rem = guard.remove(session_id);
            let others = !guard.is_empty();
            (rem, others)
        };
        if let Some(sess) = removed {
            if others_remain && !force_disconnect {
                println!(
                    "[webrtc] silent-closing session {} (client={}) because another client is still streaming",
                    session_id, sess.client_id
                );
                let _ = sess.cmd_tx.send(SessionCmd::SilentClose).await;
            } else {
                println!(
                    "[webrtc] cleanly disconnecting session {} (client={}, force={})",
                    session_id, sess.client_id, force_disconnect
                );
                let _ = sess.cmd_tx.send(SessionCmd::Disconnect).await;
            }
        }
    }

    pub async fn stop_client_sessions(&self, client_id: &str) -> bool {
        self.stop_client_sessions_with_mode(client_id, false).await
    }

    pub async fn stop_client_sessions_with_mode(&self, client_id: &str, force_disconnect: bool) -> bool {
        self.prune_dead_sessions().await;
        let (to_stop, others_remain): (Vec<(String, ActiveSession)>, bool) = {
            let mut guard = self.sessions.lock().await;
            let keys: Vec<String> = guard
                .iter()
                .filter(|(_, s)| s.client_id == client_id)
                .map(|(k, _)| k.clone())
                .collect();
            let removed = keys
                .into_iter()
                .filter_map(|k| guard.remove(&k).map(|s| (k, s)))
                .collect();
            let others = !guard.is_empty();
            (removed, others)
        };
        let had = !to_stop.is_empty();
        for (sid, s) in to_stop {
            if others_remain && !force_disconnect {
                println!(
                    "[webrtc] silent-closing client={} session {} (other client still active)",
                    client_id, sid
                );
                let _ = s.cmd_tx.send(SessionCmd::SilentClose).await;
            } else {
                println!(
                    "[webrtc] cleanly disconnecting client={} session {} (force={})",
                    client_id, sid, force_disconnect
                );
                let _ = s.cmd_tx.send(SessionCmd::Disconnect).await;
            }
        }
        had
    }

    async fn prune_dead_sessions(&self) {
        let mut dead_keys = Vec::new();
        {
            let guard = self.sessions.lock().await;
            for (k, s) in guard.iter() {
                if *s.camera_disconnected.lock().await || s.cmd_tx.is_closed() {
                    dead_keys.push(k.clone());
                }
            }
        }
        if !dead_keys.is_empty() {
            let mut guard = self.sessions.lock().await;
            for k in dead_keys {
                guard.remove(&k);
            }
        }
    }

    pub async fn stop_all(&self) -> bool {
        let old: Vec<ActiveSession> = {
            let mut guard = self.sessions.lock().await;
            guard.drain().map(|(_, v)| v).collect()
        };
        let had = !old.is_empty();
        for s in old {
            let _ = s.cmd_tx.send(SessionCmd::Disconnect).await;
        }
        had
    }

    pub async fn reset_guard(&self) {
        let mut g = self.guard.lock().await;
        g.last_start_by_client.clear();
        g.recent_starts.clear();
        g.recent_camera_disconnects.clear();
        g.cooldown_until = None;
    }

    pub async fn stop_all_and_reset_guard(&self) -> bool {
        let had = self.stop_all().await;
        self.reset_guard().await;
        if had {
            tokio::time::sleep(Duration::from_millis(350)).await;
        }
        had
    }
}

fn rand_alnum(len: usize) -> String {
    const CHARS: &[u8] = b"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    let mut rng = rand::rng();
    (0..len)
        .map(|_| CHARS[rng.random_range(0..CHARS.len())] as char)
        .collect()
}

fn build_tuya_envelope(
    msg_type: &str,
    protocol: i32,
    from: &str,
    to: &str,
    session_id: &str,
    moto_id: &str,
    msg: Value,
) -> String {
    let t = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs();
    json!({
        "protocol": protocol,
        "pv": "2.2",
        "t": t,
        "data": {
            "header": {
                "type": msg_type,
                "from": from,
                "to": to,
                "sub_dev_id": "",
                "sessionid": session_id,
                "moto_id": moto_id,
                "tid": ""
            },
            "msg": msg
        }
    })
    .to_string()
}

// --- Minimal Pure-Rust MQTT 3.1.1 Packet Codec ---

fn encode_var_len(mut len: usize, out: &mut Vec<u8>) {
    loop {
        let mut byte = (len % 128) as u8;
        len /= 128;
        if len > 0 {
            byte |= 0x80;
        }
        out.push(byte);
        if len == 0 {
            break;
        }
    }
}

fn push_mqtt_str(buf: &mut Vec<u8>, s: &str) {
    let b = s.as_bytes();
    buf.push((b.len() >> 8) as u8);
    buf.push((b.len() & 0xff) as u8);
    buf.extend_from_slice(b);
}

fn build_mqtt_connect(client_id: &str, username: &str, password: &str, keep_alive: u16) -> Vec<u8> {
    let mut body = Vec::new();
    push_mqtt_str(&mut body, "MQTT");
    body.push(4); // MQTT 3.1.1
    body.push(0xC2); // Clean Session + Username + Password
    body.push((keep_alive >> 8) as u8);
    body.push((keep_alive & 0xff) as u8);
    push_mqtt_str(&mut body, client_id);
    push_mqtt_str(&mut body, username);
    push_mqtt_str(&mut body, password);

    let mut pkt = vec![0x10u8];
    encode_var_len(body.len(), &mut pkt);
    pkt.extend_from_slice(&body);
    pkt
}

fn build_mqtt_subscribe(packet_id: u16, topic: &str, qos: u8) -> Vec<u8> {
    let mut body = Vec::new();
    body.push((packet_id >> 8) as u8);
    body.push((packet_id & 0xff) as u8);
    push_mqtt_str(&mut body, topic);
    body.push(qos);

    let mut pkt = vec![0x82u8];
    encode_var_len(body.len(), &mut pkt);
    pkt.extend_from_slice(&body);
    pkt
}

fn build_mqtt_publish(topic: &str, payload: &[u8], packet_id: u16) -> Vec<u8> {
    let mut body = Vec::new();
    push_mqtt_str(&mut body, topic);
    body.push((packet_id >> 8) as u8);
    body.push((packet_id & 0xff) as u8);
    body.extend_from_slice(payload);

    let mut pkt = vec![0x32u8]; // PUBLISH QoS 1
    encode_var_len(body.len(), &mut pkt);
    pkt.extend_from_slice(&body);
    pkt
}

async fn read_mqtt_packet<R: AsyncReadExt + Unpin>(r: &mut R) -> Result<(u8, u8, Vec<u8>)> {
    let first = r.read_u8().await?;
    let pkt_type = first >> 4;
    let flags = first & 0x0f;

    let mut mult: usize = 1;
    let mut rem_len: usize = 0;
    loop {
        let b = r.read_u8().await?;
        rem_len += ((b & 0x7f) as usize) * mult;
        if (b & 0x80) == 0 {
            break;
        }
        mult *= 128;
        if mult > 128 * 128 * 128 {
            return Err(anyhow!("Malformed MQTT remaining length"));
        }
    }

    let mut payload = vec![0u8; rem_len];
    if rem_len > 0 {
        r.read_exact(&mut payload).await?;
    }
    Ok((pkt_type, flags, payload))
}

fn parse_mqtt_publish(flags: u8, payload: &[u8]) -> Option<(String, &[u8], Option<u16>)> {
    if payload.len() < 2 {
        return None;
    }
    let tlen = ((payload[0] as usize) << 8) | (payload[1] as usize);
    if payload.len() < 2 + tlen {
        return None;
    }
    let topic = String::from_utf8_lossy(&payload[2..2 + tlen]).to_string();
    let mut idx = 2 + tlen;
    let qos = (flags >> 1) & 0x03;
    let pid = if qos > 0 {
        if payload.len() < idx + 2 {
            return None;
        }
        let p = ((payload[idx] as u16) << 8) | (payload[idx + 1] as u16);
        idx += 2;
        Some(p)
    } else {
        None
    };
    Some((topic, &payload[idx..], pid))
}
