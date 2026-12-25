#!/usr/bin/env python3
"""Lightweight HTTP update server & Web admin panel for bzbz Android APK updates."""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import os
import re
import secrets
import shutil
import threading
import time
from datetime import datetime, timezone, timedelta
from http import HTTPStatus
from http.cookies import SimpleCookie
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Optional
from urllib.parse import parse_qs, unquote, urlparse

from apk_manifest import inspect_apk

TZ_SHANGHAI = timezone(timedelta(hours=8))
ALLOWED_CHANNELS = {"all", "release", "debug"}
MAX_UPLOAD_BYTES = int(os.environ.get("BZBZ_MAX_UPLOAD_BYTES", str(300 * 1024 * 1024)))
MAX_CONFIG_SYNC_BYTES = 4 * 1024 * 1024
SESSION_COOKIE_NAME = "bzbz_admin_session"
SESSION_TTL_SECONDS = 7 * 24 * 3600


def parse_version_tuple(version_name: str) -> tuple[int, ...]:
    cleaned = version_name.strip().lstrip("vV")
    digits = []
    for ch in cleaned:
        if ch.isdigit() or ch == ".":
            digits.append(ch)
        else:
            break
    parts = [int(p) for p in "".join(digits).split(".") if p.isdigit()]
    return tuple(parts)


def sanitize_filename(name: str) -> str:
    base = os.path.basename(name.strip().replace("\\", "/"))
    safe = re.sub(r"[^A-Za-z0-9._-]+", "_", base).strip("._")
    if not safe:
        safe = f"bzbz-{int(time.time())}.apk"
    if not safe.lower().endswith(".apk"):
        safe += ".apk"
    return safe


def sanitize_profile(name: str) -> str:
    safe = re.sub(r"[^A-Za-z0-9._-]+", "_", (name or "").strip()).strip("._")[:48]
    return safe or "default"


