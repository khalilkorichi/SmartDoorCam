# SmartDoorCam — GitHub Publishing & Security Checklist

**Target Repository:** `https://github.com/khalilkorichi/SmartDoorCam`

---

## 1. Automated Pre-Push Security Audit Results (Track 3)

| Security Check | Scope | Result |
| :--- | :--- | :--- |
| **Tuya Cloud Secrets (`ACCESS_ID`, `ACCESS_SECRET`, `UID`, `OWNER_ID`, `PROJECT_CODE`, `OPEN_SCENE_ID`)** | All `git ls-files` | **0 leaks** |
| **Tuya Device ID (`TUYA_DOOR_DEVICE_ID`)** | All `git ls-files` (scrubbed from `README.md`) | **0 leaks** |
| **Server API Tokens & Bearer Secrets (`SERVER_API_TOKEN`)** | All `git ls-files` | **0 leaks** |
| **PIN-Encrypted Bundles (`SDC1:`, `SDC2:`, `SDCF1:`, `SDCF2:`, `SDCF3:`)** | All `git ls-files` | **0 leaks** |
| **Private Keys / Keystores (`*.jks`, `*.keystore`, `*.pem`, `*.key`, `keystore.properties`, `google-services.json`)** | All `git ls-files` | **0 tracked** |
| **Private Face Photos, Recordings & Review Folders (`local_tuya_faces_review/`, `faces_db/`, `recordings/`, `snapshots/`, `*.sdcf`)** | All `git ls-files` | **0 tracked** |
| **Compiled Binaries & Test Dumps (`*.apk`, `*.aab`, `*.exe`, test `*.png`, UI `*.xml`)** | All `git ls-files` | **0 tracked** |
| **Developer Personal Paths & Hardcoded Personal LAN IP** | `README.md`, `ApiClient.kt`, `.bat` scripts | **Sanitized** |

> [!WARNING]
> **Before the very first `git push` to a public GitHub repository:**
> Earlier local commits on `master` (prior to Track 3) contained a Tuya device identifier in `README.md:3` (`git log -S`). If publishing as a **public** repository, either:
> - Squash/rewrite local history before the initial push (e.g., `git filter-repo` or an orphan clean release branch from the audited `HEAD`), **or**
> - Keep the repository **private** if you want to preserve full historical local commits.

---

## 2. Permanent `.gitignore` Protections

Both root [`.gitignore`](.gitignore) and [`android-app/.gitignore`](android-app/.gitignore) permanently block:
- **Secrets & Signing:** `.env`, `.env.*` (except `!.env.example`), `local.properties` (except `!local.properties.example`), `keystore.properties`, `secrets.properties`, `*.jks`, `*.keystore`, `*.p12`, `*.pfx`, `*.pem`, `*.key`, `*.p8`, `google-services.json`.
- **Biometrics & Local Media:** `local_tuya_faces_review/`, `faces_db/`, `recordings/`, `snapshots/`, `data/`, `models/`, `*.sdcf`, `*.onnx`, `*.mp4`, `*.webm`, `*.jpg`, `*.jpeg`, `*.db`, `*.sqlite`.
- **Test Artifacts & Binaries:** `*.apk`, `*.aab`, `*.exe`, `*.dll`, `*.png` (while preserving `!android-app/app/src/main/res/**/*.png`), `*_ui.xml`, `*_dump.xml`, `*.log`, `*.hprof`, `.kotlin/`, `.gradle/`, `build/`, `target/`.

---

## 3. Android Security Hardening Summary (Verified by JVM Unit Tests)

- **Intents & Broadcasts (`android-intent-security`):**
  - 100% `PendingIntent.FLAG_IMMUTABLE` with explicit component targets (`0` `FLAG_MUTABLE`, `0` implicit PendingIntents).
  - Non-exported internal receivers (`DoorActionReceiver`, `BackgroundPollReceiver`) and service (`AlertMonitorService`).
  - `BootReceiver` restricted strictly to OS-protected `BOOT_COMPLETED` and `MY_PACKAGE_REPLACED` (`QUICKBOOT_POWERON` removed).
  - Exported `MainActivity` validates all incoming `onCreate`/`onNewIntent` payloads through `IntentSecurityPolicy` (allowlist checks, forbidden `FLAG_GRANT_*_URI_PERMISSION` rejection, `BadParcelableException` resilience).
