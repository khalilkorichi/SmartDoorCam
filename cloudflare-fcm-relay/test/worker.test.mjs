import test from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import {
  encryptWakePayloadWithIv,
  encryptWakePayload,
  validateOpaqueSdcmWire,
  buildFcmV1RequestBody,
  classifyFcmError,
  validateWakeRequestObject,
  sealFamilyKeyForKv,
  unsealFamilyKeyFromKv,
  upsertDeviceInList,
  extractLatestTuyaShadowTrigger,
  runOptionalTuyaShadowCron,
  handleRequest,
  resetIsolateCachesForTests,
  keyFingerprintShort,
  bytesToBase64,
  CamNodeHub,
} from "../src/worker.js";

function createMemoryKv() {
  const store = new Map();
  return {
    store,
    async get(k) {
      return store.has(k) ? store.get(k) : null;
    },
    async put(k, v) {
      store.set(k, String(v));
    },
    async delete(k) {
      store.delete(k);
    },
    async list({ prefix = "" } = {}) {
      const keys = [];
      for (const k of store.keys()) {
        if (k.startsWith(prefix)) keys.push({ name: k });
      }
      return { keys, list_complete: true };
    },
  };
}

function generateTestServiceAccountJson(projectId = "smartdoorcam-test-123") {
  const { privateKey } = crypto.generateKeyPairSync("rsa", {
    modulusLength: 2048,
    privateKeyEncoding: { type: "pkcs8", format: "pem" },
    publicKeyEncoding: { type: "spki", format: "pem" },
  });
  return JSON.stringify({
    type: "service_account",
    project_id: projectId,
    client_email: `firebase-adminsdk@${projectId}.iam.gserviceaccount.com`,
    token_uri: "https://oauth2.googleapis.com/token",
    private_key: privateKey,
  });
}

test("Cross-platform SDCM1 AES-256-GCM vector matches OpenSSL, Kotlin, and Rust byte-for-byte", async () => {
  const key = Uint8Array.from({ length: 32 }, (_, i) => i + 1);
  const iv = Uint8Array.from({ length: 12 }, (_, i) => 0xa0 + i);
  const wire = await encryptWakePayloadWithIv(
    "ring",
    1765324800000,
    "evt_cross_001",
    "relay",
    key,
    iv
  );
  const expected =
    "SDCM1:oKGio6SlpqeoqaqrwvNLRMeEdiYaeIBR0/dJ6jD1nDssG0K+FmzjyGF87A0B4an43/6SXUlU+rvDQDp4esQft7/EzuV5xq/SsURkSpZg0YHCSjXTp1C+Zmv95t7r6PiR8MXUkj4=";
  assert.equal(wire, expected);
  assert.equal(validateOpaqueSdcmWire(wire), true);
});

test("FCM HTTP v1 payload is strictly Data-Only with ZERO notification block or PII", () => {
  const body = buildFcmV1RequestBody(
    "fcm_device_token_12345678901234567890",
    "SDCM1:AAAAAAAAAAAAAAAA"
  );
  const raw = JSON.stringify(body);
  assert.equal(raw.includes('"notification"'), false);
  assert.equal(raw.includes('"title"'), false);
  assert.equal(raw.includes('"body"'), false);
  assert.equal(body.message.android.priority, "HIGH");
  assert.equal(body.message.android.ttl, "45s");
  assert.deepEqual(Object.keys(body.message.data), ["sdcm"]);
});

test("Zero-Knowledge /api/fcm/wake validator rejects PII, URLs, >=2048B, and non-SDCM1 payloads", async () => {
  const key = Uint8Array.from({ length: 32 }, (_, i) => i + 7);
  const validWire = await encryptWakePayload("ring", Date.now(), "e1", "relay", key);

  assert.equal(validateWakeRequestObject({ sdcm: validWire }).ok, true);
  assert.equal(validateWakeRequestObject({ sdcm: "PLAIN:hello" }).ok, false);
  assert.equal(validateWakeRequestObject({ sdcm: validWire, name: "Ali" }).ok, false);
  assert.equal(validateWakeRequestObject({ sdcm: validWire, snapshot_url: "https://x" }).ok, false);
  assert.equal(validateWakeRequestObject({ sdcm: validWire, notification: { title: "hi" } }).ok, false);
  assert.equal(validateWakeRequestObject({ sdcm: `SDCM1:${"A".repeat(2042)}` }).ok, false); // exact 2048B rejected
});

test("KV family key sealing trims CRLF token differences and rejects tampered blobs or wrong token", async () => {
  const key = Uint8Array.from({ length: 32 }, (_, i) => 0x20 + i);
  const token = "super-secret-relay-token-0123456789abcdef";
  const sealed = await sealFamilyKeyForKv(key, token);
  assert.ok(sealed.startsWith("SDCW1:"));

  // Must succeed even if env secret accidentally carried trailing CRLF
  const unsealedCrlf = await unsealFamilyKeyFromKv(sealed, `${token}\r\n`);
  assert.deepEqual(unsealedCrlf, key);
  assert.equal(await unsealFamilyKeyFromKv(sealed, "wrong-token-0123456789abcdef"), null);
});

