use crate::config::AppSettings;
use crate::dpapi;
use crate::state::{
    save_current_frame_snapshot, AppState, FaceProfile, LiveDetectionOverlay, SecurityEvent,
};
use crate::video_crypto;
use base64::Engine;
use chrono::Local;
use ring::aead::{Aad, LessSafeKey, Nonce, UnboundKey, AES_256_GCM};
use ring::rand::{SecureRandom, SystemRandom};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::fs;
use std::net::{Ipv4Addr, SocketAddr};
use std::sync::Arc;
use std::time::Duration;
use subtle::ConstantTimeEq;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncSeekExt, AsyncWrite, AsyncWriteExt};
use tokio::net::TcpListener;
use uuid::Uuid;

const INDEX_HTML: &str = include_str!("../ui/index.html");
const PLAYER_HTML: &str = include_str!("../ui/player.html");
const LAN_SYNC_MAX_SKEW_MS: i64 = 300_000;

fn generate_csp_nonce() -> String {
    let mut raw = [0u8; 16];
    let _ = SystemRandom::new().fill(&mut raw);
    hex::encode(raw)
}

fn build_html_security_headers(nonce: &str) -> String {
    format!(
        "X-Frame-Options: DENY\r\n\
         X-Content-Type-Options: nosniff\r\n\
         Referrer-Policy: no-referrer\r\n\
         Content-Security-Policy: default-src 'self'; img-src 'self' data: blob:; media-src 'self' blob:; style-src 'self' 'unsafe-inline'; script-src 'nonce-{}'; connect-src 'self'; frame-ancestors 'none'\r\n",
        nonce
    )
}

fn session_cookie_header(token: &str, is_tls: bool) -> String {
    if is_tls {
        format!(
            "Set-Cookie: sdc_session={}; HttpOnly; SameSite=Strict; Secure; Path=/\r\n",
            token
        )
    } else {
        format!(
            "Set-Cookie: sdc_session={}; HttpOnly; SameSite=Strict; Path=/\r\n",
            token
        )
    }
}

struct HttpResp<S> {
    stream: S,
    cors_headers: String,
}

impl<S: AsyncWrite + Unpin> HttpResp<S> {
    async fn bytes_ext(
        &mut self,
        status: u16,
        reason: &str,
        content_type: &str,
        body: &[u8],
        extra_headers: &str,
    ) -> anyhow::Result<()> {
        let combined = if self.cors_headers.is_empty() {
            extra_headers.to_string()
        } else {
            format!("{}{}", self.cors_headers, extra_headers)
        };
        send_bytes_ext(&mut self.stream, status, reason, content_type, body, &combined).await
    }

    async fn bytes(
        &mut self,
        status: u16,
        reason: &str,
        content_type: &str,
        body: &[u8],
    ) -> anyhow::Result<()> {
        self.bytes_ext(status, reason, content_type, body, "").await
    }

    async fn json(&mut self, status: u16, val: Value) -> anyhow::Result<()> {
        let reason = match status {
            200 => "OK",
            400 => "Bad Request",
            401 => "Unauthorized",
            403 => "Forbidden",
            404 => "Not Found",
            426 => "Upgrade Required",
            429 => "Too Many Requests",
            500 => "Internal Server Error",
            502 => "Bad Gateway",
            503 => "Service Unavailable",
            _ => "Error",
        };
        let bytes = serde_json::to_vec(&val).unwrap_or_else(|_| b"{}".to_vec());
        self.bytes(status, reason, "application/json; charset=utf-8", &bytes)
            .await
    }
}

struct HttpRequest {
    method: String,
    path: String,
    query: String,
    headers: HashMap<String, String>,
    body: Vec<u8>,
}

pub async fn run_http_server(state: Arc<AppState>) -> anyhow::Result<()> {
    let addr = SocketAddr::from(([0, 0, 0, 0], state.env.server_port));
    let listener = TcpListener::bind(addr).await?;
    println!(
        "[server] SmartDoorCam API listening on http://127.0.0.1:{} & https://{}:{} (TLS 1.3)",
        state.env.server_port, state.lan_ip, state.env.server_port
    );

    loop {
        let (stream, peer) = listener.accept().await?;
        let state_c = state.clone();
        tokio::spawn(async move {
            let mut peek = [0u8; 1];
            match tokio::time::timeout(std::time::Duration::from_secs(5), stream.peek(&mut peek)).await {
                Ok(Ok(1)) if peek[0] == 0x16 => {
                    // TLS ClientHello detected -> upgrade transparently to TLS 1.2/1.3!
                    if let Ok(tls_stream) = state_c.tls.acceptor.accept(stream).await {
                        let _ = handle_connection(tls_stream, state_c, peer, true).await;
                    }
                }
                Ok(Ok(1)) if peer.ip().is_loopback() => {
                    // Local desktop WebView2 / loopback only
                    let _ = handle_connection(stream, state_c, peer, false).await;
                }
                Ok(Ok(1)) => {
                    // Reject plaintext HTTP from non-loopback LAN peers (protects Bearer tokens & cookies!)
                    let mut s = stream;
                    let body = br#"{"ok":false,"error":"TLS required over LAN - use https://"}"#;
                    let _ = send_bytes_ext(
                        &mut s,
                        426,
                        "Upgrade Required",
                        "application/json; charset=utf-8",
                        body,
                        "Upgrade: TLS/1.2\r\n",
                    )
                    .await;
                }
                _ => {}
            }
        });
    }
}

async fn read_http_request<S: AsyncRead + Unpin>(stream: &mut S) -> anyhow::Result<Option<HttpRequest>> {
    let mut buf = Vec::with_capacity(4096);
    let mut tmp = [0u8; 4096];
    let header_end;

    loop {
        let n = stream.read(&mut tmp).await?;
        if n == 0 {
            return Ok(None);
        }
        buf.extend_from_slice(&tmp[..n]);
        if let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
            header_end = pos + 4;
            break;
        }
        if buf.len() > 65536 {
            return Err(anyhow::anyhow!("HTTP headers too large"));
        }
    }

    let mut parsed_headers = [httparse::EMPTY_HEADER; 64];
    let mut req = httparse::Request::new(&mut parsed_headers);
    let status = req.parse(&buf[..header_end])?;
    if status.is_partial() {
        return Err(anyhow::anyhow!("Incomplete HTTP headers"));
    }

    let method = req.method.unwrap_or("GET").to_uppercase();
    let raw_target = req.path.unwrap_or("/");
    let (path, query) = match raw_target.split_once('?') {
        Some((p, q)) => (p.to_string(), q.to_string()),
        None => (raw_target.to_string(), String::new()),
    };

    let mut headers = HashMap::new();
    for h in req.headers.iter() {
        headers.insert(
            h.name.to_ascii_lowercase(),
            String::from_utf8_lossy(h.value).trim().to_string(),
        );
    }

    let content_length: usize = headers
        .get("content-length")
        .and_then(|v| v.parse().ok())
        .unwrap_or(0);

    // Cap body at 45MB (plenty for base64 face upload / JPEG frame / manual video upload)
    if content_length > 45 * 1024 * 1024 {
        return Err(anyhow::anyhow!("Body too large"));
    }

    let mut body = buf[header_end..].to_vec();
    while body.len() < content_length {
        let need = (content_length - body.len()).min(16384);
        let mut chunk = vec![0u8; need];
        let n = stream.read(&mut chunk).await?;
        if n == 0 {
            break;
        }
        body.extend_from_slice(&chunk[..n]);
    }
    body.truncate(content_length);

    Ok(Some(HttpRequest {
        method,
        path,
        query,
        headers,
        body,
    }))
}

async fn send_bytes_ext<S: AsyncWrite + Unpin>(
    stream: &mut S,
    status: u16,
    reason: &str,
    content_type: &str,
    body: &[u8],
    extra_headers: &str,
) -> anyhow::Result<()> {
    let head = format!(
        "HTTP/1.1 {} {}\r\nContent-Type: {}\r\nContent-Length: {}\r\nX-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\nCache-Control: no-store\r\n{}Connection: close\r\n\r\n",
        status,
        reason,
        content_type,
        body.len(),
        extra_headers
    );
    stream.write_all(head.as_bytes()).await?;
    stream.write_all(body).await?;
    stream.flush().await?;
    Ok(())
}

fn ct_eq(a: &str, b: &str) -> bool {
    let ab = a.as_bytes();
    let bb = b.as_bytes();
    if ab.len() != bb.len() {
        return false;
    }
    ab.ct_eq(bb).into()
}

fn extract_cookie<'a>(cookie_header: Option<&'a str>, name: &str) -> &'a str {
    let Some(raw) = cookie_header else {
        return "";
    };
    for part in raw.split(';') {
        if let Some((k, v)) = part.split_once('=') {
            if k.trim() == name {
                return v.trim();
            }
        }
    }
    ""
}

fn is_private_or_loopback_ipv4(ip: Ipv4Addr) -> bool {
    ip.is_loopback() || ip.is_private() || ip.is_link_local()
}

fn split_host_and_port(authority: &str) -> Option<(&str, Option<u16>)> {
    let trimmed = authority.trim();
    if trimmed.is_empty()
        || trimmed.contains('/')
        || trimmed.contains('@')
        || trimmed.contains('?')
        || trimmed.contains('#')
    {
        return None;
    }
    if let Some(rest) = trimmed.strip_prefix('[') {
        let (ipv6, after) = rest.split_once(']')?;
        if after.is_empty() {
            return Some((ipv6, None));
        }
        let port_s = after.strip_prefix(':')?;
        let port = port_s.parse::<u16>().ok()?;
        return Some((ipv6, Some(port)));
    }
    match trimmed.rsplit_once(':') {
        Some((h, p_s)) => Some((h, Some(p_s.parse::<u16>().ok()?))),
        None => Some((trimmed, None)),
    }
}

fn is_configured_extra_host(host_part: &str) -> bool {
    if let Ok(extra) = std::env::var("SDC_ALLOWED_HOSTS") {
        for allowed in extra
            .split(',')
            .map(|s| s.trim().to_ascii_lowercase())
            .filter(|s| !s.is_empty())
        {
            if host_part == allowed {
                return true;
            }
        }
    }
    false
}

fn is_loopback_host_header(host_header: Option<&str>) -> bool {
    let Some(raw) = host_header else {
        return true;
    };
    let h = raw.trim().to_ascii_lowercase();
    if h.is_empty() {
        return true;
    }
    let Some((host_part, _)) = split_host_and_port(&h) else {
        return false;
    };
    host_part == "127.0.0.1" || host_part == "localhost" || host_part == "::1"
}

fn is_trusted_local_desktop_bootstrap(
    req: &HttpRequest,
    peer: SocketAddr,
    relay_only: bool,
) -> bool {
    if relay_only || !peer.ip().is_loopback() {
        return false;
    }
    // Never treat reverse-proxied internet traffic arriving via 127.0.0.1 as a trusted local desktop WebView!
    for hdr in [
        "x-forwarded-for",
        "x-real-ip",
        "forwarded",
        "cf-connecting-ip",
        "x-forwarded-host",
        "x-forwarded-proto",
    ] {
        if req.headers.contains_key(hdr) {
            return false;
        }
    }
    is_loopback_host_header(req.headers.get("host").map(|s| s.as_str()))
}