- **Permissions & `FileProvider` (`android-permissions-security`):**
  - Zero storage permissions (`PickMultipleVisualMedia` / `OpenMultipleDocuments`), zero `checkCallingOrSelfPermission()`.
  - `MainActivity` migrated to `ActivityResultContracts` with permanent-denial fallback to app notification settings.
  - `res/xml/file_paths.xml` strictly scoped to `cacheDir` subdirs (`share_tmp/`, `sdcf_export/`) — encrypted `filesDir` is never exposed.
- **Cryptography, Logs, TLS & Backup (`mobile-security-coder`):**
  - `android:allowBackup="false"` + `data_extraction_rules.xml` & `backup_rules.xml` excluding all files, databases, and preferences.
  - Hardware-backed Android Keystore AES-256-GCM DEK wrapping + `SDCE1` / `SDCV1` local encryption + `SDCF3:` / `SDC2:` 600,000-iteration PBKDF2 PIN bundles.
  - Global `cleartextTrafficPermitted="false"` with system PKI for public hosts and TOFU SHA-256 pinning (with user-initiated rotation/reset) strictly for private LAN PC servers.
  - `LogRedactionPolicy` redacts tokens, JSON secrets, PIN bundles, emails, and private LAN IPs from runtime logs; `proguard-rules.pro` is configured with ONNX/WebRTC/JavascriptInterface keep rules and `Log.v`/`Log.d` stripping ready for `isMinifyEnabled = true` signed release builds.
- **WebView Bridge Confinement (`auditing-mobile-webview-bridge-exposure` & `webview-footguns`):**
  - Strict zero-DNS exact-origin confinement via `shouldOverrideUrlLoading`, `shouldInterceptRequest`, and `onPermissionRequest` (`WebViewBridgeSecurityPolicy`), blocking `userInfo@host`, `data:`, `blob:`, `about:blank`, `file://`, `content://`, `intent://`, `javascript:`, and third-party frames.
  - `allowFileAccess = false`, `allowContentAccess = false`, `allowFileAccessFromFileURLs = false`, `allowUniversalAccessFromFileURLs = false`, `domStorageEnabled = false`, `setGeolocationEnabled(false)`, `setSupportMultipleWindows(false)`, `mixedContentMode = MIXED_CONTENT_NEVER_ALLOW`, `safeBrowsingEnabled = true`.
  - Both `@JavascriptInterface` methods (`onState`, `onActionResult`) enforce exact-origin verification, strict allowlists, length caps, control-char stripping, and numeric bounds; injected JSON escapes `</`, `<!--`, `\u2028`, and `\u2029`.

---

## 4. Safe Workflow for Linking & Pushing to `khalilkorichi/SmartDoorCam`

### Step A — Verify Clean Tree & Zero Secrets Before Pushing
```powershell
git status --short
git diff --staged -i -G"access_secret|tuya_secret|private key|SDCF3:|SDC2:" --name-only
```

### Step B — Connect Remote & Push (HTTPS or SSH)
```powershell
git remote add origin https://github.com/khalilkorichi/SmartDoorCam.git
git branch -M main
git push -u origin main
```

### Step C — Enable GitHub Repository Protections
In **GitHub → Settings → Code security & analysis**:
1. Enable **Secret scanning** and **Push protection**.
2. Enable **Dependabot alerts** and **Branch protection** on `main` (require pull request / CI checks before merge).

### Step D — Publish Signed Android APKs via GitHub Releases (Never in Git!)
1. Keep your release signing keystore (`*.jks`) and `keystore.properties` **strictly outside Git** (backed up securely offline or in GitHub Actions Encrypted Secrets: `SIGNING_KEYSTORE_B64`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD`).
2. Tag each release semantically and attach per-ABI APKs (`arm64-v8a`, `armeabi-v7a`, `x86_64`) + SHA-256 checksums to the GitHub Release page:
   ```powershell
   git tag -a v3.30.0 -m "SmartDoorCam v3.30.0"
   git push origin v3.30.0
   ```
   Then upload the built APK artifacts strictly as **GitHub Release assets** (never `git add *.apk`).
