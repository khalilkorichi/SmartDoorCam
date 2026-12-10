# SmartDoorCam — Firebase FCM Zero-Knowledge E2EE & Multi-Device Architecture

> **Scope:** Android (`android-app/`) + Rust Home Server / Lightweight Relay (`rust-app/`)  
> **Baseline Commit:** `76296c5` (`v3.36.0`, Build 47)  
> **Protocol Lock:** Zero changes to `TuyaWebRtcMqttManager.kt`, `TuyaCloudClient.kt`, `LocalTuyaBridgeServer.kt`, `assets/mobile_player.html`, or `rust-app/src/webrtc_mqtt.rs`.

---

## 1. Architectural Problem & Solution Overview

Running SmartDoorCam independently on 4 family Android phones introduces two operational conflicts:
1. **Tuya Pulsar Failover Subscription Stealing:** Tuya Message Service (`mqe.tuya*.com`) uses a `Failover` consumer per Access ID; when 4 phones open simultaneous Pulsar WebSocket connections, only one receives events reliably while others disconnect/steal the consumer slot.
2. **Camera P2P Session Collisions (`close_reason=100`):** When 4 phones simultaneously fire background `HeadlessBurstCoordinator` WebRTC sessions on a single motion or doorbell event, the camera's concurrent P2P slot saturates and drops streams.
3. **Android Doze Mode Sleep Delays:** On strict OEM battery savers (Samsung / Xiaomi / Oppo), background WebSockets or alarms can be delayed when the screen has been off for hours.

**Solution:**
- Use **Firebase Cloud Messaging (FCM)** on the free Spark plan (`$0`) strictly as a **Zero-Knowledge High-Priority Data-Only Wake Channel** (`android.priority = "HIGH"`, `ttl = "45s"`, ZERO `notification` payload).
- Encrypt every wake signal end-to-end (**`SDCM1:`**, AES-256-GCM) using a local 256-bit **Family E2EE Secret** stored in Android Keystore (and on the trusted `rust-app` Home Server / 24/7 Relay). Google/FCM sees only opaque ciphertext and a wake routing token — **zero names, zero faces, zero photos, zero URLs, zero relationship roles**.
- Assign explicit **Multi-Device Roles** (`PRIMARY`, `FAMILY_MEMBER`, `HOME_SERVER_CLIENT`) so at most ONE device/server listens to Tuya Pulsar and triggers background bursts while ALL 4 family phones ring together within 1–2 seconds.

---

## 2. Cryptographic Wire Specification (`SDCM1:` — Kotlin ↔ Rust Parity)

Both `android-app/.../FcmPrivacyEngine.kt` and `rust-app/src/fcm.rs` MUST implement this exact byte-identical wire format:

| Parameter | Specification |
|---|---|
| Wire prefix | ASCII `"SDCM1:"` |
| Cipher | `AES-256-GCM` (256-bit key, 128-bit authentication tag) |
| Key | 32 random bytes (`SecureRandom` / `ring::rand::SystemRandom`), stored wrapped in Android Keystore (`KEY_FCM_E2EE_SECRET`) and locally in `rust-app` (`data/fcm_e2ee_key.bin`, DPAPI-sealed on Windows / `0600` on Unix) |
| Nonce / IV | 12 random bytes per message (never reused) |
| AAD | Fixed UTF-8 bytes `"SDCM1:wake:v1"` |
| Binary layout | `IV (12 bytes) \|\| Ciphertext (N bytes) \|\| GCM Tag (16 bytes)` |
| Wire string | `"SDCM1:" + Base64.StdEncode(binary_layout)` (single-line, no newlines) |
| Max wire length | Strictly `< 2048` bytes (max plaintext JSON `<= 1024` bytes) |
| FCM transport field | `message.data = { "sdcm": "SDCM1:..." }` — **NO `message.notification` field allowed** |

### Strict Plaintext JSON Schema (Inside `SDCM1:`)
Only these 5 compact fields are permitted:
```json
{
  "v": 1,
  "ev": "ring",
  "ts": 1765324800000,
  "id": "evt_20261210_0001",
  "src": "relay"
}
```

- `v`: Integer protocol version (`1`).
- `ev`: Strict enum allowlist — `"ring"` | `"motion"` | `"door"` | `"alert"`.
- `ts`: Event timestamp in UTC epoch milliseconds (`Long` / `i64`).
- `id`: Non-blank event deduplication ID (`1..96` ASCII/safe chars).
- `src`: Origin tag — `"relay"` | `"home_server"` | `"test"`.

### Programmatic Zero-Knowledge PII Rejection Gate
Both sender (`rust-app/src/fcm.rs`) and receiver (`FcmPrivacyEngine.kt`) enforce:
1. **Strict Key Allowlist:** Reject any JSON object containing any key outside `{"v", "ev", "ts", "id", "src"}`.
2. **Explicit PII Denylist (Defense-in-Depth):** Explicitly reject keys matching `name`, `person`, `person_name`, `personName`, `face`, `face_id`, `faceId`, `image`, `photo`, `snapshot`, `snapshot_url`, `snapshotUrl`, `video`, `video_url`, `url`, `role`, `person_role`, `personRole`, `title`, `details`, `body`, `avatar`, `embedding`.
3. **Value Inspection:** Reject any string value containing `http://`, `https://`, `/media/`, or `data:image`.
4. **Anti-Replay & Cross-Channel Dedup:**
   - Reject wake messages older than **90 seconds** (`nowMs - ts > 90_000L`) or skewed more than **30 seconds** into the future (`ts - nowMs > 30_000L`).
   - Track recent `eventId` entries in a bounded ring cache (`64` entries, `120s` TTL) shared across FCM + Pulsar + Shadow Poll + SSE so a single doorbell press never double-rings.