fn is_allowed_host(host_header: Option<&str>, lan_ip: &str, port: u16) -> bool {
    let Some(raw) = host_header else {
        return true;
    };
    let h = raw.trim().to_ascii_lowercase();
    if h.is_empty() {
        return true;
    }
    let Some((host_part, opt_port)) = split_host_and_port(&h) else {
        return false;
    };
    // Reverse-proxy / VPS deployments (e.g. Nginx/Caddy forwarding Host: relay.yourdomain.com -> 127.0.0.1:8787)
    // omit the internal port or pass 443/80; check explicit SDC_ALLOWED_HOSTS before the local port gate.
    if is_configured_extra_host(host_part) {
        return match opt_port {
            None => true,
            Some(p) => p == port || p == 443 || p == 80,
        };
    }
    let port_ok = match opt_port {
        Some(p) => p == port,
        None => port == 80 || port == 443,
    };
    if !port_ok {
        return false;
    }
    if host_part == "127.0.0.1"
        || host_part == "localhost"
        || host_part == "::1"
        || host_part == lan_ip.to_ascii_lowercase()
    {
        return true;
    }
    host_part
        .parse::<Ipv4Addr>()
        .map(is_private_or_loopback_ipv4)
        .unwrap_or(false)
}

fn resolve_allowed_origin(origin_header: Option<&str>, lan_ip: &str, port: u16) -> Result<Option<String>, ()> {
    let Some(raw) = origin_header else {
        return Ok(None);
    };
    let o = raw.trim();
    if o.is_empty() {
        return Ok(None);
    }
    let lower = o.to_ascii_lowercase();
    let (is_https, authority) = if let Some(rest) = lower.strip_prefix("https://") {
        (true, rest)
    } else if let Some(rest) = lower.strip_prefix("http://") {
        (false, rest)
    } else {
        return Err(());
    };
    let Some((host_part, opt_port)) = split_host_and_port(authority) else {
        return Err(());
    };
    if is_https && is_configured_extra_host(host_part) {
        let proxy_port_ok = match opt_port {
            None => true,
            Some(p) => p == port || p == 443,
        };
        if proxy_port_ok {
            return Ok(Some(o.to_string()));
        }
        return Err(());
    }
    let port_ok = match opt_port {
        Some(p) => p == port,
        None => (is_https && port == 443) || (!is_https && port == 80),
    };
    if !port_ok {
        return Err(());
    }
    let is_loopback = host_part == "127.0.0.1" || host_part == "localhost" || host_part == "::1";
    if is_loopback {
        return Ok(Some(o.to_string()));
    }
    // Over LAN (non-loopback), ONLY https:// origins on private RFC-1918 / lan_ip addresses are permitted
    if is_https {
        if host_part == lan_ip.to_ascii_lowercase()
            || host_part
                .parse::<Ipv4Addr>()
                .map(is_private_or_loopback_ipv4)
                .unwrap_or(false)
        {
            return Ok(Some(o.to_string()));
        }
    }
    Err(())
}

fn is_cross_site_fetch(req: &HttpRequest) -> bool {
    req.headers
        .get("sec-fetch-site")
        .map(|v| v.eq_ignore_ascii_case("cross-site"))
        .unwrap_or(false)
}

fn has_valid_bearer(req: &HttpRequest, expected: &str) -> bool {
    if expected.is_empty() {
        return false;
    }
    let Some(auth) = req.headers.get("authorization") else {
        return false;
    };
    let trimmed = auth.trim();
    if let Some(tok) = trimmed.strip_prefix("Bearer ").or_else(|| trimmed.strip_prefix("bearer ")) {
        return ct_eq(tok.trim(), expected);
    }
    false
}

fn has_valid_session_cookie(req: &HttpRequest, expected: &str) -> bool {
    if expected.is_empty() {
        return false;
    }
    let tok = extract_cookie(req.headers.get("cookie").map(|s| s.as_str()), "sdc_session");
    !tok.is_empty() && ct_eq(tok, expected)
}

/// Strict authentication for ALL `/api/*` and `/media/*` requests (ZERO loopback bypass, ZERO `?token=` in URLs!).
/// - State-changing methods (POST/PUT/DELETE) REQUIRE `Authorization: Bearer <token>`.
/// - Read methods (GET/HEAD) accept `Authorization: Bearer <token>` OR `HttpOnly; SameSite=Strict` `sdc_session` cookie.
fn is_authorized(req: &HttpRequest, expected: &str) -> bool {
    if expected.is_empty() {
        return false;
    }
    if has_valid_bearer(req, expected) {
        return true;
    }
    let is_safe_read = req.method == "GET" || req.method == "HEAD";
    if is_safe_read && !is_cross_site_fetch(req) && has_valid_session_cookie(req, expected) {
        return true;
    }
    false
}

fn derive_lan_sync_key(api_token: &str) -> [u8; 32] {
    let mut hasher = Sha256::new();
    hasher.update(b"SmartDoorCam-LAN-FaceSync-v1:");
    hasher.update(api_token.trim().as_bytes());
    let out = hasher.finalize();
    let mut key = [0u8; 32];
    key.copy_from_slice(&out);
    key
}

fn encrypt_lan_sync_envelope(api_token: &str, plain_utf8: &[u8], now_ms: i64) -> anyhow::Result<Value> {
    let key_bytes = derive_lan_sync_key(api_token);
    let unbound = UnboundKey::new(&AES_256_GCM, &key_bytes)
        .map_err(|_| anyhow::anyhow!("Failed to initialize AES-256-GCM key"))?;
    let key = LessSafeKey::new(unbound);
    let mut iv = [0u8; 12];
    SystemRandom::new()
        .fill(&mut iv)
        .map_err(|_| anyhow::anyhow!("CSPRNG failed"))?;
    let nonce = Nonce::assume_unique_for_key(iv);
    let aad_str = format!("sdc-faces-sync-v1:{}", now_ms);
    let mut in_out = plain_utf8.to_vec();
    key.seal_in_place_append_tag(nonce, Aad::from(aad_str.as_bytes()), &mut in_out)
        .map_err(|_| anyhow::anyhow!("AES-256-GCM encryption failed"))?;
    Ok(json!({
        "ok": true,
        "enc_v": 1,
        "ts": now_ms,
        "iv": base64::engine::general_purpose::STANDARD.encode(iv),
        "ct": base64::engine::general_purpose::STANDARD.encode(in_out),
    }))
}

fn decrypt_lan_sync_envelope(api_token: &str, envelope: &Value, now_ms: i64) -> anyhow::Result<Vec<u8>> {
    if envelope["enc_v"].as_i64() != Some(1) {
        return Err(anyhow::anyhow!("Encrypted face sync envelope (enc_v=1) required"));
    }
    let ts = envelope["ts"]
        .as_i64()
        .ok_or_else(|| anyhow::anyhow!("Missing timestamp"))?;
    if (now_ms - ts).abs() > LAN_SYNC_MAX_SKEW_MS {
        return Err(anyhow::anyhow!("Sync envelope expired (replay protection)"));
    }
    let iv_b64 = envelope["iv"]
        .as_str()
        .ok_or_else(|| anyhow::anyhow!("Missing IV"))?;
    let ct_b64 = envelope["ct"]
        .as_str()
        .ok_or_else(|| anyhow::anyhow!("Missing ciphertext"))?;
    let iv_vec = base64::engine::general_purpose::STANDARD
        .decode(iv_b64)
        .map_err(|_| anyhow::anyhow!("Invalid IV encoding"))?;
    if iv_vec.len() != 12 {
        return Err(anyhow::anyhow!("Invalid IV length"));
    }
    let mut iv = [0u8; 12];
    iv.copy_from_slice(&iv_vec);
    let mut ct = base64::engine::general_purpose::STANDARD
        .decode(ct_b64)
        .map_err(|_| anyhow::anyhow!("Invalid ciphertext encoding"))?;
    let key_bytes = derive_lan_sync_key(api_token);
    let unbound = UnboundKey::new(&AES_256_GCM, &key_bytes)
        .map_err(|_| anyhow::anyhow!("Failed to initialize AES-256-GCM key"))?;
    let key = LessSafeKey::new(unbound);
    let nonce = Nonce::assume_unique_for_key(iv);
    let aad_str = format!("sdc-faces-sync-v1:{}", ts);
    let plain = key
        .open_in_place(nonce, Aad::from(aad_str.as_bytes()), &mut ct)
        .map_err(|_| anyhow::anyhow!("AES-256-GCM authentication failed"))?;
    Ok(plain.to_vec())
}

fn query_param<'a>(query: &'a str, key: &str) -> &'a str {
    query
        .split('&')
        .find_map(|p| p.split_once('=').and_then(|(k, v)| (k == key).then_some(v)))
        .unwrap_or("")
}

