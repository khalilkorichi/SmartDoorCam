"""
SmartDoorCam — Local AI Vision, Face Recognition, Suspicious Behavior & Smart Scheduled Recorder
Uses OpenCV YuNet (Face Detection) + SFace (128-D Face Recognition) + Door ROI Polygon +
Loitering / Night-Watch / Repeated Unknown Visits / Tamper Detector +
Web-Playable H.264 (avc1 via MSMF) / VP8 WebM Recorder with Atomic Finalization & Watchdog.
"""
import base64
import collections
import ctypes
import ctypes.wintypes
import datetime
import hmac
import json
import os
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import cv2
import numpy as np

ROOT_DIR = Path(__file__).resolve().parent.parent
MODELS_DIR = ROOT_DIR / "models"
DATA_DIR = ROOT_DIR / "data"
RECORDINGS_DIR = ROOT_DIR / "recordings"
SNAPSHOTS_DIR = ROOT_DIR / "snapshots"
FACES_DIR = ROOT_DIR / "faces_db"

for d in (DATA_DIR, RECORDINGS_DIR, SNAPSHOTS_DIR, FACES_DIR):
    d.mkdir(parents=True, exist_ok=True)

os.chdir(ROOT_DIR)

# Per-boot internal authentication token injected by Rust parent process via environment variable
INTERNAL_AUTH_TOKEN = os.environ.get("SDC_AI_INTERNAL_TOKEN", "").strip()
MAX_REQUEST_BYTES = 12 * 1024 * 1024  # 12 MB strict DoS cap
DPAPI_MAGIC = b"SDCD1"
CRYPTPROTECT_UI_FORBIDDEN = 0x01


class _DataBlob(ctypes.Structure):
    _fields_ = [
        ("cbData", ctypes.wintypes.DWORD),
        ("pbData", ctypes.POINTER(ctypes.c_char)),
    ]


def dpapi_protect(plain: bytes) -> bytes:
    """Encrypts bytes with Windows DPAPI (`SDCD1` envelope — byte-compatible with rust-app/src/dpapi.rs)."""
    if os.name != "nt":
        return plain
    buf = ctypes.create_string_buffer(plain, len(plain))
    in_blob = _DataBlob(len(plain), buf)
    out_blob = _DataBlob()
    ok = ctypes.windll.crypt32.CryptProtectData(
        ctypes.byref(in_blob), None, None, None, None, CRYPTPROTECT_UI_FORBIDDEN, ctypes.byref(out_blob)
    )
    if not ok:
        raise OSError("Windows DPAPI CryptProtectData failed")
    try:
        return DPAPI_MAGIC + ctypes.string_at(out_blob.pbData, out_blob.cbData)
    finally:
        ctypes.windll.kernel32.LocalFree(out_blob.pbData)


def dpapi_unprotect(raw: bytes) -> bytes:
    """Decrypts `SDCD1` DPAPI envelope; passes through legacy plaintext bytes transparently."""
    if os.name != "nt" or not raw.startswith(DPAPI_MAGIC):
        return raw
    cipher = raw[len(DPAPI_MAGIC):]
    buf = ctypes.create_string_buffer(cipher, len(cipher))
    in_blob = _DataBlob(len(cipher), buf)
    out_blob = _DataBlob()
    ok = ctypes.windll.crypt32.CryptUnprotectData(
        ctypes.byref(in_blob), None, None, None, None, CRYPTPROTECT_UI_FORBIDDEN, ctypes.byref(out_blob)
    )
    if not ok:
        raise OSError("Windows DPAPI CryptUnprotectData failed")
    try:
        return ctypes.string_at(out_blob.pbData, out_blob.cbData)
    finally:
        ctypes.windll.kernel32.LocalFree(out_blob.pbData)


def read_decrypted_text(path: Path) -> str:
    return dpapi_unprotect(path.read_bytes()).decode("utf-8")


def resolve_safe_face_file(name_or_path: str):
    """Confines face enrollment strictly to files inside FACES_DIR (prevents arbitrary file read)."""
    if not name_or_path or not isinstance(name_or_path, str):
        return None
    base = os.path.basename(name_or_path.strip())
    if not base or base in (".", "..") or "/" in base or "\\" in base or base.startswith("."):
        return None
    candidate = (FACES_DIR / base).resolve()
    faces_root = FACES_DIR.resolve()
    if candidate.parent != faces_root or not candidate.is_file():
        return None
    return candidate


def imread_unicode(path):
    try:
        raw = dpapi_unprotect(Path(path).read_bytes())
        data = np.frombuffer(raw, dtype=np.uint8)
        return cv2.imdecode(data, cv2.IMREAD_COLOR)
    except Exception:
        return None


def imwrite_unicode(path, img, quality=85):
    ok, buf = cv2.imencode(".jpg", img, [int(cv2.IMWRITE_JPEG_QUALITY), quality])
    if ok:
        Path(path).write_bytes(dpapi_protect(buf.tobytes()))
    return ok