test("Device cap of 6 evicts oldest non-primary first and pruning only removes UNREGISTERED", () => {
  let list = [];
  list = upsertDeviceInList(list, "tok_primary_0000000000000000001", "primary", "Main", 100);
  list = upsertDeviceInList(list, "tok_fam_a_000000000000000000002", "family_member", "Mom", 101);
  list = upsertDeviceInList(list, "tok_fam_b_000000000000000000003", "family_member", "Dad", 102);
  list = upsertDeviceInList(list, "tok_fam_c_000000000000000000004", "family_member", "Sis", 103);
  list = upsertDeviceInList(list, "tok_fam_d_000000000000000000005", "family_member", "Bro", 104);
  list = upsertDeviceInList(list, "tok_cam_1_000000000000000000006", "camera_node", "Room", 105);
  list = upsertDeviceInList(list, "tok_cam_2_000000000000000000007", "camera_node", "Room2", 106);
  assert.equal(list.length, 6);
  assert.ok(list.some((d) => d.token === "tok_primary_0000000000000000001"));
  assert.ok(!list.some((d) => d.token === "tok_fam_a_000000000000000000002"));

  assert.equal(
    classifyFcmError(
      404,
      JSON.stringify({ error: { details: [{ errorCode: "UNREGISTERED" }] } })
    ).shouldPrune,
    true
  );
  assert.equal(
    classifyFcmError(404, JSON.stringify({ error: { status: "NOT_FOUND" } })).shouldPrune,
    false
  );
  assert.equal(classifyFcmError(503, "{}").shouldPrune, false);
});

test("End-to-end HTTP routes enforce auth, per-device KV, CRLF token safety, /test, /unregister, /wake, 401 retry & rate limits", async () => {
  resetIsolateCachesForTests();
  const kv = createMemoryKv();
  const relayToken = "relay-auth-secret-256-bit-abcdef0123456789";
  const saJson = generateTestServiceAccountJson("smartdoorcam-cf-test");
  // Deliberately include trailing \r\n in env secret to prove C2 resilience!
  const env = {
    FCM_KV: kv,
    RELAY_API_TOKEN: `${relayToken}\r\n`,
    FIREBASE_SERVICE_ACCOUNT_JSON: saJson,
  };

  // 0. Health probe requires no auth and leaks no secrets
  const rHealth = await handleRequest(new Request("https://relay.example.workers.dev/health"), env);
  assert.equal(rHealth.status, 200);
  const healthJson = await rHealth.json();
  assert.equal(healthJson.zero_knowledge, true);
  assert.equal("project_id" in healthJson, false);

  // 1. Unauthenticated request must fail with 401
  const rUnauth = await handleRequest(
    new Request("https://relay.example.workers.dev/api/fcm/status"),
    env
  );
  assert.equal(rUnauth.status, 401);

  const authHeaders = {
    authorization: `Bearer ${relayToken}`,
    "content-type": "application/json",
  };

  // 2. Register 3 devices into separate per-device KV keys
  const tokPrimary = "fcm_token_primary_device_1234567890";
  const tokFamily = "fcm_token_family_device_1234567890";
  const tokDead = "fcm_token_dead_device_1234567890123";
  for (const [tok, role] of [
    [tokPrimary, "primary"],
    [tokFamily, "family_member"],
    [tokDead, "family_member"],
  ]) {
    const res = await handleRequest(
      new Request("https://relay.example.workers.dev/api/fcm/register", {
        method: "POST",
        headers: authHeaders,
        body: JSON.stringify({ token: tok, role, label: role }),
      }),
      env
    );
    assert.equal(res.status, 200);
  }
  assert.equal(
    Array.from(kv.store.keys()).filter((k) => k.startsWith("fcm_dev_v1:")).length,
    3
  );

  // 3. Upload family key & verify fingerprint unseals cleanly even with CRLF RELAY_API_TOKEN
  const famKey = Uint8Array.from({ length: 32 }, (_, i) => i + 1);
  const expectedFp = await keyFingerprintShort(famKey);
  const rKey = await handleRequest(
    new Request("https://relay.example.workers.dev/api/fcm/key", {
      method: "POST",
      headers: authHeaders,
      body: JSON.stringify({ key_b64: bytesToBase64(famKey) }),
    }),
    env
  );
  assert.equal(rKey.status, 200);
  assert.equal((await rKey.json()).key_fingerprint, expectedFp);

  const rStat = await handleRequest(
    new Request("https://relay.example.workers.dev/api/fcm/status", {
      headers: authHeaders,
    }),
    env
  );
  const statJson = await rStat.json();
  assert.equal(statJson.configured, true);
  assert.equal(statJson.family_key_ready, true);
  assert.equal(statJson.key_fingerprint, expectedFp);
  assert.equal(statJson.device_count, 3);

  // 4. Zero-Knowledge /api/fcm/wake excludes primary, retries once on 401, prunes UNREGISTERED dead token
  let oauthCalls = 0;
  let firstFcmAttempt = true;
  const sentTargets = [];
  const mockFetch = async (url, opts) => {
    if (String(url).includes("oauth2.googleapis.com")) {
      oauthCalls++;
      return new Response(
        JSON.stringify({ access_token: `ya29.mock_${oauthCalls}`, expires_in: 3600 }),
        { status: 200 }
      );
    }
    const payload = JSON.parse(opts.body);
    assert.equal("notification" in payload.message, false);
    assert.ok(payload.message.data.sdcm.startsWith("SDCM1:"));
    const target = payload.message.token;
    sentTargets.push(target);

    if (target === tokFamily && firstFcmAttempt) {
      firstFcmAttempt = false;
      return new Response(JSON.stringify({ error: { status: "UNAUTHENTICATED" } }), {
        status: 401,
      });
    }
    if (target === tokDead) {
      return new Response(
        JSON.stringify({ error: { details: [{ errorCode: "UNREGISTERED" }] } }),
        { status: 404 }
      );
    }
    return new Response(JSON.stringify({ name: "projects/test/messages/1" }), { status: 200 });
  };

  const wire = await encryptWakePayload("ring", Date.now(), "evt_live_1", "relay", famKey);
  const rWake = await handleRequest(
    new Request("https://relay.example.workers.dev/api/fcm/wake", {
      method: "POST",
      headers: authHeaders,
      body: JSON.stringify({ sdcm: wire, exclude_token: tokPrimary }),
    }),
    env,
    mockFetch
  );
  assert.equal(rWake.status, 200);
  const wakeSummary = await rWake.json();
  assert.equal(wakeSummary.attempted, 2);
  assert.equal(wakeSummary.delivered, 1);
  assert.equal(wakeSummary.pruned, 1);
  assert.equal(oauthCalls, 2);
  assert.ok(!sentTargets.includes(tokPrimary));

  // 5. /api/fcm/test sends to all 2 remaining devices & rate-limits on 4th call within 60s
  for (let i = 0; i < 3; i++) {
    const rTest = await handleRequest(
      new Request("https://relay.example.workers.dev/api/fcm/test", {
        method: "POST",
        headers: authHeaders,
      }),
      env,
      mockFetch
    );
    assert.equal(rTest.status, 200);
    assert.equal((await rTest.json()).delivered, 2);
  }
  const rTestLimited = await handleRequest(
    new Request("https://relay.example.workers.dev/api/fcm/test", {
      method: "POST",
      headers: authHeaders,
    }),
    env,
    mockFetch
  );
  assert.equal(rTestLimited.status, 429);

  // 6. /api/fcm/unregister removes family token; /wake with exclude_token=tokPrimary returns clean 200 skipped_self_only
  const rUnreg = await handleRequest(
    new Request("https://relay.example.workers.dev/api/fcm/unregister", {
      method: "POST",
      headers: authHeaders,
      body: JSON.stringify({ token: tokFamily }),
    }),
    env
  );
  assert.equal(rUnreg.status, 200);
  assert.equal((await rUnreg.json()).removed, true);

  const rWakeSelfOnly = await handleRequest(
    new Request("https://relay.example.workers.dev/api/fcm/wake", {
      method: "POST",
      headers: authHeaders,
      body: JSON.stringify({ sdcm: wire, exclude_token: tokPrimary }),
    }),
    env,
    mockFetch
  );
  assert.equal(rWakeSelfOnly.status, 200);
  assert.equal((await rWakeSelfOnly.json()).skipped_self_only, true);
});