async fn handle_connection<S: AsyncRead + AsyncWrite + Unpin>(
    mut stream: S,
    state: Arc<AppState>,
    peer: SocketAddr,
    is_tls: bool,
) -> anyhow::Result<()> {
    let Some(req) = read_http_request(&mut stream).await? else {
        return Ok(());
    };
    let mut resp = HttpResp {
        stream,
        cors_headers: String::new(),
    };

    // 1) DNS-Rebinding Guard: reject unrecognized Host headers (supports all RFC-1918 NICs!)
    if !is_allowed_host(
        req.headers.get("host").map(|s| s.as_str()),
        &state.lan_ip,
        state.env.server_port,
    ) {
        return resp
            .json(403, json!({ "ok": false, "error": "Forbidden host" }))
            .await;
    }

    // 2) Strict CSRF / CORS Origin Guard: NEVER allow cross-origin browser requests!
    let allowed_origin = match resolve_allowed_origin(
        req.headers.get("origin").map(|s| s.as_str()),
        &state.lan_ip,
        state.env.server_port,
    ) {
        Ok(v) => v,
        Err(()) => {
            return resp
                .json(
                    403,
                    json!({ "ok": false, "error": "Cross-origin request forbidden" }),
                )
                .await;
        }
    };
    if let Some(ref o) = allowed_origin {
        resp.cors_headers = format!(
            "Access-Control-Allow-Origin: {}\r\nVary: Origin\r\nAccess-Control-Allow-Credentials: true\r\n",
            o
        );
    }
    if is_cross_site_fetch(&req) {
        return resp
            .json(
                403,
                json!({ "ok": false, "error": "Cross-site request forbidden" }),
            )
            .await;
    }

    if req.method == "OPTIONS" {
        let extra = if allowed_origin.is_some() {
            "Access-Control-Allow-Methods: GET, POST, PUT, DELETE, OPTIONS\r\nAccess-Control-Allow-Headers: Content-Type, Authorization\r\n"
        } else {
            ""
        };
        return resp
            .bytes_ext(204, "No Content", "text/plain", b"", extra)
            .await;
    }

    if req.method == "GET" && (req.path == "/" || req.path == "/index.html") {
        if state.relay_only {
            return resp
                .json(404, json!({ "ok": false, "error": "وضع وسيط الإشعارات لا يشغّل واجهة الويب" }))
                .await;
        }
        let nonce = generate_csp_nonce();
        let sec_hdrs = build_html_security_headers(&nonce);
        let is_doc = req
            .headers
            .get("sec-fetch-dest")
            .map(|d| d.eq_ignore_ascii_case("document") || d.eq_ignore_ascii_case("empty"))
            .unwrap_or(true);
        let html_base = INDEX_HTML.replace("{{CSP_NONCE}}", &nonce);
        if is_trusted_local_desktop_bootstrap(&req, peer, state.relay_only) && is_doc {
            let tok_js = serde_json::to_string(&state.env.server_api_token)
                .unwrap_or_else(|_| "\"\"".to_string())
                .replace('<', "\\u003c");
            let boot_script = format!(
                "<script nonce=\"{}\">window.__SDC_BOOT_TOKEN__={};</script>",
                nonce, tok_js
            );
            let html = html_base.replace("<!--SDC_BOOT-->", &boot_script);
            let extra = format!(
                "{}{}",
                sec_hdrs,
                session_cookie_header(&state.env.server_api_token, is_tls)
            );
            return resp
                .bytes_ext(200, "OK", "text/html; charset=utf-8", html.as_bytes(), &extra)
                .await;
        }
        let html = html_base.replace("<!--SDC_BOOT-->", "");
        return resp
            .bytes_ext(
                200,
                "OK",
                "text/html; charset=utf-8",
                html.as_bytes(),
                &sec_hdrs,
            )
            .await;
    }

    if req.method == "GET" && req.path == "/player" {
        if state.relay_only {
            return resp
                .json(404, json!({ "ok": false, "error": "وضع وسيط الإشعارات لا يشغّل واجهة الويب" }))
                .await;
        }
        let nonce = generate_csp_nonce();
        let sec_hdrs = build_html_security_headers(&nonce);
        let is_doc = req
            .headers
            .get("sec-fetch-dest")
            .map(|d| d.eq_ignore_ascii_case("document") || d.eq_ignore_ascii_case("empty"))
            .unwrap_or(true);
        let html_base = PLAYER_HTML.replace("{{CSP_NONCE}}", &nonce);
        if is_trusted_local_desktop_bootstrap(&req, peer, state.relay_only) && is_doc {
            let tok_js = serde_json::to_string(&state.env.server_api_token)
                .unwrap_or_else(|_| "\"\"".to_string())
                .replace('<', "\\u003c");
            let boot_script = format!(
                "<script nonce=\"{}\">window.__SDC_BOOT_TOKEN__={};</script>",
                nonce, tok_js
            );
            let html = html_base.replace("<!--SDC_BOOT-->", &boot_script);
            let extra = format!(
                "{}{}",
                sec_hdrs,
                session_cookie_header(&state.env.server_api_token, is_tls)
            );
            return resp
                .bytes_ext(200, "OK", "text/html; charset=utf-8", html.as_bytes(), &extra)
                .await;
        }
        let html = html_base.replace("<!--SDC_BOOT-->", "");
        return resp
            .bytes_ext(
                200,
                "OK",
                "text/html; charset=utf-8",
                html.as_bytes(),
                &sec_hdrs,
            )
            .await;
    }

    if req.method == "GET" && req.path == "/api/ping" {
        return resp
            .json(
                200,
                json!({
                    "ok": true,
                    "app": "SmartDoorCam",
                    "lan_ip": state.lan_ip,
                    "port": state.env.server_port,
                    "https_available": true,
                    "tls_sha256": state.tls.cert_sha256_hex
                }),
            )
            .await;
    }

    // 3) Auth Brute-Force Rate Limit check (>15 failed auth attempts per IP / 60s -> 429)
    if req.path.starts_with("/api/") || req.path.starts_with("/media/") {
        let auth_blocked = state
            .rate_limiter
            .lock()
            .map(|mut rl| rl.is_blocked(peer.ip(), "auth_fail", 15, Duration::from_secs(60)))
            .unwrap_or(false);
        if auth_blocked {
            return resp
                .json(
                    429,
                    json!({ "ok": false, "error": "تم إيقاف المحاولات مؤقتاً لكثرة أخطاء المصادقة — انتظر دقيقة" }),
                )
                .await;
        }
    }

    // Session cookie bootstrap for authenticated clients (sets HttpOnly; SameSite=Strict[; Secure] cookie!)
    if req.method == "POST" && req.path == "/api/session" {
        if !has_valid_bearer(&req, &state.env.server_api_token) {
            if let Ok(mut rl) = state.rate_limiter.lock() {
                rl.check_and_record(peer.ip(), "auth_fail", 15, Duration::from_secs(60));
            }
            return resp
                .json(
                    401,
                    json!({ "ok": false, "error": "رمز المصادقة (API Token) غير صحيح أو مفقود" }),
                )
                .await;
        }
        let extra = session_cookie_header(&state.env.server_api_token, is_tls);
        return resp
            .bytes_ext(
                200,
                "OK",
                "application/json; charset=utf-8",
                br#"{"ok":true}"#,
                &extra,
            )
            .await;
    }

    if (req.path.starts_with("/api/") || req.path.starts_with("/media/"))
        && !is_authorized(&req, &state.env.server_api_token)
    {
        if let Ok(mut rl) = state.rate_limiter.lock() {
            rl.check_and_record(peer.ip(), "auth_fail", 15, Duration::from_secs(60));
        }
        return resp
            .json(
                401,
                json!({ "ok": false, "error": "رمز المصادقة (API Token) غير صحيح أو مفقود" }),
            )
            .await;
    }

    // 4) Critical hardware endpoints Rate Limiting (/api/door/*, /api/device/restart, /api/webrtc/flush: max 5 per 15s / IP)
    if req.method == "POST"
        && (req.path == "/api/door/open"
            || req.path == "/api/door/close"
            || req.path == "/api/device/restart"
            || req.path == "/api/webrtc/flush")
    {
        let allowed = state
            .rate_limiter
            .lock()
            .map(|mut rl| rl.check_and_record(peer.ip(), "critical_hw", 5, Duration::from_secs(15)))
            .unwrap_or(true);
        if !allowed {
            return resp
                .json(
                    429,
                    json!({ "ok": false, "error": "تم تجاوز الحد الأقصى لأوامر التحكم المتتالية — انتظر 15 ثانية" }),
                )
                .await;
        }
    }

    // 4b) FCM endpoints Rate Limiting (prevent test push floods and disk write spam)
    if req.method == "POST" && req.path == "/api/fcm/test" {
        let allowed = state
            .rate_limiter
            .lock()
            .map(|mut rl| rl.check_and_record(peer.ip(), "fcm_test", 3, Duration::from_secs(60)))
            .unwrap_or(true);
        if !allowed {
            return resp
                .json(
                    429,
                    json!({ "ok": false, "error": "تم تجاوز الحد الأقصى لاختبارات الإشعارات — انتظر دقيقة" }),
                )
                .await;
        }
    }
    if req.method == "POST"
        && (req.path == "/api/fcm/register"
            || req.path == "/api/fcm/unregister"
            || req.path == "/api/fcm/key")
    {
        let allowed = state
            .rate_limiter
            .lock()
            .map(|mut rl| rl.check_and_record(peer.ip(), "fcm_admin", 10, Duration::from_secs(60)))
            .unwrap_or(true);
        if !allowed {
            return resp
                .json(
                    429,
                    json!({ "ok": false, "error": "تم تجاوز حد طلبات إدارة الإشعارات — حاول لاحقاً" }),
                )
                .await;
        }
    }

    // --- HEALTH (NEVER leaks api_token & never stalls 600ms waiting on Python AI!) ---
    if req.method == "GET" && req.path == "/api/health" {
        let summary = state.device_summary.read().await.clone();
        let mut overlay = state.latest_overlay.read().await.clone();
        let now_ms = Local::now().timestamp_millis();
        let overlay_fresh = overlay.updated_at > 0 && (now_ms - overlay.updated_at) < 3000;
        if !state.relay_only && !overlay_fresh {
            if let Ok(r) = state
                .ai_http
                .get("http://127.0.0.1:8788/health")
                .timeout(std::time::Duration::from_millis(120))
                .send()
                .await
            {
                if let Ok(v) = r.json::<Value>().await {
                    if let Some(ra) = v["recording_active"].as_bool() {
                        overlay.recording_active = ra;
                        state.latest_overlay.write().await.recording_active = ra;
                    }
                    overlay.ai_online = true;
                }
            }
        }
        let settings = state.settings.read().await.clone();
        let faces_count = state.faces.read().await.len();
        let events_count = state.events.read().await.len();
        let live_frames_fresh = overlay.updated_at > 0 && (now_ms - overlay.updated_at) < 4000;
        return resp.json(
            200,
            json!({
                "ok": true,
                "lan_ip": state.lan_ip,
                "port": state.env.server_port,
                "android_url": format!("https://{}:{}", state.lan_ip, state.env.server_port),
                "tls_sha256": state.tls.cert_sha256_hex,
                "device_id": state.env.tuya_door_device_id,
                "device": summary,
                "overlay": overlay,
                "live_frames_fresh": live_frames_fresh,
                "door_close_enabled": settings.door_close.enabled,
                "faces_count": faces_count,
                "events_count": events_count
            }),
        )
        .await;
    }

    // --- CONFIG ---
    if req.method == "GET" && req.path == "/api/config" {
        let cfg = state.settings.read().await.clone();
        return resp.json( 200, json!({ "ok": true, "config": cfg })).await;
    }
    if req.method == "POST" && req.path == "/api/config" {
        match serde_json::from_slice::<AppSettings>(&req.body) {
            Ok(new_cfg) => match state.save_settings(new_cfg.clone()).await {
                Ok(_) => return resp.json( 200, json!({ "ok": true, "config": new_cfg })).await,
                Err(e) => return resp.json( 500, json!({ "ok": false, "error": e.to_string() })).await,
            },
            Err(e) => return resp.json( 400, json!({ "ok": false, "error": e.to_string() })).await,
        }
    }

    // --- DOOR OPEN ---
    if req.method == "POST" && req.path == "/api/door/open" {
        let cfg = state.settings.read().await.door_open.clone();
        match state.tuya.execute_door_action(&cfg).await {
            Ok((latency_ms, via)) => {
                let snap = save_current_frame_snapshot(&state, "door_open").await;
                let evt = state
                    .push_event(SecurityEvent {
                        id: String::new(),
                        timestamp: String::new(),
                        unix_ts: 0,
                        kind: "door_open".to_string(),
                        severity: "info".to_string(),
                        title: "تم فتح الباب".to_string(),
                        details: format!("تم إرسال أمر الفتح ({}) خلال {}ms", via, latency_ms),
                        person_name: None,
                        snapshot_url: snap,
                        video_url: None,
                        latency_ms: Some(latency_ms),
                    })
                    .await;
                return resp.json(
                    200,
                    json!({ "ok": true, "latency_ms": latency_ms, "via": via, "event": evt }),
                )
                .await;
            }
            Err(e) => return resp.json( 502, json!({ "ok": false, "error": e.to_string() })).await,
        }
    }

    // --- DOOR CLOSE (Future Closer / Relay #2 DP 232) ---
    if req.method == "POST" && req.path == "/api/door/close" {
        let cfg = state.settings.read().await.door_close.clone();
        if !cfg.enabled {
            return resp.json(
                400,
                json!({
                    "ok": false,
                    "not_configured": true,
                    "error": "زر غلق الباب جاهز للعمل فور تفعيله من الإعدادات وربطه بالمخرج الثاني للكاميرا (DP 232) أو أداة الغلق المستقبلية."
                }),
            )
            .await;
        }
        match state.tuya.execute_door_action(&cfg).await {
            Ok((latency_ms, via)) => {
                let snap = save_current_frame_snapshot(&state, "door_close").await;
                let evt = state
                    .push_event(SecurityEvent {
                        id: String::new(),
                        timestamp: String::new(),
                        unix_ts: 0,
                        kind: "door_close".to_string(),
                        severity: "info".to_string(),
                        title: "تم غلق الباب".to_string(),
                        details: format!("تم إرسال أمر الغلق ({}) خلال {}ms", via, latency_ms),
                        person_name: None,
                        snapshot_url: snap,
                        video_url: None,
                        latency_ms: Some(latency_ms),
                    })
                    .await;
                return resp.json(
                    200,
                    json!({ "ok": true, "latency_ms": latency_ms, "via": via, "event": evt }),
                )
                .await;
            }
            Err(e) => return resp.json( 502, json!({ "ok": false, "error": e.to_string() })).await,
        }
    }

    // --- DEVICE SOFT REBOOT (DP 162: device_restart = true) ---
    if req.method == "POST" && req.path == "/api/device/restart" {
        let t0 = std::time::Instant::now();
        match state
            .tuya
            .set_device_property(&state.env.tuya_door_device_id, "device_restart", json!(true))
            .await
        {
            Ok(_) => {
                let latency_ms = t0.elapsed().as_millis() as u64;
                let evt = state
                    .push_event(SecurityEvent {
                        id: String::new(),
                        timestamp: String::new(),
                        unix_ts: 0,
                        kind: "device_restart".into(),
                        severity: "info".into(),
                        title: "إعادة تشغيل الكاميرا".into(),
                        details: format!("تم إرسال أمر إعادة تشغيل ناعمة (Soft Reboot — DP 162) خلال {}ms", latency_ms),
                        person_name: None,
                        snapshot_url: None,
                        video_url: None,
                        latency_ms: Some(latency_ms),
                    })
                    .await;
                return resp.json(
                    200,
                    json!({ "ok": true, "latency_ms": latency_ms, "cooldown_sec": 25, "event": evt }),
                )
                .await;
            }
            Err(e) => {
                return resp.json( 502, json!({ "ok": false, "error": e.to_string() })).await;
            }
        }
    }

    // --- DEVICE PROPERTY ---
    if req.method == "POST" && req.path == "/api/device/property" {
        if let Ok(v) = serde_json::from_slice::<Value>(&req.body) {
            let code = v["code"].as_str().unwrap_or("");
            let val = v["value"].clone();
            if code.is_empty() {
                return resp.json( 400, json!({ "ok": false, "error": "Missing code" })).await;
            }
            match state
                .tuya
                .set_device_property(&state.env.tuya_door_device_id, code, val)
                .await
            {
                Ok(_) => return resp.json( 200, json!({ "ok": true })).await,
                Err(e) => return resp.json( 502, json!({ "ok": false, "error": e.to_string() })).await,
            }
        }
    }

    // --- WEBRTC SIGNALING ---
    if req.method == "GET" && req.path == "/api/webrtc/config" {
        match state.tuya.get_webrtc_configs().await {
            Ok(cfg) => return resp.json( 200, json!({ "ok": true, "config": cfg })).await,
            Err(e) => return resp.json( 502, json!({ "ok": false, "error": e.to_string() })).await,
        }
    }
    if req.method == "POST" && req.path == "/api/webrtc/offer" {
        if let Ok(v) = serde_json::from_slice::<Value>(&req.body) {
            let sdp = v["sdp"].as_str().unwrap_or("");
            let res = v["resolution"].as_str().unwrap_or("hd");
            let client_id = v["client_id"].as_str().unwrap_or(if peer.ip().is_loopback() {
                "windows"
            } else {
                "android"
            });
            if sdp.is_empty() {
                return resp.json( 400, json!({ "ok": false, "error": "Missing SDP" })).await;
            }
            match state
                .webrtc
                .start_session(&state.tuya, &state.env.tuya_door_device_id, sdp, res, client_id)
                .await
            {
                Ok(ans) => return resp.json( 200, json!({ "ok": true, "session": ans })).await,
                Err(e) => return resp.json( 502, json!({ "ok": false, "error": e.to_string() })).await,
            }
        }
    }
    if req.method == "POST" && req.path == "/api/webrtc/candidate" {
        if let Ok(v) = serde_json::from_slice::<Value>(&req.body) {
            let sid = v["session_id"].as_str().unwrap_or("");
            if let Some(arr) = v["candidates"].as_array() {
                let batch: Vec<String> = arr
                    .iter()
                    .filter_map(|x| x.as_str().map(|s| s.to_string()))
                    .collect();
                let _ = state.webrtc.send_candidates_batch(sid, batch).await;
            } else if let Some(cand) = v["candidate"].as_str() {
                let _ = state.webrtc.send_candidate(sid, cand.to_string()).await;
            }
            return resp.json( 200, json!({ "ok": true })).await;
        }
    }
    if req.method == "GET" && req.path == "/api/webrtc/candidates" {
        let sid = query_param(&req.query, "session_id");
        let (cands, disconnected, close_reason) = state.webrtc.poll_candidates(sid).await;
        return resp.json(
            200,
            json!({
                "ok": true,
                "candidates": cands,
                "disconnected": disconnected,
                "close_reason": close_reason
            }),
        )
        .await;
    }
    if req.method == "POST" && req.path == "/api/webrtc/speaker" {
        if let Ok(v) = serde_json::from_slice::<Value>(&req.body) {
            let sid = v["session_id"].as_str().unwrap_or("");
            let on = v["on"].as_bool().unwrap_or(false);
            let _ = state.webrtc.set_speaker(sid, on).await;
            return resp.json( 200, json!({ "ok": true, "speaker": on })).await;
        }
    }
    if req.method == "POST" && req.path == "/api/webrtc/resolution" {
        if let Ok(v) = serde_json::from_slice::<Value>(&req.body) {
            let sid = v["session_id"].as_str().unwrap_or("");
            let hd = v["hd"].as_bool().unwrap_or(true);
            let _ = state.webrtc.set_resolution(sid, hd).await;
            return resp.json( 200, json!({ "ok": true, "hd": hd })).await;
        }
    }
    if req.method == "POST" && req.path == "/api/webrtc/stop" {
        let v = serde_json::from_slice::<Value>(&req.body).unwrap_or(json!({}));
        let sid = v["session_id"].as_str().unwrap_or("");
        let cid = v["client_id"].as_str().unwrap_or("");
        let stop_all = v["all"].as_bool().unwrap_or(false);
        let force_disconnect = v["force_disconnect"].as_bool().unwrap_or(false);
        if stop_all {
            state.webrtc.stop_all().await;
        } else if !sid.is_empty() {
            state.webrtc.stop_session_with_mode(sid, force_disconnect).await;
        } else if !cid.is_empty() {
            state.webrtc.stop_client_sessions_with_mode(cid, force_disconnect).await;
        }
        return resp.json( 200, json!({ "ok": true, "force_disconnect": force_disconnect })).await;
    }

    // --- HARDWARE-SAFE 3-STEP INSTANT SESSION FLUSH (NO REBOOT!) ---
    if req.method == "POST" && req.path == "/api/webrtc/flush" {
        let v = serde_json::from_slice::<Value>(&req.body).unwrap_or(json!({}));
        let skip_cloud_pulse = v["skip_cloud_pulse"].as_bool().unwrap_or(false);

        // Step 1: Force-disconnect all local MQTT/WebRTC sessions & reset P2P cooldown guard
        let local_cleared = state.webrtc.stop_all_and_reset_guard().await;
        let mut token_refreshed = false;
        let mut basic_private_supported = false;
        let mut privacy_pulsed = false;

        if !skip_cloud_pulse && state.tuya.is_configured() {
            state.tuya.invalidate_token().await;
            token_refreshed = state.tuya.refresh_token().await.is_ok();
            // Step 2: Auto-detect basic_private (DP 105) from shadow/properties and pulse 2.5s ONLY if supported
            if let Ok((sup, pulsed)) = state.tuya.pulse_basic_private(2500).await {
                basic_private_supported = sup;
                privacy_pulsed = pulsed;
            }
        }

        let (message, settle_delay_ms) = if privacy_pulsed {
            (
                "تم تفريغ جميع الجلسات بنجاح عبر نبضة الخصوصية (بدون إعادة تشغيل) — جاري إعادة الاتصال...".to_string(),
                2600u64,
            )
        } else if basic_private_supported {
            (
                format!(
                    "تم تفريغ جلسات الخادم وتصفير الحماية{} — تعذرت نبضة الخصوصية، جاري إعادة الاتصال...",
                    if token_refreshed { " وتجديد التوكن" } else { "" }
                ),
                2000u64,
            )
        } else if skip_cloud_pulse {
            ("تم تفريغ جلسات خادم الكمبيوتر وتصفير الحماية فوراً".to_string(), 1500u64)
        } else {
            (
                format!(
                    "تم تفريغ جلسات الخادم وتصفير الحماية{} — ملاحظة: هذا الموديل لا يدعم وضع الخصوصية (basic_private) لقطع الأجهزة الأخرى دون إعادة تشغيل",
                    if token_refreshed { " وتجديد التوكن" } else { "" }
                ),
                1800u64,
            )
        };

        if !skip_cloud_pulse {
            state
                .push_event(SecurityEvent {
                    id: String::new(),
                    timestamp: String::new(),
                    unix_ts: 0,
                    kind: "session_flush".into(),
                    severity: "info".into(),
                    title: "تفريغ فوري لجلسات الكاميرا".into(),
                    details: message.clone(),
                    person_name: None,
                    snapshot_url: None,
                    video_url: None,
                    latency_ms: None,
                })
                .await;
        }

        return resp
            .json(
                200,
                json!({
                    "ok": true,
                    "local_cleared": local_cleared,
                    "token_refreshed": token_refreshed,
                    "basic_private_supported": basic_private_supported,
                    "privacy_pulsed": privacy_pulsed,
                    "settle_delay_ms": settle_delay_ms,
                    "message": message
                }),
            )
            .await;
    }

    // --- STREAM URLS ---
    if req.method == "GET" && req.path == "/api/stream/urls" {
        let rtsp = state.tuya.allocate_stream("rtsp").await.ok();
        let hls = state.tuya.allocate_stream("hls").await.ok();
        return resp.json( 200, json!({ "ok": true, "rtsp": rtsp, "hls": hls })).await;
    }

    // --- LIVE FRAME INGEST -> AI WORKER + ANDROID MJPEG ---
    if req.method == "POST" && req.path == "/api/vision/frame" {
        if req.body.len() < 100 {
            return resp.json( 400, json!({ "ok": false })).await;
        }
        let mut final_frame = req.body.clone();
        let mut overlay = state.latest_overlay.read().await.clone();

        if let Ok(resp) = state
            .ai_http
            .post("http://127.0.0.1:8788/analyze")
            .header("Content-Type", "image/jpeg")
            .body(req.body)
            .send()
            .await
        {
            if let Ok(v) = resp.json::<Value>().await {
                overlay = LiveDetectionOverlay {
                    updated_at: Local::now().timestamp_millis(),
                    faces: v["faces"].as_array().cloned().unwrap_or_default(),
                    motion_in_roi: v["motion_in_roi"].as_bool().unwrap_or(false),
                    loiter_elapsed_sec: v["loiter_elapsed_sec"].as_f64().unwrap_or(0.0) as f32,
                    suspicious_active: v["suspicious_active"].as_bool().unwrap_or(false),
                    suspicious_reason: v["suspicious_reason"]
                        .as_str()
                        .unwrap_or("")
                        .to_string(),
                    recording_active: v["recording_active"].as_bool().unwrap_or(false),
                    ai_online: true,
                };
                if let Some(b64) = v["annotated_jpg_b64"].as_str() {
                    if let Ok(decoded) = base64::engine::general_purpose::STANDARD.decode(b64) {
                        final_frame = decoded;
                    }
                }
                if let Some(evts) = v["events"].as_array() {
                    let mut seal_names: Vec<String> = Vec::new();
                    for e in evts {
                        if let Some(vu) = e["video_url"].as_str() {
                            if let Some(fname) = vu.strip_prefix("/media/recordings/") {
                                if !fname.is_empty() && !fname.contains('/') && !fname.contains("..") {
                                    seal_names.push(fname.to_string());
                                }
                            }
                        }
                    }
                    if !seal_names.is_empty() {
                        let rec_dir = state.recordings_dir.clone();
                        let dek = state.video_dek;
                        let _ = tokio::task::spawn_blocking(move || {
                            for fname in seal_names {
                                let _ = video_crypto::encrypt_file_in_place(&dek, &rec_dir.join(fname));
                            }
                        })
                        .await;
                    }
                    for e in evts {
                        if let Ok(se) = serde_json::from_value::<SecurityEvent>(e.clone()) {
                            state.push_event(se).await;
                        }
                    }
                }
            }
        } else {
            overlay.ai_online = false;
            overlay.updated_at = Local::now().timestamp_millis();
        }

        *state.latest_frame.write().await = Some(final_frame.clone());
        *state.latest_overlay.write().await = overlay.clone();
        let _ = state.frame_tx.send(Arc::new(final_frame));

        return resp.json( 200, json!({ "ok": true, "overlay": overlay })).await;
    }

    // --- LIVE JPEG SNAPSHOT ---
    if req.method == "GET" && req.path == "/api/live.jpg" {
        if let Some(frame) = state.latest_frame.read().await.clone() {
            return resp.bytes( 200, "OK", "image/jpeg", &frame).await;
        }
        return resp.json(
            503,
            json!({ "ok": false, "error": "لا توجد صورة بث حية بعد" }),
        )
        .await;
    }

    // --- LIVE MJPEG STREAM (for authenticated Android App & local viewers — zero wildcard CORS!) ---
    if req.method == "GET" && req.path == "/api/live.mjpeg" {
        let head = format!(
            "HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=frame\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\n{}Connection: close\r\n\r\n",
            resp.cors_headers
        );
        resp.stream.write_all(head.as_bytes()).await?;
        let mut rx = state.frame_tx.subscribe();
        if let Some(first) = state.latest_frame.read().await.clone() {
            let part_head = format!(
                "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: {}\r\n\r\n",
                first.len()
            );
            resp.stream.write_all(part_head.as_bytes()).await?;
            resp.stream.write_all(&first).await?;
            resp.stream.write_all(b"\r\n").await?;
            resp.stream.flush().await?;
        }
        loop {
            match rx.recv().await {
                Ok(jpg) => {
                    let part_head = format!(
                        "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: {}\r\n\r\n",
                        jpg.len()
                    );
                    if resp.stream.write_all(part_head.as_bytes()).await.is_err()
                        || resp.stream.write_all(&jpg).await.is_err()
                        || resp.stream.write_all(b"\r\n").await.is_err()
                    {
                        break;
                    }
                    let _ = resp.stream.flush().await;
                }
                Err(tokio::sync::broadcast::error::RecvError::Lagged(_)) => continue,
                Err(_) => break,
            }
        }
        return Ok(());
    }

    // --- MANUAL SNAPSHOT & RECORD ---
    if req.method == "POST" && req.path == "/api/snapshot" {
        if let Some(url) = save_current_frame_snapshot(&state, "manual").await {
            let evt = state
                .push_event(SecurityEvent {
                    id: String::new(),
                    timestamp: String::new(),
                    unix_ts: 0,
                    kind: "scheduled_photo".to_string(),
                    severity: "info".to_string(),
                    title: "تم التقاط لقطة يدوية".to_string(),
                    details: "تم حفظ صورة من البث المباشر".to_string(),
                    person_name: None,
                    snapshot_url: Some(url.clone()),
                    video_url: None,
                    latency_ms: None,
                })
                .await;
            return resp.json( 200, json!({ "ok": true, "url": url, "event": evt })).await;
        }
        return resp.json( 503, json!({ "ok": false, "error": "لا يوجد إطار بث حالي" })).await;
    }

    // --- CLEAN RECORDING / SNAPSHOT FRAME PUSH (NO AI SUSPICIOUS ALERTS) ---
    if req.method == "POST" && req.path == "/api/record/frame" {
        if req.body.len() < 100 {
            return resp.json(400, json!({ "ok": false })).await;
        }
        *state.latest_frame.write().await = Some(req.body.clone());
        if let Ok(r) = state
            .ai_http
            .post("http://127.0.0.1:8788/record/frame")
            .header("Content-Type", "image/jpeg")
            .body(req.body)
            .send()
            .await
        {
            let v = r.json::<Value>().await.unwrap_or(json!({"ok": true}));
            if let Some(ra) = v["recording_active"].as_bool() {
                state.latest_overlay.write().await.recording_active = ra;
            }
            if let Some(fname) = v["finalized"]["filename"].as_str() {
                if !fname.is_empty() && !fname.contains('/') && !fname.contains("..") {
                    let p = state.recordings_dir.join(fname);
                    let dek = state.video_dek;
                    let _ = tokio::task::spawn_blocking(move || {
                        let _ = video_crypto::encrypt_file_in_place(&dek, &p);
                    })
                    .await;
                }
                if let Ok(se) = serde_json::from_value::<SecurityEvent>(v["finalized"]["event"].clone()) {
                    state.push_event(se).await;
                }
            }
            return resp.json(200, v).await;
        }
        return resp.json(200, json!({ "ok": true })).await;
    }

    if req.method == "POST" && req.path == "/api/record/manual" {
        let parsed = serde_json::from_slice::<Value>(&req.body).unwrap_or(json!({}));
        let secs = parsed["seconds"].as_u64().unwrap_or(60);
        let fps = parsed["fps"].as_f64().unwrap_or(8.0);
        match state
            .ai_http
            .post("http://127.0.0.1:8788/record")
            .json(&json!({ "seconds": secs, "fps": fps, "reason": "تسجيل يدوي" }))
            .send()
            .await
        {
            Ok(r) => {
                let body = r.json::<Value>().await.unwrap_or(json!({"ok": false}));
                if body["ok"].as_bool().unwrap_or(false) {
                    state.latest_overlay.write().await.recording_active = true;
                }
                return resp.json(200, body).await;
            }
            Err(e) => {
                return resp
                    .json(
                        503,
                        json!({ "ok": false, "error": format!("محرك التسجيل غير متصل: {}", e) }),
                    )
                    .await;
            }
        }
    }

    if req.method == "POST" && req.path == "/api/record/stop" {
        match state
            .ai_http
            .post("http://127.0.0.1:8788/record/stop")
            .send()
            .await
        {
            Ok(r) => {
                let body = r.json::<Value>().await.unwrap_or(json!({"ok": true}));
                state.latest_overlay.write().await.recording_active = false;
                if let Some(fname) = body["filename"].as_str() {
                    if !fname.is_empty() && !fname.contains('/') && !fname.contains("..") {
                        let p = state.recordings_dir.join(fname);
                        let dek = state.video_dek;
                        let _ = tokio::task::spawn_blocking(move || {
                            let _ = video_crypto::encrypt_file_in_place(&dek, &p);
                        })
                        .await;
                    }
                }
                if let Some(url) = body["url"].as_str() {
                    if !url.is_empty() {
                        let _ = state
                            .push_event(SecurityEvent {
                                id: String::new(),
                                timestamp: String::new(),
                                unix_ts: 0,
                                kind: "scheduled_video".to_string(),
                                severity: "info".to_string(),
                                title: "تم حفظ تسجيل فيديو يدوي".to_string(),
                                details: "تم حفظ مقطع فيديو مشفّر من البث المباشر".to_string(),
                                person_name: None,
                                snapshot_url: None,
                                video_url: Some(url.to_string()),
                                latency_ms: None,
                            })
                            .await;
                    }
                }
                return resp.json(200, body).await;
            }
            Err(e) => {
                state.latest_overlay.write().await.recording_active = false;
                return resp
                    .json(
                        503,
                        json!({ "ok": false, "error": format!("محرك التسجيل غير متصل: {}", e) }),
                    )
                    .await;
            }
        }
    }

    // --- DIRECT CLIENT VIDEO UPLOAD (MediaRecorder HD + Audio -> SDCV1 Encrypted rec_*.mp4 / .webm) ---
    if req.method == "POST" && req.path == "/api/recordings/upload" {
        if req.body.len() < 1024 {
            return resp
                .json(
                    400,
                    json!({ "ok": false, "error": "ملف الفيديو فارغ أو قصير جداً" }),
                )
                .await;
        }
        let ct = req
            .headers
            .get("content-type")
            .map(|s| s.to_lowercase())
            .unwrap_or_default();
        let q_ext = query_param(&req.query, "ext").to_lowercase();
        let ext = if q_ext == "mp4" || ct.contains("mp4") {
            "mp4"
        } else {
            "webm"
        };
        let ts = Local::now().format("%Y%m%d_%H%M%S").to_string();
        let fname = format!("rec_{}.{}", ts, ext);
        let final_path = state.recordings_dir.join(&fname);
        let size_bytes = req.body.len();
        let dek = state.video_dek;
        let body_bytes = req.body;
        let enc_res = tokio::task::spawn_blocking(move || {
            video_crypto::encrypt_bytes_to_sdcv1_file(&dek, &body_bytes, &final_path)
        })
        .await;
        match enc_res {
            Ok(Ok(_)) => {}
            Ok(Err(e)) => return resp.json(500, json!({ "ok": false, "error": e.to_string() })).await,
            Err(e) => return resp.json(500, json!({ "ok": false, "error": e.to_string() })).await,
        }
        let url = format!("/media/recordings/{}", fname);
        let _ = state
            .push_event(SecurityEvent {
                id: String::new(),
                timestamp: String::new(),
                unix_ts: 0,
                kind: "scheduled_video".to_string(),
                severity: "info".to_string(),
                title: "تم حفظ تسجيل فيديو يدوي".to_string(),
                details: format!("تم حفظ مقطع فيديو مشفّر ({} KB) من البث المباشر", size_bytes / 1024),
                person_name: None,
                snapshot_url: None,
                video_url: Some(url.clone()),
                latency_ms: None,
            })
            .await;
        return resp
            .json(
                200,
                json!({ "ok": true, "filename": fname, "url": url, "size_bytes": size_bytes }),
            )
            .await;
    }

    // --- ZERO-KNOWLEDGE E2EE FCM WAKE MANAGEMENT (Protected by Bearer API Token + Rate Limit) ---
    if req.method == "GET" && req.path == "/api/fcm/status" {
        let st = state.fcm.status().await;
        return resp.json(200, serde_json::to_value(&st).unwrap_or(json!({ "ok": true }))).await;
    }
    if req.method == "POST" && req.path == "/api/fcm/register" {
        let Ok(v) = serde_json::from_slice::<Value>(&req.body) else {
            return resp.json(400, json!({ "ok": false, "error": "صيغة JSON غير صالحة" })).await;
        };
        let token = v["token"].as_str().unwrap_or("");
        let role = v["role"].as_str().unwrap_or("family_member");
        let label = v["label"].as_str().unwrap_or("");
        return match state.fcm.register_device(token, role, label).await {
            Ok(count) => resp.json(200, json!({ "ok": true, "device_count": count })).await,
            Err(e) => {
                let raw = e.to_string();
                let is_bad_req = raw.contains("invalid FCM");
                eprintln!("[fcm] /api/fcm/register failed: {}", raw);
                let (status, user_msg) = if is_bad_req {
                    (400, "رمز الإشعارات المرسل غير صالح")
                } else {
                    (500, "تعذر حفظ تسجيل الجهاز على الخادم")
                };
                resp.json(status, json!({ "ok": false, "error": user_msg })).await
            }
        };
    }
    if req.method == "POST" && req.path == "/api/fcm/unregister" {
        let Ok(v) = serde_json::from_slice::<Value>(&req.body) else {
            return resp.json(400, json!({ "ok": false, "error": "صيغة JSON غير صالحة" })).await;
        };
        let token = v["token"].as_str().unwrap_or("");
        if token.trim().is_empty() {
            return resp.json(400, json!({ "ok": false, "error": "رمز الجهاز مفقود" })).await;
        }
        return match state.fcm.unregister_device(token).await {
            Ok(removed) => resp.json(200, json!({ "ok": true, "removed": removed })).await,
            Err(e) => {
                eprintln!("[fcm] /api/fcm/unregister failed: {}", e);
                resp.json(500, json!({ "ok": false, "error": "تعذر إلغاء تسجيل الجهاز على الخادم" })).await
            }
        };
    }
    if req.method == "POST" && req.path == "/api/fcm/key" {
        let Ok(v) = serde_json::from_slice::<Value>(&req.body) else {
            return resp.json(400, json!({ "ok": false, "error": "صيغة JSON غير صالحة" })).await;
        };
        let key_b64 = v["key_b64"].as_str().unwrap_or("");
        return match state.fcm.set_family_key_b64(key_b64).await {
            Ok(fp) => resp.json(200, json!({ "ok": true, "key_fingerprint": fp })).await,
            Err(e) => {
                let raw = e.to_string();
                let is_bad_req = raw.contains("empty") || raw.contains("32 bytes") || raw.contains("Invalid");
                eprintln!("[fcm] /api/fcm/key failed: {}", raw);
                let (status, user_msg) = if is_bad_req {
                    (400, "صيغة المفتاح العائلي غير صالحة")
                } else {
                    (500, "تعذر حفظ المفتاح العائلي على الخادم")
                };
                resp.json(status, json!({ "ok": false, "error": user_msg })).await
            }
        };
    }
    if req.method == "POST" && req.path == "/api/fcm/test" {
        let summary = state.fcm.send_test_wake().await;
        let code = if summary.ok {
            200
        } else if summary.upstream_error {
            502
        } else {
            400
        };
        return resp
            .json(code, serde_json::to_value(&summary).unwrap_or(json!({ "ok": false })))
            .await;
    }

    // --- EVENTS ---
    if req.method == "GET" && req.path == "/api/events" {
        let list = state.events.read().await.clone();
        return resp.json( 200, json!({ "ok": true, "events": list })).await;
    }
    if req.method == "DELETE" && req.path.starts_with("/api/events/") {
        let id = req.path.trim_start_matches("/api/events/");
        let deleted = state.delete_event(id).await;
        return resp.json( 200, json!({ "ok": deleted })).await;
    }

    // --- FACES ---
    if req.method == "GET" && req.path == "/api/faces" {
        let list: Vec<FaceProfile> = state
            .faces
            .read()
            .await
            .iter()
            .filter(|f| !f.deleted)
            .cloned()
            .collect();
        return resp.json( 200, json!({ "ok": true, "faces": list })).await;
    }

    // --- END-TO-END AES-256-GCM ENCRYPTED BI-DIRECTIONAL LAN FACE SYNC ---
    if req.method == "POST" && req.path == "/api/faces/sync" {
        let outer = serde_json::from_slice::<Value>(&req.body).unwrap_or(json!({}));
        let now_ms = Local::now().timestamp_millis();
        let plain_bytes = match decrypt_lan_sync_envelope(&state.env.server_api_token, &outer, now_ms) {
            Ok(b) => b,
            Err(e) => {
                return resp.json(
                    400,
                    json!({ "ok": false, "error": format!("فشل التحقق من تشفير المزامنة: {}", e) }),
                )
                .await;
            }
        };
        let v = serde_json::from_slice::<Value>(&plain_bytes).unwrap_or(json!({}));
        let incoming = v["faces"].as_array().cloned().unwrap_or_default();

        let mut disk_ops: Vec<(std::path::PathBuf, Option<Vec<u8>>)> = Vec::new();
        {
            let mut list = state.faces.write().await;
            let now_ms = Local::now().timestamp_millis();
            // Ensure existing legacy entries have updated_at populated
            for f in list.iter_mut() {
                if f.updated_at == 0 {
                    f.updated_at = now_ms - 1000;
                }
            }

            for inc in incoming {
                let id = inc["id"].as_str().unwrap_or("").trim().to_string();
                if id.is_empty() {
                    continue;
                }
                let inc_updated = inc["updated_at"].as_i64().unwrap_or(now_ms);
                let inc_deleted = inc["deleted"].as_bool().unwrap_or(false);
                let inc_name = inc["name"].as_str().unwrap_or("").trim().to_string();
                let inc_role = inc["role"].as_str().unwrap_or("عائلة").trim().to_string();
                let inc_created = inc["created_at"]
                    .as_str()
                    .unwrap_or("")
                    .to_string();
                let inc_file = {
                    let raw_f = inc["image_file"].as_str().unwrap_or("").trim();
                    if raw_f.is_empty() || raw_f.contains("..") || raw_f.contains('/') || raw_f.contains('\\') {
                        format!("face_{}.jpg", &id[..id.len().min(8)])
                    } else {
                        raw_f.to_string()
                    }
                };
                let inc_emb: Option<Vec<f32>> = inc["embedding"].as_array().and_then(|arr| {
                    if arr.len() == 128 {
                        Some(arr.iter().map(|x| x.as_f64().unwrap_or(0.0) as f32).collect())
                    } else {
                        None
                    }
                });
                let inc_extras: Vec<Vec<f32>> = inc["extra_embeddings"]
                    .as_array()
                    .map(|outer| {
                        outer
                            .iter()
                            .filter_map(|sub| {
                                let arr = sub.as_array()?;
                                if arr.len() == 128 {
                                    Some(arr.iter().map(|x| x.as_f64().unwrap_or(0.0) as f32).collect())
                                } else {
                                    None
                                }
                            })
                            .take(29)
                            .collect()
                    })
                    .unwrap_or_default();
                let inc_quals: Vec<f32> = inc["sample_qualities"]
                    .as_array()
                    .map(|arr| {
                        arr.iter()
                            .filter_map(|x| x.as_f64().map(|v| v as f32))
                            .filter(|q| *q >= 0.0)
                            .take(30)
                            .collect()
                    })
                    .unwrap_or_default();

                let existing_idx = list.iter().position(|f| f.id == id);
                let has_new_extras = existing_idx
                    .map(|idx| !inc_deleted && !list[idx].deleted && inc_extras.len() > list[idx].extra_embeddings.len())
                    .unwrap_or(false);
                let should_apply = match existing_idx {
                    None => true,
                    Some(idx) => {
                        let ex = &list[idx];
                        inc_updated > ex.updated_at
                            || (ex.embedding.is_none() && inc_emb.is_some() && !inc_deleted)
                            || has_new_extras
                    }
                };

                if should_apply {
                    if !inc_deleted {
                        if let Some(b64) = inc["image_b64"].as_str() {
                            let clean = b64.split(',').last().unwrap_or(b64);
                            if let Ok(bytes) = base64::engine::general_purpose::STANDARD.decode(clean) {
                                if bytes.len() > 100 {
                                    disk_ops.push((state.faces_dir.join(&inc_file), Some(bytes)));
                                }
                            }
                        }
                    } else {
                        disk_ops.push((state.faces_dir.join(&inc_file), None));
                    }

                    // Merge embeddings without duplicates (>0.96 cosine) up to 30 samples so PC never strips Android angles
                    let mut kept: Vec<Vec<f32>> = Vec::new();
                    if let Some(idx) = existing_idx {
                        if !list[idx].deleted {
                            if let Some(ref e) = list[idx].embedding {
                                kept.push(e.clone());
                            }
                            for ex_e in &list[idx].extra_embeddings {
                                if kept.len() < 30 {
                                    kept.push(ex_e.clone());
                                }
                            }
                        }
                    }
                    let mut candidates: Vec<Vec<f32>> = Vec::new();
                    if let Some(e) = inc_emb.clone() {
                        candidates.push(e);
                    }
                    candidates.extend(inc_extras);
                    for cand in candidates {
                        if kept.len() >= 30 {
                            break;
                        }
                        let is_dup = kept.iter().any(|prev| {
                            if prev.len() != cand.len() {
                                return false;
                            }
                            let dot: f32 = prev.iter().zip(cand.iter()).map(|(a, b)| a * b).sum();
                            dot > 0.96
                        });
                        if !is_dup {
                            kept.push(cand);
                        }
                    }
                    let final_primary = kept.first().cloned();
                    let final_extras = if kept.len() > 1 { kept[1..].to_vec() } else { Vec::new() };
                    let final_sample_count = (if final_primary.is_some() { 1 } else { 0 } + final_extras.len()) as u32;
                    let final_quals = if !inc_quals.is_empty() {
                        inc_quals
                    } else {
                        existing_idx
                            .map(|i| list[i].sample_qualities.clone())
                            .unwrap_or_default()
                    };

                    let merged = FaceProfile {
                        id: id.clone(),
                        name: if inc_name.is_empty() {
                            existing_idx.map(|i| list[i].name.clone()).unwrap_or_default()
                        } else {
                            inc_name
                        },
                        role: inc_role,
                        created_at: if inc_created.is_empty() {
                            Local::now().format("%Y-%m-%d %H:%M:%S").to_string()
                        } else {
                            inc_created
                        },
                        image_url: format!("/media/faces_db/{}", inc_file),
                        image_file: inc_file,
                        sample_count: final_sample_count.max(1),
                        updated_at: inc_updated,
                        deleted: inc_deleted,
                        embedding: final_primary,
                        extra_embeddings: final_extras,
                        sample_qualities: final_quals,
                    };

                    if let Some(idx) = existing_idx {
                        list[idx] = merged;
                    } else {
                        list.insert(0, merged);
                    }
                }
            }
        }
        if !disk_ops.is_empty() {
            let _ = tokio::task::spawn_blocking(move || {
                for (p, maybe_bytes) in disk_ops {
                    match maybe_bytes {
                        Some(b) => {
                            let _ = dpapi::write_encrypted_file(&p, &b);
                        }
                        None => {
                            let _ = fs::remove_file(&p);
                        }
                    }
                }
            })
            .await;
        }

        // Sync merged faces live into vision_worker.py & backfill any missing 128-D embeddings
        let snapshot_list = state.faces.read().await.clone();
        if let Ok(r) = state
            .ai_http
            .post("http://127.0.0.1:8788/faces/sync")
            .json(&json!({ "faces": snapshot_list }))
            .send()
            .await
        {
            if let Ok(rv) = r.json::<Value>().await {
                if let Some(emb_map) = rv["embeddings"].as_object() {
                    let mut list = state.faces.write().await;
                    for f in list.iter_mut() {
                        if !f.deleted {
                            if let Some(arr) = emb_map.get(&f.id).and_then(|x| x.as_array()) {
                                if arr.len() == 128 {
                                    f.embedding = Some(
                                        arr.iter().map(|x| x.as_f64().unwrap_or(0.0) as f32).collect(),
                                    );
                                }
                            }
                        }
                    }
                }
            }
        }

        state.save_faces_list().await;

        // Build authoritative response with compact base64 thumbnails off async worker thread
        let final_list = state.faces.read().await.clone();
        let faces_dir = state.faces_dir.clone();
        let resp_arr = tokio::task::spawn_blocking(move || {
            let mut arr = Vec::with_capacity(final_list.len());
            for f in &final_list {
                let mut item = serde_json::to_value(f).unwrap_or(json!({}));
                if !f.deleted && !f.image_file.is_empty() {
                    if let Ok(bytes) = dpapi::read_decrypted_file(&faces_dir.join(&f.image_file)) {
                        if bytes.len() <= 500_000 {
                            item["image_b64"] =
                                json!(base64::engine::general_purpose::STANDARD.encode(bytes));
                        }
                    }
                }
                arr.push(item);
            }
            arr
        })
        .await
        .unwrap_or_default();
        let inner_bytes = serde_json::to_vec(&json!({ "faces": resp_arr })).unwrap_or_else(|_| b"{}".to_vec());
        match encrypt_lan_sync_envelope(&state.env.server_api_token, &inner_bytes, Local::now().timestamp_millis()) {
            Ok(enc_resp) => return resp.json(200, enc_resp).await,
            Err(e) => return resp.json(500, json!({ "ok": false, "error": e.to_string() })).await,
        }
    }
    if req.method == "POST" && req.path == "/api/faces" {
        if let Ok(v) = serde_json::from_slice::<Value>(&req.body) {
            let name = v["name"].as_str().unwrap_or("").trim().to_string();
            let role = v["role"].as_str().unwrap_or("عائلة").trim().to_string();
            if name.is_empty() {
                return resp.json(400, json!({ "ok": false, "error": "الرجاء إدخال الاسم" })).await;
            }
            let img_bytes = if let Some(b64) = v["image_b64"].as_str() {
                let clean = b64.split(',').last().unwrap_or(b64);
                match base64::engine::general_purpose::STANDARD.decode(clean) {
                    Ok(b) => b,
                    Err(_) => return resp.json(400, json!({ "ok": false, "error": "صورة غير صالحة" })).await,
                }
            } else if let Some(live) = state.latest_frame.read().await.clone() {
                live
            } else {
                return resp
                    .json(
                        400,
                        json!({ "ok": false, "error": "لا توجد صورة — ارفع صورة أو شغّل البث المباشر" }),
                    )
                    .await;
            };

            let id = Uuid::new_v4().to_string();
            let fname = format!("face_{}.jpg", &id[..8]);
            let fpath = state.faces_dir.join(&fname);
            let fpath_w = fpath.clone();
            let write_res = tokio::task::spawn_blocking(move || dpapi::write_encrypted_file(&fpath_w, &img_bytes)).await;
            match write_res {
                Ok(Ok(())) => {}
                Ok(Err(e)) => return resp.json(500, json!({ "ok": false, "error": e.to_string() })).await,
                Err(e) => return resp.json(500, json!({ "ok": false, "error": e.to_string() })).await,
            }

            let mut enrolled_emb: Option<Vec<f32>> = None;
            if let Ok(r) = state
                .ai_http
                .post("http://127.0.0.1:8788/faces/enroll")
                .json(&json!({ "id": id, "name": name, "image_file": fname }))
                .send()
                .await
            {
                if let Ok(rv) = r.json::<Value>().await {
                    if !rv["ok"].as_bool().unwrap_or(false) {
                        let fpath_rm = fpath.clone();
                        let _ = tokio::task::spawn_blocking(move || {
                            let _ = fs::remove_file(&fpath_rm);
                        })
                        .await;
                        return resp
                            .json(
                                400,
                                json!({ "ok": false, "error": rv["error"].as_str().unwrap_or("لم يتم اكتشاف وجه واضح") }),
                            )
                            .await;
                    }
                    enrolled_emb = rv["embedding"].as_array().and_then(|arr| {
                        if arr.len() == 128 {
                            Some(arr.iter().map(|x| x.as_f64().unwrap_or(0.0) as f32).collect())
                        } else {
                            None
                        }
                    });
                }
            }

            let profile = FaceProfile {
                id: id.clone(),
                name,
                role,
                created_at: Local::now().format("%Y-%m-%d %H:%M:%S").to_string(),
                image_url: format!("/media/faces_db/{}", fname),
                image_file: fname,
                sample_count: 1,
                updated_at: Local::now().timestamp_millis(),
                deleted: false,
                embedding: enrolled_emb,
                extra_embeddings: Vec::new(),
                sample_qualities: Vec::new(),
            };
            state.faces.write().await.insert(0, profile.clone());
            state.save_faces_list().await;
            return resp.json(200, json!({ "ok": true, "face": profile })).await;
        }
    }
    if req.method == "DELETE" && req.path.starts_with("/api/faces/") {
        let id = req.path.trim_start_matches("/api/faces/").to_string();
        let removed_file = {
            let mut list = state.faces.write().await;
            let mut target_file = None;
            for f in list.iter_mut() {
                if f.id == id && !f.deleted {
                    f.deleted = true;
                    f.updated_at = Local::now().timestamp_millis();
                    f.embedding = None;
                    target_file = Some(f.image_file.clone());
                    break;
                }
            }
            target_file
        };
        if let Some(img_file) = removed_file {
            let p_rm = state.faces_dir.join(&img_file);
            let _ = tokio::task::spawn_blocking(move || {
                let _ = fs::remove_file(&p_rm);
            })
            .await;
            state.save_faces_list().await;
            let _ = state
                .ai_http
                .post("http://127.0.0.1:8788/faces/delete")
                .json(&json!({ "id": id }))
                .send()
                .await;
            return resp.json(200, json!({ "ok": true })).await;
        }
        return resp.json(404, json!({ "ok": false })).await;
    }

    // --- RECORDINGS (LIST + DELETE) ---
    if req.method == "GET" && req.path == "/api/recordings" {
        let items = state.list_recordings_async().await;
        return resp.json(200, json!({ "ok": true, "recordings": items })).await;
    }
    if req.method == "DELETE" && req.path.starts_with("/api/recordings/") {
        let rel = req.path.trim_start_matches("/api/recordings/");
        let Some((folder, filename)) = rel.split_once('/') else {
            return resp.json(400, json!({ "ok": false, "error": "مسار غير صالح" })).await;
        };
        let deleted = state.delete_recording_async(folder, filename).await;
        if deleted {
            state.broadcast_sse("recordings_updated", json!({ "deleted": rel }));
            return resp.json(200, json!({ "ok": true })).await;
        }
        return resp.json(404, json!({ "ok": false, "error": "الملف غير موجود" })).await;
    }

    // --- STATIC MEDIA FILES (DPAPI IMAGES + SDCV1 ENCRYPTED STREAMING RANGE 206 FOR HTML5 VIDEO!) ---
    if (req.method == "GET" || req.method == "HEAD") && req.path.starts_with("/media/") {
        let rel = req.path.trim_start_matches("/media/");
        let mut parts = rel.splitn(2, '/');
        let folder = parts.next().unwrap_or("");
        let filename = parts.next().unwrap_or("");
        if filename.contains("..") || filename.contains('/') || filename.contains('\\') || filename.starts_with('.') {
            return resp.json(400, json!({ "ok": false })).await;
        }
        let base_dir = match folder {
            "recordings" => &state.recordings_dir,
            "snapshots" => &state.snapshots_dir,
            "faces_db" => &state.faces_dir,
            _ => return resp.json(404, json!({ "ok": false })).await,
        };
        let fpath = base_dir.join(filename);
        let lower = filename.to_lowercase();
        let mime = if lower.ends_with(".mp4") {
            "video/mp4"
        } else if lower.ends_with(".webm") {
            "video/webm"
        } else if lower.ends_with(".png") {
            "image/png"
        } else {
            "image/jpeg"
        };

        // DPAPI-encrypted snapshots & face photos: decrypt off async worker thread and serve
        if folder == "snapshots" || folder == "faces_db" {
            let p_clone = fpath.clone();
            let dec_res = tokio::task::spawn_blocking(move || dpapi::read_decrypted_file(&p_clone)).await;
            if let Ok(Ok(bytes)) = dec_res {
                let head = format!(
                    "HTTP/1.1 200 OK\r\nContent-Type: {}\r\nContent-Length: {}\r\nAccept-Ranges: bytes\r\nX-Content-Type-Options: nosniff\r\nCache-Control: no-store\r\n{}Connection: close\r\n\r\n",
                    mime,
                    bytes.len(),
                    resp.cors_headers
                );
                resp.stream.write_all(head.as_bytes()).await?;
                if req.method != "HEAD" {
                    resp.stream.write_all(&bytes).await?;
                }
                resp.stream.flush().await?;
                return Ok(());
            }
            return resp.json(404, json!({ "ok": false })).await;
        }

        // Non-blocking async streaming file I/O with transparent SDCV1 chunk decryption & HTTP 206 Range seek!
        if let Ok(mut file) = tokio::fs::File::open(&fpath).await {
            let Ok(meta) = file.metadata().await else {
                return resp.json(404, json!({ "ok": false })).await;
            };
            if !meta.is_file() {
                return resp.json(404, json!({ "ok": false })).await;
            }
            let disk_len = meta.len();
            let mut sdcv_hdr: Option<video_crypto::Sdcv1Header> = None;
            if disk_len >= video_crypto::SDCV1_HEADER_SIZE as u64 {
                let mut hdr_buf = [0u8; video_crypto::SDCV1_HEADER_SIZE];
                if file.read_exact(&mut hdr_buf).await.is_ok() {
                    sdcv_hdr = video_crypto::parse_header_bytes(&hdr_buf);
                }
            }
            let total = sdcv_hdr.as_ref().map(|h| h.plain_size).unwrap_or(disk_len);

            let mut start: u64 = 0;
            let mut end: u64 = total.saturating_sub(1);
            let mut is_partial = false;

            if let Some(range_hdr) = req.headers.get("range") {
                if let Some(spec) = range_hdr.strip_prefix("bytes=") {
                    if total > 0 {
                        let first_range = spec.split(',').next().unwrap_or("").trim();
                        let (start_s, end_s) = first_range.split_once('-').unwrap_or(("0", ""));
                        let (s, e) = if start_s.is_empty() {
                            let suffix: u64 = end_s.parse().unwrap_or(0).min(total);
                            (total.saturating_sub(suffix), total - 1)
                        } else {
                            let s_val: u64 = start_s.parse().unwrap_or(0);
                            let e_val: u64 = if end_s.is_empty() {
                                total - 1
                            } else {
                                end_s.parse().unwrap_or(total - 1).min(total - 1)
                            };
                            (s_val, e_val)
                        };
                        if s <= e && s < total {
                            start = s;
                            end = e;
                            is_partial = true;
                        }
                    }
                }
            }

            let len = if total == 0 { 0 } else { end - start + 1 };
            let head = if is_partial {
                format!(
                    "HTTP/1.1 206 Partial Content\r\nContent-Type: {}\r\nContent-Length: {}\r\nContent-Range: bytes {}-{}/{}\r\nAccept-Ranges: bytes\r\nX-Content-Type-Options: nosniff\r\nCache-Control: no-store\r\n{}Connection: close\r\n\r\n",
                    mime, len, start, end, total, resp.cors_headers
                )
            } else {
                format!(
                    "HTTP/1.1 200 OK\r\nContent-Type: {}\r\nContent-Length: {}\r\nAccept-Ranges: bytes\r\nX-Content-Type-Options: nosniff\r\nCache-Control: no-store\r\n{}Connection: close\r\n\r\n",
                    mime, total, resp.cors_headers
                )
            };
            resp.stream.write_all(head.as_bytes()).await?;
            if req.method != "HEAD" && len > 0 {
                if let Some(ref hdr) = sdcv_hdr {
                    let _ = video_crypto::stream_decrypt_sdcv1_range(
                        &state.video_dek,
                        &mut file,
                        hdr,
                        start,
                        end,
                        &mut resp.stream,
                    )
                    .await;
                } else {
                    file.seek(std::io::SeekFrom::Start(start)).await?;
                    let mut reader = tokio::io::BufReader::with_capacity(65536, file).take(len);
                    let _ = tokio::io::copy(&mut reader, &mut resp.stream).await;
                }
            }
            resp.stream.flush().await?;
            return Ok(());
        }
        return resp.json(404, json!({ "ok": false })).await;
    }

    // --- SERVER-SENT EVENTS (SSE) ---
    if req.method == "GET" && req.path == "/api/sse" {
        let head = format!(
            "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nCache-Control: no-cache\r\nX-Content-Type-Options: nosniff\r\n{}Connection: keep-alive\r\n\r\n",
            resp.cors_headers
        );
        resp.stream.write_all(head.as_bytes()).await?;
        let init = format!("data: {}\n\n", json!({"type": "connected", "data": {"ok": true}}));
        resp.stream.write_all(init.as_bytes()).await?;
        resp.stream.flush().await?;

        let mut rx = state.sse_tx.subscribe();
        loop {
            match tokio::time::timeout(std::time::Duration::from_secs(20), rx.recv()).await {
                Ok(Ok(msg)) => {
                    let line = format!("data: {}\n\n", msg);
                    if resp.stream.write_all(line.as_bytes()).await.is_err() {
                        break;
                    }
                    let _ = resp.stream.flush().await;
                }
                Ok(Err(tokio::sync::broadcast::error::RecvError::Lagged(_))) => continue,
                Ok(Err(_)) => break,
                Err(_) => {
                    if resp.stream.write_all(b": ping\n\n").await.is_err() {
                        break;
                    }
                    let _ = resp.stream.flush().await;
                }
            }
        }
        return Ok(());
    }

    resp.json(404, json!({ "ok": false, "error": "Endpoint not found" })).await
}