def open_web_video_writer(base_rel_no_ext, fps, size):
    """
    Opens a browser/Android-WebView-playable video writer:
      1) H.264 Constrained Baseline (avc1) via Windows Media Foundation (CAP_MSMF) -> .mp4
      2) VP8 (VP80) via FFmpeg -> .webm
      3) Fallback H.264 auto backend -> .mp4
    Returns (writer, ext) or (None, None).
    """
    candidates = [
        (cv2.CAP_MSMF, "avc1", ".mp4"),
        (cv2.CAP_MSMF, "H264", ".mp4"),
        (cv2.CAP_FFMPEG, "VP80", ".webm"),
        (0, "avc1", ".mp4"),
    ]
    for backend, fourcc_str, ext in candidates:
        out_path = f"{base_rel_no_ext}{ext}"
        try:
            fourcc = cv2.VideoWriter_fourcc(*fourcc_str)
            writer = cv2.VideoWriter(out_path, backend, fourcc, float(fps), size)
            if writer is not None and writer.isOpened():
                return writer, ext
            if writer is not None:
                writer.release()
        except Exception:
            pass
        try:
            p = ROOT_DIR / out_path
            if p.exists():
                p.unlink(missing_ok=True)
        except Exception:
            pass
    return None, None


class VisionEngine:
    def __init__(self):
        self.lock = threading.Lock()
        self.settings = self._load_settings()

        yunet_rel = "models/face_detection_yunet_2023mar.onnx"
        sface_rel = "models/face_recognition_sface_2021dec.onnx"

        self.detector = None
        self.recognizer = None
        if (ROOT_DIR / yunet_rel).exists():
            try:
                self.detector = cv2.FaceDetectorYN.create(
                    yunet_rel, "", (640, 360), score_threshold=0.72, nms_threshold=0.3, top_k=20
                )
                print("[ai] Loaded YuNet face detector")
            except Exception as e:
                print(f"[ai] YuNet load error: {e}")
        if (ROOT_DIR / sface_rel).exists():
            try:
                self.recognizer = cv2.FaceRecognizerSF.create(sface_rel, "")
                print("[ai] Loaded SFace face recognizer")
            except Exception as e:
                print(f"[ai] SFace load error: {e}")

        # face_id -> {name, feat}
        self.face_db = {}
        self._load_enrolled_faces()

        # Frame buffer (Pre-Event Circular Buffer at ~2 FPS -> up to 60 frames = 30s)
        self.pre_buffer = collections.deque(maxlen=60)
        self.last_raw_frame = None
        self.prev_gray = None
        self.last_analyze_ts = 0.0

        # Suspicious behavior tracking state (gap-safe & streak-protected!)
        self.loiter_accum_sec = 0.0
        self.motion_streak = 0
        self.tamper_dark_streak = 0
        self.last_loiter_alert_ts = 0.0
        self.last_night_alert_ts = 0.0
        self.last_tamper_alert_ts = 0.0
        self.last_known_seen = {}  # name -> unix_ts
        self.last_unknown_event_ts = 0.0
        self.unknown_visit_timestamps = collections.deque(maxlen=30)
        self.last_repeated_alert_ts = 0.0
        self.prev_unknown_present = False

        # Active video recorder state (atomic temp file -> final file)
        self.rec_writer = None
        self.rec_end_ts = 0.0
        self.rec_started_ts = 0.0
        self.rec_last_frame_ts = 0.0
        self.rec_size = (640, 360)
        self.rec_tmp_rel = None
        self.rec_final_name = None
        self.rec_reason = None
        self.rec_kind = None
        self.rec_frames_written = 0
        self.rec_pending_event = None
        self.pending_finalized_events = []

        # Scheduled recording trackers
        self.last_schedule_photo_ts = {}
        self.last_schedule_video_end = {}
        self.last_retention_cleanup_ts = 0.0

        # Clean up any leftover temp files from prior crashes
        for tmp_p in RECORDINGS_DIR.glob(".tmp_*"):
            try:
                tmp_p.unlink(missing_ok=True)
            except Exception:
                pass

        # Background watchdog so recordings ALWAYS finalize cleanly even if frame stream stops!
        self._watchdog = threading.Thread(target=self._rec_watchdog_loop, daemon=True)
        self._watchdog.start()

    def _rec_watchdog_loop(self):
        while True:
            time.sleep(0.5)
            now = time.time()
            with self.lock:
                if self.rec_writer is None:
                    continue
                expired = now >= self.rec_end_ts
                stalled = (self.rec_frames_written > 0 and (now - self.rec_last_frame_ts) > 5.0)
                never_fed = (self.rec_frames_written == 0 and (now - self.rec_started_ts) > 8.0)
                if expired or stalled or never_fed:
                    self._finalize_recording_locked()

    def _load_settings(self):
        p = DATA_DIR / "settings.json"
        if p.exists():
            try:
                return json.loads(read_decrypted_text(p))
            except Exception:
                pass
        return {
            "roi_polygon": [[0.08, 0.08], [0.92, 0.08], [0.92, 0.92], [0.08, 0.92]],
            "suspicious_rules": {
                "enabled": True,
                "loiter_seconds": 15,
                "night_watch_enabled": True,
                "night_start": "00:00",
                "night_end": "05:30",
                "repeated_visits_limit": 3,
                "repeated_window_minutes": 60,
                "tamper_dark_threshold": 16,
                "auto_record_seconds": 20,
                "pre_buffer_seconds": 12,
                "face_match_threshold": 0.36,
            },
            "schedules": [],
        }

    def update_settings(self, new_cfg):
        with self.lock:
            self.settings = new_cfg

    def _extract_embedding(self, bgr_img):
        if self.detector is None or self.recognizer is None or bgr_img is None:
            return None, None
        h, w = bgr_img.shape[:2]
        self.detector.setInputSize((w, h))
        _, faces = self.detector.detect(bgr_img)
        if faces is None or len(faces) == 0:
            return None, None
        best = max(faces, key=lambda f: f[2] * f[3])
        aligned = self.recognizer.alignCrop(bgr_img, best)
        feat = self.recognizer.feature(aligned)
        return best, feat

    def _load_enrolled_faces(self):
        faces_json = DATA_DIR / "faces.json"
        if not faces_json.exists():
            return
        try:
            profiles = json.loads(read_decrypted_text(faces_json))
        except Exception:
            return
        loaded = 0
        for p in profiles:
            if p.get("deleted", False):
                continue
            emb = p.get("embedding")
            if isinstance(emb, list) and len(emb) == 128:
                arr = np.array([emb], dtype=np.float32)
                norm = float(np.linalg.norm(arr))
                if norm > 1e-8:
                    arr = arr / norm
                self.face_db[p["id"]] = {"name": p["name"], "feat": arr}
                loaded += 1
                continue
            img_path = FACES_DIR / p.get("image_file", "")
            if not img_path.exists():
                continue
            img = imread_unicode(img_path)
            _, feat = self._extract_embedding(img)
            if feat is not None:
                self.face_db[p["id"]] = {"name": p["name"], "feat": feat}
                loaded += 1
        print(f"[ai] Loaded {loaded} face embeddings from faces_db")

    def enroll_face(self, face_id, name, image_path):
        img = imread_unicode(image_path)
        if img is None:
            return False, "تعذر قراءة ملف الصورة", None
        with self.lock:
            _, feat = self._extract_embedding(img)
            if feat is None:
                return False, "لم يتم العثور على وجه واضح في الصورة — جرّب صورة أقرب وأوضح", None
            vec = feat[0].astype(np.float32)
            norm = float(np.linalg.norm(vec))
            if norm > 1e-8:
                vec = vec / norm
            self.face_db[face_id] = {"name": name, "feat": vec.reshape(1, -1)}
            return True, "ok", [round(float(x), 6) for x in vec.tolist()]

    def sync_faces(self, profiles):
        """Updates in-memory SFace DB from merged LAN Auto-Sync records & returns normalized 128-D embeddings map."""
        out_embs = {}
        with self.lock:
            self.face_db.clear()
            for p in profiles:
                fid = p.get("id")
                if not fid or p.get("deleted", False):
                    continue
                emb = p.get("embedding")
                feat_mat = None
                if isinstance(emb, list) and len(emb) == 128:
                    vec = np.array(emb, dtype=np.float32)
                    norm = float(np.linalg.norm(vec))
                    if norm > 1e-8:
                        vec = vec / norm
                    feat_mat = vec.reshape(1, -1)
                else:
                    img_path = FACES_DIR / p.get("image_file", "")
                    if img_path.exists():
                        img = imread_unicode(img_path)
                        _, feat = self._extract_embedding(img)
                        if feat is not None:
                            vec = feat[0].astype(np.float32)
                            norm = float(np.linalg.norm(vec))
                            if norm > 1e-8:
                                vec = vec / norm
                            feat_mat = vec.reshape(1, -1)
                if feat_mat is not None:
                    self.face_db[fid] = {"name": p.get("name", ""), "feat": feat_mat}
                    out_embs[fid] = [round(float(x), 6) for x in feat_mat[0].tolist()]
        return out_embs

    def delete_face(self, face_id):
        with self.lock:
            self.face_db.pop(face_id, None)

    def _point_in_roi(self, nx, ny):
        poly = self.settings.get("roi_polygon") or [[0, 0], [1, 0], [1, 1], [0, 1]]
        if len(poly) < 3:
            return True
        pts = np.array(poly, dtype=np.float32)
        return cv2.pointPolygonTest(pts, (float(nx), float(ny)), False) >= 0

    def _in_time_window(self, now_dt, start_hhmm, end_hhmm):
        try:
            sh, sm = map(int, start_hhmm.split(":"))
            eh, em = map(int, end_hhmm.split(":"))
            now_m = now_dt.hour * 60 + now_dt.minute
            start_m = sh * 60 + sm
            end_m = eh * 60 + em
            if start_m <= end_m:
                return start_m <= now_m <= end_m
            return now_m >= start_m or now_m <= end_m
        except Exception:
            return False

    def _finalize_recording_locked(self):
        if self.rec_writer is None:
            return None
        writer = self.rec_writer
        tmp_rel = self.rec_tmp_rel
        final_name = self.rec_final_name
        frames_written = self.rec_frames_written
        kind = self.rec_kind
        pending_evt = self.rec_pending_event

        self.rec_writer = None
        self.rec_tmp_rel = None
        self.rec_final_name = None
        self.rec_reason = None
        self.rec_kind = None
        self.rec_frames_written = 0
        self.rec_end_ts = 0.0
        self.rec_pending_event = None

        try:
            writer.release()
        except Exception as e:
            print(f"[ai] writer.release error: {e}")

        if not tmp_rel or not final_name:
            return None
        tmp_path = ROOT_DIR / tmp_rel
        final_path = RECORDINGS_DIR / final_name
        try:
            if tmp_path.exists():
                sz = tmp_path.stat().st_size
                if sz >= 1024 and frames_written >= 2:
                    os.replace(str(tmp_path), str(final_path))
                    print(f"[ai] Finalized {kind} video: {final_name} ({frames_written} frames, {sz} bytes)")
                    url = f"/media/recordings/{final_name}"
                    finalized_evt = None
                    if isinstance(pending_evt, dict):
                        finalized_evt = dict(pending_evt)
                        finalized_evt["video_url"] = url
                        self.pending_finalized_events.append(finalized_evt)
                    return {
                        "filename": final_name,
                        "url": url,
                        "size_bytes": sz,
                        "frames": frames_written,
                        "event": finalized_evt,
                    }
                else:
                    tmp_path.unlink(missing_ok=True)
                    print(f"[ai] Discarded incomplete video ({frames_written} frames, {sz} bytes)")
        except Exception as e:
            print(f"[ai] finalize rename error: {e}")
        return None

    def _write_rec_frame_locked(self, img):
        if self.rec_writer is None or img is None:
            return
        w, h = self.rec_size
        if img.shape[1] != w or img.shape[0] != h:
            img = cv2.resize(img, (w, h))
        self.rec_writer.write(img)
        self.rec_frames_written += 1
        self.rec_last_frame_ts = time.time()

    def start_recording_locked(self, frame_shape, seconds, reason, kind="manual_record", fps=4.0, include_prebuffer=True):
        now = time.time()
        # If manual recording requested while a non-manual recording is active, finalize the old one cleanly first!
        if self.rec_writer is not None:
            if kind == "manual_record" and self.rec_kind != "manual_record":
                self._finalize_recording_locked()
            else:
                self.rec_end_ts = max(self.rec_end_ts, now + max(5, int(seconds)))
                return self.rec_final_name

        h, w = int(frame_shape[0]), int(frame_shape[1])
        # H.264 requires even width and height
        w = max(320, w - (w % 2))
        h = max(180, h - (h % 2))

        ts = datetime.datetime.now().strftime("%Y%m%d_%H%M%S")
        prefix = "suspicious" if kind.startswith("suspicious") else ("sched" if kind.startswith("scheduled") else "rec")
        base_name = f"{prefix}_{ts}"
        tmp_base_rel = f"recordings/.tmp_{base_name}"

        writer, ext = open_web_video_writer(tmp_base_rel, fps, (w, h))
        if writer is None or ext is None:
            print("[ai] Failed to open any web-compatible video writer")
            return None

        final_name = f"{base_name}{ext}"
        self.rec_writer = writer
        self.rec_tmp_rel = f"{tmp_base_rel}{ext}"
        self.rec_final_name = final_name
        self.rec_size = (w, h)
        self.rec_started_ts = now
        self.rec_last_frame_ts = now
        self.rec_end_ts = now + max(5, int(seconds))
        self.rec_reason = reason
        self.rec_kind = kind
        self.rec_frames_written = 0
        self.rec_pending_event = None

        if include_prebuffer:
            pre_secs = int(self.settings.get("suspicious_rules", {}).get("pre_buffer_seconds", 12))
            cutoff = now - pre_secs
            for fts, fimg in list(self.pre_buffer):
                if fts >= cutoff:
                    self._write_rec_frame_locked(fimg)

        print(f"[ai] Started {kind} recording -> {final_name} ({w}x{h} @ {fps}fps)")
        return final_name

    def trigger_manual_record(self, seconds=60, reason="تسجيل يدوي", fps=8.0):
        with self.lock:
            ref_img = self.last_raw_frame
            if ref_img is None and self.pre_buffer:
                ref_img = self.pre_buffer[-1][1]
            if ref_img is None:
                return None
            fname = self.start_recording_locked(
                ref_img.shape, seconds, reason, kind="manual_record", fps=fps, include_prebuffer=False
            )
            if fname is not None:
                self._write_rec_frame_locked(ref_img)
            return fname

    def stop_recording(self):
        with self.lock:
            return self._finalize_recording_locked()

    def push_recording_frame(self, jpg_bytes):
        """Accepts a raw JPEG frame strictly for latest frame / manual recording without triggering AI suspicious rules."""
        arr = np.frombuffer(jpg_bytes, dtype=np.uint8)
        frame = cv2.imdecode(arr, cv2.IMREAD_COLOR)
        if frame is None:
            return {"ok": False}
        now = time.time()
        with self.lock:
            self.last_raw_frame = frame
            if self.rec_writer is not None:
                self._write_rec_frame_locked(frame)
                if now >= self.rec_end_ts:
                    res = self._finalize_recording_locked()
                    return {"ok": True, "recording_active": False, "finalized": res}
            return {
                "ok": True,
                "recording_active": self.rec_writer is not None,
                "recording_filename": self.rec_final_name,
                "frames": self.rec_frames_written,
            }

    def _save_snapshot(self, bgr_img, prefix="evt"):
        ts = datetime.datetime.now().strftime("%Y%m%d_%H%M%S_%f")[:18]
        fname = f"{prefix}_{ts}.jpg"
        imwrite_unicode(SNAPSHOTS_DIR / fname, bgr_img, 85)
        return f"/media/snapshots/{fname}"

    def _cleanup_retention(self, max_days):
        now = time.time()
        if now - self.last_retention_cleanup_ts < 3600:
            return
        self.last_retention_cleanup_ts = now
        cutoff = now - max(1, max_days) * 86400
        for folder in (RECORDINGS_DIR, SNAPSHOTS_DIR):
            for p in folder.iterdir():
                if not p.is_file() or p.name.startswith("."):
                    continue
                limit = cutoff - max_days * 86400 if p.name.startswith("suspicious_") else cutoff
                try:
                    if p.stat().st_mtime < limit:
                        p.unlink(missing_ok=True)
                except Exception:
                    pass

    def analyze_frame(self, jpg_bytes):
        arr = np.frombuffer(jpg_bytes, dtype=np.uint8)
        frame = cv2.imdecode(arr, cv2.IMREAD_COLOR)
        if frame is None:
            return {"ok": False}

        now = time.time()
        now_dt = datetime.datetime.now()
        h, w = frame.shape[:2]
        events = []

        with self.lock:
            self.last_raw_frame = frame
            rules = self.settings.get("suspicious_rules", {})
            sus_enabled = rules.get("enabled", True)
            face_thresh = float(rules.get("face_match_threshold", 0.36))
            loiter_limit = float(rules.get("loiter_seconds", 15))
            auto_rec_secs = int(rules.get("auto_record_seconds", 20))
            tamper_thresh = float(rules.get("tamper_dark_threshold", 16))

            # Gap protection: if frames weren't streaming continuously (>3.5s gap),
            # reset temporal trackers so stale comparisons NEVER trigger false suspicious alerts!
            dt = (now - self.last_analyze_ts) if self.last_analyze_ts > 0 else 999.0
            is_continuous = 0.05 <= dt <= 3.5
            self.last_analyze_ts = now

            gray = cv2.cvtColor(frame, cv2.COLOR_BGR2GRAY)
            mean_lum = float(np.mean(gray))
            std_lum = float(np.std(gray))

            if not is_continuous:
                self.prev_gray = gray
                self.loiter_accum_sec = 0.0
                self.motion_streak = 0
                self.tamper_dark_streak = 0

            # 1. Motion inside ROI (requires continuous stream & significant area >1.5%)
            motion_in_roi = False
            if is_continuous and self.prev_gray is not None and self.prev_gray.shape == gray.shape:
                diff = cv2.absdiff(self.prev_gray, gray)
                _, th = cv2.threshold(diff, 38, 255, cv2.THRESH_BINARY)
                contours, _ = cv2.findContours(th, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
                for cnt in contours:
                    if cv2.contourArea(cnt) > (w * h * 0.08):
                        x, y, bw, bh = cv2.boundingRect(cnt)
                        cx, cy = (x + bw / 2.0) / w, (y + bh / 2.0) / h
                        if self._point_in_roi(cx, cy):
                            motion_in_roi = True
                            break
            self.prev_gray = gray
            self.motion_streak = (self.motion_streak + 1) if motion_in_roi else 0

            # 2. Face Detection (YuNet) & Recognition (SFace)
            detected_faces = []
            unknown_in_roi = False
            known_in_roi = []

            if self.detector is not None:
                self.detector.setInputSize((w, h))
                _, faces = self.detector.detect(frame)
                if faces is not None:
                    for f in faces:
                        fx, fy, fw, fh = float(f[0]), float(f[1]), float(f[2]), float(f[3])
                        cx, cy = (fx + fw / 2.0) / w, (fy + fh / 2.0) / h
                        in_roi = self._point_in_roi(cx, cy)

                        best_name = None
                        best_score = 0.0
                        if self.recognizer is not None and self.face_db:
                            try:
                                aligned = self.recognizer.alignCrop(frame, f)
                                feat = self.recognizer.feature(aligned)
                                for _, prof in self.face_db.items():
                                    score = float(
                                        self.recognizer.match(
                                            feat, prof["feat"], cv2.FaceRecognizerSF_FR_COSINE
                                        )
                                    )
                                    if score > best_score:
                                        best_score = score
                                        best_name = prof["name"]
                            except Exception:
                                pass

                        is_known = best_name is not None and best_score >= face_thresh
                        if in_roi:
                            if is_known:
                                known_in_roi.append((best_name, best_score))
                            else:
                                unknown_in_roi = True

                        detected_faces.append(
                            {
                                "bbox_norm": [
                                    round(max(0.0, fx / w), 4),
                                    round(max(0.0, fy / h), 4),
                                    round(min(1.0, fw / w), 4),
                                    round(min(1.0, fh / h), 4),
                                ],
                                "known": is_known,
                                "name": best_name if is_known else "مجهول",
                                "score": round(best_score, 3),
                                "in_roi": in_roi,
                            }
                        )

            # 3. Known / Unknown visitor events (debounced)
            for kname, kscore in known_in_roi:
                if now - self.last_known_seen.get(kname, 0) > 45:
                    self.last_known_seen[kname] = now
                    snap_url = self._save_snapshot(frame, "known")
                    events.append(
                        {
                            "id": "",
                            "timestamp": "",
                            "unix_ts": 0,
                            "kind": "face_known",
                            "severity": "info",
                            "title": f"تم التعرف على: {kname}",
                            "details": f"وصل {kname} أمام الباب (تطابق {int(kscore * 100)}%)",
                            "person_name": kname,
                            "snapshot_url": snap_url,
                            "video_url": None,
                            "latency_ms": None,
                        }
                    )

            if unknown_in_roi and not self.prev_unknown_present:
                self.unknown_visit_timestamps.append(now)
                if now - self.last_unknown_event_ts > 35:
                    self.last_unknown_event_ts = now
                    snap_url = self._save_snapshot(frame, "unknown")
                    events.append(
                        {
                            "id": "",
                            "timestamp": "",
                            "unix_ts": 0,
                            "kind": "face_unknown",
                            "severity": "warning",
                            "title": "شخص غير معروف أمام الباب",
                            "details": "تم رصد وجه غير مسجل في منطقة الباب",
                            "person_name": None,
                            "snapshot_url": snap_url,
                            "video_url": None,
                            "latency_ms": None,
                        }
                    )
            self.prev_unknown_present = unknown_in_roi

            # 4. Suspicious Behavior Engine (strictly continuous stream & never hijacks manual recording!)
            suspicious_active = False
            suspicious_reason = ""
            loiter_elapsed = 0.0

            if sus_enabled and is_continuous:
                # Rule A: Loitering (unknown face OR sustained consecutive motion without known face)
                if unknown_in_roi or (self.motion_streak >= 2 and not known_in_roi):
                    self.loiter_accum_sec += min(dt, 1.5)
                    loiter_elapsed = self.loiter_accum_sec
                    if loiter_elapsed >= loiter_limit:
                        suspicious_active = True
                        suspicious_reason = f"تسكع / وقوف مشبوه قرب الباب ({int(loiter_elapsed)}ث)"
                        if now - self.last_loiter_alert_ts > 60:
                            self.last_loiter_alert_ts = now
                            snap_url = self._save_snapshot(frame, "suspicious_loiter")
                            vid_name = (
                                self.start_recording_locked(
                                    frame.shape, auto_rec_secs, suspicious_reason, kind="suspicious_loitering", fps=2.0
                                )
                                if self.rec_kind != "manual_record"
                                else None
                            )
                            # Publish immediate alert with real snapshot only; defer video_url until finalized!
                            events.append(
                                {
                                    "id": "",
                                    "timestamp": "",
                                    "unix_ts": 0,
                                    "kind": "suspicious_loitering",
                                    "severity": "critical",
                                    "title": "سلوك مشبوه: وقوف طويل أمام الباب",
                                    "details": f"{suspicious_reason} — جارٍ تسجيل المقطع تلقائياً",
                                    "person_name": None,
                                    "snapshot_url": snap_url,
                                    "video_url": None,
                                    "latency_ms": None,
                                }
                            )
                            if vid_name and self.rec_pending_event is None:
                                self.rec_pending_event = {
                                    "id": "",
                                    "timestamp": "",
                                    "unix_ts": 0,
                                    "kind": "suspicious_loitering",
                                    "severity": "critical",
                                    "title": "تم حفظ فيديو: وقوف طويل أمام الباب",
                                    "details": f"{suspicious_reason} — اكتمل حفظ مقطع الفيديو",
                                    "person_name": None,
                                    "snapshot_url": snap_url,
                                    "video_url": None,
                                    "latency_ms": None,
                                }
                else:
                    self.loiter_accum_sec = max(0.0, self.loiter_accum_sec - dt * 1.5)

                # Rule B: Night-Watch Presence
                if rules.get("night_watch_enabled", True) and (unknown_in_roi or self.motion_streak >= 2):
                    if self._in_time_window(
                        now_dt, rules.get("night_start", "00:00"), rules.get("night_end", "05:30")
                    ):
                        suspicious_active = True
                        suspicious_reason = "حركة ليلية في ساعات المراقبة الحساسة"
                        if now - self.last_night_alert_ts > 90:
                            self.last_night_alert_ts = now
                            snap_url = self._save_snapshot(frame, "suspicious_night")
                            vid_name = (
                                self.start_recording_locked(
                                    frame.shape, auto_rec_secs, suspicious_reason, kind="suspicious_night", fps=2.0
                                )
                                if self.rec_kind != "manual_record"
                                else None
                            )
                            events.append(
                                {
                                    "id": "",
                                    "timestamp": "",
                                    "unix_ts": 0,
                                    "kind": "suspicious_night",
                                    "severity": "critical",
                                    "title": "تنبيه ليلي أمام الباب",
                                    "details": "تم رصد حركة/شخص خلال ساعات المراقبة الليلية — جارٍ التسجيل تلقائياً",
                                    "person_name": None,
                                    "snapshot_url": snap_url,
                                    "video_url": None,
                                    "latency_ms": None,
                                }
                            )
                            if vid_name and self.rec_pending_event is None:
                                self.rec_pending_event = {
                                    "id": "",
                                    "timestamp": "",
                                    "unix_ts": 0,
                                    "kind": "suspicious_night",
                                    "severity": "critical",
                                    "title": "تم حفظ فيديو: تنبيه ليلي أمام الباب",
                                    "details": "اكتمل حفظ المقطع الليلي التلقائي",
                                    "person_name": None,
                                    "snapshot_url": snap_url,
                                    "video_url": None,
                                    "latency_ms": None,
                                }

                # Rule C: Repeated Unknown Visits
                rep_limit = int(rules.get("repeated_visits_limit", 3))
                rep_win = int(rules.get("repeated_window_minutes", 60)) * 60
                recent_unknowns = [t for t in self.unknown_visit_timestamps if now - t <= rep_win]
                if len(recent_unknowns) >= rep_limit and unknown_in_roi:
                    suspicious_active = True
                    suspicious_reason = f"تكرار مريب لزائر مجهول ({len(recent_unknowns)} مرات)"
                    if now - self.last_repeated_alert_ts > 300:
                        self.last_repeated_alert_ts = now
                        snap_url = self._save_snapshot(frame, "suspicious_repeat")
                        vid_name = (
                            self.start_recording_locked(
                                frame.shape, auto_rec_secs, suspicious_reason, kind="suspicious_repeated", fps=2.0
                            )
                            if self.rec_kind != "manual_record"
                            else None
                        )
                        events.append(
                            {
                                "id": "",
                                "timestamp": "",
                                "unix_ts": 0,
                                "kind": "suspicious_repeated",
                                "severity": "critical",
                                "title": "تكرار مريب أمام الباب",
                                "details": f"تكرر ظهور شخص مجهول {len(recent_unknowns)} مرات خلال ساعة — جارٍ التسجيل",
                                "person_name": None,
                                "snapshot_url": snap_url,
                                "video_url": None,
                                "latency_ms": None,
                            }
                        )
                        if vid_name and self.rec_pending_event is None:
                            self.rec_pending_event = {
                                "id": "",
                                "timestamp": "",
                                "unix_ts": 0,
                                "kind": "suspicious_repeated",
                                "severity": "critical",
                                "title": "تم حفظ فيديو: تكرار مريب أمام الباب",
                                "details": f"اكتمل حفظ مقطع الزائر المتكرر ({len(recent_unknowns)} مرات)",
                                "person_name": None,
                                "snapshot_url": snap_url,
                                "video_url": None,
                                "latency_ms": None,
                            }

                # Rule D: Lens Occlusion / Tampering (requires >= 8 consecutive dark frames, never 1 blank frame!)
                if mean_lum < tamper_thresh and std_lum < 6.0:
                    self.tamper_dark_streak += 1
                    if self.tamper_dark_streak >= 8:
                        suspicious_active = True
                        suspicious_reason = "احتمال تغطية العدسة أو عبث بالكاميرا"
                        if now - self.last_tamper_alert_ts > 120:
                            self.last_tamper_alert_ts = now
                            snap_url = self._save_snapshot(frame, "suspicious_tamper")
                            vid_name = (
                                self.start_recording_locked(
                                    frame.shape, auto_rec_secs, suspicious_reason, kind="suspicious_tamper", fps=2.0
                                )
                                if self.rec_kind != "manual_record"
                                else None
                            )
                            events.append(
                                {
                                    "id": "",
                                    "timestamp": "",
                                    "unix_ts": 0,
                                    "kind": "suspicious_tamper",
                                    "severity": "critical",
                                    "title": "تحذير عبث أو تغطية الكاميرا",
                                    "details": "انخفضت إضاءة الصورة فجأة بشكل غير طبيعي — جارٍ حفظ المقطع المسبق",
                                    "person_name": None,
                                    "snapshot_url": snap_url,
                                    "video_url": None,
                                    "latency_ms": None,
                                }
                            )
                            if vid_name and self.rec_pending_event is None:
                                self.rec_pending_event = {
                                    "id": "",
                                    "timestamp": "",
                                    "unix_ts": 0,
                                    "kind": "suspicious_tamper",
                                    "severity": "critical",
                                    "title": "تم حفظ فيديو: تحذير عبث بالكاميرا",
                                    "details": "اكتمل حفظ مقطع العبث / تغطية العدسة",
                                    "person_name": None,
                                    "snapshot_url": snap_url,
                                    "video_url": None,
                                    "latency_ms": None,
                                }
                else:
                    self.tamper_dark_streak = 0

            # 5. Smart Scheduled Recording (Video MP4 or Periodic Photo JPEG)
            weekday = now_dt.weekday()
            for sch in self.settings.get("schedules", []):
                if not sch.get("enabled", False):
                    continue
                if weekday not in (sch.get("days") or [0, 1, 2, 3, 4, 5, 6]):
                    continue
                if not self._in_time_window(now_dt, sch.get("start_time", "00:00"), sch.get("end_time", "23:59")):
                    continue
                sid = sch.get("id", "sch")
                self._cleanup_retention(int(sch.get("retention_days", 14)))
                if sch.get("mode") == "photo":
                    iv = max(5, int(sch.get("interval_seconds", 60)))
                    if now - self.last_schedule_photo_ts.get(sid, 0) >= iv:
                        self.last_schedule_photo_ts[sid] = now
                        snap_url = self._save_snapshot(frame, "sched_photo")
                        events.append(
                            {
                                "id": "",
                                "timestamp": "",
                                "unix_ts": 0,
                                "kind": "scheduled_photo",
                                "severity": "info",
                                "title": f"لقطة مجدولة ({sch.get('name', '')})",
                                "details": "تم التقاط صورة ضمن الجدول المحدد",
                                "person_name": None,
                                "snapshot_url": snap_url,
                                "video_url": None,
                                "latency_ms": None,
                            }
                        )
                elif sch.get("mode") == "video":
                    clip_dur = max(15, int(sch.get("clip_duration_seconds", 60)))
                    if self.rec_writer is None and now >= self.last_schedule_video_end.get(sid, 0):
                        vid_name = self.start_recording_locked(
                            frame.shape, clip_dur, sch.get("name", "تسجيل مجدول"), kind="scheduled_video", fps=2.0
                        )
                        self.last_schedule_video_end[sid] = now + clip_dur + 2
                        if vid_name:
                            # Defer publishing scheduled_video event until recording actually finalizes on disk!
                            self.rec_pending_event = {
                                "id": "",
                                "timestamp": "",
                                "unix_ts": 0,
                                "kind": "scheduled_video",
                                "severity": "info",
                                "title": f"تسجيل فيديو مجدول ({sch.get('name', '')})",
                                "details": f"تم حفظ مقطع فيديو مجدول ({clip_dur} ثانية)",
                                "person_name": None,
                                "snapshot_url": None,
                                "video_url": None,
                                "latency_ms": None,
                            }

            # 6. Annotate frame for Android MJPEG stream
            annotated = frame.copy()
            poly = self.settings.get("roi_polygon") or []
            if len(poly) >= 3:
                pts = np.array([[int(px * w), int(py * h)] for px, py in poly], dtype=np.int32)
                color = (0, 0, 255) if suspicious_active else (246, 130, 59)
                cv2.polylines(annotated, [pts], True, color, 2)

            for f in detected_faces:
                bx, by, bw, bh = f["bbox_norm"]
                x1, y1 = int(bx * w), int(by * h)
                x2, y2 = int((bx + bw) * w), int((by + bh) * h)
                color = (129, 185, 16) if f["known"] else ((68, 68, 239) if suspicious_active else (11, 158, 245))
                cv2.rectangle(annotated, (x1, y1), (x2, y2), color, 2)
                lbl = f"{f['name']}" if f["known"] else "UNKNOWN"
                cv2.putText(annotated, lbl, (x1, max(16, y1 - 6)), cv2.FONT_HERSHEY_SIMPLEX, 0.55, color, 2)

            # Update Pre-Event buffer & write active auto/scheduled recording
            self.pre_buffer.append((now, annotated.copy()))
            if self.rec_writer is not None:
                self._write_rec_frame_locked(annotated if self.rec_kind != "manual_record" else frame)
                if now >= self.rec_end_ts:
                    self._finalize_recording_locked()

            # Drain any finalized video events (including ones finalized by background watchdog)
            if self.pending_finalized_events:
                events.extend(self.pending_finalized_events)
                self.pending_finalized_events.clear()

            ok_enc, enc = cv2.imencode(".jpg", annotated, [int(cv2.IMWRITE_JPEG_QUALITY), 80])
            b64_img = base64.b64encode(enc.tobytes()).decode("ascii") if ok_enc else None

            return {
                "ok": True,
                "faces": detected_faces,
                "motion_in_roi": motion_in_roi,
                "loiter_elapsed_sec": round(loiter_elapsed, 1),
                "suspicious_active": suspicious_active,
                "suspicious_reason": suspicious_reason,
                "recording_active": self.rec_writer is not None,
                "annotated_jpg_b64": b64_img,
                "events": events,
            }


engine = VisionEngine()


class WorkerHandler(BaseHTTPRequestHandler):
    def log_message(self, format, *args):
        pass

    def _send_json(self, code, obj):
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _is_authorized(self):
        if not INTERNAL_AUTH_TOKEN:
            # Fail closed if launched without parent internal token
            return False
        provided = (self.headers.get("X-SDC-Internal-Token") or "").strip()
        return bool(provided) and hmac.compare_digest(provided, INTERNAL_AUTH_TOKEN)

    def do_GET(self):
        if not self._is_authorized():
            self._send_json(401, {"ok": False, "error": "Unauthorized"})
            return
        if self.path == "/health":
            self._send_json(
                200,
                {
                    "ok": True,
                    "faces_loaded": len(engine.face_db),
                    "recording_active": engine.rec_writer is not None,
                },
            )
        else:
            self._send_json(404, {"ok": False})

    def do_POST(self):
        if not self._is_authorized():
            self._send_json(401, {"ok": False, "error": "Unauthorized"})
            return
        try:
            cl = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            self._send_json(400, {"ok": False, "error": "Invalid Content-Length"})
            return
        if cl < 0 or cl > MAX_REQUEST_BYTES:
            self._send_json(413, {"ok": False, "error": "Payload too large"})
            return
        raw = self.rfile.read(cl) if cl > 0 else b""
        if self.path == "/analyze":
            res = engine.analyze_frame(raw)
            self._send_json(200, res)
        elif self.path == "/record/frame":
            res = engine.push_recording_frame(raw)
            self._send_json(200, res)
        elif self.path == "/record/stop":
            res = engine.stop_recording()
            if res:
                self._send_json(200, {"ok": True, **res})
            else:
                self._send_json(200, {"ok": True, "filename": None, "url": None, "size_bytes": 0})
        elif self.path == "/config":
            try:
                engine.update_settings(json.loads(raw.decode("utf-8")))
                self._send_json(200, {"ok": True})
            except Exception as e:
                self._send_json(400, {"ok": False, "error": str(e)})
        elif self.path == "/faces/enroll":
            try:
                v = json.loads(raw.decode("utf-8"))
                # Strictly confine face file lookup inside FACES_DIR — never allow arbitrary filesystem paths!
                raw_ref = v.get("image_file") or v.get("image_path") or ""
                safe_path = resolve_safe_face_file(raw_ref)
                if safe_path is None:
                    self._send_json(403, {"ok": False, "error": "Forbidden face image path"})
                    return
                ok, err, emb = engine.enroll_face(v["id"], v["name"], str(safe_path))
                self._send_json(200 if ok else 400, {"ok": ok, "error": None if ok else err, "embedding": emb})
            except Exception as e:
                self._send_json(400, {"ok": False, "error": str(e)})
        elif self.path == "/faces/sync":
            try:
                v = json.loads(raw.decode("utf-8"))
                embs = engine.sync_faces(v.get("faces", []))
                self._send_json(200, {"ok": True, "embeddings": embs})
            except Exception as e:
                self._send_json(400, {"ok": False, "error": str(e)})
        elif self.path == "/faces/delete":
            try:
                v = json.loads(raw.decode("utf-8"))
                engine.delete_face(v["id"])
                self._send_json(200, {"ok": True})
            except Exception as e:
                self._send_json(400, {"ok": False, "error": str(e)})
        elif self.path == "/record":
            try:
                v = json.loads(raw.decode("utf-8")) if raw else {}
                secs = int(v.get("seconds", 60))
                fps = float(v.get("fps", 8.0))
                fname = engine.trigger_manual_record(secs, v.get("reason", "تسجيل يدوي"), fps=fps)
                if fname:
                    self._send_json(200, {"ok": True, "recording_active": True, "filename": fname, "url": f"/media/recordings/{fname}"})
                else:
                    self._send_json(503, {"ok": False, "error": "شغّل البث المباشر أولاً لبدء التسجيل"})
            except Exception as e:
                self._send_json(400, {"ok": False, "error": str(e)})
        else:
            self._send_json(404, {"ok": False})


if __name__ == "__main__":
    srv = ThreadingHTTPServer(("127.0.0.1", 8788), WorkerHandler)
    print("[ai] SmartDoorCam Vision Worker listening on http://127.0.0.1:8788")
    srv.serve_forever()