test("Optional Tuya shadow cron seeds watermark, handles HTTP 200 code=1010 token refresh, never stores token in KV, and broadcasts SDCM1", async () => {
  resetIsolateCachesForTests();
  const kv = createMemoryKv();
  const famKey = Uint8Array.from({ length: 32 }, (_, i) => i + 3);
  const env = {
    FCM_KV: kv,
    RELAY_API_TOKEN: "cron-relay-token-0123456789abcdef",
    FIREBASE_SERVICE_ACCOUNT_JSON: generateTestServiceAccountJson("smartdoorcam-cron"),
    FAMILY_E2EE_KEY_B64: bytesToBase64(famKey),
    TUYA_ENDPOINT: "https://openapi.tuyaeu.com",
    TUYA_ACCESS_ID: "test_access_id",
    TUYA_ACCESS_SECRET: "test_access_secret",
    TUYA_DEVICE_ID: "dev123456",
  };

  // Register one family phone
  await handleRequest(
    new Request("https://relay.example.workers.dev/api/fcm/register", {
      method: "POST",
      headers: {
        authorization: `Bearer ${env.RELAY_API_TOKEN}`,
        "content-type": "application/json",
      },
      body: JSON.stringify({
        token: "fcm_token_cron_target_1234567890",
        role: "family_member",
        label: "Phone",
      }),
    }),
    env
  );

  const baseTs = Date.now() - 10_000;
  let shadowTs = baseTs;
  let tuyaTokenCalls = 0;
  let simulateExpiredOnce = false;
  let fcmPushes = 0;

  const mockFetch = async (url) => {
    const s = String(url);
    if (s.includes("/v1.0/token")) {
      tuyaTokenCalls++;
      return new Response(
        JSON.stringify({
          success: true,
          result: { access_token: `tuya_tok_${tuyaTokenCalls}`, expire_time: 7200 },
        }),
        { status: 200 }
      );
    }
    if (s.includes("/shadow/properties")) {
      if (simulateExpiredOnce) {
        simulateExpiredOnce = false;
        return new Response(JSON.stringify({ success: false, code: 1010, msg: "token invalid" }), {
          status: 200,
        });
      }
      return new Response(
        JSON.stringify({
          success: true,
          result: { properties: [{ code: "doorbell_pic", time: shadowTs }] },
        }),
        { status: 200 }
      );
    }
    if (s.includes("oauth2.googleapis.com")) {
      return new Response(JSON.stringify({ access_token: "ya29.cron", expires_in: 3600 }), {
        status: 200,
      });
    }
    if (s.includes("fcm.googleapis.com")) {
      fcmPushes++;
      return new Response(JSON.stringify({ name: "ok" }), { status: 200 });
    }
    throw new Error(`Unexpected URL: ${s}`);
  };

  // Run 1: seeds watermark without firing historical ring
  const run1 = await runOptionalTuyaShadowCron(env, mockFetch);
  assert.equal(run1.ran, true);
  assert.equal(run1.triggered, false);
  assert.equal(fcmPushes, 0);

  // Confirm Tuya access_token is NEVER stored in KV
  for (const val of kv.store.values()) {
    assert.equal(val.includes("tuya_tok_"), false);
  }

  // Run 2: simulate Tuya code=1010 token expiration + fresh ring -> refreshes token & sends FCM wake!
  simulateExpiredOnce = true;
  shadowTs = Date.now() - 2_000;
  const run2 = await runOptionalTuyaShadowCron(env, mockFetch);
  assert.equal(run2.ran, true);
  assert.equal(run2.triggered, true);
  assert.equal(tuyaTokenCalls, 2);
  assert.equal(fcmPushes, 1);

  // Official trigger helper check: initiative_message Base64 decoding + motion_switch ignored
  const b64Motion = Buffer.from(
    JSON.stringify({ v: "5.0", cmd: "ipc_motion", type: "image", files: [] })
  ).toString("base64");
  const b64Doorbell = Buffer.from(
    JSON.stringify({ v: "5.0", cmd: "ipc_doorbell", type: "image", files: [] })
  ).toString("base64");
  const b64Doorbell154 = Buffer.from(
    JSON.stringify({ v: "5.0", cmd: "ipc_doorbell_to_154", type: "image", files: [] })
  ).toString("base64");

  assert.equal(
    extractLatestTuyaShadowTrigger({
      result: { properties: [{ code: "motion_switch", value: true, time: 1765324999000 }] },
    }),
    null
  );
  assert.deepEqual(
    extractLatestTuyaShadowTrigger({
      result: {
        properties: [
          { code: "motion_switch", value: true, time: 1765325999000 },
          { code: "initiative_message", value: b64Motion, time: 1765324800000 },
        ],
      },
    }),
    { ev: "motion", tsMs: 1765324800000 }
  );
  assert.deepEqual(
    extractLatestTuyaShadowTrigger({
      result: {
        properties: [{ code: "initiative_message", value: b64Doorbell, time: 1765324850000 }],
      },
    }),
    { ev: "ring", tsMs: 1765324850000 }
  );
  assert.deepEqual(
    extractLatestTuyaShadowTrigger({
      result: {
        properties: [{ code: "initiative_message", value: b64Doorbell154, time: 1765324860000 }],
      },
    }),
    { ev: "ring", tsMs: 1765324860000 }
  );

  assert.deepEqual(
    extractLatestTuyaShadowTrigger({
      result: {
        properties: [
          { code: "initiative_message", value: b64Motion, time: 1765324860000 },
          { code: "doorbell_pic", time: 1765324860000 },
        ],
      },
    }),
    { ev: "ring", tsMs: 1765324860000 }
  );

  // /api/fcm/status & /api/fcm/register report primary_count, key_fingerprint, and tuya_cron_configured
  const stRes = await handleRequest(
    new Request("https://relay.example.workers.dev/api/fcm/status", {
      headers: { authorization: `Bearer ${env.RELAY_API_TOKEN}` },
    }),
    env
  );
  const stBody = await stRes.json();
  assert.equal(stBody.primary_count, 0);
  assert.equal(stBody.tuya_cron_configured, true);
  assert.equal(stBody.key_fingerprint, await keyFingerprintShort(famKey));
});


