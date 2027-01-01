/**
 * SmartDoorCam Zero-Knowledge E2EE Firebase FCM Relay (Cloudflare Worker)
 *
 * 100% independent of Rust and the home PC (24/7 Free Tier $0/month).
 *
 * Strict Privacy & Zero-Knowledge Invariants (AGENTS.md §9):
 * - NEVER accepts, stores, fetches, or forwards visitor names, relationships, faces, photos, or media URLs.
 * - Strictly Data-Only High-Priority FCM HTTP v1 payloads: {"data":{"sdcm":"SDCM1:..."},"android":{"priority":"HIGH","ttl":"45s"}}.
 * - ZERO `notification` block (prevents Google servers from ever seeing cleartext titles/bodies).
 * - Mode A (1-2s Instant Zero-Knowledge Relay): PRIMARY phone encrypts `SDCM1:` locally inside Android Keystore
 *   and posts ONLY `{"sdcm":"SDCM1:..."}` to `POST /api/fcm/wake` — even Cloudflare cannot decrypt it!
 * - Mode B (Optional 24/7 Cron Fallback): If optional Tuya secrets + Family E2EE Key are configured as encrypted
 *   Cloudflare Secrets, `scheduled()` checks Tuya trigger shadow timestamps once per minute (without fetching any
 *   media/URLs) and broadcasts an encrypted `SDCM1:` wake even when both the PRIMARY phone and PC are turned OFF.
 * - Per-device KV keys (`fcm_dev_v1:<sha256>`) prevent concurrent registration lost updates.
 * - ZERO raw secret logging (`console.log`/`console.error` never emit tokens, private keys, or family keys).
 */

export const PROTOCOL_VERSION = 1;
export const WIRE_PREFIX = "SDCM1:";
export const PHOTO_WIRE_PREFIX = "SDCP1:";
export const FACES_WIRE_PREFIX = "SDCFS1:";
export const SIG_WIRE_PREFIX = "SDCSIG1:";
export const WAKE_AAD_STR = "SDCM1:wake:v1";
export const IV_BYTES_LEN = 12;
export const KEY_BYTES_LEN = 32;
export const TAG_BYTES_LEN = 16;
export const MAX_WIRE_BYTES = 2048;
export const MAX_PHOTO_WIRE_BYTES = 144 * 1024;
export const MAX_FACES_WIRE_BYTES = 6 * 1024 * 1024;
export const MAX_SIG_WIRE_BYTES = 36 * 1024;
export const PHOTO_TTL_SEC = 120;
export const SIG_TTL_SEC = 90;
export const CAM_STATUS_TTL_SEC = 300;
export const MAX_REGISTERED_DEVICES = 6;

const KV_DEVICE_PREFIX = "fcm_dev_v1:";
const KV_SEALED_FAMILY_KEY = "fcm_family_key_sealed_v1";
const KV_TUYA_WATERMARK_KEY = "tuya_cron_watermark_v1";
const KV_PHOTO_PREFIX = "fcm_photo_v1:";
const KV_PHOTO_LATEST_KEY = "fcm_photo_latest_v1";
const KV_PHOTO_LATEST_CAM_KEY = "fcm_photo_latest_cam_v1";
const KV_FACES_VAULT_KEY = "fcm_faces_vault_v1";
const KV_FACES_META_KEY = "fcm_faces_meta_v1";
const KV_CAM_SIG_PREFIX = "cam_sig_v1:";
const KV_CAM_SIG_PENDING_KEY = "cam_sig_pending_v1";
const KV_CAM_STATUS_KEY = "cam_status_v1";
const SAFE_PHOTO_ID_RE = /^[A-Za-z0-9._-]{4,64}$/;
const SAFE_SHA256_RE = /^[0-9a-f]{64}$/;
const MAX_RATE_BUCKETS = 1024;
const DEVICES_CACHE_TTL_MS = 60_000;
const PHOTO_LATEST_MAX_AGE_MS = 95_000;
const TUYA_QUOTA_ERROR_CODES = new Set([28841004, 28841002, 28841006]);
const TUYA_QUOTA_BACKOFF_MS = 60 * 60 * 1000;
const TUYA_CRON_TRIGGER_WINDOW_MS = 20 * 60 * 1000;
const TUYA_LIVE_RING_MAX_AGE_MS = 55_000;
const PRIMARY_PULSAR_FRESH_MS = 35 * 60 * 1000;
const PRIMARY_HEARTBEAT_PERSIST_INTERVAL_MS = 10 * 60 * 1000;
const CAM_STATUS_PERSIST_INTERVAL_MS = 90_000;

const ALLOWED_WAKE_EVENTS = new Set(["ring", "missed_ring", "motion", "door", "alert", "sync_faces", "cam_stream", "cam_alert", "cam_reset"]);
const ALLOWED_WAKE_SOURCES = new Set(["relay", "home_server", "test", "fcm", "camnode"]);
const ALLOWED_WAKE_REQUEST_KEYS = new Set(["sdcm", "exclude_token", "target_role"]);
const ALLOWED_TARGET_ROLES = new Set(["all", "viewers", "camera_node"]);
const ALLOWED_TUYA_ENDPOINTS = new Set([
  "https://openapi.tuyaeu.com",
  "https://openapi.tuyaus.com",
  "https://openapi.tuyacn.com",
  "https://openapi.tuyain.com",
  "https://openapi-ueaz.tuyaus.com",
  "https://openapi-weaz.tuyaeu.com",
]);
const FORBIDDEN_PII_KEYS = new Set([
  "name",
  "person",
  "person_name",
  "face",
  "face_id",
  "image",
  "photo",
  "snapshot",
  "snapshot_url",
  "video",
  "video_url",
  "url",
  "role",
  "title",
  "body",
  "notification",
  "details",
]);

const textEncoder = new TextEncoder();
const textDecoder = new TextDecoder();

// Isolate-local short-lived caches (safe across requests in the same Worker isolate)
let cachedOAuth = null; // { token: string, expiresAtMs: number, cacheKey: string }
let cachedServiceAccount = null; // { rawHash: string, account: object | null }
let cachedTuyaToken = null; // { token: string, expiresAtMs: number, cacheKey: string }
let cachedDevices = null; // { kv: object, devices: Array, expiresAtMs: number }
const rateBuckets = new Map(); // key -> number[] epochMs

function isCamNodePhotoId(id) {
  return typeof id === "string" && id.trim().toLowerCase().startsWith("cam_");
}

function getCamHubStub(env) {
  return env?.CAMNODE_HUB
    ? env.CAMNODE_HUB.get(env.CAMNODE_HUB.idFromName("camnode-main"))
    : null;
}

async function callCamHub(env, op, payload = {}) {
  const hub = getCamHubStub(env);
  if (!hub) return null;
  const resp = await hub.fetch("https://camnode-hub.internal/" + op, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(payload || {}),
  });
  const data = await resp.json();
  return { status: resp.status, data };
}

// ==================== BASE64 / UTF-8 / CONSTANT-TIME HELPERS ====================

export function bytesToBase64(bytes) {
  let binary = "";
  const chunk = 0x8000;
  for (let i = 0; i < bytes.length; i += chunk) {
    binary += String.fromCharCode(...bytes.subarray(i, i + chunk));
  }
  return btoa(binary);
}

export function bytesToBase64Url(bytes) {
  return bytesToBase64(bytes).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}

export function base64ToBytes(raw) {
  if (typeof raw !== "string") return null;
  const clean = raw.trim();
  if (!clean || !/^[A-Za-z0-9+/]+={0,2}$/.test(clean) || clean.length % 4 !== 0) {
    return null;
  }
  try {
    const bin = atob(clean);
    const out = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) {
      out[i] = bin.charCodeAt(i);
    }
    return out;
  } catch {
    return null;
  }
}

export async function sha256Bytes(bytes) {
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  return new Uint8Array(digest);
}

export function bytesToHexUpper(bytes) {
  return Array.from(bytes)
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("")
    .toUpperCase();
}