class UpdateRepository:
    def __init__(self, data_dir: Path) -> None:
        self.data_dir = data_dir
        self.apks_dir = data_dir / "apks"
        self.tmp_dir = data_dir / "tmp"
        self.config_sync_dir = data_dir / "config_sync"
        self.metadata_path = data_dir / "metadata.json"
        self.secret_path = data_dir / ".session_secret"
        self.password_path = data_dir / "admin_password.txt"
        self._lock = threading.RLock()

        self.data_dir.mkdir(parents=True, exist_ok=True)
        self.apks_dir.mkdir(parents=True, exist_ok=True)
        self.tmp_dir.mkdir(parents=True, exist_ok=True)
        self.config_sync_dir.mkdir(parents=True, exist_ok=True)
        try:
            os.chmod(self.config_sync_dir, 0o700)
        except OSError:
            pass
        self._clean_stale_tmp()

        self.session_secret = self._load_or_create_secret()
        self.admin_password = self._resolve_admin_password()
        self.sync_token_path = data_dir / "sync_token.txt"
        self.sync_token = self._resolve_sync_token()
        self._versions = self._load_metadata()

    @staticmethod
    def _write_private_bytes(path: Path, data: bytes) -> None:
        flags = os.O_WRONLY | os.O_CREAT | os.O_TRUNC
        if hasattr(os, "O_BINARY"):
            flags |= os.O_BINARY
        fd = os.open(str(path), flags, 0o600)
        try:
            fh = os.fdopen(fd, "wb")
        except Exception:
            try:
                os.close(fd)
            except OSError:
                pass
            raise
        with fh:
            fh.write(data)
        try:
            os.chmod(path, 0o600)
        except OSError:
            pass

    def _clean_stale_tmp(self) -> None:
        for item in self.tmp_dir.iterdir():
            if item.is_file():
                item.unlink(missing_ok=True)

    def _load_or_create_secret(self) -> bytes:
        env_secret = os.environ.get("BZBZ_SESSION_SECRET", "").strip()
        if env_secret:
            return env_secret.encode("utf-8")
        if self.secret_path.exists():
            raw = self.secret_path.read_bytes().strip()
            if raw:
                return raw
        secret = secrets.token_hex(32).encode("ascii")
        self._write_private_bytes(self.secret_path, secret)
        return secret

    def _resolve_admin_password(self) -> str:
        env_pwd = os.environ.get("BZBZ_ADMIN_PASSWORD", "").strip()
        if env_pwd:
            return env_pwd
        if self.password_path.exists():
            saved = self.password_path.read_text(encoding="utf-8").strip()
            if saved:
                return saved
        generated = secrets.token_urlsafe(12)
        self._write_private_bytes(self.password_path, (generated + "\n").encode("utf-8"))
        print(f"[INFO] Generated initial admin password saved in {self.password_path}", flush=True)
        return generated

    def _resolve_sync_token(self) -> str:
        env_tok = os.environ.get("BZBZ_SYNC_TOKEN", "").strip()
        if env_tok:
            return env_tok
        if self.sync_token_path.exists():
            saved = self.sync_token_path.read_text(encoding="utf-8").strip()
            if saved:
                return saved
        generated = secrets.token_urlsafe(18)
        self._write_private_bytes(self.sync_token_path, (generated + "\n").encode("utf-8"))
        print(f"[INFO] Generated dedicated config sync token saved in {self.sync_token_path}", flush=True)
        return generated

    def _load_metadata(self) -> list[dict[str, Any]]:
        if not self.metadata_path.exists():
            return []
        try:
            raw = json.loads(self.metadata_path.read_text(encoding="utf-8"))
            items = raw.get("versions", []) if isinstance(raw, dict) else []
            if not isinstance(items, list):
                return []
            return self._sorted_versions([item for item in items if isinstance(item, dict)])
        except Exception:
            return []

    def _save_metadata_locked(self) -> None:
        tmp = self.metadata_path.with_suffix(".json.tmp")
        payload = {"versions": self._sorted_versions(self._versions)}
        tmp.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
        tmp.replace(self.metadata_path)

    def _sorted_versions(self, items: list[dict[str, Any]]) -> list[dict[str, Any]]:
        return sorted(
            items,
            key=lambda v: (
                int(v.get("versionCode") or 0),
                parse_version_tuple(str(v.get("versionName") or "")),
                int(v.get("uploadedAtMs") or 0),
            ),
            reverse=True,
        )

    def list_versions(self, channel: Optional[str] = None) -> list[dict[str, Any]]:
        with self._lock:
            items = self._sorted_versions(list(self._versions))
            if not channel or channel == "all":
                return [dict(v) for v in items]
            filtered = [v for v in items if v.get("channel") in (channel, "all")]
            return [dict(v) for v in filtered]

    def add_apk_from_temp(
        self,
        temp_path: Path,
        original_filename: str,
        channel: str = "all",
        version_name_override: Optional[str] = None,
        version_code_override: Optional[int] = None,
        changelog: str = "",
    ) -> dict[str, Any]:
        safe_channel = channel.strip().lower() if channel else "all"
        if safe_channel not in ALLOWED_CHANNELS:
            raise ValueError(f"Unsupported channel: {safe_channel}")

        manifest = inspect_apk(temp_path)
        version_name = (version_name_override or manifest.version_name or "").strip()
        if not version_name:
            raise ValueError("无法从 APK 解析 versionName，请在表单中手动填写版本号")

        version_code = version_code_override if version_code_override and version_code_override > 0 else manifest.version_code
        if not version_code or version_code <= 0:
            raise ValueError("无法从 APK 解析 versionCode，请在表单中手动填写版本数字")

        sha = hashlib.sha256()
        total_size = 0
        with temp_path.open("rb") as f:
            while True:
                chunk = f.read(64 * 1024)
                if not chunk:
                    break
                sha.update(chunk)
                total_size += len(chunk)
        if total_size <= 0:
            raise ValueError("上传的 APK 文件为空")
        sha_hex = sha.hexdigest()

        now_ms = int(time.time() * 1000)
        now_str = datetime.now(TZ_SHANGHAI).isoformat(timespec="seconds")
        version_id = f"{safe_channel}-{version_code}-{now_ms}"
        clean_orig = sanitize_filename(original_filename)
        stored_name = f"bzbz-{version_name}-{safe_channel}-{now_ms}.apk"
        stored_name = sanitize_filename(stored_name)

        with self._lock:
            dest = self.apks_dir / stored_name
            shutil.move(str(temp_path), str(dest))
            record: dict[str, Any] = {
                "id": version_id,
                "channel": safe_channel,
                "packageName": manifest.package_name or "blbl.flagz",
                "versionCode": int(version_code),
                "versionName": version_name,
                "changelog": changelog.strip(),
                "fileName": stored_name,
                "originalFileName": clean_orig,
                "apkPath": f"/downloads/{stored_name}",
                "fileSize": total_size,
                "sha256": sha_hex,
                "uploadedAt": now_str,
                "uploadedAtMs": now_ms,
                "downloadCount": 0,
            }
            self._versions.append(record)
            self._versions = self._sorted_versions(self._versions)
            self._save_metadata_locked()
            return dict(record)

    def update_version(self, version_id: str, changelog: Optional[str] = None) -> Optional[dict[str, Any]]:
        if changelog is not None and not isinstance(changelog, str):
            raise ValueError("changelog 必须是字符串")
        with self._lock:
            for item in self._versions:
                if item.get("id") == version_id:
                    if changelog is not None:
                        item["changelog"] = changelog.strip()
                    self._save_metadata_locked()
                    return dict(item)
            return None

    def delete_version(self, version_id: str) -> bool:
        with self._lock:
            target = None
            for item in self._versions:
                if item.get("id") == version_id:
                    target = item
                    break
            if target is None:
                return False
            self._versions = [v for v in self._versions if v.get("id") != version_id]
            file_name = target.get("fileName")
            if isinstance(file_name, str) and file_name:
                apk_path = (self.apks_dir / file_name).resolve()
                if apk_path.parent == self.apks_dir.resolve():
                    apk_path.unlink(missing_ok=True)
            self._save_metadata_locked()
            return True

    def resolve_apk_file(self, raw_name: str) -> Optional[Path]:
        clean = os.path.basename(unquote(raw_name))
        if not clean or clean in (".", ".."):
            return None
        candidate = (self.apks_dir / clean).resolve()
        if candidate.parent != self.apks_dir.resolve():
            return None
        if not candidate.is_file():
            return None
        return candidate

    def record_download(self, stored_name: str) -> None:
        with self._lock:
            changed = False
            for item in self._versions:
                if item.get("fileName") == stored_name:
                    item["downloadCount"] = int(item.get("downloadCount") or 0) + 1
                    changed = True
                    break
            if changed:
                self._save_metadata_locked()

    def save_config_sync(self, profile: str, raw_bytes: bytes) -> dict[str, Any]:
        if not raw_bytes or len(raw_bytes) > MAX_CONFIG_SYNC_BYTES:
            raise ValueError("配置体积无效或超过 4 MiB 限制")
        try:
            parsed = json.loads(raw_bytes.decode("utf-8-sig"))
        except Exception as exc:
            raise ValueError("配置内容不是有效的 JSON") from exc
        if (
            not isinstance(parsed, dict)
            or parsed.get("kind") != "blbl_config_backup"
            or parsed.get("schema") != 2
            or not isinstance(parsed.get("config"), dict)
            or not isinstance(parsed["config"].get("prefs"), dict)
        ):
            raise ValueError("不是有效的 bzbz v2 配置文件")

        safe_profile = sanitize_profile(profile)
        target = (self.config_sync_dir / f"{safe_profile}.json").resolve()
        if target.parent != self.config_sync_dir.resolve():
            raise ValueError("非法配置名称")
        now_ms = int(time.time() * 1000)
        with self._lock:
            tmp = target.with_suffix(f".{secrets.token_hex(6)}.tmp")
            try:
                self._write_private_bytes(tmp, raw_bytes)
                tmp.replace(target)
                try:
                    os.chmod(target, 0o600)
                except OSError:
                    pass
            except Exception:
                tmp.unlink(missing_ok=True)
                raise
        return {
            "ok": True,
            "profile": safe_profile,
            "bytes": len(raw_bytes),
            "updatedAtMs": now_ms,
        }

    def load_config_sync(self, profile: str) -> Optional[tuple[bytes, int]]:
        safe_profile = sanitize_profile(profile)
        target = (self.config_sync_dir / f"{safe_profile}.json").resolve()
        if target.parent != self.config_sync_dir.resolve():
            return None
        with self._lock:
            if not target.is_file():
                return None
            try:
                data = target.read_bytes()
                mtime_ms = int(target.stat().st_mtime * 1000)
                return data, mtime_ms
            except FileNotFoundError:
                return None

    def sign_session(self, expires_at: int) -> str:
        payload = str(expires_at).encode("ascii")
        sig = hmac.new(self.session_secret, payload, hashlib.sha256).hexdigest()
        return f"{expires_at}.{sig}"

    def verify_session(self, token: Optional[str]) -> bool:
        if not token or "." not in token:
            return False
        exp_str, sig = token.split(".", 1)
        if not exp_str.isdigit():
            return False
        exp = int(exp_str)
        if exp < int(time.time()):
            return False
        expected = hmac.new(self.session_secret, exp_str.encode("ascii"), hashlib.sha256).hexdigest()
        return hmac.compare_digest(sig, expected)