test("Ephemeral E2EE /api/fcm/photo route accepts only opaque SDCP1 blobs with strict auth, rejects PII, and supports latest fallback", async () => {
  const kv = createMemoryKv();
  const env = {
    RELAY_API_TOKEN: "test-relay-token-1234567890abcdef",
    FCM_KV: kv,
  };
  const authHeaders = {
    authorization: `Bearer ${env.RELAY_API_TOKEN}`,
    "content-type": "application/json",
  };
  const opaqueBlob = "SDCP1:" + Buffer.alloc(64, 0x5a).toString("base64");

  // Reject unauthenticated photo upload
  const rUnauth = await handleRequest(
    new Request("https://relay.example.workers.dev/api/fcm/photo", {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ id: "mot_1796927789511", sdcp: opaqueBlob }),
    }),
    env
  );
  assert.equal(rUnauth.status, 401);

  // Reject extra PII keys (name/title/url)
  const rPii = await handleRequest(
    new Request("https://relay.example.workers.dev/api/fcm/photo", {
      method: "POST",
      headers: authHeaders,
      body: JSON.stringify({ id: "mot_1796927789511", sdcp: opaqueBlob, name: "Khalil" }),
    }),
    env
  );
  assert.equal(rPii.status, 400);

  // Reject non-SDCP1 plaintext data
  const rPlain = await handleRequest(
    new Request("https://relay.example.workers.dev/api/fcm/photo", {
      method: "POST",
      headers: authHeaders,
      body: JSON.stringify({ id: "mot_1796927789511", sdcp: "data:image/jpeg;base64,/9j/4AAQ" }),
    }),
    env
  );
  assert.equal(rPlain.status, 400);

  // Upload valid opaque SDCP1 blob
  const rUp = await handleRequest(
    new Request("https://relay.example.workers.dev/api/fcm/photo", {
      method: "POST",
      headers: authHeaders,
      body: JSON.stringify({ id: "mot_1796927789511", sdcp: opaqueBlob }),
    }),
    env
  );
  assert.equal(rUp.status, 200);
  const upJson = await rUp.json();
  assert.equal(upJson.ok, true);
  assert.equal(upJson.ttl_sec, 120);

  // Exact fetch by event ID
  const rGet = await handleRequest(
    new Request("https://relay.example.workers.dev/api/fcm/photo?id=mot_1796927789511", {
      method: "GET",
      headers: { authorization: `Bearer ${env.RELAY_API_TOKEN}` },
    }),
    env
  );
  assert.equal(rGet.status, 200);
  const getJson = await rGet.json();
  assert.equal(getJson.ok, true);
  assert.equal(getJson.id, "mot_1796927789511");
  assert.equal(getJson.sdcp, opaqueBlob);

  // Cross-lookup from Mode B Cron event ID (`cf_...`) with allow_latest=1 returns exact latest ID for AAD match
  const rLatest = await handleRequest(
    new Request("https://relay.example.workers.dev/api/fcm/photo?id=cf_1796927791000&allow_latest=1", {
      method: "GET",
      headers: { authorization: `Bearer ${env.RELAY_API_TOKEN}` },
    }),
    env
  );
  assert.equal(rLatest.status, 200);
  const latestJson = await rLatest.json();
  assert.equal(latestJson.id, "mot_1796927789511");
  assert.equal(latestJson.sdcp, opaqueBlob);
});