#[cfg(test)]
mod security_tests {
    use super::*;

    fn mk_req(method: &str, path: &str, query: &str, headers: &[(&str, &str)]) -> HttpRequest {
        let mut h = HashMap::new();
        for (k, v) in headers {
            h.insert(k.to_ascii_lowercase(), v.to_string());
        }
        HttpRequest {
            method: method.to_string(),
            path: path.to_string(),
            query: query.to_string(),
            headers: h,
            body: Vec::new(),
        }
    }

    #[test]
    fn auth_rejects_missing_token_and_query_token() {
        let tok = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        // Missing token must fail even on loopback
        let r_none = mk_req("POST", "/api/door/open", "", &[]);
        assert!(!is_authorized(&r_none, tok));

        // ?token= in URL query string MUST be rejected
        let r_query = mk_req("GET", "/api/health", &format!("token={}", tok), &[]);
        assert!(!is_authorized(&r_query, tok));

        // Cookie alone must NOT authorize state-changing POST (CSRF immunity!)
        let r_post_cookie = mk_req("POST", "/api/door/open", "", &[("cookie", &format!("sdc_session={}", tok))]);
        assert!(!is_authorized(&r_post_cookie, tok));

        // Cookie authorizes same-origin GET (for <video>/<img>/SSE)
        let r_get_cookie = mk_req("GET", "/api/sse", "", &[("cookie", &format!("sdc_session={}", tok))]);
        assert!(is_authorized(&r_get_cookie, tok));

        // Cross-site cookie GET is blocked
        let r_get_cross = mk_req(
            "GET",
            "/api/health",
            "",
            &[("cookie", &format!("sdc_session={}", tok)), ("sec-fetch-site", "cross-site")],
        );
        assert!(!is_authorized(&r_get_cross, tok));

        // Bearer header authorizes POST
        let r_bearer = mk_req("POST", "/api/door/open", "", &[("authorization", &format!("Bearer {}", tok))]);
        assert!(is_authorized(&r_bearer, tok));
    }