class UpdateRequestHandler(BaseHTTPRequestHandler):
    repo: UpdateRepository
    web_index_path: Path
    public_base_url: str = ""

    server_version = "BzbzUpdateServer/1.0"

    def setup(self) -> None:
        super().setup()
        try:
            self.connection.settimeout(30.0)
        except OSError:
            pass

    @staticmethod
    def _safe_compare_secret(a: str, b: str) -> bool:
        return hmac.compare_digest(a.encode("utf-8"), b.encode("utf-8"))

    def log_message(self, format: str, *args: Any) -> None:
        ts = datetime.now(TZ_SHANGHAI).strftime("%Y-%m-%d %H:%M:%S")
        print(f"[{ts}] {self.address_string()} - {format % args}", flush=True)

    def _base_url(self) -> str:
        if self.public_base_url:
            return self.public_base_url.rstrip("/")
        host = self.headers.get("Host", "").strip()
        if host:
            return f"http://{host}"
        return ""

    def _with_full_urls(self, v: dict[str, Any]) -> dict[str, Any]:
        out = dict(v)
        base = self._base_url()
        apk_path = str(out.get("apkPath") or "")
        out["apkUrl"] = f"{base}{apk_path}" if base and apk_path.startswith("/") else apk_path
        return out

    def _send_json(self, status: int, payload: Any, extra_headers: Optional[dict[str, str]] = None) -> None:
        raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        if extra_headers:
            for k, v in extra_headers.items():
                self.send_header(k, v)
        self.end_headers()
        self.wfile.write(raw)

    def _send_bytes(self, status: int, content_type: str, raw: bytes) -> None:
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(raw)

    def _read_json_body(self) -> dict[str, Any]:
        length = int(self.headers.get("Content-Length") or "0")
        if length <= 0 or length > 1024 * 1024:
            return {}
        raw = self.rfile.read(length)
        data = json.loads(raw.decode("utf-8"))
        return data if isinstance(data, dict) else {}

    def _is_authenticated(self) -> bool:
        auth = self.headers.get("Authorization", "").strip()
        if auth.startswith("Bearer "):
            token = auth[len("Bearer ") :].strip()
            if token and self._safe_compare_secret(token, self.repo.admin_password):
                return True
        cookie_header = self.headers.get("Cookie", "")
        if cookie_header:
            try:
                c = SimpleCookie()
                c.load(cookie_header)
                morsel = c.get(SESSION_COOKIE_NAME)
                if morsel and self.repo.verify_session(morsel.value):
                    return True
            except Exception:
                pass
        return False

    def _is_sync_authenticated(self) -> bool:
        if self._is_authenticated():
            return True
        sync_hdr = self.headers.get("X-Sync-Token", "").strip()
        if sync_hdr and (
            self._safe_compare_secret(sync_hdr, self.repo.sync_token)
            or self._safe_compare_secret(sync_hdr, self.repo.admin_password)
        ):
            return True
        auth = self.headers.get("Authorization", "").strip()
        if auth.startswith("Bearer "):
            token = auth[len("Bearer ") :].strip()
            if token and (
                self._safe_compare_secret(token, self.repo.sync_token)
                or self._safe_compare_secret(token, self.repo.admin_password)
            ):
                return True
        return False

    def _require_auth(self) -> bool:
        if self._is_authenticated():
            return True
        self._send_json(HTTPStatus.UNAUTHORIZED, {"error": "未登录或会话已过期"})
        return False

    def do_HEAD(self) -> None:
        self._handle_download_or_head(head_only=True)

    def do_GET(self) -> None:
        parsed = urlparse(self.path)
        path = parsed.path

        if path == "/health":
            self._send_json(HTTPStatus.OK, {"ok": True, "versions": len(self.repo.list_versions())})
            return

        if path in ("/", "/admin", "/index.html"):
            if not self.web_index_path.is_file():
                self._send_bytes(HTTPStatus.NOT_FOUND, "text/plain; charset=utf-8", b"index.html not found")
                return
            self._send_bytes(HTTPStatus.OK, "text/html; charset=utf-8", self.web_index_path.read_bytes())
            return

        if path == "/api/update/latest":
            qs = parse_qs(parsed.query)
            channel = (qs.get("channel") or ["all"])[0].strip().lower()
            versions = [self._with_full_urls(v) for v in self.repo.list_versions(channel=channel)]
            latest = versions[0] if versions else None
            self._send_json(
                HTTPStatus.OK,
                {
                    "serverTimeMs": int(time.time() * 1000),
                    "publicBaseUrl": self._base_url(),
                    "latest": latest,
                    "versions": versions,
                },
            )
            return

        if path == "/api/update/versions":
            qs = parse_qs(parsed.query)
            channel = (qs.get("channel") or ["all"])[0].strip().lower()
            versions = [self._with_full_urls(v) for v in self.repo.list_versions(channel=channel)]
            self._send_json(HTTPStatus.OK, {"versions": versions})
            return

        if path == "/api/admin/session":
            self._send_json(HTTPStatus.OK, {"authenticated": self._is_authenticated()})
            return

        if path == "/api/admin/versions":
            if not self._require_auth():
                return
            versions = [self._with_full_urls(v) for v in self.repo.list_versions()]
            self._send_json(HTTPStatus.OK, {"versions": versions})
            return

        if path == "/api/v1/sync/config":
            if not self._is_sync_authenticated():
                self._send_json(HTTPStatus.UNAUTHORIZED, {"error": "同步令牌无效或未提供"})
                return
            qs = parse_qs(parsed.query)
            profile = (qs.get("profile") or ["default"])[0]
            found = self.repo.load_config_sync(profile)
            if found is None:
                self._send_json(HTTPStatus.NOT_FOUND, {"error": "云端暂无该槽位的配置备份"})
                return
            raw_bytes, updated_ms = found
            self.send_response(HTTPStatus.OK)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw_bytes)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Updated-At-Ms", str(updated_ms))
            self.end_headers()
            self.wfile.write(raw_bytes)
            return

        if path.startswith("/downloads/"):
            self._handle_download_or_head(head_only=False)
            return

        self._send_json(HTTPStatus.NOT_FOUND, {"error": "Not found"})

    def do_POST(self) -> None:
        parsed = urlparse(self.path)
        path = parsed.path

        if path == "/api/admin/login":
            try:
                body = self._read_json_body()
            except Exception:
                self._send_json(HTTPStatus.BAD_REQUEST, {"error": "请求格式错误"})
                return
            password = str(body.get("password") or "")
            if not self._safe_compare_secret(password, self.repo.admin_password):
                self._send_json(HTTPStatus.UNAUTHORIZED, {"error": "密码错误"})
                return
            exp = int(time.time()) + SESSION_TTL_SECONDS
            token = self.repo.sign_session(exp)
            cookie_val = f"{SESSION_COOKIE_NAME}={token}; Path=/; HttpOnly; SameSite=Lax; Max-Age={SESSION_TTL_SECONDS}"
            self._send_json(HTTPStatus.OK, {"ok": True}, extra_headers={"Set-Cookie": cookie_val})
            return

        if path == "/api/admin/logout":
            cookie_val = f"{SESSION_COOKIE_NAME}=; Path=/; HttpOnly; SameSite=Lax; Max-Age=0"
            self._send_json(HTTPStatus.OK, {"ok": True}, extra_headers={"Set-Cookie": cookie_val})
            return

        if path == "/api/admin/upload":
            if not self._require_auth():
                return
            self._handle_upload(parsed.query)
            return

        self._send_json(HTTPStatus.NOT_FOUND, {"error": "Not found"})

    def do_PUT(self) -> None:
        parsed = urlparse(self.path)
        if parsed.path != "/api/v1/sync/config":
            self._send_json(HTTPStatus.NOT_FOUND, {"error": "Not found"})
            return
        if not self._is_sync_authenticated():
            self._send_json(HTTPStatus.UNAUTHORIZED, {"error": "同步令牌无效或未提供"})
            return
        content_length_raw = self.headers.get("Content-Length", "").strip()
        if not content_length_raw.isdigit():
            self._send_json(HTTPStatus.LENGTH_REQUIRED, {"error": "缺少 Content-Length"})
            return
        content_length = int(content_length_raw)
        if content_length <= 0:
            self._send_json(HTTPStatus.BAD_REQUEST, {"error": "配置内容不能为空"})
            return
        if content_length > MAX_CONFIG_SYNC_BYTES:
            self._send_json(HTTPStatus.REQUEST_ENTITY_TOO_LARGE, {"error": "配置大小超出 4 MiB 限制"})
            return
        qs = parse_qs(parsed.query)
        profile = (qs.get("profile") or ["default"])[0]
        chunks: list[bytes] = []
        remaining = content_length
        while remaining > 0:
            chunk = self.rfile.read(min(64 * 1024, remaining))
            if not chunk:
                self._send_json(HTTPStatus.BAD_REQUEST, {"error": "上传流提前中断"})
                return
            chunks.append(chunk)
            remaining -= len(chunk)
        raw_bytes = b"".join(chunks)
        try:
            result = self.repo.save_config_sync(profile=profile, raw_bytes=raw_bytes)
            self._send_json(HTTPStatus.OK, result)
        except ValueError as e:
            self._send_json(HTTPStatus.BAD_REQUEST, {"error": str(e)})
        except Exception as e:
            self._send_json(HTTPStatus.INTERNAL_SERVER_ERROR, {"error": f"保存配置失败: {e}"})

    def do_PATCH(self) -> None:
        parsed = urlparse(self.path)
        if not parsed.path.startswith("/api/admin/versions/"):
            self._send_json(HTTPStatus.NOT_FOUND, {"error": "Not found"})
            return
        if not self._require_auth():
            return
        version_id = unquote(parsed.path[len("/api/admin/versions/") :])
        try:
            body = self._read_json_body()
        except Exception:
            self._send_json(HTTPStatus.BAD_REQUEST, {"error": "JSON 解析失败"})
            return
        raw_changelog = body.get("changelog")
        if raw_changelog is not None and not isinstance(raw_changelog, str):
            self._send_json(HTTPStatus.BAD_REQUEST, {"error": "changelog 必须是字符串"})
            return
        updated = self.repo.update_version(version_id, changelog=raw_changelog)
        if updated is None:
            self._send_json(HTTPStatus.NOT_FOUND, {"error": "版本不存在"})
            return
        self._send_json(HTTPStatus.OK, {"version": self._with_full_urls(updated)})

    def do_DELETE(self) -> None:
        parsed = urlparse(self.path)
        if not parsed.path.startswith("/api/admin/versions/"):
            self._send_json(HTTPStatus.NOT_FOUND, {"error": "Not found"})
            return
        if not self._require_auth():
            return
        version_id = unquote(parsed.path[len("/api/admin/versions/") :])
        if not self.repo.delete_version(version_id):
            self._send_json(HTTPStatus.NOT_FOUND, {"error": "版本不存在"})
            return
        self._send_json(HTTPStatus.OK, {"ok": True})

    def _handle_upload(self, query_str: str) -> None:
        content_length_raw = self.headers.get("Content-Length", "").strip()
        if not content_length_raw.isdigit():
            self._send_json(HTTPStatus.LENGTH_REQUIRED, {"error": "缺少 Content-Length"})
            return
        content_length = int(content_length_raw)
        if content_length <= 0:
            self._send_json(HTTPStatus.BAD_REQUEST, {"error": "文件不能为空"})
            return
        if content_length > MAX_UPLOAD_BYTES:
            self._send_json(HTTPStatus.REQUEST_ENTITY_TOO_LARGE, {"error": "文件体积超出限制"})
            return

        qs = parse_qs(query_str)
        filename = (qs.get("filename") or ["upload.apk"])[0]
        channel = (qs.get("channel") or ["all"])[0]
        version_name = (qs.get("versionName") or [""])[0].strip() or None
        vc_raw = (qs.get("versionCode") or [""])[0].strip()
        version_code = int(vc_raw) if vc_raw.isdigit() else None

        changelog_b64 = self.headers.get("X-Changelog-B64", "").strip()
        if changelog_b64:
            try:
                changelog = base64.b64decode(changelog_b64).decode("utf-8", errors="replace")
            except Exception:
                changelog = ""
        else:
            changelog = (qs.get("changelog") or [""])[0]

        tmp_path = self.repo.tmp_dir / f"upload-{secrets.token_hex(8)}.apk.part"
        remaining = content_length
        try:
            with tmp_path.open("wb") as out:
                while remaining > 0:
                    chunk = self.rfile.read(min(64 * 1024, remaining))
                    if not chunk:
                        raise IOError("上传流提前结束")
                    out.write(chunk)
                    remaining -= len(chunk)

            record = self.repo.add_apk_from_temp(
                temp_path=tmp_path,
                original_filename=filename,
                channel=channel,
                version_name_override=version_name,
                version_code_override=version_code,
                changelog=changelog,
            )
            self._send_json(HTTPStatus.CREATED, {"version": self._with_full_urls(record)})
        except ValueError as e:
            tmp_path.unlink(missing_ok=True)
            self._send_json(HTTPStatus.BAD_REQUEST, {"error": str(e)})
        except Exception as e:
            tmp_path.unlink(missing_ok=True)
            self._send_json(HTTPStatus.INTERNAL_SERVER_ERROR, {"error": f"上传失败: {e}"})

    def _handle_download_or_head(self, head_only: bool) -> None:
        parsed = urlparse(self.path)
        if not parsed.path.startswith("/downloads/"):
            self.send_error(HTTPStatus.NOT_FOUND)
            return
        name = parsed.path[len("/downloads/") :]
        file_path = self.repo.resolve_apk_file(name)
        if file_path is None:
            self._send_json(HTTPStatus.NOT_FOUND, {"error": "APK 文件不存在"})
            return

        total_size = file_path.stat().st_size
        range_header = self.headers.get("Range", "").strip()
        start = 0
        end = total_size - 1
        partial = False

        if range_header.startswith("bytes="):
            spec = range_header[len("bytes=") :].split(",", 1)[0].strip()
            if "-" in spec:
                s_part, e_part = spec.split("-", 1)
                if s_part == "" and e_part.isdigit():
                    suffix = int(e_part)
                    start = max(0, total_size - suffix)
                elif s_part.isdigit():
                    start = int(s_part)
                    if e_part.isdigit():
                        end = min(total_size - 1, int(e_part))
                if start > end or start >= total_size:
                    self.send_response(HTTPStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                    self.send_header("Content-Range", f"bytes */{total_size}")
                    self.end_headers()
                    return
                partial = True

        length = max(0, end - start + 1)
        self.send_response(HTTPStatus.PARTIAL_CONTENT if partial else HTTPStatus.OK)
        self.send_header("Content-Type", "application/vnd.android.package-archive")
        self.send_header("Content-Disposition", f'attachment; filename="{file_path.name}"')
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(length))
        if partial:
            self.send_header("Content-Range", f"bytes {start}-{end}/{total_size}")
        self.end_headers()

        if head_only:
            return

        if not partial or start == 0:
            self.repo.record_download(file_path.name)

        try:
            with file_path.open("rb") as f:
                f.seek(start)
                left = length
                while left > 0:
                    chunk = f.read(min(64 * 1024, left))
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    left -= len(chunk)
        except (BrokenPipeError, ConnectionResetError):
            pass


def create_server(
    host: str = "0.0.0.0",
    port: int = 8181,
    data_dir: Optional[Path] = None,
    public_base_url: str = "",
) -> ThreadingHTTPServer:
    base_dir = Path(__file__).resolve().parent
    resolved_data = data_dir or Path(os.environ.get("BZBZ_DATA_DIR", str(base_dir / "data")))
    repo = UpdateRepository(resolved_data)
    web_index = base_dir / "web" / "index.html"

    class ConfiguredHandler(UpdateRequestHandler):
        pass

    ConfiguredHandler.repo = repo
    ConfiguredHandler.web_index_path = web_index
    ConfiguredHandler.public_base_url = public_base_url
    return ThreadingHTTPServer((host, port), ConfiguredHandler)


def main() -> None:
    host = os.environ.get("BZBZ_HOST", "0.0.0.0")
    port = int(os.environ.get("BZBZ_PORT", "8181"))
    public_base_url = os.environ.get("BZBZ_PUBLIC_BASE_URL", "http://47.100.78.241:8181").strip()
    server = create_server(host=host, port=port, public_base_url=public_base_url)
    print(f"[INFO] bzbz update server listening on http://{host}:{port} (public={public_base_url})", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