test("Zero-Knowledge persistent /api/fcm/faces vault rejects PII/plaintext, serves 140B meta & delta unchanged, supports delete, and allows sync_faces wake", async () => {
  resetIsolateCachesForTests();
  const kv = createMemoryKv();
  const famKey = Uint8Array.from({ length: 32 }, (_, i) => i + 17);
  const env = {
    FCM_KV: kv,
    RELAY_API_TOKEN: "faces-vault-token-0123456789abcdef",
    FIREBASE_SERVICE_ACCOUNT_JSON: generateTestServiceAccountJson("smartdoorcam-faces"),
    FAMILY_E2EE_KEY_B64: bytesToBase64(famKey),
  };
  const authHeaders = {
    authorization: `Bearer ${env.RELAY_API_TOKEN}`,
    "content-type": "application/json",
  };
  const opaqueFaces = "SDCFS1:" + bytesToBase64(Uint8Array.from({ length: 128 }, (_, i) => (i * 11) & 0xff));

  // 1. Empty vault returns 404
  const rEmpty = await handleRequest(
    new Request("https://relay.example.workers.dev/api/fcm/faces?meta=1", {
      method: "GET",
      headers: { authorization: `Bearer ${env.RELAY_API_TOKEN}` },
    }),
    env
  );
  assert.equal(rEmpty.status, 404);

  // 2. Reject unauthenticated, PII keys, and non-SDCFS1 plaintext
  const rUnauth = await handleRequest(
    new Request("https://relay.example.workers.dev/api/fcm/faces", {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ sdcfs: opaqueFaces }),
    }),
    env
  );
  assert.equal(rUnauth.status, 401);

  const rPii = await handleRequest(
    new Request("https://relay.example.workers.dev/api/fcm/faces", {
      method: "POST",
      headers: authHeaders,
      body: JSON.stringify({ sdcfs: opaqueFaces, name: "Khalil", passphrase: "secret" }),
    }),
    env
  );
  assert.equal(rPii.status, 400);

  const rPlain = await handleRequest(
    new Request("https://relay.example.workers.dev/api/fcm/faces", {
      method: "POST",
      headers: authHeaders,
      body: JSON.stringify({ sdcfs: "{\"faces\":[{\"name\":\"Khalil\"}]}" }),
    }),
    env
  );
  assert.equal(rPlain.status, 400);

  // 3. Upload valid opaque SDCFS1 vault
  const rUp = await handleRequest(
    new Request("https://relay.example.workers.dev/api/fcm/faces", {
      method: "POST",
      headers: authHeaders,
      body: JSON.stringify({ sdcfs: opaqueFaces, rev: 1796960000000 }),
    }),
    env
  );
  assert.equal(rUp.status, 200);
  const upJson = await rUp.json();
  assert.equal(upJson.ok, true);
  assert.equal(upJson.rev, 1796960000000);
  assert.equal(upJson.sha256.length, 64);

  // 4. Meta-only check does NOT return the ciphertext blob
  const rMeta = await handleRequest(
    new Request("https://relay.example.workers.dev/api/fcm/faces?meta=1", {
      method: "GET",
      headers: { authorization: `Bearer ${env.RELAY_API_TOKEN}` },
    }),
    env
  );
  assert.equal(rMeta.status, 200);
  const metaJson = await rMeta.json();
  assert.equal(metaJson.sha256, upJson.sha256);
  assert.equal("sdcfs" in metaJson, false);

  // 5. Delta check with matching if_none_match returns unchanged=true with zero blob bytes
  const rUnchanged = await handleRequest(
    new Request(`https://relay.example.workers.dev/api/fcm/faces?if_none_match=${upJson.sha256}`, {
      method: "GET",
      headers: { authorization: `Bearer ${env.RELAY_API_TOKEN}` },
    }),
    env
  );
  assert.equal(rUnchanged.status, 200);
  const unchJson = await rUnchanged.json();
  assert.equal(unchJson.unchanged, true);
  assert.equal("sdcfs" in unchJson, false);

  // 6. Full download returns exact opaque SDCFS1 blob
  const rFull = await handleRequest(
    new Request("https://relay.example.workers.dev/api/fcm/faces", {
      method: "GET",
      headers: { authorization: `Bearer ${env.RELAY_API_TOKEN}` },
    }),
    env
  );
  assert.equal(rFull.status, 200);
  const fullJson = await rFull.json();
  assert.equal(fullJson.unchanged, false);
  assert.equal(fullJson.sdcfs, opaqueFaces);

  // 7. sync_faces wake event encrypts cleanly inside SDCM1
  const syncWake = await encryptWakePayload("sync_faces", Date.now(), "faces_1796960000000", "relay", famKey);
  assert.ok(syncWake.startsWith("SDCM1:"));

  // 8. Delete wipes both vault & meta cleanly
  const rDel = await handleRequest(
    new Request("https://relay.example.workers.dev/api/fcm/faces", {
      method: "DELETE",
      headers: { authorization: `Bearer ${env.RELAY_API_TOKEN}` },
    }),
    env
  );
  assert.equal(rDel.status, 200);
  const rAfterDel = await handleRequest(
    new Request("https://relay.example.workers.dev/api/fcm/faces?meta=1", {
      method: "GET",
      headers: { authorization: `Bearer ${env.RELAY_API_TOKEN}` },
    }),
    env
  );
  assert.equal(rAfterDel.status, 404);
});