    #[test]
    fn origin_and_host_block_csrf_and_dns_rebinding_and_support_multinic() {
        assert!(resolve_allowed_origin(Some("https://evil.example"), "192.168.100.2", 8787).is_err());
        assert!(resolve_allowed_origin(Some("http://127.0.0.1:9999"), "192.168.100.2", 8787).is_err());
        assert!(resolve_allowed_origin(Some("https://8.8.8.8:8787"), "192.168.100.2", 8787).is_err());
        // Plaintext HTTP LAN origin must be rejected (TLS required over LAN!)
        assert!(resolve_allowed_origin(Some("http://192.168.100.2:8787"), "192.168.100.2", 8787).is_err());
        // Loopback HTTP/HTTPS and ANY private RFC-1918 HTTPS origin at port are permitted
        assert!(resolve_allowed_origin(Some("http://127.0.0.1:8787"), "192.168.100.2", 8787).is_ok());
        assert!(resolve_allowed_origin(Some("https://192.168.100.2:8787"), "192.168.100.2", 8787).is_ok());
        assert!(resolve_allowed_origin(Some("https://192.168.1.55:8787"), "192.168.100.2", 8787).is_ok());
        assert!(resolve_allowed_origin(Some("https://10.0.2.2:8787"), "192.168.100.2", 8787).is_ok());

        // Host header accepts loopback + any RFC-1918 NIC IP on port, rejects external domains / public IPs / wrong port
        assert!(!is_allowed_host(Some("evil.attacker.com:8787"), "192.168.100.2", 8787));
        assert!(!is_allowed_host(Some("8.8.8.8:8787"), "192.168.100.2", 8787));
        assert!(!is_allowed_host(Some("192.168.100.2:9999"), "192.168.100.2", 8787));
        assert!(is_allowed_host(Some("127.0.0.1:8787"), "192.168.100.2", 8787));
        assert!(is_allowed_host(Some("192.168.100.2:8787"), "192.168.100.2", 8787));
        assert!(is_allowed_host(Some("192.168.43.10:8787"), "192.168.100.2", 8787));
        assert!(is_allowed_host(Some("172.16.0.5:8787"), "192.168.100.2", 8787));
    }