export function bytesToHexLower(bytes) {
  return Array.from(bytes)
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

export async function keyFingerprintShort(key32) {
  const hash = await sha256Bytes(key32);
  return bytesToHexUpper(hash.subarray(0, 4));
}

export async function timingSafeEqualStrings(a, b) {
  if (typeof a !== "string" || typeof b !== "string") return false;
  const ha = await sha256Bytes(textEncoder.encode(a));
  const hb = await sha256Bytes(textEncoder.encode(b));
  let diff = 0;
  for (let i = 0; i < ha.length; i++) {
    diff |= ha[i] ^ hb[i];
  }
  return diff === 0;
}

// ==================== SDCM1: AES-256-GCM ZERO-KNOWLEDGE CODEC ====================

function sanitizeShortToken(raw, maxLen) {
  if (typeof raw !== "string") return "";
  return raw
    .trim()
    .replace(/[^A-Za-z0-9._-]/g, "")
    .slice(0, maxLen);
}

export async function encryptWakePayloadWithIv(ev, tsMs, eventId, src, key32, iv12) {
  if (!ALLOWED_WAKE_EVENTS.has(ev)) {
    throw new Error("invalid wake event kind");
  }
  if (typeof tsMs !== "number" || !Number.isFinite(tsMs) || tsMs <= 0) {
    throw new Error("invalid wake timestamp");
  }
  if (!(key32 instanceof Uint8Array) || key32.length !== KEY_BYTES_LEN) {
    throw new Error("invalid 32-byte family key");
  }
  if (!(iv12 instanceof Uint8Array) || iv12.length !== IV_BYTES_LEN) {
    throw new Error("invalid 12-byte IV");
  }
  const safeTs = Math.trunc(tsMs);
  const safeId = sanitizeShortToken(eventId, 64) || `evt_${safeTs}`;
  const rawSrc = sanitizeShortToken(src, 24).toLowerCase();
  const safeSrc = ALLOWED_WAKE_SOURCES.has(rawSrc) ? rawSrc : "relay";

  // Exact canonical flat JSON matching Kotlin FcmPrivacyEngine & Rust fcm.rs byte-for-byte
  const json = `{"v":${PROTOCOL_VERSION},"ev":"${ev}","ts":${safeTs},"id":"${safeId}","src":"${safeSrc}"}`;
  const plaintext = textEncoder.encode(json);
  const aad = textEncoder.encode(WAKE_AAD_STR);

  const cryptoKey = await crypto.subtle.importKey(
    "raw",
    key32,
    { name: "AES-GCM" },
    false,
    ["encrypt"]
  );
  const sealedBuf = await crypto.subtle.encrypt(
    { name: "AES-GCM", iv: iv12, additionalData: aad, tagLength: 128 },
    cryptoKey,
    plaintext
  );
  const sealed = new Uint8Array(sealedBuf);
  const packed = new Uint8Array(IV_BYTES_LEN + sealed.length);
  packed.set(iv12, 0);
  packed.set(sealed, IV_BYTES_LEN);

  const wire = WIRE_PREFIX + bytesToBase64(packed);
  // Strict `< MAX_WIRE_BYTES` matching Kotlin & Rust
  if (textEncoder.encode(wire).length >= MAX_WIRE_BYTES) {
    throw new Error("encrypted wake exceeds 2 KB cap");
  }
  return wire;
}

export async function encryptWakePayload(ev, tsMs, eventId, src, key32) {
  const iv = new Uint8Array(IV_BYTES_LEN);
  crypto.getRandomValues(iv);
  return encryptWakePayloadWithIv(ev, tsMs, eventId, src, key32, iv);
}

/** Validates an opaque pre-encrypted `SDCM1:` wire string without ever decrypting it. */
export function validateOpaqueSdcmWire(wire) {
  if (typeof wire !== "string") return false;
  const trimmed = wire.trim();
  if (!trimmed.startsWith(WIRE_PREFIX)) return false;
  // Strict `< MAX_WIRE_BYTES` matching Kotlin & Rust
  if (textEncoder.encode(trimmed).length >= MAX_WIRE_BYTES) return false;
  const b64 = trimmed.slice(WIRE_PREFIX.length);
  const decoded = base64ToBytes(b64);
  if (!decoded || decoded.length < IV_BYTES_LEN + 1 + TAG_BYTES_LEN) return false;
  return true;
}

/** Strictly Data-Only FCM HTTP v1 body — ZERO `notification` block, ZERO PII! */
export function buildFcmV1RequestBody(deviceToken, wireSdcm) {
  return {
    message: {
      token: deviceToken,
      data: {
        sdcm: wireSdcm,
      },
      android: {
        priority: "HIGH",
        ttl: "45s",
      },
    },
  };
}

// ==================== VALIDATION & ERROR CLASSIFICATION ====================

export function isValidFcmDeviceToken(raw) {
  if (typeof raw !== "string") return false;
  const t = raw.trim();
  if (t.length < 20 || t.length > 512) return false;
  for (let i = 0; i < t.length; i++) {
    const code = t.charCodeAt(i);
    if (code <= 32 || code === 127) return false;
  }
  return true;
}

export function isValidProjectId(raw) {
  return typeof raw === "string" && /^[a-z0-9-]{4,64}$/.test(raw.trim());
}

export function isAllowedGoogleTokenUri(raw) {
  if (typeof raw !== "string") return false;
  const t = raw.trim().toLowerCase();
  return (
    t === "https://oauth2.googleapis.com/token" ||
    t === "https://accounts.google.com/o/oauth2/token"
  );
}

export function isAllowedTuyaEndpoint(raw) {
  if (typeof raw !== "string") return false;
  const normalized = raw.trim().toLowerCase().replace(/\/+$/, "");
  return ALLOWED_TUYA_ENDPOINTS.has(normalized);
}

/**
 * Classifies FCM HTTP v1 error responses so ONLY genuinely dead (`UNREGISTERED`) tokens are pruned.
 * Never prunes transient 404/429/500/503 or project/config errors.
 */
export function classifyFcmError(status, bodyText) {
  let errCode = `HTTP_${status}`;
  let shouldPrune = false;
  try {
    const parsed = JSON.parse(bodyText || "{}");
    const details = parsed?.error?.details;
    if (Array.isArray(details)) {
      for (const d of details) {
        if (typeof d?.errorCode === "string" && d.errorCode) {
          errCode = d.errorCode;
          if (d.errorCode === "UNREGISTERED") {
            shouldPrune = true;
          }
          break;
        }
      }
    }
    if (errCode === `HTTP_${status}` && typeof parsed?.error?.status === "string") {
      errCode = parsed.error.status;
    }
  } catch {
    // Non-JSON upstream error body — never prune
  }
  return { errCode, shouldPrune };
}

export function normalizeRole(raw) {
  const c = typeof raw === "string" ? raw.trim().toLowerCase() : "";
  if (c === "primary" || c === "family_member" || c === "home_server_client" || c === "camera_node") {
    return c;
  }
  return "family_member";
}

export function sanitizeLabel(raw) {
  if (typeof raw !== "string") return "";
  return raw
    .trim()
    .replace(/[\x00-\x1F\x7F]/g, "")
    .slice(0, 48);
}

/** Rejects any unknown or forbidden PII/URL keys in an incoming JSON object. */
export function validateWakeRequestObject(obj) {
  if (!obj || typeof obj !== "object" || Array.isArray(obj)) {
    return { ok: false, error: "صيغة الطلب غير صالحة" };
  }
  const keys = Object.keys(obj);
  for (const k of keys) {
    const lower = k.toLowerCase();
    if (FORBIDDEN_PII_KEYS.has(lower) || !ALLOWED_WAKE_REQUEST_KEYS.has(k)) {
      return { ok: false, error: "تم رفض الطلب لاحتوائه على حقول غير مسموح بها" };
    }
  }
  if (!validateOpaqueSdcmWire(obj.sdcm)) {
    return { ok: false, error: "حزمة الإيقاظ المشفّرة غير صالحة أو تتجاوز الحد المسموح" };
  }
  const excludeToken =
    typeof obj.exclude_token === "string" ? obj.exclude_token.trim() : "";
  if (excludeToken && !isValidFcmDeviceToken(excludeToken)) {
    return { ok: false, error: "معرّف الاستثناء غير صالح" };
  }
  const rawTargetRole =
    typeof obj.target_role === "string" ? obj.target_role.trim().toLowerCase() : "all";
  const targetRole = rawTargetRole || "all";
  if (!ALLOWED_TARGET_ROLES.has(targetRole)) {
    return { ok: false, error: "فئة الاستهداف غير صالحة" };
  }
  return { ok: true, sdcm: obj.sdcm.trim(), excludeToken, targetRole };
}

// ==================== DEFENSE-IN-DEPTH KV FAMILY KEY SEALING ====================

async function deriveKvWrappingKey(relayApiToken) {
  // Always normalize whitespace/CRLF so secret-put formatting differences never break KV unsealing
  const cleanToken = String(relayApiToken || "").trim();
  const material = await sha256Bytes(
    textEncoder.encode(`SDCW1:kv-wrap:${cleanToken}`)
  );
  return crypto.subtle.importKey(
    "raw",
    material,
    { name: "AES-GCM" },
    false,
    ["encrypt", "decrypt"]
  );
}

export async function sealFamilyKeyForKv(key32, relayApiToken) {
  const wrapKey = await deriveKvWrappingKey(relayApiToken);
  const iv = new Uint8Array(IV_BYTES_LEN);
  crypto.getRandomValues(iv);
  const ctBuf = await crypto.subtle.encrypt(
    {
      name: "AES-GCM",
      iv,
      additionalData: textEncoder.encode("SDCW1:family_key"),
      tagLength: 128,
    },
    wrapKey,
    key32
  );
  const ct = new Uint8Array(ctBuf);
  const packed = new Uint8Array(IV_BYTES_LEN + ct.length);
  packed.set(iv, 0);
  packed.set(ct, IV_BYTES_LEN);
  return `SDCW1:${bytesToBase64(packed)}`;
}

export async function unsealFamilyKeyFromKv(sealedStr, relayApiToken) {
  if (typeof sealedStr !== "string" || !sealedStr.startsWith("SDCW1:")) {
    return null;
  }
  const packed = base64ToBytes(sealedStr.slice(6));
  if (!packed || packed.length !== IV_BYTES_LEN + KEY_BYTES_LEN + TAG_BYTES_LEN) {
    return null;
  }
  try {
    const wrapKey = await deriveKvWrappingKey(relayApiToken);
    const iv = packed.subarray(0, IV_BYTES_LEN);
    const ct = packed.subarray(IV_BYTES_LEN);
    const plainBuf = await crypto.subtle.decrypt(
      {
        name: "AES-GCM",
        iv,
        additionalData: textEncoder.encode("SDCW1:family_key"),
        tagLength: 128,
      },
      wrapKey,
      ct
    );
    const out = new Uint8Array(plainBuf);
    return out.length === KEY_BYTES_LEN ? out : null;
  } catch {
    return null;
  }
}

// ==================== FIREBASE SERVICE ACCOUNT & RS256 OAUTH2 ====================

function decodePkcs8PemToDer(pem) {
  if (typeof pem !== "string") return null;
  const cleaned = pem
    .replace(/\\n/g, "\n")
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter((line) => line && !line.startsWith("-----"))
    .join("");
  return base64ToBytes(cleaned);
}

export async function parseServiceAccount(rawJson) {
  if (typeof rawJson !== "string" || !rawJson.trim()) return null;
  const rawHash = bytesToHexLower(await sha256Bytes(textEncoder.encode(rawJson)));
  if (cachedServiceAccount && cachedServiceAccount.rawHash === rawHash) {
    return cachedServiceAccount.account;
  }

  let parsed;
  try {
    parsed = JSON.parse(rawJson);
  } catch {
    cachedServiceAccount = { rawHash, account: null };
    return null;
  }
  const projectId = (parsed?.project_id || "").trim();
  const clientEmail = (parsed?.client_email || "").trim();
  const tokenUri = (parsed?.token_uri || "https://oauth2.googleapis.com/token").trim();
  if (!isValidProjectId(projectId) || !clientEmail || !isAllowedGoogleTokenUri(tokenUri)) {
    cachedServiceAccount = { rawHash, account: null };
    return null;
  }
  const der = decodePkcs8PemToDer(parsed?.private_key);
  if (!der || der.length < 128) {
    cachedServiceAccount = { rawHash, account: null };
    return null;
  }
  try {
    const signingKey = await crypto.subtle.importKey(
      "pkcs8",
      der,
      { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
      false,
      ["sign"]
    );
    der.fill(0);
    const account = { projectId, clientEmail, tokenUri, signingKey };
    cachedServiceAccount = { rawHash, account };
    return account;
  } catch {
    der.fill(0);
    cachedServiceAccount = { rawHash, account: null };
    return null;
  }
}

async function signGoogleOAuthJwt(account, nowSec) {
  const headerB64 = bytesToBase64Url(
    textEncoder.encode(JSON.stringify({ alg: "RS256", typ: "JWT" }))
  );
  const claimsB64 = bytesToBase64Url(
    textEncoder.encode(
      JSON.stringify({
        iss: account.clientEmail,
        scope: "https://www.googleapis.com/auth/firebase.messaging",
        aud: account.tokenUri,
        iat: nowSec,
        exp: nowSec + 3600,
      })
    )
  );
  const signingInput = `${headerB64}.${claimsB64}`;
  const sigBuf = await crypto.subtle.sign(
    "RSASSA-PKCS1-v1_5",
    account.signingKey,
    textEncoder.encode(signingInput)
  );
  return `${signingInput}.${bytesToBase64Url(new Uint8Array(sigBuf))}`;
}

async function getOAuthAccessToken(account, fetchFn = fetch) {
  const nowMs = Date.now();
  const cacheKey = `${account.projectId}:${account.clientEmail}`;
  if (
    cachedOAuth &&
    cachedOAuth.cacheKey === cacheKey &&
    nowMs < cachedOAuth.expiresAtMs
  ) {
    return cachedOAuth.token;
  }
  const assertion = await signGoogleOAuthJwt(account, Math.floor(nowMs / 1000));
  const form = new URLSearchParams({
    grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer",
    assertion,
  });
  const resp = await fetchFn(account.tokenUri, {
    method: "POST",
    headers: { "content-type": "application/x-www-form-urlencoded" },
    body: form.toString(),
    redirect: "manual",
  });
  if (!resp.ok) {
    await resp.body?.cancel?.().catch(() => {});
    throw new Error(`OAuth2 token exchange failed (${resp.status})`);
  }
  const data = await resp.json();
  const token = typeof data?.access_token === "string" ? data.access_token.trim() : "";
  if (!token) {
    throw new Error("OAuth2 response missing access_token");
  }
  const expiresInSec = Math.max(120, Math.min(3500, Number(data?.expires_in) || 3000));
  cachedOAuth = {
    token,
    cacheKey,
    expiresAtMs: nowMs + Math.max(60, expiresInSec - 300) * 1000,
  };
  return token;
}

export function resetIsolateCachesForTests() {
  cachedOAuth = null;
  cachedServiceAccount = null;
  cachedTuyaToken = null;
  cachedDevices = null;
  rateBuckets.clear();
}

export const resetOAuthCacheForTests = resetIsolateCachesForTests;

// ==================== PER-DEVICE KV REGISTRY (RACE-FREE) ====================

async function deviceKvKeyForToken(token) {
  const hashHex = bytesToHexLower(await sha256Bytes(textEncoder.encode(token.trim())));
  return `${KV_DEVICE_PREFIX}${hashHex}`;
}

export async function loadDevices(kv, { forceRefresh = false } = {}) {
  if (!kv) return [];
  const nowMs = Date.now();
  if (!forceRefresh && cachedDevices && cachedDevices.kv === kv && nowMs < cachedDevices.expiresAtMs) {
    return cachedDevices.devices;
  }
  try {
    const listed = await kv.list({ prefix: KV_DEVICE_PREFIX, limit: 32 });
    const keys = Array.isArray(listed?.keys) ? listed.keys : [];
    if (keys.length === 0) {
      cachedDevices = { kv, devices: [], expiresAtMs: nowMs + DEVICES_CACHE_TTL_MS };
      return [];
    }
    const entries = await Promise.all(
      keys.map(async (k) => {
        try {
          const raw = await kv.get(k.name);
          if (!raw) return null;
          const obj = JSON.parse(raw);
          if (obj && typeof obj.token === "string" && obj.token.trim()) {
            return { ...obj, _kvKey: k.name };
          }
          return null;
        } catch {
          return null;
        }
      })
    );
    const devices = entries.filter(Boolean);
    cachedDevices = { kv, devices, expiresAtMs: nowMs + DEVICES_CACHE_TTL_MS };
    return devices;
  } catch {
    return cachedDevices && cachedDevices.kv === kv ? cachedDevices.devices : [];
  }
}

export function selectEvictionTargets(devices, maxAllowed = MAX_REGISTERED_DEVICES) {
  if (devices.length <= maxAllowed) return [];
  const pool = [...devices];
  const evicted = [];
  while (pool.length > maxAllowed) {
    let evictIdx = -1;
    let oldestNonPrimary = Infinity;
    for (let i = 0; i < pool.length; i++) {
      if (pool[i].role !== "primary" && pool[i].registered_at < oldestNonPrimary) {
        oldestNonPrimary = pool[i].registered_at;
        evictIdx = i;
      }
    }
    if (evictIdx < 0) {
      let oldestAny = Infinity;
      for (let i = 0; i < pool.length; i++) {
        if (pool[i].registered_at < oldestAny) {
          oldestAny = pool[i].registered_at;
          evictIdx = i;
        }
      }
    }
    const [removed] = pool.splice(Math.max(0, evictIdx), 1);
    if (removed) evicted.push(removed);
  }
  return evicted;
}

export function upsertDeviceInList(list, token, role, label, nowSec) {
  const next = list.map((d) => ({ ...d }));
  const cleanTok = token.trim();
  const normRole = normalizeRole(role);
  const cleanLabel = sanitizeLabel(label);

  const existing = next.find((d) => d.token === cleanTok);
  if (existing) {
    existing.role = normRole;
    existing.label = cleanLabel;
    existing.registered_at = nowSec;
  } else {
    next.push({
      token: cleanTok,
      role: normRole,
      label: cleanLabel,
      registered_at: nowSec,
    });
    const toEvict = new Set(selectEvictionTargets(next, MAX_REGISTERED_DEVICES).map((d) => d.token));
    if (toEvict.size > 0) {
      return next.filter((d) => !toEvict.has(d.token));
    }
  }
  return next;
}

async function registerDeviceInKv(kv, token, role, label, nowSec) {
  const cleanTok = token.trim();
  const kvKey = await deviceKvKeyForToken(cleanTok);
  const record = {
    token: cleanTok,
    role: normalizeRole(role),
    label: sanitizeLabel(label),
    registered_at: nowSec,
  };
  await kv.put(kvKey, JSON.stringify(record));
  cachedDevices = null;

  // Enforce MAX_REGISTERED_DEVICES cap by deleting only the oldest non-primary key(s),
  // and compute accurate counts in one KV pass merged with the just-written record
  // to avoid eventual-consistency stale primary_count=0 right after kv.put.
  const loaded = await loadDevices(kv, { forceRefresh: true });
  const merged = loaded.filter((d) => d._kvKey !== kvKey && d.token !== cleanTok);
  merged.push({ ...record, _kvKey: kvKey });
  const evicted = selectEvictionTargets(merged, MAX_REGISTERED_DEVICES);
  const evictedKeys = new Set();
  for (const ev of evicted) {
    if (ev._kvKey && ev._kvKey !== kvKey) {
      await kv.delete(ev._kvKey);
      evictedKeys.add(ev._kvKey);
    }
  }
  const surviving = merged.filter((d) => !evictedKeys.has(d._kvKey));
  cachedDevices = { kv, devices: surviving, expiresAtMs: Date.now() + DEVICES_CACHE_TTL_MS };
  const primaryCount = surviving.filter((d) => d.role === "primary").length;
  return { count: Math.max(1, surviving.length), primaryCount };
}

async function unregisterDeviceInKv(kv, token) {
  const kvKey = await deviceKvKeyForToken(token);
  const existed = (await kv.get(kvKey)) !== null;
  if (existed) {
    await kv.delete(kvKey);
    cachedDevices = null;
  }
  return existed;
}

async function resolveFamilyKey(env) {
  if (typeof env?.FAMILY_E2EE_KEY_B64 === "string" && env.FAMILY_E2EE_KEY_B64.trim()) {
    const decoded = base64ToBytes(env.FAMILY_E2EE_KEY_B64.trim());
    if (decoded && decoded.length === KEY_BYTES_LEN) {
      return decoded;
    }
  }
  const cleanRelayTok =
    typeof env?.RELAY_API_TOKEN === "string" ? env.RELAY_API_TOKEN.trim() : "";
  if (env?.FCM_KV && cleanRelayTok) {
    const sealed = await env.FCM_KV.get(KV_SEALED_FAMILY_KEY);
    if (sealed) {
      return unsealFamilyKeyFromKv(sealed, cleanRelayTok);
    }
  }
  return null;
}

export async function broadcastOpaqueSdcm({
  account,
  kv,
  wireSdcm,
  excludeToken = "",
  targetRole = "all",
  fetchFn = fetch,
}) {
  if (!account) {
    return {
      ok: false,
      attempted: 0,
      delivered: 0,
      pruned: 0,
      upstream_error: false,
      message: "ملف اعتماد خدمة الإشعارات غير مهيأ في أسرار الوسيط السحابي",
    };
  }
  if (!validateOpaqueSdcmWire(wireSdcm)) {
    return {
      ok: false,
      attempted: 0,
      delivered: 0,
      pruned: 0,
      upstream_error: false,
      message: "حزمة الإيقاظ المشفّرة غير صالحة",
    };
  }
  const devices = await loadDevices(kv);
  const nonExcluded = devices.filter((d) => d.token && d.token !== excludeToken);
  let selectedDevices = nonExcluded;
  if (targetRole === "viewers") {
    selectedDevices = nonExcluded.filter((d) => d.role !== "camera_node");
  } else if (targetRole === "camera_node") {
    const camOnly = nonExcluded.filter((d) => d.role === "camera_node");
    // Backward-compatible rollout fallback if the Camera Node hasn't re-synced its role from family_member yet
    selectedDevices = camOnly.length > 0 ? camOnly : nonExcluded;
  }
  const targets = selectedDevices.map((d) => d.token);

  if (targets.length === 0) {
    if (excludeToken && devices.length > 0) {
      return {
        ok: true,
        attempted: 0,
        delivered: 0,
        pruned: 0,
        upstream_error: false,
        skipped_self_only: true,
        message: "لا توجد هواتف عائلية أخرى مسجلة سوى هذا الهاتف حالياً",
      };
    }
    return {
      ok: false,
      attempted: 0,
      delivered: 0,
      pruned: 0,
      upstream_error: false,
      message: "لا توجد هواتف مسجلة للإشعارات الفورية بعد",
    };
  }

  const endpoint = `https://fcm.googleapis.com/v1/projects/${account.projectId}/messages:send`;
  const attempted = targets.length;
  let remaining = [...targets];
  let delivered = 0;
  const deadTokens = [];
  let retriedAuth = false;

  while (remaining.length > 0) {
    let accessToken;
    try {
      accessToken = await getOAuthAccessToken(account, fetchFn);
    } catch {
      return {
        ok: delivered > 0,
        attempted,
        delivered,
        pruned: 0,
        upstream_error: true,
        message: "تعذر مصادقة وسيط الإشعارات مع الخادم السحابي",
      };
    }

    const batch = remaining;
    remaining = [];
    const results = await Promise.all(
      batch.map(async (tok) => {
        try {
          const resp = await fetchFn(endpoint, {
            method: "POST",
            headers: {
              authorization: `Bearer ${accessToken}`,
              "content-type": "application/json; charset=utf-8",
            },
            body: JSON.stringify(buildFcmV1RequestBody(tok, wireSdcm)),
            redirect: "manual",
          });
          if (resp.ok) {
            await resp.body?.cancel?.().catch(() => {});
            return { tok, status: 200, shouldPrune: false };
          }
          const bodyText = await resp.text().catch(() => "");
          const { shouldPrune } = classifyFcmError(resp.status, bodyText);
          return { tok, status: resp.status, shouldPrune };
        } catch {
          return { tok, status: 0, shouldPrune: false };
        }
      })
    );

    const unauthorized = [];
    for (const r of results) {
      if (r.status >= 200 && r.status < 300) {
        delivered++;
      } else if (r.status === 401 && !retriedAuth) {
        unauthorized.push(r.tok);
      } else if (r.shouldPrune) {
        deadTokens.push(r.tok);
      }
    }

    if (unauthorized.length > 0 && !retriedAuth) {
      retriedAuth = true;
      cachedOAuth = null;
      remaining = unauthorized;
      continue;
    }
    break;
  }

  let pruned = 0;
  if (deadTokens.length > 0 && kv) {
    for (const deadTok of deadTokens) {
      if (await unregisterDeviceInKv(kv, deadTok)) {
        pruned++;
      }
    }
  }

  return {
    ok: delivered > 0,
    attempted,
    delivered,
    pruned,
    upstream_error: delivered === 0 && attempted > 0,
    message:
      delivered > 0
        ? `تم إرسال إيقاظ مشفّر حقيقي إلى ${delivered}/${attempted} جهاز`
        : "تعذر تسليم إشارة الإيقاظ لأي جهاز",
  };
}

// ==================== OPTIONAL 24/7 TUYA SHADOW CRON FALLBACK ====================

async function hmacSha256HexUpper(secretStr, msgStr) {
  const key = await crypto.subtle.importKey(
    "raw",
    textEncoder.encode(secretStr),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"]
  );
  const sig = await crypto.subtle.sign("HMAC", key, textEncoder.encode(msgStr));
  return bytesToHexUpper(new Uint8Array(sig));
}

async function tuyaSignedGet(endpoint, accessId, accessSecret, pathAndQuery, accessToken, fetchFn = fetch) {
  const t = String(Date.now());
  const emptySha256 = bytesToHexLower(await sha256Bytes(new Uint8Array(0)));
  const stringToSign = `GET\n${emptySha256}\n\n${pathAndQuery}`;
  const signPayload = accessToken
    ? `${accessId}${accessToken}${t}${stringToSign}`
    : `${accessId}${t}${stringToSign}`;
  const sign = await hmacSha256HexUpper(accessSecret, signPayload);
  const headers = {
    client_id: accessId,
    sign,
    t,
    sign_method: "HMAC-SHA256",
  };
  if (accessToken) {
    headers.access_token = accessToken;
  }
  const resp = await fetchFn(`${endpoint.replace(/\/+$/, "")}${pathAndQuery}`, {
    method: "GET",
    headers,
    redirect: "manual",
  });
  if (!resp.ok) {
    await resp.body?.cancel?.().catch(() => {});
    throw new Error(`Tuya HTTP ${resp.status}`);
  }
  return resp.json();
}

function decodeInitiativeMessageCmd(rawVal) {
  if (typeof rawVal !== "string") return "";
  const trimmed = rawVal.trim();
  if (!trimmed) return "";
  let jsonText = "";
  if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
    jsonText = trimmed;
  } else {
    const bytes = base64ToBytes(trimmed.replace(/\s+/g, ""));
    if (!bytes || bytes.length < 2) return "";
    jsonText = textDecoder.decode(bytes).trim();
  }
  if (!jsonText.startsWith("{")) return "";
  try {
    const parsed = JSON.parse(jsonText);
    const cmd = parsed?.cmd || parsed?.event || parsed?.action || "";
    return typeof cmd === "string" ? cmd.trim().toLowerCase() : "";
  } catch {
    return "";
  }
}

export function extractLatestTuyaShadowTrigger(shadowJson) {
  const props = shadowJson?.result?.properties;
  if (!Array.isArray(props)) return null;
  let best = null;
  for (const p of props) {
    const code = typeof p?.code === "string" ? p.code.toLowerCase() : "";
    const tsRaw = Number(p?.time || 0);
    if (!Number.isFinite(tsRaw) || tsRaw <= 0) continue;
    const tsMs = tsRaw < 1e12 ? tsRaw * 1000 : tsRaw;
    let ev = null;
    if (
      code === "doorbell_pic" ||
      code === "doorbell_active" ||
      code.includes("doorbell")
    ) {
      ev = "ring";
    } else if (code === "initiative_message") {
      const cmd = decodeInitiativeMessageCmd(p?.value);
      ev = /(?:^|[^a-z0-9])(ipc_doorbell|doorbell_ring|doorbell|ring)(?:$|[^a-z0-9])/i.test(cmd)
        ? "ring"
        : "motion";
    } else if (
      code === "alarm_message" ||
      code === "movement_detect_pic" ||
      code === "pir_state"
    ) {
      ev = "motion";
    }
    if (
      ev &&
      (!best ||
        tsMs > best.tsMs ||
        (tsMs === best.tsMs && ev === "ring" && best.ev !== "ring"))
    ) {
      best = { ev, tsMs };
    }
  }
  return best;
}

async function fetchTuyaAccessToken(endpoint, accessId, accessSecret, forceRefresh, fetchFn, env = null) {
  const nowMs = Date.now();
  const cacheKey = `${endpoint}:${accessId}`;
  if (
    !forceRefresh &&
    cachedTuyaToken &&
    cachedTuyaToken.cacheKey === cacheKey &&
    nowMs < cachedTuyaToken.expiresAtMs - 60_000
  ) {
    return cachedTuyaToken.token;
  }
  // Reuse RAM-only DO token across Worker isolate cold starts (never persisted to SQLite/KV disk!)
  if (!forceRefresh && env) {
    const hubTok = await callCamHub(env, "tuya_token_get", { cacheKey }).catch(() => null);
    if (
      hubTok?.status === 200 &&
      typeof hubTok.data?.token === "string" &&
      hubTok.data.token &&
      Number(hubTok.data.expiresAtMs || 0) > nowMs + 60_000
    ) {
      cachedTuyaToken = {
        token: hubTok.data.token,
        cacheKey,
        expiresAtMs: Number(hubTok.data.expiresAtMs),
      };
      return cachedTuyaToken.token;
    }
  }
  const tokResp = await tuyaSignedGet(
    endpoint,
    accessId,
    accessSecret,
    "/v1.0/token?grant_type=1",
    "",
    fetchFn
  );
  if (!tokResp?.success || !tokResp?.result?.access_token) {
    cachedTuyaToken = null;
    return "";
  }
  const token = String(tokResp.result.access_token).trim();
  const expireSec = Math.max(300, Number(tokResp.result.expire_time) || 7200);
  cachedTuyaToken = {
    token,
    cacheKey,
    expiresAtMs: nowMs + expireSec * 1000,
  };
  if (env) {
    await callCamHub(env, "tuya_token_put", cachedTuyaToken).catch(() => null);
  }
  return token;
}

async function loadTuyaCronState(env) {
  const hubRes = await callCamHub(env, "cron_state_get").catch(() => null);
  if (hubRes?.status === 200 && hubRes.data?.state) {
    const st = hubRes.data.state;
    if (
      Number(st.lastTsMs || 0) > 0 ||
      Number(st.quotaBackoffUntilMs || 0) > 0 ||
      Number(st.primaryPulsarSeenAtMs || 0) > 0
    ) {
      return {
        lastTsMs: Number(st.lastTsMs || 0) || 0,
        quotaBackoffUntilMs: Number(st.quotaBackoffUntilMs || 0) || 0,
        lastErrCode: Number(st.lastErrCode || 0) || 0,
        lastErrAtMs: Number(st.lastErrAtMs || 0) || 0,
        primaryPulsarSeenAtMs: Number(st.primaryPulsarSeenAtMs || 0) || 0,
        viaHub: true,
      };
    }
    // One-time seed from legacy KV watermark when DO is fresh
    try {
      const raw = await env?.FCM_KV?.get(KV_TUYA_WATERMARK_KEY);
      if (raw) {
        const parsed = JSON.parse(raw);
        return {
          lastTsMs: Number(parsed?.lastTsMs || 0) || 0,
          quotaBackoffUntilMs: Number(parsed?.quotaBackoffUntilMs || 0) || 0,
          lastErrCode: Number(parsed?.lastErrCode || 0) || 0,
          lastErrAtMs: Number(parsed?.lastErrAtMs || 0) || 0,
          primaryPulsarSeenAtMs: Number(parsed?.primaryPulsarSeenAtMs || 0) || 0,
          viaHub: true,
        };
      }
    } catch {
      // ignore
    }
    return { lastTsMs: 0, quotaBackoffUntilMs: 0, lastErrCode: 0, lastErrAtMs: 0, primaryPulsarSeenAtMs: 0, viaHub: true };
  }
  try {
    const raw = await env?.FCM_KV?.get(KV_TUYA_WATERMARK_KEY);
    if (raw) {
      const parsed = JSON.parse(raw);
      return {
        lastTsMs: Number(parsed?.lastTsMs || 0) || 0,
        quotaBackoffUntilMs: Number(parsed?.quotaBackoffUntilMs || 0) || 0,
        lastErrCode: Number(parsed?.lastErrCode || 0) || 0,
        lastErrAtMs: Number(parsed?.lastErrAtMs || 0) || 0,
        primaryPulsarSeenAtMs: Number(parsed?.primaryPulsarSeenAtMs || 0) || 0,
        viaHub: false,
      };
    }
  } catch {
    // ignore
  }
  return { lastTsMs: 0, quotaBackoffUntilMs: 0, lastErrCode: 0, lastErrAtMs: 0, primaryPulsarSeenAtMs: 0, viaHub: false };
}

async function saveTuyaCronState(env, state) {
  const payload = {
    lastTsMs: Number(state.lastTsMs || 0) || 0,
    quotaBackoffUntilMs: Number(state.quotaBackoffUntilMs || 0) || 0,
    lastErrCode: Number(state.lastErrCode || 0) || 0,
    lastErrAtMs: Number(state.lastErrAtMs || 0) || 0,
    primaryPulsarSeenAtMs: Number(state.primaryPulsarSeenAtMs || 0) || 0,
  };
  if (state.viaHub || getCamHubStub(env)) {
    const hubRes = await callCamHub(env, "cron_state_put", payload).catch(() => null);
    if (hubRes?.status === 200) return;
  }
  try {
    await env?.FCM_KV?.put(KV_TUYA_WATERMARK_KEY, JSON.stringify(payload));
  } catch {
    // Never throw unhandled scriptThrewException if KV free-tier write limit is exhausted
  }
}

export async function runOptionalTuyaShadowCron(env, fetchFn = fetch) {
  if (String(env?.TUYA_CRON_ENABLED ?? "1").trim() === "0") {
    return { ran: false, triggered: false, reason: "tuya_cron_disabled" };
  }
  const accessId = (env?.TUYA_ACCESS_ID || "").trim();
  const accessSecret = (env?.TUYA_ACCESS_SECRET || "").trim();
  const deviceId = (env?.TUYA_DEVICE_ID || "").trim();
  if (!accessId || !accessSecret || !deviceId || !env?.FCM_KV) {
    return { ran: false, reason: "tuya_not_configured" };
  }
  const endpoint = (env?.TUYA_ENDPOINT || "https://openapi.tuyaeu.com")
    .trim()
    .replace(/\/+$/, "");
  if (!isAllowedTuyaEndpoint(endpoint)) {
    return { ran: false, reason: "invalid_tuya_endpoint" };
  }
  const account = await parseServiceAccount(env?.FIREBASE_SERVICE_ACCOUNT_JSON);
  const key32 = await resolveFamilyKey(env);
  if (!account || !key32) {
    return { ran: false, reason: "fcm_or_key_missing" };
  }

  try {
    // Store ONLY non-sensitive watermark/backoff/heartbeat state (never persist Tuya accessToken on disk!)
    const cronState = await loadTuyaCronState(env);
    const nowStartMs = Date.now();
    if (cronState.quotaBackoffUntilMs > nowStartMs) {
      return {
        ran: false,
        triggered: false,
        reason: "tuya_quota_backoff",
        code: cronState.lastErrCode,
      };
    }
    // Economy Mode: skip Tuya REST cron completely (0 API calls/day!) while PRIMARY phone's Pulsar WSS is alive!
    if (
      cronState.primaryPulsarSeenAtMs > 0 &&
      nowStartMs - cronState.primaryPulsarSeenAtMs <= PRIMARY_PULSAR_FRESH_MS
    ) {
      return {
        ran: false,
        triggered: false,
        reason: "primary_pulsar_online",
      };
    }
    const lastTsMs = cronState.lastTsMs;

    let token = await fetchTuyaAccessToken(endpoint, accessId, accessSecret, false, fetchFn, env);
    if (!token) {
      return { ran: true, triggered: false, reason: "tuya_token_failed" };
    }

    const shadowPath = `/v2.0/cloud/thing/${encodeURIComponent(deviceId)}/shadow/properties?codes=initiative_message,doorbell_pic,doorbell_active,alarm_message,movement_detect_pic,pir_state`;
    let shadowResp = await tuyaSignedGet(endpoint, accessId, accessSecret, shadowPath, token, fetchFn);

    // Handle Tuya HTTP-200 token expiration/revocation (code 1010) immediately instead of stalling 2 hours!
    if (shadowResp?.success === false && Number(shadowResp?.code) === 1010) {
      token = await fetchTuyaAccessToken(endpoint, accessId, accessSecret, true, fetchFn, env);
      if (!token) {
        return { ran: true, triggered: false, reason: "tuya_token_refresh_failed" };
      }
      shadowResp = await tuyaSignedGet(endpoint, accessId, accessSecret, shadowPath, token, fetchFn);
    }

    if (shadowResp?.success === false) {
      const errCode = Number(shadowResp?.code || 0) || 0;
      const nowErrMs = Date.now();
      if (TUYA_QUOTA_ERROR_CODES.has(errCode)) {
        await saveTuyaCronState(env, {
          ...cronState,
          quotaBackoffUntilMs: nowErrMs + TUYA_QUOTA_BACKOFF_MS,
          lastErrCode: errCode,
          lastErrAtMs: nowErrMs,
        });
        return { ran: true, triggered: false, reason: "tuya_quota_exhausted", code: errCode };
      }
      return { ran: true, triggered: false, reason: "tuya_shadow_error", code: errCode };
    }

    const nowMs = Date.now();
    const trigger = extractLatestTuyaShadowTrigger(shadowResp);
    let triggered = false;
    let nextLastTs = lastTsMs;

    // On first run, seed watermark without firing a stale historical alert
    if (trigger && lastTsMs === 0) {
      nextLastTs = trigger.tsMs;
    } else if (trigger && trigger.tsMs > lastTsMs && nowMs - trigger.tsMs <= TUYA_CRON_TRIGGER_WINDOW_MS) {
      nextLastTs = trigger.tsMs;
      const ageMs = Math.max(0, nowMs - trigger.tsMs);
      // NEVER disguise an older (>55s) doorbell ring as a live incoming call!
      // Emit "missed_ring" carrying the true original trigger timestamp inside eventId (`cf_mr_<tsMs>`).
      let wakeEv = trigger.ev;
      let wakeTs = trigger.tsMs;
      let wakeId = `cf_${trigger.tsMs}`;
      if (trigger.ev === "ring" && ageMs > TUYA_LIVE_RING_MAX_AGE_MS) {
        wakeEv = "missed_ring";
        wakeTs = nowMs;
        wakeId = `cf_mr_${trigger.tsMs}`;
      } else if (Math.abs(nowMs - trigger.tsMs) > 85_000) {
        wakeTs = nowMs;
      }
      const wire = await encryptWakePayload(
        wakeEv,
        wakeTs,
        wakeId,
        "relay",
        key32
      );
      await broadcastOpaqueSdcm({
        account,
        kv: env.FCM_KV,
        wireSdcm: wire,
        targetRole: "viewers",
        fetchFn,
      });
      triggered = true;
    } else if (trigger && trigger.tsMs > lastTsMs) {
      nextLastTs = trigger.tsMs;
    }

    const hadErrorState = cronState.quotaBackoffUntilMs > 0 || cronState.lastErrCode !== 0;
    if (nextLastTs !== lastTsMs || hadErrorState) {
      await saveTuyaCronState(env, {
        ...cronState,
        lastTsMs: nextLastTs,
        quotaBackoffUntilMs: 0,
        lastErrCode: 0,
        lastErrAtMs: 0,
      });
    }
    return { ran: true, triggered };
  } finally {
    key32.fill(0);
  }
}

// ==================== HTTP ROUTER & SECURITY HEADERS ====================

function jsonResponse(status, payload) {
  return new Response(JSON.stringify(payload), {
    status,
    headers: {
      "content-type": "application/json; charset=utf-8",
      "cache-control": "no-store",
      "x-content-type-options": "nosniff",
      "referrer-policy": "no-referrer",
    },
  });
}

function checkRateLimit(clientKey, bucket, maxCount, windowMs) {
  const now = Date.now();
  const mapKey = `${bucket}:${clientKey}`;
  if (rateBuckets.size > MAX_RATE_BUCKETS && !rateBuckets.has(mapKey)) {
    const oldestKey = rateBuckets.keys().next().value;
    if (oldestKey) rateBuckets.delete(oldestKey);
  }
  const prev = rateBuckets.get(mapKey) || [];
  const fresh = prev.filter((ts) => now - ts < windowMs);
  if (fresh.length >= maxCount) {
    rateBuckets.set(mapKey, fresh);
    return false;
  }
  fresh.push(now);
  rateBuckets.set(mapKey, fresh);
  return true;
}

async function readJsonBodyBounded(request, maxBytes = 8192) {
  const contentLen = Number(request.headers.get("content-length") || 0);
  if (Number.isFinite(contentLen) && contentLen > maxBytes) {
    return { ok: false, status: 413, error: "حجم الطلب يتجاوز الحد المسموح" };
  }
  const buf = await request.arrayBuffer();
  if (buf.byteLength > maxBytes) {
    return { ok: false, status: 413, error: "حجم الطلب يتجاوز الحد المسموح" };
  }
  try {
    const text = textDecoder.decode(buf);
    const data = text.trim() ? JSON.parse(text) : {};
    return { ok: true, data };
  } catch {
    return { ok: false, status: 400, error: "صيغة البيانات غير صالحة" };
  }
}

export async function handleRequest(request, env, fetchFn = fetch) {
  const url = new URL(request.url);
  const path = url.pathname.replace(/\/+$/, "") || "/";
  const method = request.method.toUpperCase();

  // Lightweight unauthenticated health probe (reveals ZERO secrets, ZERO project IDs, ZERO device counts)
  if (method === "GET" && (path === "/health" || path === "/")) {
    return jsonResponse(200, {
      ok: true,
      service: "smartdoorcam-fcm-relay",
      zero_knowledge: true,
    });
  }

  const clientIp =
    request.headers.get("cf-connecting-ip") ||
    request.headers.get("x-forwarded-for")?.split(",")[0]?.trim() ||
    "client";

  // Strictly require Bearer RELAY_API_TOKEN for ALL /api/fcm/* routes (never query params!)
  const configuredToken =
    typeof env?.RELAY_API_TOKEN === "string" ? env.RELAY_API_TOKEN.trim() : "";
  if (configuredToken.length < 16) {
    return jsonResponse(503, {
      ok: false,
      error: "رمز الوصول للوسيط غير مهيأ على الخادم السحابي",
    });
  }
  const authHeader = request.headers.get("authorization") || "";
  const providedToken = authHeader.startsWith("Bearer ")
    ? authHeader.slice(7).trim()
    : "";
  if (!(await timingSafeEqualStrings(providedToken, configuredToken))) {
    if (!checkRateLimit(clientIp, "auth_fail", 20, 60_000)) {
      return jsonResponse(429, { ok: false, error: "محاولات مصادقة كثيرة — حاول لاحقاً" });
    }
    return jsonResponse(401, { ok: false, error: "رمز الوصول غير صالح" });
  }

  if (!env?.FCM_KV) {
    return jsonResponse(503, {
      ok: false,
      error: "مساحة التخزين السحابية غير مرتبطة بعد",
    });
  }

  if (method === "GET" && path === "/api/fcm/status") {
    if (!checkRateLimit(clientIp, "fcm_status", 30, 60_000)) {
      return jsonResponse(429, { ok: false, error: "عدد الطلبات كثير — حاول بعد دقيقة" });
    }
    const account = await parseServiceAccount(env?.FIREBASE_SERVICE_ACCOUNT_JSON);
    const key32 = await resolveFamilyKey(env);
    let fp = "";
    if (key32) {
      try {
        fp = await keyFingerprintShort(key32);
      } finally {
        key32.fill(0);
      }
    }
    const devices = await loadDevices(env.FCM_KV);
    const primaryCount = devices.filter((d) => d.role === "primary").length;
    const tuyaCronConfigured = Boolean(
      (env?.TUYA_ACCESS_ID || "").trim() &&
        (env?.TUYA_ACCESS_SECRET || "").trim() &&
        (env?.TUYA_DEVICE_ID || "").trim()
    );
    let facesVaultReady = false;
    let facesVaultUpdatedAt = 0;
    const rawFacesMeta = await env.FCM_KV.get(KV_FACES_META_KEY);
    if (rawFacesMeta) {
      try {
        const parsedMeta = JSON.parse(rawFacesMeta);
        if (parsedMeta?.sha256) {
          facesVaultReady = true;
          facesVaultUpdatedAt = Number(parsedMeta.updated_at || 0);
        }
      } catch {
        // ignore corrupt meta
      }
    }
    const cronState = await loadTuyaCronState(env);
    const nowStatusMs = Date.now();
    const tuyaQuotaExhausted =
      cronState.quotaBackoffUntilMs > nowStatusMs &&
      TUYA_QUOTA_ERROR_CODES.has(cronState.lastErrCode);
    const primaryPulsarOnline =
      cronState.primaryPulsarSeenAtMs > 0 &&
      nowStatusMs - cronState.primaryPulsarSeenAtMs <= PRIMARY_PULSAR_FRESH_MS;
    return jsonResponse(200, {
      ok: true,
      configured: account !== null,
      project_id: account?.projectId || "",
      family_key_ready: Boolean(fp),
      key_fingerprint: fp,
      device_count: devices.length,
      primary_count: primaryCount,
      tuya_cron_configured: tuyaCronConfigured,
      tuya_quota_exhausted: tuyaQuotaExhausted,
      tuya_last_error_code: cronState.lastErrCode,
      tuya_quota_backoff_until_ms: cronState.quotaBackoffUntilMs,
      primary_pulsar_online: primaryPulsarOnline,
      primary_pulsar_seen_at_ms: cronState.primaryPulsarSeenAtMs,
      faces_vault_ready: facesVaultReady,
      faces_vault_updated_at: facesVaultUpdatedAt,
      relay_only: true,
      provider: "cloudflare_worker",
    });
  }

  if (method === "POST" && path === "/api/fcm/primary-heartbeat") {
    if (!checkRateLimit(clientIp, "fcm_heartbeat", 30, 60_000)) {
      return jsonResponse(429, { ok: false, error: "عدد الطلبات كثير — حاول بعد دقيقة" });
    }
    const bodyRes = await readJsonBodyBounded(request, 1024);
    if (!bodyRes.ok) {
      return jsonResponse(bodyRes.status, { ok: false, error: bodyRes.error });
    }
    const pulsarConnected = bodyRes.data?.pulsar_connected !== false;
    const hubRes = await callCamHub(env, "primary_heartbeat", {
      pulsar_connected: pulsarConnected,
    }).catch(() => null);
    if (hubRes?.status === 200) {
      return jsonResponse(200, hubRes.data);
    }
    return jsonResponse(200, {
      ok: true,
      primary_pulsar_online: pulsarConnected,
      primary_pulsar_seen_at_ms: pulsarConnected ? Date.now() : 0,
    });
  }

  if (method === "POST" && path === "/api/fcm/register") {
    if (!checkRateLimit(clientIp, "fcm_mgmt", 15, 60_000)) {
      return jsonResponse(429, { ok: false, error: "عدد الطلبات كثير — حاول بعد دقيقة" });
    }
    const bodyRes = await readJsonBodyBounded(request, 4096);
    if (!bodyRes.ok) {
      return jsonResponse(bodyRes.status, { ok: false, error: bodyRes.error });
    }
    const token = bodyRes.data?.token;
    if (!isValidFcmDeviceToken(token)) {
      return jsonResponse(400, { ok: false, error: "رمز الإشعارات المرسل غير صالح" });
    }
    const { count, primaryCount } = await registerDeviceInKv(
      env.FCM_KV,
      token,
      bodyRes.data?.role,
      bodyRes.data?.label,
      Math.floor(Date.now() / 1000)
    );
    const key32 = await resolveFamilyKey(env);
    let fp = "";
    if (key32) {
      try {
        fp = await keyFingerprintShort(key32);
      } finally {
        key32.fill(0);
      }
    }
    const tuyaCronConfigured = Boolean(
      (env?.TUYA_ACCESS_ID || "").trim() &&
        (env?.TUYA_ACCESS_SECRET || "").trim() &&
        (env?.TUYA_DEVICE_ID || "").trim()
    );
    return jsonResponse(200, {
      ok: true,
      device_count: count,
      primary_count: primaryCount,
      key_fingerprint: fp,
      tuya_cron_configured: tuyaCronConfigured,
    });
  }

  if (method === "POST" && path === "/api/fcm/unregister") {
    if (!checkRateLimit(clientIp, "fcm_mgmt", 15, 60_000)) {
      return jsonResponse(429, { ok: false, error: "عدد الطلبات كثير — حاول بعد دقيقة" });
    }
    const bodyRes = await readJsonBodyBounded(request, 2048);
    if (!bodyRes.ok) {
      return jsonResponse(bodyRes.status, { ok: false, error: bodyRes.error });
    }
    const token = typeof bodyRes.data?.token === "string" ? bodyRes.data.token.trim() : "";
    if (!token) {
      return jsonResponse(400, { ok: false, error: "رمز الجهاز مفقود" });
    }
    const removed = await unregisterDeviceInKv(env.FCM_KV, token);
    return jsonResponse(200, { ok: true, removed });
  }

  if (method === "POST" && path === "/api/fcm/key") {
    if (!checkRateLimit(clientIp, "fcm_mgmt", 15, 60_000)) {
      return jsonResponse(429, { ok: false, error: "عدد الطلبات كثير — حاول بعد دقيقة" });
    }
    const bodyRes = await readJsonBodyBounded(request, 2048);
    if (!bodyRes.ok) {
      return jsonResponse(bodyRes.status, { ok: false, error: bodyRes.error });
    }
    const keyBytes = base64ToBytes(bodyRes.data?.key_b64);
    if (!keyBytes || keyBytes.length !== KEY_BYTES_LEN) {
      return jsonResponse(400, { ok: false, error: "صيغة المفتاح العائلي غير صالحة" });
    }
    try {
      const fp = await keyFingerprintShort(keyBytes);
      const sealed = await sealFamilyKeyForKv(keyBytes, configuredToken);
      await env.FCM_KV.put(KV_SEALED_FAMILY_KEY, sealed);
      return jsonResponse(200, { ok: true, key_fingerprint: fp });
    } finally {
      keyBytes.fill(0);
    }
  }

  if (method === "POST" && path === "/api/fcm/photo") {
    if (!checkRateLimit(clientIp, "fcm_photo_up", 30, 60_000)) {
      return jsonResponse(429, { ok: false, error: "تم تجاوز حد رفع اللقطات المشفّرة مؤقتاً" });
    }
    const bodyRes = await readJsonBodyBounded(request, MAX_PHOTO_WIRE_BYTES + 2048);
    if (!bodyRes.ok) {
      return jsonResponse(bodyRes.status, { ok: false, error: bodyRes.error });
    }
    const data = bodyRes.data;
    if (!data || typeof data !== "object" || Array.isArray(data)) {
      return jsonResponse(400, { ok: false, error: "صيغة الطلب غير صالحة" });
    }
    for (const k of Object.keys(data)) {
      if (k !== "id" && k !== "sdcp") {
        return jsonResponse(400, { ok: false, error: "يُسمح فقط بالمعرّف والبيانات المشفّرة" });
      }
    }
    const id = typeof data.id === "string" ? data.id.trim() : "";
    const sdcp = typeof data.sdcp === "string" ? data.sdcp.trim() : "";
    if (!SAFE_PHOTO_ID_RE.test(id)) {
      return jsonResponse(400, { ok: false, error: "معرّف الحدث غير صالح" });
    }
    if (
      !sdcp.startsWith(PHOTO_WIRE_PREFIX) ||
      sdcp.length > MAX_PHOTO_WIRE_BYTES ||
      sdcp.length < PHOTO_WIRE_PREFIX.length + 48
    ) {
      return jsonResponse(400, { ok: false, error: "صيغة اللقطة المشفّرة غير صالحة" });
    }
    const b64Part = sdcp.slice(PHOTO_WIRE_PREFIX.length);
    if (!/^[A-Za-z0-9+/]+={0,2}$/.test(b64Part) || b64Part.length % 4 !== 0) {
      return jsonResponse(400, { ok: false, error: "ترميز اللقطة المشفّرة غير صالح" });
    }
    // Store ONLY opaque AES-256-GCM ciphertext with short 120s auto-expiration TTL (Worker NEVER decrypts!).
    // Prefer Durable Object RAM store (ZERO KV/SQLite writes) so bursty room/door photos never hit KV's 1k/day cap.
    const hubPut = await callCamHub(env, "photo_put", { id, sdcp }).catch(() => null);
    if (hubPut?.status === 200) {
      return jsonResponse(200, hubPut.data);
    }
    const entry = JSON.stringify({ id, sdcp, ts: Date.now() });
    const latestKey = isCamNodePhotoId(id) ? KV_PHOTO_LATEST_CAM_KEY : KV_PHOTO_LATEST_KEY;
    try {
      await env.FCM_KV.put(`${KV_PHOTO_PREFIX}${id}`, entry, { expirationTtl: PHOTO_TTL_SEC });
      await env.FCM_KV.put(latestKey, entry, { expirationTtl: PHOTO_TTL_SEC });
    } catch {
      return jsonResponse(503, { ok: false, error: "تعذر حفظ اللقطة مؤقتاً — حاول لاحقاً" });
    }
    return jsonResponse(200, { ok: true, id, ttl_sec: PHOTO_TTL_SEC });
  }

  if (method === "GET" && path === "/api/fcm/photo") {
    if (!checkRateLimit(clientIp, "fcm_photo_get", 60, 60_000)) {
      return jsonResponse(429, { ok: false, error: "عدد الطلبات كثير — حاول بعد دقيقة" });
    }
    const rawId = (url.searchParams.get("id") || "").trim();
    const allowLatest = url.searchParams.get("allow_latest") === "1";
    if (rawId && rawId !== "latest" && !SAFE_PHOTO_ID_RE.test(rawId)) {
      return jsonResponse(400, { ok: false, error: "معرّف الحدث غير صالح" });
    }
    const hubGet = await callCamHub(env, "photo_get", {
      id: rawId,
      allow_latest: allowLatest,
    }).catch(() => null);
    if (hubGet?.status === 200) {
      return jsonResponse(200, hubGet.data);
    }
    let rawRecord = null;
    if (rawId && rawId !== "latest") {
      rawRecord = await env.FCM_KV.get(`${KV_PHOTO_PREFIX}${rawId}`);
    }
    if (!rawRecord && (allowLatest || rawId === "latest")) {
      const latestKey = isCamNodePhotoId(rawId) ? KV_PHOTO_LATEST_CAM_KEY : KV_PHOTO_LATEST_KEY;
      const latestRaw = await env.FCM_KV.get(latestKey);
      if (latestRaw) {
        try {
          const parsedLatest = JSON.parse(latestRaw);
          if (parsedLatest?.ts && Date.now() - Number(parsedLatest.ts) <= PHOTO_LATEST_MAX_AGE_MS) {
            rawRecord = latestRaw;
          }
        } catch {
          rawRecord = null;
        }
      }
    }
    if (!rawRecord) {
      return jsonResponse(404, { ok: false, error: "not_found" });
    }
    try {
      const parsed = JSON.parse(rawRecord);
      return jsonResponse(200, {
        ok: true,
        id: String(parsed.id || rawId),
        sdcp: String(parsed.sdcp || ""),
        ts: Number(parsed.ts || 0),
      });
    } catch {
      return jsonResponse(404, { ok: false, error: "not_found" });
    }
  }

  if (method === "POST" && path === "/api/fcm/faces") {
    if (!checkRateLimit(clientIp, "fcm_faces_up", 15, 60_000)) {
      return jsonResponse(429, { ok: false, error: "تم تجاوز حد رفع مزامنة الوجوه مؤقتاً" });
    }
    const bodyRes = await readJsonBodyBounded(request, MAX_FACES_WIRE_BYTES + 4096);
    if (!bodyRes.ok) {
      return jsonResponse(bodyRes.status, { ok: false, error: bodyRes.error });
    }
    const data = bodyRes.data;
    if (!data || typeof data !== "object" || Array.isArray(data)) {
      return jsonResponse(400, { ok: false, error: "صيغة الطلب غير صالحة" });
    }
    for (const k of Object.keys(data)) {
      if (k !== "sdcfs" && k !== "rev") {
        return jsonResponse(400, { ok: false, error: "يُسمح فقط بحزمة الوجوه المشفّرة طرفياً" });
      }
    }
    const sdcfs = typeof data.sdcfs === "string" ? data.sdcfs.trim() : "";
    if (
      !sdcfs.startsWith(FACES_WIRE_PREFIX) ||
      sdcfs.length > MAX_FACES_WIRE_BYTES ||
      sdcfs.length < FACES_WIRE_PREFIX.length + 64
    ) {
      return jsonResponse(400, { ok: false, error: "صيغة حزمة الوجوه المشفّرة غير صالحة" });
    }
    const b64Part = sdcfs.slice(FACES_WIRE_PREFIX.length);
    if (!/^[A-Za-z0-9+/]+={0,2}$/.test(b64Part) || b64Part.length % 4 !== 0) {
      return jsonResponse(400, { ok: false, error: "ترميز حزمة الوجوه المشفّرة غير صالح" });
    }
    const nowMs = Date.now();
    const rawRev = Number(data.rev);
    const rev = Number.isFinite(rawRev) && rawRev > 0 ? Math.trunc(rawRev) : nowMs;
    const wireBytes = textEncoder.encode(sdcfs);
    const sha256 = bytesToHexLower(await sha256Bytes(wireBytes));
    const meta = {
      sha256,
      rev,
      updated_at: nowMs,
      size_bytes: wireBytes.length,
    };
    // Durable Zero-Knowledge E2EE vault: Worker NEVER holds the local sync passphrase and NEVER decrypts!
    await env.FCM_KV.put(KV_FACES_VAULT_KEY, sdcfs);
    await env.FCM_KV.put(KV_FACES_META_KEY, JSON.stringify(meta));
    return jsonResponse(200, { ok: true, ...meta });
  }

  if (method === "GET" && path === "/api/fcm/faces") {
    if (!checkRateLimit(clientIp, "fcm_faces_get", 60, 60_000)) {
      return jsonResponse(429, { ok: false, error: "عدد الطلبات كثير — حاول بعد دقيقة" });
    }
    const metaOnly = url.searchParams.get("meta") === "1";
    const ifNoneMatch = (url.searchParams.get("if_none_match") || "").trim().toLowerCase();
    const rawMeta = await env.FCM_KV.get(KV_FACES_META_KEY);
    if (!rawMeta) {
      return jsonResponse(404, { ok: false, error: "not_found" });
    }
    let meta;
    try {
      meta = JSON.parse(rawMeta);
    } catch {
      return jsonResponse(404, { ok: false, error: "not_found" });
    }
    const sha256 = typeof meta?.sha256 === "string" ? meta.sha256 : "";
    const rev = Number(meta?.rev || 0);
    const updatedAt = Number(meta?.updated_at || 0);
    const sizeBytes = Number(meta?.size_bytes || 0);
    if (!sha256) {
      return jsonResponse(404, { ok: false, error: "not_found" });
    }
    if (metaOnly) {
      return jsonResponse(200, {
        ok: true,
        sha256,
        rev,
        updated_at: updatedAt,
        size_bytes: sizeBytes,
      });
    }
    if (ifNoneMatch && SAFE_SHA256_RE.test(ifNoneMatch) && ifNoneMatch === sha256) {
      return jsonResponse(200, {
        ok: true,
        unchanged: true,
        sha256,
        rev,
        updated_at: updatedAt,
        size_bytes: sizeBytes,
      });
    }
    const sdcfs = await env.FCM_KV.get(KV_FACES_VAULT_KEY);
    if (!sdcfs) {
      return jsonResponse(404, { ok: false, error: "not_found" });
    }
    return jsonResponse(200, {
      ok: true,
      unchanged: false,
      sdcfs,
      sha256,
      rev,
      updated_at: updatedAt,
      size_bytes: sizeBytes,
    });
  }

  if (method === "DELETE" && path === "/api/fcm/faces") {
    if (!checkRateLimit(clientIp, "fcm_faces_del", 10, 60_000)) {
      return jsonResponse(429, { ok: false, error: "عدد الطلبات كثير — حاول بعد دقيقة" });
    }
    await env.FCM_KV.delete(KV_FACES_VAULT_KEY);
    await env.FCM_KV.delete(KV_FACES_META_KEY);
    return jsonResponse(200, { ok: true, deleted: true });
  }

  if (method === "POST" && path === "/api/fcm/wake") {
    if (!checkRateLimit(clientIp, "fcm_wake", 30, 60_000)) {
      return jsonResponse(429, { ok: false, error: "تم تجاوز حد إرسال التنبيهات مؤقتاً" });
    }
    const bodyRes = await readJsonBodyBounded(request, 4096);
    if (!bodyRes.ok) {
      return jsonResponse(bodyRes.status, { ok: false, error: bodyRes.error });
    }
    const checked = validateWakeRequestObject(bodyRes.data);
    if (!checked.ok) {
      return jsonResponse(400, { ok: false, error: checked.error });
    }
    const account = await parseServiceAccount(env?.FIREBASE_SERVICE_ACCOUNT_JSON);
    const summary = await broadcastOpaqueSdcm({
      account,
      kv: env.FCM_KV,
      wireSdcm: checked.sdcm,
      excludeToken: checked.excludeToken,
      targetRole: checked.targetRole,
      fetchFn,
    });
    const code = summary.ok ? 200 : summary.upstream_error ? 502 : 400;
    return jsonResponse(code, summary);
  }

  if (method === "POST" && path === "/api/fcm/test") {
    if (!checkRateLimit(clientIp, "fcm_test", 3, 60_000)) {
      return jsonResponse(429, { ok: false, error: "انتظر دقيقة قبل إرسال اختبار آخر" });
    }
    const key32 = await resolveFamilyKey(env);
    if (!key32) {
      return jsonResponse(400, {
        ok: false,
        message: "المفتاح العائلي غير مزامن مع الوسيط بعد — اضغط «مزامنة التسجيل» على الهاتف الرئيسي أولاً",
      });
    }
    try {
      const account = await parseServiceAccount(env?.FIREBASE_SERVICE_ACCOUNT_JSON);
      const nowMs = Date.now();
      const wireSdcm = await encryptWakePayload(
        "ring",
        nowMs,
        `test_${nowMs}`,
        "test",
        key32
      );
      const summary = await broadcastOpaqueSdcm({
        account,
        kv: env.FCM_KV,
        wireSdcm,
        fetchFn,
      });
      const code = summary.ok ? 200 : summary.upstream_error ? 502 : 400;
      return jsonResponse(code, summary);
    } finally {
      key32.fill(0);
    }
  }

  // ==================== ZERO-KNOWLEDGE CAMERA NODE E2EE SIGNALING (SDCSIG1:) ====================
  const validateOpaqueSdcSig = (wire) => {
    if (typeof wire !== "string") return false;
    const trimmed = wire.trim();
    if (!trimmed.startsWith(SIG_WIRE_PREFIX)) return false;
    if (textEncoder.encode(trimmed).length > MAX_SIG_WIRE_BYTES) return false;
    const decoded = base64ToBytes(trimmed.slice(SIG_WIRE_PREFIX.length));
    return !!(decoded && decoded.length >= IV_BYTES_LEN + 1 + TAG_BYTES_LEN);
  };

  // Prefer Durable Object hub (in-memory signaling, zero KV writes) when bound; KV path kept as legacy fallback.
  const camHub = getCamHubStub(env);
  const camHubCall = async (op, payload) => {
    const res = await callCamHub(env, op, payload);
    return jsonResponse(res.status, res.data);
  };

  if (method === "POST" && path === "/api/camnode/signal") {
    if (!checkRateLimit(clientIp, "camnode_sig_post", 120, 60_000)) {
      return jsonResponse(429, { ok: false, error: "عدد الطلبات كثير" });
    }
    const bodyRes = await readJsonBodyBounded(request, MAX_SIG_WIRE_BYTES + 1024);
    if (!bodyRes.ok) {
      return jsonResponse(bodyRes.status, { ok: false, error: bodyRes.error });
    }
    const sid = sanitizeShortToken(bodyRes.data?.session_id, 48);
    const fromRole = bodyRes.data?.from === "camera" ? "camera" : bodyRes.data?.from === "viewer" ? "viewer" : "";
    const seq = Number.isInteger(bodyRes.data?.seq) && bodyRes.data.seq >= 0 && bodyRes.data.seq <= 1000 ? bodyRes.data.seq : -1;
    const sdcsig = typeof bodyRes.data?.sdcsig === "string" ? bodyRes.data.sdcsig.trim() : "";
    if (!sid || !fromRole || seq < 0 || !validateOpaqueSdcSig(sdcsig)) {
      return jsonResponse(400, { ok: false, error: "حمولة إشارة غير صالحة" });
    }
    if (camHub) {
      return camHubCall("signal_put", { session_id: sid, from: fromRole, seq, sdcsig });
    }
    const key = `${KV_CAM_SIG_PREFIX}${sid}:${fromRole}:${String(seq).padStart(4, "0")}`;
    await env.FCM_KV.put(key, sdcsig, { expirationTtl: SIG_TTL_SEC });
    if (fromRole === "viewer" && seq === 0) {
      await env.FCM_KV.put(
        KV_CAM_SIG_PENDING_KEY,
        JSON.stringify({ session_id: sid, ts: Date.now() }),
        { expirationTtl: SIG_TTL_SEC }
      );
    }
    return jsonResponse(200, { ok: true, session_id: sid, from: fromRole, seq });
  }

  if (method === "GET" && path === "/api/camnode/signal") {
    if (!checkRateLimit(clientIp, "camnode_sig_get", 240, 60_000)) {
      return jsonResponse(429, { ok: false, error: "عدد الطلبات كثير" });
    }
    const mode = url.searchParams.get("mode") || "";
    if (mode === "pending" && camHub) {
      return camHubCall("pending_get", {});
    }
    if (mode === "pending") {
      const rawPending = await env.FCM_KV.get(KV_CAM_SIG_PENDING_KEY);
      if (!rawPending) return jsonResponse(200, { ok: true, pending: null });
      try {
        const parsed = JSON.parse(rawPending);
        const ageMs = Math.max(0, Date.now() - Number(parsed?.ts || 0));
        return jsonResponse(200, { ok: true, pending: { ...parsed, age_ms: ageMs } });
      } catch {
        return jsonResponse(200, { ok: true, pending: null });
      }
    }
    const sid = sanitizeShortToken(url.searchParams.get("session_id") || "", 48);
    const fromRole = url.searchParams.get("from") === "camera" ? "camera" : url.searchParams.get("from") === "viewer" ? "viewer" : "";
    const parsedSince = parseInt(url.searchParams.get("since_seq") || "-1", 10);
    const sinceSeq = Math.max(-1, Math.min(1000, Number.isNaN(parsedSince) ? -1 : parsedSince));
    if (!sid || !fromRole) {
      return jsonResponse(400, { ok: false, error: "معرّف الجلسة مطلوب" });
    }
    if (camHub) {
      return camHubCall("signal_get", { session_id: sid, from: fromRole, since_seq: sinceSeq });
    }
    const prefix = `${KV_CAM_SIG_PREFIX}${sid}:${fromRole}:`;
    // Direct parallel KV.get(sinceSeq+1 .. sinceSeq+20) avoids Cloudflare KV.list() eventual-consistency lag!
    const startSeq = sinceSeq + 1;
    const probeSeqs = [];
    for (let s = startSeq; s < startSeq + 20 && s <= 1000; s++) {
      probeSeqs.push(s);
    }
    const vals = await Promise.all(
      probeSeqs.map((s) => env.FCM_KV.get(`${prefix}${String(s).padStart(4, "0")}`))
    );
    const items = [];
    for (let i = 0; i < probeSeqs.length; i++) {
      if (vals[i]) items.push({ seq: probeSeqs[i], sdcsig: vals[i] });
    }
    return jsonResponse(200, { ok: true, session_id: sid, from: fromRole, items });
  }

  if (method === "POST" && path === "/api/camnode/status") {
    if (!checkRateLimit(clientIp, "camnode_status_post", 60, 60_000)) {
      return jsonResponse(429, { ok: false, error: "عدد الطلبات كثير" });
    }
    const bodyRes = await readJsonBodyBounded(request, 8192);
    if (!bodyRes.ok) {
      return jsonResponse(bodyRes.status, { ok: false, error: bodyRes.error });
    }
    const sdcsig = typeof bodyRes.data?.sdcsig === "string" ? bodyRes.data.sdcsig.trim() : "";
    if (!validateOpaqueSdcSig(sdcsig)) {
      return jsonResponse(400, { ok: false, error: "حالة غير صالحة" });
    }
    if (camHub) {
      return camHubCall("status_put", { sdcsig });
    }
    await env.FCM_KV.put(
      KV_CAM_STATUS_KEY,
      JSON.stringify({ sdcsig, updated_at: Date.now() }),
      { expirationTtl: CAM_STATUS_TTL_SEC }
    );
    return jsonResponse(200, { ok: true, updated_at: Date.now() });
  }

  if (method === "GET" && path === "/api/camnode/status") {
    if (!checkRateLimit(clientIp, "camnode_status_get", 120, 60_000)) {
      return jsonResponse(429, { ok: false, error: "عدد الطلبات كثير" });
    }
    if (camHub) {
      return camHubCall("status_get", {});
    }
    const raw = await env.FCM_KV.get(KV_CAM_STATUS_KEY);
    if (!raw) return jsonResponse(200, { ok: true, online: false, sdcsig: null, updated_at: 0 });
    try {
      const parsed = JSON.parse(raw);
      const updatedAt = Number(parsed.updated_at || 0);
      const ageMs = updatedAt > 0 ? Math.max(0, Date.now() - updatedAt) : 0;
      return jsonResponse(200, {
        ok: true,
        online: true,
        sdcsig: parsed.sdcsig || null,
        updated_at: updatedAt,
        age_ms: ageMs,
      });
    } catch {
      return jsonResponse(200, { ok: true, online: false, sdcsig: null, updated_at: 0 });
    }
  }

  if (method === "POST" && path === "/api/camnode/reset") {
    if (!checkRateLimit(clientIp, "camnode_reset", 20, 60_000)) {
      return jsonResponse(429, { ok: false, error: "عدد الطلبات كثير" });
    }
    if (camHub) {
      return camHubCall("reset", {});
    }
    await env.FCM_KV.delete(KV_CAM_SIG_PENDING_KEY);
    return jsonResponse(200, { ok: true, reset: true, ts: Date.now() });
  }

  return jsonResponse(404, { ok: false, error: "المسار غير موجود" });
}

/**
 * Single-instance SQLite-backed Durable Object hub for Camera Node E2EE signaling, status,
 * ephemeral SDCP1 photo relay (RAM-only, 0 KV/SQLite writes), and Tuya cron watermark/backoff.
 * - Never decrypts anything: payloads stay opaque end-to-end.
 */
export class CamNodeHub {
  constructor(ctx, env) {
    this.ctx = ctx;
    this.env = env;
    this.signals = new Map(); // key -> { sdcsig, exp }
    this.photos = new Map(); // id -> { id, sdcp, ts, exp }
    this.latestDoorPhoto = null;
    this.latestCamPhoto = null;
    this.pending = null; // { session_id, ts, offer_sdcsig? }
    this.status = null; // { sdcsig, updated_at }
    this.tuyaToken = null; // RAM-only { token, cacheKey, expiresAtMs } — NEVER persisted to storage!
    this.cronState = { lastTsMs: 0, quotaBackoffUntilMs: 0, lastErrCode: 0, lastErrAtMs: 0, primaryPulsarSeenAtMs: 0 };
    this.lastStatusPersistAt = 0;
    this.lastHeartbeatPersistAt = 0;
    this.loadPromise = null;
    if (typeof ctx?.blockConcurrencyWhile === "function") {
      this.loadPromise = ctx.blockConcurrencyWhile(() => this.loadFromStorage());
    }
  }

  async loadFromStorage() {
    try {
      const [p, s, c] = await Promise.all([
        this.ctx.storage.get("pending"),
        this.ctx.storage.get("status"),
        this.ctx.storage.get("cron_state"),
      ]);
      if (p && typeof p === "object") {
        this.pending = p;
        // Restore viewer's initial seq=0 offer after DO eviction so waking camera still receives it
        if (p.session_id && p.offer_sdcsig && Number(p.ts || 0) > 0) {
          const key = `${p.session_id}:viewer:0000`;
          this.signals.set(key, {
            sdcsig: p.offer_sdcsig,
            exp: Number(p.ts) + SIG_TTL_SEC * 1000,
          });
        }
      }
      if (s && typeof s === "object") {
        this.status = s;
        this.lastStatusPersistAt = Number(s.updated_at || 0);
      }
      if (c && typeof c === "object") {
        this.cronState = {
          lastTsMs: Number(c.lastTsMs || 0) || 0,
          quotaBackoffUntilMs: Number(c.quotaBackoffUntilMs || 0) || 0,
          lastErrCode: Number(c.lastErrCode || 0) || 0,
          lastErrAtMs: Number(c.lastErrAtMs || 0) || 0,
          primaryPulsarSeenAtMs: Number(c.primaryPulsarSeenAtMs || 0) || 0,
        };
        this.lastHeartbeatPersistAt = this.cronState.primaryPulsarSeenAtMs;
      }
    } catch {
      // Storage unavailable — continue purely in memory
    }
  }

  async ensureLoaded() {
    if (!this.loadPromise) {
      this.loadPromise = this.loadFromStorage();
    }
    await this.loadPromise;
  }

  prunePhotos(now) {
    for (const [k, v] of this.photos) {
      if (v.exp <= now) this.photos.delete(k);
    }
    if (this.latestDoorPhoto && this.latestDoorPhoto.exp <= now) this.latestDoorPhoto = null;
    if (this.latestCamPhoto && this.latestCamPhoto.exp <= now) this.latestCamPhoto = null;
    // Cap RAM at 24 ephemeral photos (~3.4 MB worst case)
    if (this.photos.size > 24) {
      const overflow = this.photos.size - 24;
      let i = 0;
      for (const k of this.photos.keys()) {
        if (i++ >= overflow) break;
        this.photos.delete(k);
      }
    }
  }

  pruneSignals(now) {
    for (const [k, v] of this.signals) {
      if (v.exp <= now) this.signals.delete(k);
    }
    // Hard cap so a misbehaving client can never exhaust memory
    if (this.signals.size > 600) {
      const overflow = this.signals.size - 600;
      let i = 0;
      for (const k of this.signals.keys()) {
        if (i++ >= overflow) break;
        this.signals.delete(k);
      }
    }
  }

  reply(status, obj) {
    return new Response(JSON.stringify(obj), {
      status,
      headers: { "Content-Type": "application/json; charset=utf-8" },
    });
  }

  async fetch(request) {
    await this.ensureLoaded();
    const op = new URL(request.url).pathname.replace(/^\/+/, "");
    let body = {};
    try {
      body = await request.json();
    } catch {
      body = {};
    }
    const now = Date.now();
    this.pruneSignals(now);
    this.prunePhotos(now);

    if (op === "photo_put") {
      const id = typeof body.id === "string" ? body.id.trim() : "";
      const sdcp = typeof body.sdcp === "string" ? body.sdcp.trim() : "";
      const entry = { id, sdcp, ts: now, exp: now + PHOTO_TTL_SEC * 1000 };
      this.photos.set(id, entry);
      if (isCamNodePhotoId(id)) {
        this.latestCamPhoto = entry;
      } else {
        this.latestDoorPhoto = entry;
      }
      return this.reply(200, { ok: true, id, ttl_sec: PHOTO_TTL_SEC });
    }

    if (op === "photo_get") {
      const rawId = typeof body.id === "string" ? body.id.trim() : "";
      const allowLatest = Boolean(body.allow_latest);
      let entry = rawId && rawId !== "latest" ? this.photos.get(rawId) || null : null;
      if (!entry && (allowLatest || rawId === "latest")) {
        const candidate = isCamNodePhotoId(rawId) ? this.latestCamPhoto : this.latestDoorPhoto;
        if (candidate && now - candidate.ts <= PHOTO_LATEST_MAX_AGE_MS) {
          entry = candidate;
        }
      }
      if (!entry) {
        return this.reply(404, { ok: false, error: "not_found" });
      }
      return this.reply(200, { ok: true, id: entry.id, sdcp: entry.sdcp, ts: entry.ts });
    }

    if (op === "tuya_token_get") {
      const ck = typeof body.cacheKey === "string" ? body.cacheKey : "";
      const t = this.tuyaToken;
      if (t && t.cacheKey === ck && t.expiresAtMs > now + 60_000) {
        return this.reply(200, { ok: true, token: t.token, expiresAtMs: t.expiresAtMs });
      }
      return this.reply(404, { ok: false, error: "not_found" });
    }

    if (op === "tuya_token_put") {
      const tok = typeof body.token === "string" ? body.token.trim() : "";
      const ck = typeof body.cacheKey === "string" ? body.cacheKey : "";
      const exp = Number(body.expiresAtMs || 0);
      if (tok && ck && exp > now) {
        this.tuyaToken = { token: tok, cacheKey: ck, expiresAtMs: exp };
      }
      return this.reply(200, { ok: true });
    }

    if (op === "primary_heartbeat") {
      const online = body.pulsar_connected !== false;
      const nextSeen = online ? now : 0;
      const prevSeen = Number(this.cronState.primaryPulsarSeenAtMs || 0);
      this.cronState = { ...this.cronState, primaryPulsarSeenAtMs: nextSeen };
      const shouldPersist =
        !online ||
        prevSeen === 0 ||
        now - this.lastHeartbeatPersistAt >= PRIMARY_HEARTBEAT_PERSIST_INTERVAL_MS;
      if (shouldPersist) {
        this.lastHeartbeatPersistAt = nextSeen;
        try {
          await this.ctx.storage.put("cron_state", this.cronState);
        } catch {
          // non-fatal
        }
      }
      return this.reply(200, {
        ok: true,
        primary_pulsar_online: online,
        primary_pulsar_seen_at_ms: nextSeen,
      });
    }

    if (op === "cron_state_get") {
      return this.reply(200, { ok: true, state: this.cronState });
    }

    if (op === "cron_state_put") {
      this.cronState = {
        lastTsMs: Number(body.lastTsMs || 0) || 0,
        quotaBackoffUntilMs: Number(body.quotaBackoffUntilMs || 0) || 0,
        lastErrCode: Number(body.lastErrCode || 0) || 0,
        lastErrAtMs: Number(body.lastErrAtMs || 0) || 0,
        primaryPulsarSeenAtMs:
          body.primaryPulsarSeenAtMs !== undefined
            ? Number(body.primaryPulsarSeenAtMs || 0) || 0
            : Number(this.cronState.primaryPulsarSeenAtMs || 0) || 0,
      };
      try {
        await this.ctx.storage.put("cron_state", this.cronState);
      } catch {
        // non-fatal
      }
      return this.reply(200, { ok: true });
    }

    if (op === "signal_put") {
      const { session_id: sid, from, seq, sdcsig } = body;
      const key = `${sid}:${from}:${String(seq).padStart(4, "0")}`;
      this.signals.set(key, { sdcsig, exp: now + SIG_TTL_SEC * 1000 });
      if (from === "viewer" && seq === 0) {
        this.pending = { session_id: sid, ts: now, offer_sdcsig: sdcsig };
        try {
          await this.ctx.storage.put("pending", this.pending);
        } catch {
          // memory copy is enough while the hub is hot
        }
      }
      return this.reply(200, { ok: true, session_id: sid, from, seq });
    }

    if (op === "signal_get") {
      const { session_id: sid, from } = body;
      const sinceSeq = Number(body.since_seq ?? -1);
      const prefix = `${sid}:${from}:`;
      const items = [];
      for (const [k, v] of this.signals) {
        if (!k.startsWith(prefix)) continue;
        const seq = parseInt(k.slice(prefix.length), 10);
        if (Number.isInteger(seq) && seq > sinceSeq) items.push({ seq, sdcsig: v.sdcsig });
      }
      items.sort((a, b) => a.seq - b.seq);
      return this.reply(200, { ok: true, session_id: sid, from, items: items.slice(0, 40) });
    }

    if (op === "pending_get") {
      const p = this.pending;
      if (!p || now - Number(p.ts || 0) > SIG_TTL_SEC * 1000) {
        return this.reply(200, { ok: true, pending: null });
      }
      return this.reply(200, {
        ok: true,
        pending: {
          session_id: p.session_id,
          ts: Number(p.ts || 0),
          age_ms: Math.max(0, now - Number(p.ts || 0)),
        },
      });
    }

    if (op === "status_put") {
      this.status = { sdcsig: body.sdcsig, updated_at: now };
      if (now - this.lastStatusPersistAt >= CAM_STATUS_PERSIST_INTERVAL_MS) {
        this.lastStatusPersistAt = now;
        try {
          await this.ctx.storage.put("status", this.status);
        } catch {
          // non-fatal
        }
      }
      return this.reply(200, { ok: true, updated_at: now });
    }

    if (op === "status_get") {
      const s = this.status;
      const ageMs = s ? Math.max(0, now - Number(s.updated_at || 0)) : Infinity;
      if (!s || ageMs > CAM_STATUS_TTL_SEC * 1000) {
        return this.reply(200, { ok: true, online: false, sdcsig: null, updated_at: 0 });
      }
      return this.reply(200, {
        ok: true,
        online: true,
        sdcsig: s.sdcsig || null,
        updated_at: Number(s.updated_at || 0),
        age_ms: ageMs,
      });
    }

    if (op === "reset") {
      this.pending = null;
      this.signals.clear();
      try {
        await this.ctx.storage.delete("pending");
      } catch {
        // non-fatal
      }
      return this.reply(200, { ok: true, reset: true, ts: now });
    }

    return this.reply(404, { ok: false, error: "unknown op" });
  }
}

export default {
  async fetch(request, env, _ctx) {
    try {
      return await handleRequest(request, env, fetch);
    } catch {
      return jsonResponse(503, { ok: false, error: "الوسيط السحابي مشغول مؤقتاً — حاول لاحقاً" });
    }
  },
  async scheduled(_event, env, ctx) {
    ctx.waitUntil(runOptionalTuyaShadowCron(env, fetch).catch(() => {}));
  },
};
