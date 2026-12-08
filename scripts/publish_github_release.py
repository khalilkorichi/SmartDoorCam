#!/usr/bin/env python3
"""
SmartDoorCam Automated GitHub Release Publisher (Windows/Linux/macOS, Python 3 stdlib only).

Solves Go-on-Windows `gh.exe` / Windows Schannel `SEC_E_UNTRUSTED_ROOT` failures under
HTTPS proxies by using Python's OpenSSL `ssl.create_default_context()` (which natively
honors `SSL_CERT_FILE` and `HTTPS_PROXY` with full TLS certificate verification enabled).

Security guarantees:
- Strict TLS verification ALWAYS enabled (never disables certificate checks).
- Strict host allowlist: only `api.github.com` and `uploads.github.com`.
- Reads token strictly in-memory from `GH_TOKEN` or `gh auth token`; NEVER prints or saves it.
- Streams APK binaries in 256 KiB chunks directly to GitHub Releases (never tracked in Git).
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import http.client
import json
import os
import re
import ssl
import subprocess
import sys
import time
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

ALLOWED_HOSTS = frozenset({"api.github.com", "uploads.github.com"})
REPO_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.-]*/[A-Za-z0-9][A-Za-z0-9_.-]*$")
DEFAULT_ASSETS = (
    "app-arm64-v8a-debug.apk",
    "app-armeabi-v7a-debug.apk",
    "app-x86_64-debug.apk",
    "checksums.txt",
)
CHUNK_BYTES = 256 * 1024
USER_AGENT = "SmartDoorCam-Release-Publisher/1.0"


def resolve_token() -> str:
    env_tok = (os.environ.get("GH_TOKEN") or os.environ.get("GITHUB_TOKEN") or "").strip()
    if env_tok:
        return env_tok
    try:
        proc = subprocess.run(
            ["gh", "auth", "token"],
            capture_output=True,
            text=True,
            timeout=15,
            check=False,
        )
        tok = (proc.stdout or "").strip()
        if proc.returncode == 0 and len(tok) >= 10:
            return tok
    except FileNotFoundError:
        pass
    raise RuntimeError(
        "GitHub token unavailable. Run `gh auth login` once or provide GH_TOKEN."
    )


def build_ssl_context() -> ssl.SSLContext:
    # Uses OpenSSL default verify paths + SSL_CERT_FILE automatically; full TLS verification ON.
    ctx = ssl.create_default_context()
    ctx.check_hostname = True
    ctx.verify_mode = ssl.CERT_REQUIRED
    return ctx


def open_https_connection(
    host: str,
    timeout: int = 120,
    ssl_ctx: Optional[ssl.SSLContext] = None,
) -> http.client.HTTPSConnection:
    if host not in ALLOWED_HOSTS:
        raise ValueError(f"Blocked untrusted host: {host}")
    ctx = ssl_ctx or build_ssl_context()
    proxies = urllib.request.getproxies()
    https_proxy = proxies.get("https") or proxies.get("all")
    if https_proxy and not urllib.request.proxy_bypass(host):
        parsed = urllib.parse.urlparse(
            https_proxy if "://" in https_proxy else f"http://{https_proxy}"
        )
        proxy_host = parsed.hostname
        proxy_port = parsed.port or (443 if parsed.scheme == "https" else 8080)
        if not proxy_host:
            raise ValueError("Invalid HTTPS_PROXY configuration")
        conn = http.client.HTTPSConnection(
            proxy_host, proxy_port, timeout=timeout, context=ctx
        )
        tunnel_headers: Dict[str, str] = {}
        if parsed.username is not None:
            user = urllib.parse.unquote(parsed.username)
            pwd = urllib.parse.unquote(parsed.password or "")
            cred = base64.b64encode(f"{user}:{pwd}".encode("utf-8")).decode("ascii")
            tunnel_headers["Proxy-Authorization"] = f"Basic {cred}"
        conn.set_tunnel(host, 443, headers=tunnel_headers or None)
        return conn
    return http.client.HTTPSConnection(host, 443, timeout=timeout, context=ctx)


def api_request(
    method: str,
    path: str,
    token: str,
    payload: Optional[Dict[str, Any]] = None,
    timeout: int = 45,
) -> Tuple[int, Any, Dict[str, str]]:
    body_bytes = (
        json.dumps(payload, ensure_ascii=False).encode("utf-8")
        if payload is not None
        else None
    )
    headers = {
        "Authorization": f"Bearer {token}",
        "Accept": "application/vnd.github+json",
        "X-GitHub-Api-Version": "2022-11-28",
        "User-Agent": USER_AGENT,
    }
    if body_bytes is not None:
        headers["Content-Type"] = "application/json; charset=utf-8"
        headers["Content-Length"] = str(len(body_bytes))

    conn = open_https_connection("api.github.com", timeout=timeout)
    try:
        conn.request(method, path, body=body_bytes, headers=headers)
        resp = conn.getresponse()
        raw = resp.read()
        resp_headers = {k.lower(): v for k, v in resp.getheaders()}
        parsed: Any = None
        if raw:
            try:
                parsed = json.loads(raw.decode("utf-8"))
            except Exception:
                parsed = raw.decode("utf-8", errors="replace")
        return resp.status, parsed, resp_headers
    finally:
        conn.close()


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while True:
            chunk = f.read(CHUNK_BYTES)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest().lower()


def content_type_for(path: Path) -> str:
    suf = path.suffix.lower()
    if suf == ".apk":
        return "application/vnd.android.package-archive"
    if suf in (".txt", ".md", ".sha256"):
        return "text/plain; charset=utf-8"
    return "application/octet-stream"


def upload_asset_streaming(
    repo: str,
    release_id: int,
    file_path: Path,
    token: str,
    max_attempts: int = 3,
) -> Dict[str, Any]:
    size = file_path.stat().st_size
    encoded_name = urllib.parse.quote(file_path.name, safe=".-_")
    upload_path = f"/repos/{repo}/releases/{release_id}/assets?name={encoded_name}"
    ctype = content_type_for(file_path)

    last_err: Optional[str] = None
    for attempt in range(1, max_attempts + 1):
        conn = open_https_connection("uploads.github.com", timeout=300)
        try:
            conn.putrequest("POST", upload_path)
            conn.putheader("Authorization", f"Bearer {token}")
            conn.putheader("Accept", "application/vnd.github+json")
            conn.putheader("X-GitHub-Api-Version", "2022-11-28")
            conn.putheader("User-Agent", USER_AGENT)
            conn.putheader("Content-Type", ctype)
            conn.putheader("Content-Length", str(size))
            conn.endheaders()

            sent = 0
            with file_path.open("rb") as f:
                while True:
                    chunk = f.read(CHUNK_BYTES)
                    if not chunk:
                        break
                    conn.send(chunk)
                    sent += len(chunk)

            resp = conn.getresponse()
            raw = resp.read()
            if 200 <= resp.status < 300:
                data = json.loads(raw.decode("utf-8"))
                print(
                    f"  UPLOADED: {file_path.name} ({sent / (1024 * 1024):.2f} MB, HTTP {resp.status})",
                    flush=True,
                )
                return data
            err_msg = raw.decode("utf-8", errors="replace")[:300]
            last_err = f"HTTP {resp.status}: {err_msg}"
            if resp.status in (400, 401, 403, 404, 422):
                break
        except Exception as exc:
            last_err = str(exc)
        finally:
            conn.close()

        if attempt < max_attempts:
            wait_s = attempt * 3
            print(
                f"  RETRY {attempt}/{max_attempts} for {file_path.name} in {wait_s}s ({last_err})",
                flush=True,
            )
            time.sleep(wait_s)

    raise RuntimeError(f"Failed uploading {file_path.name}: {last_err}")


def delete_asset(repo: str, asset_id: int, token: str) -> None:
    code, body, _ = api_request(
        "DELETE", f"/repos/{repo}/releases/assets/{asset_id}", token
    )
    if code not in (204, 404):
        raise RuntimeError(f"Failed deleting asset {asset_id}: HTTP {code} {body}")


def resolve_asset_paths(
    assets_dir: Optional[str], explicit_files: List[str]
) -> List[Path]:
    paths: List[Path] = []
    if assets_dir:
        base = Path(assets_dir)
        for name in DEFAULT_ASSETS:
            p = base / name
            if not p.is_file():
                raise FileNotFoundError(f"Missing expected release asset: {p}")
            paths.append(p)
    for raw in explicit_files:
        p = Path(raw)
        if not p.is_file():
            raise FileNotFoundError(f"Missing asset file: {p}")
        if p.resolve() not in {x.resolve() for x in paths}:
            paths.append(p)
    if not paths:
        raise ValueError("Provide --assets-dir and/or one or more --asset files.")
    return paths


def verify_release(
    repo: str,
    tag: str,
    expected_files: List[Path],
    token: str,
    require_latest: bool,
) -> None:
    # 1. Verify push permission & authenticated API health
    p_code, repo_info, p_hdrs = api_request("GET", f"/repos/{repo}", token)
    if p_code != 200 or not isinstance(repo_info, dict):
        raise RuntimeError(f"Cannot inspect repo {repo}: HTTP {p_code}")
    can_push = bool((repo_info.get("permissions") or {}).get("push"))
    rem = p_hdrs.get("x-ratelimit-remaining", "?")
    print(f"AUTH_OK: repo={repo} push={can_push} rate_remaining={rem}")

    # 2. Verify uploads.github.com strict TLS + proxy tunnel handshake
    t_conn = open_https_connection("uploads.github.com", timeout=20)
    try:
        t_conn.connect()
        print("UPLOADS_TLS_OK=True")
    finally:
        t_conn.close()

    # 3. Verify live release metadata & exact asset sizes + SHA-256 digests
    endpoint = (
        f"/repos/{repo}/releases/latest"
        if require_latest
        else f"/repos/{repo}/releases/tags/{urllib.parse.quote(tag, safe='')}"
    )
    code, rel, _ = api_request("GET", endpoint, token)
    if code != 200 or not isinstance(rel, dict):
        raise RuntimeError(f"Release check failed ({endpoint}): HTTP {code}")
    if rel.get("tag_name") != tag:
        raise RuntimeError(
            f"Expected latest tag '{tag}', but GitHub returned '{rel.get('tag_name')}'"
        )
    if rel.get("draft") or rel.get("prerelease"):
        raise RuntimeError(
            f"Release {tag} has invalid flags: draft={rel.get('draft')} pre={rel.get('prerelease')}"
        )

    remote_by_name = {a["name"]: a for a in (rel.get("assets") or [])}
    for local_file in expected_files:
        remote = remote_by_name.get(local_file.name)
        if not remote:
            raise RuntimeError(f"Asset missing on GitHub Release {tag}: {local_file.name}")
        local_size = local_file.stat().st_size
        remote_size = int(remote.get("size") or 0)
        if local_size != remote_size:
            raise RuntimeError(
                f"Size mismatch for {local_file.name}: local={local_size} remote={remote_size}"
            )
        remote_digest = (remote.get("digest") or "").lower().removeprefix("sha256:")
        local_sha = sha256_file(local_file)
        if remote_digest and remote_digest != local_sha:
            raise RuntimeError(
                f"SHA-256 mismatch for {local_file.name}: local={local_sha} remote={remote_digest}"
            )
        print(
            f"  VERIFIED_ASSET: {local_file.name} | {remote_size} bytes | sha256={local_sha[:12]}..."
        )
    print(f"RELEASE_VERIFIED: {rel.get('html_url')} (assets={len(remote_by_name)})")


def publish_release(args: argparse.Namespace) -> int:
    if not REPO_RE.match(args.repo) or ".." in args.repo:
        raise ValueError(f"Invalid repository format: {args.repo}")

    token = resolve_token()
    effective_assets_dir = (
        args.assets_dir
        if args.assets_dir is not None
        else (None if args.asset else "android-app/app/build/outputs/apk/debug")
    )
    asset_paths = resolve_asset_paths(effective_assets_dir, args.asset or [])

    if args.verify_only:
        verify_release(
            repo=args.repo,
            tag=args.tag,
            expected_files=asset_paths,
            token=token,
            require_latest=args.latest,
        )
        return 0

    notes_body = ""
    if args.notes_file:
        notes_path = Path(args.notes_file)
        if not notes_path.is_file():
            raise FileNotFoundError(f"Missing notes file: {notes_path}")
        notes_body = notes_path.read_text(encoding="utf-8")

    # 1. Fetch existing release by tag or create a new one
    tag_enc = urllib.parse.quote(args.tag, safe="")
    code, rel, _ = api_request("GET", f"/repos/{args.repo}/releases/tags/{tag_enc}", token)
    if code == 200 and isinstance(rel, dict):
        release_id = int(rel["id"])
        print(f"EXISTING_RELEASE: id={release_id} tag={args.tag}", flush=True)
        if args.title or notes_body:
            patch_payload: Dict[str, Any] = {
                "draft": False,
                "prerelease": bool(args.prerelease),
                "make_latest": "true" if args.latest else "false",
            }
            if args.title:
                patch_payload["name"] = args.title
            if notes_body:
                patch_payload["body"] = notes_body
            p_code, p_rel, _ = api_request(
                "PATCH", f"/repos/{args.repo}/releases/{release_id}", token, patch_payload
            )
            if p_code != 200 or not isinstance(p_rel, dict):
                raise RuntimeError(f"Failed updating release {args.tag}: HTTP {p_code} {p_rel}")
            rel = p_rel
    elif code == 404:
        create_payload: Dict[str, Any] = {
            "tag_name": args.tag,
            "target_commitish": args.target,
            "name": args.title or args.tag,
            "body": notes_body,
            "draft": False,
            "prerelease": bool(args.prerelease),
            "make_latest": "true" if args.latest else "false",
        }
        c_code, rel, _ = api_request(
            "POST", f"/repos/{args.repo}/releases", token, create_payload
        )
        if c_code not in (200, 201) or not isinstance(rel, dict):
            raise RuntimeError(f"Failed creating release {args.tag}: HTTP {c_code} {rel}")
        release_id = int(rel["id"])
        print(f"CREATED_RELEASE: id={release_id} tag={args.tag} url={rel.get('html_url')}", flush=True)
    else:
        raise RuntimeError(f"Unexpected response checking release {args.tag}: HTTP {code} {rel}")

    # 2. Upload all assets (replacing incomplete/mismatched assets cleanly)
    existing_assets = {a["name"]: a for a in (rel.get("assets") or [])}
    for file_path in asset_paths:
        local_size = file_path.stat().st_size
        local_sha = sha256_file(file_path)
        existing = existing_assets.get(file_path.name)
        if existing is not None:
            remote_state = existing.get("state")
            remote_size = int(existing.get("size") or 0)
            remote_digest = (existing.get("digest") or "").lower().removeprefix("sha256:")
            same_content = (
                remote_state == "uploaded"
                and remote_size == local_size
                and (not remote_digest or remote_digest == local_sha)
            )
            if same_content and not args.clobber:
                print(f"  SKIP_UNCHANGED: {file_path.name} ({local_size} bytes)", flush=True)
                continue
            print(f"  REPLACING_ASSET: {file_path.name} (id={existing['id']})", flush=True)
            delete_asset(args.repo, int(existing["id"]), token)

        upload_asset_streaming(args.repo, release_id, file_path, token)

    # 3. End-to-end live verification against GitHub Releases API
    verify_release(
        repo=args.repo,
        tag=args.tag,
        expected_files=asset_paths,
        token=token,
        require_latest=args.latest,
    )
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Publish and verify SmartDoorCam GitHub Releases with strict OpenSSL TLS."
    )
    parser.add_argument("--repo", default="khalilkorichi/SmartDoorCam")
    parser.add_argument("--tag", required=True, help="Release tag (e.g. v3.33.0)")
    parser.add_argument("--target", default="main", help="Target branch for new release")
    parser.add_argument("--title", default="", help="Release title")
    parser.add_argument("--notes-file", default="", help="UTF-8 Markdown release notes path")
    parser.add_argument(
        "--assets-dir",
        default=None,
        help="Directory containing the 3 per-ABI APKs and checksums.txt (defaults to android-app/app/build/outputs/apk/debug when --asset is not given)",
    )
    parser.add_argument("--asset", action="append", help="Additional asset file(s)")
    parser.add_argument("--latest", action="store_true", default=True)
    parser.add_argument("--prerelease", action="store_true", default=False)
    parser.add_argument("--clobber", action="store_true", default=False)
    parser.add_argument(
        "--verify-only",
        action="store_true",
        help="Verify auth, uploads TLS handshake, and existing release assets without mutating",
    )
    args = parser.parse_args()
    try:
        return publish_release(args)
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