    #[test]
    fn rate_limiter_blocks_bursts_and_csp_nonce_has_no_unsafe_inline_scripts() {
        let mut rl = crate::state::RateLimiter::new();
        let ip: std::net::IpAddr = "192.168.1.99".parse().unwrap();
        for _ in 0..5 {
            assert!(rl.check_and_record(ip, "critical_hw", 5, Duration::from_secs(15)));
        }
        assert!(!rl.check_and_record(ip, "critical_hw", 5, Duration::from_secs(15)));
        assert!(rl.is_blocked(ip, "critical_hw", 5, Duration::from_secs(15)));

        let nonce = generate_csp_nonce();
        assert_eq!(nonce.len(), 32);
        let hdrs = build_html_security_headers(&nonce);
        assert!(hdrs.contains(&format!("script-src 'nonce-{}'", nonce)));
        assert!(!hdrs.contains("script-src 'self' 'unsafe-inline'"));
        assert!(session_cookie_header("tok", true).contains("; Secure;"));
        assert!(!session_cookie_header("tok", false).contains("; Secure;"));
    }

    #[test]
    fn lan_face_sync_aes_gcm_roundtrip_and_replay_protection() {
        let tok = "super-strong-256-bit-lan-sync-token-abcdef0123456789";
        let now = 1_733_512_345_678_i64;
        let payload = br#"{"faces":[{"id":"f1","name":"Test","embedding":[0.1,0.2]}]}"#;
        let env = encrypt_lan_sync_envelope(tok, payload, now).expect("encrypt");
        let dec = decrypt_lan_sync_envelope(tok, &env, now + 5_000).expect("decrypt");
        assert_eq!(dec, payload);

        // Wrong token must fail GCM tag verification
        assert!(decrypt_lan_sync_envelope("wrong-token-0000000000000000", &env, now).is_err());

        // Stale timestamp (> 5 min) must fail anti-replay
        assert!(decrypt_lan_sync_envelope(tok, &env, now + 400_000).is_err());

        // Plaintext payload (missing enc_v) must be rejected
        assert!(decrypt_lan_sync_envelope(tok, &json!({"faces": []}), now).is_err());
    }