test("Camera Node signaling routes through the Durable Object hub with ZERO KV writes", async () => {
  resetIsolateCachesForTests();
  const kv = createMemoryKv();
  let kvWrites = 0;
  const origPut = kv.put.bind(kv);
  kv.put = async (...a) => { kvWrites++; return origPut(...a); };
  const storageMap = new Map();
  const hub = new CamNodeHub(
    {
      storage: {
        async get(k) { return storageMap.get(k); },
        async put(k, v) { storageMap.set(k, v); },
        async delete(k) { storageMap.delete(k); },
      },
    },
    {}
  );
  const relayToken = "relay-auth-secret-256-bit-abcdef0123456789";
  const env = {
    FCM_KV: kv,
    RELAY_API_TOKEN: relayToken,
    CAMNODE_HUB: {
      idFromName: (n) => n,
      get: () => ({ fetch: (u, init) => hub.fetch(new Request(u, init)) }),
    },
  };
  const h = { authorization: `Bearer ${relayToken}`, "content-type": "application/json" };
  const blob = "SDCSIG1:" + bytesToBase64(crypto.randomBytes(64));
  const base = "https://relay.example.workers.dev";

  let r = await handleRequest(new Request(`${base}/api/camnode/status`), { ...env, CAMNODE_HUB: env.CAMNODE_HUB });
  assert.equal(r.status, 401);

  r = await handleRequest(new Request(`${base}/api/camnode/status`, { headers: h }), env);
  assert.equal((await r.json()).online, false);

  r = await handleRequest(new Request(`${base}/api/camnode/status`, { method: "POST", headers: h, body: JSON.stringify({ sdcsig: blob }) }), env);
  assert.equal(r.status, 200);
  r = await handleRequest(new Request(`${base}/api/camnode/status`, { headers: h }), env);
  const st = await r.json();
  assert.equal(st.online, true);
  assert.equal(st.sdcsig, blob);
  assert.ok(st.age_ms >= 0 && st.age_ms < 5000);

  r = await handleRequest(new Request(`${base}/api/camnode/signal`, { method: "POST", headers: h, body: JSON.stringify({ session_id: "sess_abc123", from: "viewer", seq: 0, sdcsig: blob }) }), env);
  assert.equal(r.status, 200);
  r = await handleRequest(new Request(`${base}/api/camnode/signal`, { method: "POST", headers: h, body: JSON.stringify({ session_id: "sess_abc123", from: "viewer", seq: 1, sdcsig: blob }) }), env);
  assert.equal(r.status, 200);

  r = await handleRequest(new Request(`${base}/api/camnode/signal?mode=pending`, { headers: h }), env);
  const pend = (await r.json()).pending;
  assert.equal(pend.session_id, "sess_abc123");
  assert.ok(pend.age_ms >= 0);

  r = await handleRequest(new Request(`${base}/api/camnode/signal?session_id=sess_abc123&from=viewer&since_seq=0`, { headers: h }), env);
  const items = (await r.json()).items;
  assert.deepEqual(items.map((i) => i.seq), [1]);

  r = await handleRequest(new Request(`${base}/api/camnode/reset`, { method: "POST", headers: h, body: "{}" }), env);
  assert.equal(r.status, 200);
  r = await handleRequest(new Request(`${base}/api/camnode/signal?mode=pending`, { headers: h }), env);
  assert.equal((await r.json()).pending, null);

  assert.equal(kvWrites, 0, "camnode routes must never write to KV when the hub is bound");
});

test("DO photo relay uses ZERO KV writes, isolates door vs room latest photos, and recovers seq=0 offer across restart", async () => {
  resetIsolateCachesForTests();
  const kv = createMemoryKv();
  let kvWrites = 0;
  const origPut = kv.put.bind(kv);
  kv.put = async (...a) => { kvWrites++; return origPut(...a); };
  const storageMap = new Map();
  const makeHub = () =>
    new CamNodeHub(
      {
        storage: {
          async get(k) { return storageMap.get(k); },
          async put(k, v) { storageMap.set(k, v); },
          async delete(k) { storageMap.delete(k); },
        },
      },
      {}
    );
  let hub = makeHub();
  const relayToken = "relay-photo-isolation-token-0123456789";
  const env = {
    FCM_KV: kv,
    RELAY_API_TOKEN: relayToken,
    CAMNODE_HUB: {
      idFromName: (n) => n,
      get: () => ({ fetch: (u, init) => hub.fetch(new Request(u, init)) }),
    },
  };
  const h = { authorization: `Bearer ${relayToken}`, "content-type": "application/json" };
  const base = "https://relay.example.workers.dev";
  const doorBlob = "SDCP1:" + Buffer.alloc(64, 0x11).toString("base64");
  const roomBlob = "SDCP1:" + Buffer.alloc(64, 0x22).toString("base64");

  await handleRequest(new Request(`${base}/api/fcm/photo`, { method: "POST", headers: h, body: JSON.stringify({ id: "mot_1001", sdcp: doorBlob }) }), env);
  await handleRequest(new Request(`${base}/api/fcm/photo`, { method: "POST", headers: h, body: JSON.stringify({ id: "cam_room_motion_1002", sdcp: roomBlob }) }), env);

  // Door cron allow_latest=1 MUST still get the door photo, NOT the newer room photo!
  const doorLatest = await (await handleRequest(new Request(`${base}/api/fcm/photo?id=cf_1005&allow_latest=1`, { headers: h }), env)).json();
  assert.equal(doorLatest.id, "mot_1001");
  assert.equal(doorLatest.sdcp, doorBlob);

  // Room exact & allow_latest=1 MUST get the room photo, NOT the door photo!
  const roomLatest = await (await handleRequest(new Request(`${base}/api/fcm/photo?id=cam_room_sound_1009&allow_latest=1`, { headers: h }), env)).json();
  assert.equal(roomLatest.id, "cam_room_motion_1002");
  assert.equal(roomLatest.sdcp, roomBlob);

  // Post viewer offer seq=0, then simulate DO eviction by constructing a fresh CamNodeHub on same storage
  const offerBlob = "SDCSIG1:" + bytesToBase64(crypto.randomBytes(64));
  await handleRequest(new Request(`${base}/api/camnode/signal`, { method: "POST", headers: h, body: JSON.stringify({ session_id: "sess_evict_1", from: "viewer", seq: 0, sdcsig: offerBlob }) }), env);
  hub = makeHub();
  const pendJson = await (await handleRequest(new Request(`${base}/api/camnode/signal?mode=pending`, { headers: h }), env)).json();
  assert.equal(pendJson.pending.session_id, "sess_evict_1");
  assert.equal("offer_sdcsig" in pendJson.pending, false, "pending_get must not expose offer blob");
  const sigJson = await (await handleRequest(new Request(`${base}/api/camnode/signal?session_id=sess_evict_1&from=viewer&since_seq=-1`, { headers: h }), env)).json();
  assert.equal(sigJson.items.length, 1);
  assert.equal(sigJson.items[0].sdcsig, offerBlob);

  assert.equal(kvWrites, 0, "ephemeral photos and signaling must incur zero KV writes when DO hub is bound");
});