---

## 3. Family Key Sharing Format (`SDCK1:` — Local PIN-Protected Transfer)

To share the 32-byte Family E2EE Key across the 4 family phones without touching any cloud service:
- Uses `SecurityCrypto.encryptPinBundle` / `decryptPinBundle`:
  - KDF: `PBKDF2-HMAC-SHA256` (`600,000` iterations, 16-byte random salt, PIN >= 6 chars with Arabic/Persian digit normalization).
  - Cipher: `AES-256-GCM` with 12-byte random IV and AAD `"SDCK1:"`.
  - Wire format: `"SDCK1:" + Base64(salt[16] || iv[12] || ct || tag[16])`.
  - Plaintext JSON: `{"v":1,"k":"<base64_32B_key>","r":"<optional_relay_url>"}`.
- Requires `ReAuthGateDialog` whenever App Lock is enabled before displaying or copying the exported key bundle.

---

## 4. Multi-Device Role Policy Matrix (4 Family Phones)

| Capability | `PRIMARY` (هاتف رئيسي) | `FAMILY_MEMBER` (فرد عائلة) | `HOME_SERVER_CLIENT` (خادم المنزل) |
|---|---|---|---|
| **Tuya Pulsar WSS (`TuyaPulsarClient`)** | **Enabled** (single cloud consumer) | **Disabled** (zero Failover stealing) | **Disabled** (server/relay owns Tuya) |
| **Background `HeadlessBurstCoordinator`** | **Enabled** (single burst owner, closes with `protocol:302`) | **Disabled** (zero `close_reason=100` collision) | **Disabled** (uses server snapshots/AI) |
| **FCM E2EE Wake (`SmartDoorCamMessagingService`)** | **Enabled** (instant Doze wake + deduped with Pulsar) | **Enabled** (primary 1–2s wake channel) | **Enabled** (Doze & away-from-Wi-Fi wake) |
| **On `ev == "ring"` (Doorbell)** | Rings immediately + captures fast snapshot/burst | Rings immediately (clean screen, NO background burst; opens Live ONLY when user drags Answer) | Rings immediately + fetches snapshot/identity from `rust-app` locally (NO direct camera session) |
| **On `ev == "motion" \| "door" \| "alert"`** | Local high-priority notification (respects Snooze & dedup) | Local high-priority notification (respects Snooze & dedup) | Local high-priority notification + optional server refresh |
| **Manual Live View & Safe Door Control** | **Allowed** (with `DoorSecurityGate`) | **Allowed** (with `DoorSecurityGate`) | **Allowed** (via `rust-app` + `DoorSecurityGate`) |
| **LAN SSE (`/api/sse`)** | Only if PC/Hybrid mode | Only if PC/Hybrid mode | **Enabled** when on Wi-Fi |

---

## 5. Security, Telemetry & Public Repository Guardrails

1. **Zero Google Telemetry & Cloud Storage:**
   - Only `com.google.firebase:firebase-messaging` is added to `android-app` — strictly NO `firebase-analytics`, `firebase-crashlytics`, `firebase-perf`, `firebase-storage`, or `firebase-firestore`.
   - `AndroidManifest.xml` explicitly disables analytics and Ad ID collection:
     - `firebase_analytics_collection_deactivated = true`
     - `google_analytics_adid_collection_enabled = false`
2. **Strict Secret Isolation:**
   - `firebase-service-account.json` (private RSA sending key) MUST NEVER exist inside `android-app/` or Git; it lives exclusively on the user's trusted `rust-app` host/relay.
   - `google-services.json` is strictly `.gitignore`d and applied conditionally in `android-app/app/build.gradle.kts` (`if (file("google-services.json").exists()) apply(plugin = "com.google.gms.google-services")`), exposing `BuildConfig.FCM_CONFIGURED`.
   - Android builds and JVM tests MUST pass with `exit 0` both WITH and WITHOUT `google-services.json`.
   - `SmartDoorCamMessagingService` is declared `android:exported="false"` (non-exported, invoked solely via Firebase's internal `MESSAGING_EVENT` binding) and never prints FCM tokens or E2EE keys in `Log.*`.
3. **Authenticated `rust-app` FCM Endpoints (Bearer Token Required):**
   - `POST /api/fcm/register` — registers `{ token, role, label }` (persisted in `data/fcm_devices.json`, DPAPI-encrypted on Windows; never returned raw by status API).
   - `POST /api/fcm/unregister` — removes a device token.
   - `GET /api/fcm/status` — returns `{ configured, key_configured, device_count, relay_only, roles_summary }` with ZERO raw tokens or secrets.
   - `POST /api/fcm/test` — sends a safe `SDCM1:` (`ev = "ring", src = "test"`) wake to all registered family phones.
   - Lightweight 24/7 mode: `--fcm-relay-only` or `SDC_FCM_RELAY_ONLY=1` disables WebView2 GUI and Python AI worker while keeping the HTTP/TLS API + Tuya trigger listener + parallel FCM v1 broadcaster running with minimal RAM.