    #[test]
    fn reverse_proxy_host_allowlist_and_bootstrap_hardening() {
        std::env::set_var("SDC_ALLOWED_HOSTS", "relay.example.com, cam2.example.org");
        // Reverse-proxied portless Host header targeting internal port 8787 must be accepted
        assert!(is_allowed_host(Some("relay.example.com"), "192.168.1.10", 8787));
        assert!(is_allowed_host(Some("relay.example.com:443"), "192.168.1.10", 8787));
        assert!(is_allowed_host(Some("cam2.example.org:8787"), "192.168.1.10", 8787));
        assert!(!is_allowed_host(Some("evil.example.com"), "192.168.1.10", 8787));
        assert!(resolve_allowed_origin(Some("https://relay.example.com"), "192.168.1.10", 8787).is_ok());
        assert!(resolve_allowed_origin(Some("http://relay.example.com"), "192.168.1.10", 8787).is_err());

        let loopback_peer: SocketAddr = "127.0.0.1:54321".parse().unwrap();
        let make_req = |hdrs: &[(&str, &str)]| {
            let mut headers = HashMap::new();
            for (k, v) in hdrs {
                headers.insert((*k).to_string(), (*v).to_string());
            }
            HttpRequest {
                method: "GET".to_string(),
                path: "/".to_string(),
                query: String::new(),
                headers,
                body: Vec::new(),
            }
        };

        // Direct desktop WebView on loopback with loopback Host is trusted when NOT relay_only
        let direct_local = make_req(&[("host", "127.0.0.1:8787")]);
        assert!(is_trusted_local_desktop_bootstrap(&direct_local, loopback_peer, false));
        // relay_only mode NEVER injects desktop bootstrap token
        assert!(!is_trusted_local_desktop_bootstrap(&direct_local, loopback_peer, true));
        // Reverse proxy forwarding to 127.0.0.1 with external Host or X-Forwarded-For is NEVER trusted
        let proxied_host = make_req(&[("host", "relay.example.com")]);
        assert!(!is_trusted_local_desktop_bootstrap(&proxied_host, loopback_peer, false));
        let proxied_xff = make_req(&[("host", "127.0.0.1:8787"), ("x-forwarded-for", "203.0.113.5")]);
        assert!(!is_trusted_local_desktop_bootstrap(&proxied_xff, loopback_peer, false));

        std::env::remove_var("SDC_ALLOWED_HOSTS");
    }
}