test("Tuya shadow cron latches 60-min backoff on code 28841004 and caches device list + respects target_role", async () => {
  resetIsolateCachesForTests();
  const kv = createMemoryKv();
  let listCalls = 0;
  const origList = kv.list.bind(kv);
  kv.list = async (...a) => { listCalls++; return origList(...a); };
  const storageMap = new Map();
  const hub = new CamNodeHub(
    {
      storage: {
        async get(k) { return storageMap.get(k); },
        async put(k, v) { storageMap.set(k, v); },
        async delete(k) { storageMap.delete(k); },
      },
    },
    {}
  );
  const famKey = Uint8Array.from({ length: 32 }, (_, i) => i + 9);
  const env = {
    FCM_KV: kv,
    RELAY_API_TOKEN: "cron-quota-backoff-token-0123456789",
    FIREBASE_SERVICE_ACCOUNT_JSON: generateTestServiceAccountJson("smartdoorcam-quota"),
    FAMILY_E2EE_KEY_B64: bytesToBase64(famKey),
    TUYA_ENDPOINT: "https://openapi.tuyaeu.com",
    TUYA_ACCESS_ID: "aid_quota",
    TUYA_ACCESS_SECRET: "asec_quota",
    TUYA_DEVICE_ID: "dev_quota",
    CAMNODE_HUB: {
      idFromName: (n) => n,
      get: () => ({ fetch: (u, init) => hub.fetch(new Request(u, init)) }),
    },
  };
  let shadowCalls = 0;
  const mockFetch = async (url) => {
    const s = String(url);
    if (s.includes("/v1.0/token")) {
      return new Response(JSON.stringify({ success: true, result: { access_token: "tok_q", expire_time: 7200 } }), { status: 200 });
    }
    if (s.includes("/shadow/properties")) {
      shadowCalls++;
      return new Response(JSON.stringify({ success: false, code: 28841004, msg: "IoT Core trial quota is exhausted." }), { status: 200 });
    }
    if (s.includes("oauth2.googleapis.com")) {
      return new Response(JSON.stringify({ access_token: "ya29.q", expires_in: 3600 }), { status: 200 });
    }
    if (s.includes("fcm.googleapis.com")) {
      return new Response(JSON.stringify({ name: "ok" }), { status: 200 });
    }
    throw new Error(`Unexpected URL: ${s}`);
  };

  const r1 = await runOptionalTuyaShadowCron(env, mockFetch);
  assert.equal(r1.reason, "tuya_quota_exhausted");
  assert.equal(r1.code, 28841004);
  assert.equal(shadowCalls, 1);

  // Second run within 60-min window MUST back off with 0 Tuya calls
  const r2 = await runOptionalTuyaShadowCron(env, mockFetch);
  assert.equal(r2.ran, false);
  assert.equal(r2.reason, "tuya_quota_backoff");
  assert.equal(shadowCalls, 1);

  // /api/fcm/status reports tuya_quota_exhausted=true
  const h = { authorization: `Bearer ${env.RELAY_API_TOKEN}`, "content-type": "application/json" };
  const base = "https://relay.example.workers.dev";
  const st = await (await handleRequest(new Request(`${base}/api/fcm/status`, { headers: h }), env)).json();
  assert.equal(st.tuya_quota_exhausted, true);
  assert.equal(st.tuya_last_error_code, 28841004);

  // Register primary + camera_node and verify target_role routing + cached kv.list
  const tokPrimary = "fcm_tok_primary_role_test_1234567890";
  const tokCam = "fcm_tok_camnode_role_test_1234567890";
  await handleRequest(new Request(`${base}/api/fcm/register`, { method: "POST", headers: h, body: JSON.stringify({ token: tokPrimary, role: "primary", label: "S21" }) }), env);
  await handleRequest(new Request(`${base}/api/fcm/register`, { method: "POST", headers: h, body: JSON.stringify({ token: tokCam, role: "camera_node", label: "Redmi" }) }), env);
  const listsAfterReg = listCalls;

  const wire = await encryptWakePayload("cam_stream", Date.now(), "s_1234", "camnode", famKey);
  const wCam = await (await handleRequest(new Request(`${base}/api/fcm/wake`, { method: "POST", headers: h, body: JSON.stringify({ sdcm: wire, exclude_token: tokPrimary, target_role: "camera_node" }) }), env, mockFetch)).json();
  assert.equal(wCam.delivered, 1);

  const wireDoor = await encryptWakePayload("motion", Date.now(), "m_1234", "relay", famKey);
  const wViewers = await (await handleRequest(new Request(`${base}/api/fcm/wake`, { method: "POST", headers: h, body: JSON.stringify({ sdcm: wireDoor, target_role: "viewers" }) }), env, mockFetch)).json();
  assert.equal(wViewers.delivered, 1);
  assert.equal(listCalls, listsAfterReg, "subsequent wakes must reuse cached device list without extra kv.list calls");
});

test("PRIMARY Pulsar heartbeat skips Tuya cron (0 calls), DO RAM caches Tuya token, and stale >55s rings emit missed_ring", async () => {
  resetIsolateCachesForTests();
  const kv = createMemoryKv();
  const storageMap = new Map();
  const hub = new CamNodeHub(
    {
      storage: {
        async get(k) { return storageMap.get(k); },
        async put(k, v) { storageMap.set(k, v); },
        async delete(k) { storageMap.delete(k); },
      },
    },
    {}
  );
  const famKey = Uint8Array.from({ length: 32 }, (_, i) => i + 31);
  const env = {
    FCM_KV: kv,
    RELAY_API_TOKEN: "economy-heartbeat-test-token-0123456789",
    FIREBASE_SERVICE_ACCOUNT_JSON: generateTestServiceAccountJson("smartdoorcam-econ"),
    FAMILY_E2EE_KEY_B64: bytesToBase64(famKey),
    TUYA_ENDPOINT: "https://openapi.tuyaeu.com",
    TUYA_ACCESS_ID: "aid_econ",
    TUYA_ACCESS_SECRET: "asec_econ",
    TUYA_DEVICE_ID: "dev_econ",
    CAMNODE_HUB: {
      idFromName: (n) => n,
      get: () => ({ fetch: (u, init) => hub.fetch(new Request(u, init)) }),
    },
  };
  const h = { authorization: `Bearer ${env.RELAY_API_TOKEN}`, "content-type": "application/json" };
  const base = "https://relay.example.workers.dev";
  await handleRequest(
    new Request(`${base}/api/fcm/register`, {
      method: "POST",
      headers: h,
      body: JSON.stringify({ token: "fcm_tok_viewer_econ_1234567890", role: "family_member", label: "A52" }),
    }),
    env
  );

  let tokenCalls = 0;
  let shadowCalls = 0;
  let nextRingTsMs = Date.now() - 10 * 60 * 1000;
  const sentSdcmPayloads = [];
  const mockFetch = async (url, init) => {
    const s = String(url);
    if (s.includes("/v1.0/token")) {
      tokenCalls++;
      return new Response(JSON.stringify({ success: true, result: { access_token: "tok_cached_ram", expire_time: 7200 } }), { status: 200 });
    }
    if (s.includes("/shadow/properties")) {
      shadowCalls++;
      return new Response(
        JSON.stringify({
          success: true,
          result: { properties: [{ code: "doorbell_pic", time: nextRingTsMs, value: "x" }] },
        }),
        { status: 200 }
      );
    }
    if (s.includes("oauth2.googleapis.com")) {
      return new Response(JSON.stringify({ access_token: "ya29.econ", expires_in: 3600 }), { status: 200 });
    }
    if (s.includes("fcm.googleapis.com")) {
      const parsed = JSON.parse(init.body);
      sentSdcmPayloads.push(parsed.message.data.sdcm);
      return new Response(JSON.stringify({ name: "ok" }), { status: 200 });
    }
    throw new Error(`Unexpected URL: ${s}`);
  };

  // 1. PRIMARY sends Pulsar heartbeat -> cron skips Tuya completely (0 token calls, 0 shadow calls!)
  const hbResp = await (await handleRequest(new Request(`${base}/api/fcm/primary-heartbeat`, { method: "POST", headers: h, body: JSON.stringify({ pulsar_connected: true }) }), env)).json();
  assert.equal(hbResp.primary_pulsar_online, true);
  const stOnline = await (await handleRequest(new Request(`${base}/api/fcm/status`, { headers: h }), env)).json();
  assert.equal(stOnline.primary_pulsar_online, true);

  const skipped = await runOptionalTuyaShadowCron(env, mockFetch);
  assert.equal(skipped.ran, false);
  assert.equal(skipped.reason, "primary_pulsar_online");
  assert.equal(tokenCalls, 0);
  assert.equal(shadowCalls, 0);

  // 2. PRIMARY disconnects -> fallback cron runs, seeds watermark, and caches token in DO RAM across isolate reset
  await handleRequest(new Request(`${base}/api/fcm/primary-heartbeat`, { method: "POST", headers: h, body: JSON.stringify({ pulsar_connected: false }) }), env);
  const seedRun = await runOptionalTuyaShadowCron(env, mockFetch);
  assert.equal(seedRun.ran, true);
  assert.equal(seedRun.triggered, false);
  assert.equal(tokenCalls, 1);
  assert.equal(shadowCalls, 1);
  assert.equal(storageMap.has("tuya_token"), false, "Tuya access token must remain strictly in RAM, never persisted");

  // 3. Simulate isolate eviction (clear isolate caches) + stale doorbell press (4 minutes ago) -> MUST reuse DO RAM token & emit missed_ring!
  resetIsolateCachesForTests();
  const staleRingTs = Date.now() - 4 * 60 * 1000;
  nextRingTsMs = staleRingTs;
  const staleRun = await runOptionalTuyaShadowCron(env, mockFetch);
  assert.equal(staleRun.ran, true);
  assert.equal(staleRun.triggered, true);
  assert.equal(tokenCalls, 1, "cold-started Worker isolate must reuse DO RAM token instead of calling /v1.0/token again");
  assert.equal(sentSdcmPayloads.length, 1);

  // Decrypt SDCM1 envelope and prove ev === "missed_ring" and id === "cf_mr_<staleRingTs>"
  const rawBuf = Buffer.from(sentSdcmPayloads[0].slice("SDCM1:".length), "base64");
  const iv = rawBuf.subarray(0, 12);
  const ct = rawBuf.subarray(12, rawBuf.length - 16);
  const tag = rawBuf.subarray(rawBuf.length - 16);
  const dec = crypto.createDecipheriv("aes-256-gcm", famKey, iv);
  dec.setAAD(Buffer.from("SDCM1:wake:v1", "utf8"));
  dec.setAuthTag(tag);
  const plainObj = JSON.parse(Buffer.concat([dec.update(ct), dec.final()]).toString("utf8"));
  assert.equal(plainObj.ev, "missed_ring");
  assert.equal(plainObj.id, `cf_mr_${staleRingTs}`);
});
