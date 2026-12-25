#!/usr/bin/env bash
set -euo pipefail

INSTALL_DIR="${BZBZ_INSTALL_DIR:-/opt/bzbz-update-server}"
HOST="${BZBZ_HOST:-0.0.0.0}"
PORT="${BZBZ_PORT:-8181}"
PUBLIC_URL="${BZBZ_PUBLIC_URL:-http://47.100.78.241:8181}"
ADMIN_PWD="${BZBZ_ADMIN_PASSWORD:-}"
SERVICE_NAME="bzbz-update"
UNINSTALL=0

usage() {
  cat <<'EOF'
bzbz APK 更新服务一键安装脚本

用法:
  sudo bash install.sh [选项]

选项:
  --port <端口>          监听端口 (默认: 8181)
  --host <地址>          绑定地址 (默认: 0.0.0.0)
  --public-url <URL>     对外访问地址 (默认: http://47.100.78.241:8181)
  --password <密码>      管理员登录密码 (默认读取已有密码或自动随机生成)
  --dir <目录>           安装目录 (默认: /opt/bzbz-update-server)
  --uninstall            卸载服务与程序文件 (保留 data/ 数据目录)
  -h, --help             显示帮助
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --port)
      PORT="${2:-}"
      shift 2
      ;;
    --host)
      HOST="${2:-}"
      shift 2
      ;;
    --public-url)
      PUBLIC_URL="${2:-}"
      shift 2
      ;;
    --password)
      ADMIN_PWD="${2:-}"
      shift 2
      ;;
    --dir)
      INSTALL_DIR="${2:-}"
      shift 2
      ;;
    --uninstall)
      UNINSTALL=1
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "未知参数: $1" >&2
      usage >&2
      exit 1
      ;;
  esac
done

if [[ "${EUID}" -ne 0 ]]; then
  echo "请使用 root 或 sudo 运行此脚本，例如: sudo bash $0" >&2
  exit 1
fi

if [[ "${UNINSTALL}" -eq 1 ]]; then
  echo "正在停止并卸载 ${SERVICE_NAME}..."
  if command -v systemctl >/dev/null 2>&1 && [[ -d /run/systemd/system ]]; then
    systemctl stop "${SERVICE_NAME}.service" >/dev/null 2>&1 || true
    systemctl disable "${SERVICE_NAME}.service" >/dev/null 2>&1 || true
    rm -f "/etc/systemd/system/${SERVICE_NAME}.service"
    systemctl daemon-reload >/dev/null 2>&1 || true
  fi
  if [[ -f "${INSTALL_DIR}/server.pid" ]]; then
    pid="$(cat "${INSTALL_DIR}/server.pid" 2>/dev/null || true)"
    if [[ -n "${pid}" ]] && kill -0 "${pid}" >/dev/null 2>&1; then
      kill "${pid}" >/dev/null 2>&1 || true
    fi
    rm -f "${INSTALL_DIR}/server.pid"
  fi
  rm -f "${INSTALL_DIR}/server.py" "${INSTALL_DIR}/apk_manifest.py"
  rm -rf "${INSTALL_DIR}/web"
  echo "已卸载服务程序（已上传的 APK 与配置仍保留在 ${INSTALL_DIR}/data）。"
  exit 0
fi

ensure_python3() {
  if command -v python3 >/dev/null 2>&1; then
    return 0
  fi
  echo "未检测到 python3，尝试自动安装..."
  if command -v apt-get >/dev/null 2>&1; then
    apt-get update -y && apt-get install -y python3
  elif command -v dnf >/dev/null 2>&1; then
    dnf install -y python3
  elif command -v yum >/dev/null 2>&1; then
    yum install -y python3
  elif command -v zypper >/dev/null 2>&1; then
    zypper install -y python3
  elif command -v apk >/dev/null 2>&1; then
    apk add --no-cache python3
  else
    echo "无法自动安装 python3，请先手动安装 python3 后重试。" >&2
    exit 1
  fi
}

open_firewall_port() {
  if command -v ufw >/dev/null 2>&1; then
    if ufw status 2>/dev/null | grep -qi "Status: active"; then
      ufw allow "${PORT}/tcp" >/dev/null 2>&1 || true
      echo "已通过 ufw 放行端口 ${PORT}/tcp"
    fi
  fi
  if command -v firewall-cmd >/dev/null 2>&1; then
    if firewall-cmd --state >/dev/null 2>&1; then
      firewall-cmd --permanent --add-port="${PORT}/tcp" >/dev/null 2>&1 || true
      firewall-cmd --reload >/dev/null 2>&1 || true
      echo "已通过 firewalld 放行端口 ${PORT}/tcp"
    fi
  fi
}

ensure_python3
PYTHON_BIN="$(command -v python3)"

echo "正在安装 bzbz 更新服务到 ${INSTALL_DIR} ..."
mkdir -p "${INSTALL_DIR}/web" "${INSTALL_DIR}/data/apks"

cat <<'__BZBZ_EOF_APK_MANIFEST__' > "${INSTALL_DIR}/apk_manifest.py"
"""Minimal pure-Python parser for AndroidManifest.xml (AXML) inside APK files."""

from __future__ import annotations

import struct
import zipfile
from dataclasses import dataclass
from pathlib import Path
from typing import Optional

_CHUNK_STRING_POOL = 0x0001
_CHUNK_XML = 0x0003
_CHUNK_RESOURCE_MAP = 0x0180
_CHUNK_XML_START_ELEMENT = 0x0102

_ATTR_RESOURCE_VERSION_CODE = 0x0101021B
_ATTR_RESOURCE_VERSION_NAME = 0x0101021C

_TYPE_STRING = 0x03
_TYPE_INT_DEC = 0x10
_TYPE_INT_HEX = 0x11

_FLAG_UTF8 = 1 << 8


@dataclass
class ApkManifestInfo:
    package_name: Optional[str] = None
    version_code: Optional[int] = None
    version_name: Optional[str] = None


def _read_u16(buf: bytes, off: int) -> int:
    return struct.unpack_from("<H", buf, off)[0]


def _read_u32(buf: bytes, off: int) -> int:
    return struct.unpack_from("<I", buf, off)[0]


def _read_i32(buf: bytes, off: int) -> int:
    return struct.unpack_from("<i", buf, off)[0]


def _decode_length_utf8(buf: bytes, pos: int) -> tuple[int, int]:
    first = buf[pos]
    if first & 0x80:
        second = buf[pos + 1]
        return ((first & 0x7F) << 8) | second, pos + 2
    return first, pos + 1


def _decode_length_utf16(buf: bytes, pos: int) -> tuple[int, int]:
    first = _read_u16(buf, pos)
    if first & 0x8000:
        second = _read_u16(buf, pos + 2)
        return ((first & 0x7FFF) << 16) | second, pos + 4
    return first, pos + 2


def _parse_string_pool(buf: bytes, offset: int, chunk_size: int) -> list[str]:
    string_count = _read_u32(buf, offset + 8)
    flags = _read_u32(buf, offset + 16)
    strings_start = offset + _read_u32(buf, offset + 20)
    is_utf8 = bool(flags & _FLAG_UTF8)

    offsets = [
        _read_u32(buf, offset + 28 + i * 4)
        for i in range(string_count)
    ]
    out: list[str] = []
    chunk_end = offset + chunk_size
    for rel_off in offsets:
        pos = strings_start + rel_off
        if pos >= chunk_end:
            out.append("")
            continue
        if is_utf8:
            _, pos = _decode_length_utf8(buf, pos)
            byte_len, pos = _decode_length_utf8(buf, pos)
            raw = buf[pos : min(pos + byte_len, chunk_end)]
            out.append(raw.decode("utf-8", errors="replace"))
        else:
            char_len, pos = _decode_length_utf16(buf, pos)
            raw = buf[pos : min(pos + char_len * 2, chunk_end)]
            out.append(raw.decode("utf-16-le", errors="replace"))
    return out


def parse_axml_manifest(axml: bytes) -> ApkManifestInfo:
    if len(axml) < 8:
        return ApkManifestInfo()
    root_type = _read_u16(axml, 0)
    header_size = _read_u16(axml, 2)
    total_size = _read_u32(axml, 4)
    if root_type != _CHUNK_XML:
        return ApkManifestInfo()

    pos = header_size
    end = min(total_size, len(axml))
    strings: list[str] = []
    resource_ids: list[int] = []

    while pos + 8 <= end:
        chunk_type = _read_u16(axml, pos)
        chunk_header_size = _read_u16(axml, pos + 2)
        chunk_size = _read_u32(axml, pos + 4)
        if chunk_size < 8 or pos + chunk_size > end:
            break

        if chunk_type == _CHUNK_STRING_POOL:
            strings = _parse_string_pool(axml, pos, chunk_size)
        elif chunk_type == _CHUNK_RESOURCE_MAP:
            count = (chunk_size - chunk_header_size) // 4
            resource_ids = [
                _read_u32(axml, pos + chunk_header_size + i * 4)
                for i in range(count)
            ]
        elif chunk_type == _CHUNK_XML_START_ELEMENT:
            if pos + 36 > pos + chunk_size:
                break
            name_idx = _read_i32(axml, pos + 20)
            elem_name = strings[name_idx] if 0 <= name_idx < len(strings) else ""
            if elem_name == "manifest":
                attr_start = _read_u16(axml, pos + 24)
                attr_size = _read_u16(axml, pos + 26)
                attr_count = _read_u16(axml, pos + 28)
                base_attr = pos + 16 + attr_start
                info = ApkManifestInfo()
                for i in range(attr_count):
                    a_off = base_attr + i * attr_size
                    if a_off + 20 > pos + chunk_size:
                        break
                    attr_name_idx = _read_i32(axml, a_off + 4)
                    raw_val_idx = _read_i32(axml, a_off + 8)
                    val_type = axml[a_off + 15]
                    val_data = _read_i32(axml, a_off + 16)

                    attr_name = strings[attr_name_idx] if 0 <= attr_name_idx < len(strings) else ""
                    attr_res_id = (
                        resource_ids[attr_name_idx]
                        if 0 <= attr_name_idx < len(resource_ids)
                        else 0
                    )

                    str_val: Optional[str] = None
                    if val_type == _TYPE_STRING and 0 <= val_data < len(strings):
                        str_val = strings[val_data]
                    elif 0 <= raw_val_idx < len(strings):
                        str_val = strings[raw_val_idx]

                    if attr_name == "package" and str_val:
                        info.package_name = str_val.strip()
                    elif attr_res_id == _ATTR_RESOURCE_VERSION_CODE or attr_name == "versionCode":
                        if val_type in (_TYPE_INT_DEC, _TYPE_INT_HEX):
                            info.version_code = int(val_data)
                        elif str_val and str_val.strip().isdigit():
                            info.version_code = int(str_val.strip())
                    elif attr_res_id == _ATTR_RESOURCE_VERSION_NAME or attr_name == "versionName":
                        if str_val:
                            info.version_name = str_val.strip()
                        elif val_type in (_TYPE_INT_DEC, _TYPE_INT_HEX):
                            info.version_name = str(val_data)
                return info

        pos += chunk_size

    return ApkManifestInfo()


def inspect_apk(apk_path: Path | str) -> ApkManifestInfo:
    path = Path(apk_path)
    try:
        with zipfile.ZipFile(path, "r") as zf:
            if "AndroidManifest.xml" not in zf.namelist():
                return ApkManifestInfo()
            raw = zf.read("AndroidManifest.xml")
            return parse_axml_manifest(raw)
    except Exception:
        return ApkManifestInfo()
__BZBZ_EOF_APK_MANIFEST__

cat <<'__BZBZ_EOF_SERVER_PY__' > "${INSTALL_DIR}/server.py"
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
__BZBZ_EOF_SERVER_PY__

cat <<'__BZBZ_EOF_WEB_INDEX__' > "${INSTALL_DIR}/web/index.html"
<!doctype html>
<html lang="zh-CN">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>bzbz 应用更新管理后台</title>
  <style>
    :root {
      color-scheme: dark;
      --bg: #0f131a;
      --card: #171d27;
      --card-2: #1e2633;
      --border: #2a3446;
      --text: #eef2f8;
      --muted: #9aa7bd;
      --accent: #fb7299;
      --accent-hover: #ff86a8;
      --ok: #3ad29f;
      --danger: #f56c6c;
    }
    * { box-sizing: border-box; }
    body {
      margin: 0;
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, "PingFang SC", "Microsoft YaHei", sans-serif;
      background: var(--bg);
      color: var(--text);
      line-height: 1.5;
    }
    .wrap {
      max-width: 980px;
      margin: 0 auto;
      padding: 28px 18px 48px;
    }
    header {
      display: flex;
      justify-content: space-between;
      align-items: center;
      gap: 12px;
      margin-bottom: 22px;
      flex-wrap: wrap;
    }
    h1 {
      margin: 0;
      font-size: 22px;
      display: flex;
      align-items: center;
      gap: 10px;
    }
    .badge {
      font-size: 12px;
      padding: 2px 8px;
      border-radius: 999px;
      background: rgba(251, 114, 153, 0.16);
      color: var(--accent);
      border: 1px solid rgba(251, 114, 153, 0.35);
    }
    .card {
      background: var(--card);
      border: 1px solid var(--border);
      border-radius: 14px;
      padding: 20px;
      margin-bottom: 18px;
    }
    .card h2 {
      margin: 0 0 14px;
      font-size: 17px;
    }
    .row {
      display: grid;
      grid-template-columns: repeat(auto-fit, minmax(200px, 1fr));
      gap: 12px;
      margin-bottom: 12px;
    }
    label {
      display: block;
      font-size: 13px;
      color: var(--muted);
      margin-bottom: 6px;
    }
    input, select, textarea {
      width: 100%;
      padding: 10px 12px;
      border-radius: 9px;
      border: 1px solid var(--border);
      background: var(--card-2);
      color: var(--text);
      font-size: 14px;
      font-family: inherit;
    }
    textarea { min-height: 92px; resize: vertical; }
    input:focus, select:focus, textarea:focus {
      outline: none;
      border-color: var(--accent);
    }
    .dropzone {
      border: 2px dashed var(--border);
      border-radius: 12px;
      padding: 24px 16px;
      text-align: center;
      background: rgba(30, 38, 51, 0.45);
      cursor: pointer;
      margin-bottom: 14px;
      transition: border-color 0.2s, background 0.2s;
    }
    .dropzone.dragover {
      border-color: var(--accent);
      background: rgba(251, 114, 153, 0.08);
    }
    .btn {
      display: inline-flex;
      align-items: center;
      justify-content: center;
      gap: 6px;
      padding: 9px 16px;
      border-radius: 9px;
      border: 1px solid transparent;
      font-size: 14px;
      font-weight: 600;
      cursor: pointer;
      color: #fff;
      background: var(--accent);
      text-decoration: none;
    }
    .btn:hover { background: var(--accent-hover); }
    .btn:disabled { opacity: 0.55; cursor: not-allowed; }
    .btn-ghost {
      background: var(--card-2);
      color: var(--text);
      border-color: var(--border);
    }
    .btn-ghost:hover { border-color: var(--muted); background: #263041; }
    .btn-danger {
      background: rgba(245, 108, 108, 0.16);
      color: #ff9c9c;
      border-color: rgba(245, 108, 108, 0.35);
    }
    .btn-danger:hover { background: rgba(245, 108, 108, 0.28); }
    .progress-wrap {
      display: none;
      margin-top: 12px;
    }
    .progress-bar {
      height: 8px;
      background: var(--card-2);
      border-radius: 999px;
      overflow: hidden;
      margin-bottom: 6px;
    }
    .progress-bar > div {
      height: 100%;
      width: 0%;
      background: linear-gradient(90deg, var(--accent), #ff9eb8);
      transition: width 0.15s;
    }
    .muted { color: var(--muted); font-size: 13px; }
    .msg {
      margin-top: 10px;
      font-size: 13px;
      min-height: 20px;
    }
    .msg.ok { color: var(--ok); }
    .msg.err { color: var(--danger); }
    .version-item {
      border: 1px solid var(--border);
      background: var(--card-2);
      border-radius: 12px;
      padding: 14px 16px;
      margin-bottom: 10px;
    }
    .version-head {
      display: flex;
      justify-content: space-between;
      align-items: flex-start;
      gap: 12px;
      flex-wrap: wrap;
    }
    .version-title {
      font-size: 16px;
      font-weight: 700;
      display: flex;
      align-items: center;
      gap: 8px;
      flex-wrap: wrap;
    }
    .tag {
      font-size: 12px;
      padding: 1px 7px;
      border-radius: 6px;
      background: #283346;
      color: var(--muted);
      font-weight: 500;
    }
    .tag.latest {
      background: rgba(58, 210, 159, 0.15);
      color: var(--ok);
      border: 1px solid rgba(58, 210, 159, 0.35);
    }
    .actions {
      display: flex;
      gap: 8px;
      flex-wrap: wrap;
    }
    pre.changelog {
      margin: 10px 0 6px;
      padding: 10px 12px;
      border-radius: 8px;
      background: #121720;
      border: 1px solid #242e3f;
      white-space: pre-wrap;
      font-family: inherit;
      font-size: 13px;
      color: #d6deeb;
    }
    .meta-line {
      font-size: 12px;
      color: var(--muted);
      word-break: break-all;
    }
    .hidden { display: none !important; }
  </style>
</head>
<body>
  <div class="wrap">
    <header>
      <h1>bzbz APK 更新发布台 <span class="badge">blbl.flagz</span></h1>
      <div class="actions">
        <a class="btn btn-ghost" href="/api/update/latest" target="_blank">查看更新 JSON</a>
        <button id="btn-logout" class="btn btn-ghost hidden" type="button">退出登录</button>
      </div>
    </header>

    <section id="login-card" class="card hidden">
      <h2>管理员登录</h2>
      <p class="muted">请输入管理员密码后上传或管理 APK 版本。</p>
      <div class="row">
        <div>
          <label for="login-password">管理员密码</label>
          <input id="login-password" type="password" autocomplete="current-password" placeholder="输入密码" />
        </div>
      </div>
      <button id="btn-login" class="btn" type="button">登录</button>
      <div id="login-msg" class="msg"></div>
    </section>

    <main id="admin-main" class="hidden">
      <section class="card">
        <h2>上传新版本 APK</h2>
        <div id="dropzone" class="dropzone">
          <input id="apk-file" type="file" accept=".apk" class="hidden" />
          <div id="dropzone-text">点击或拖拽 <strong>.apk</strong> 文件到此处</div>
          <div id="file-info" class="muted" style="margin-top:6px;">上传后服务端将自动解析包名与版本信息</div>
        </div>
        <div class="row">
          <div>
            <label for="version-name">版本号 (versionName，留空则从 APK 自动解析)</label>
            <input id="version-name" type="text" placeholder="例如 1.0.1" />
          </div>
          <div>
            <label for="version-code">版本数字 (versionCode，留空则自动解析)</label>
            <input id="version-code" type="number" min="1" placeholder="例如 10001" />
          </div>
          <div>
            <label for="channel">分发通道</label>
            <select id="channel">
              <option value="all">all（Debug/Release 通用）</option>
              <option value="release">release（正式版）</option>
              <option value="debug">debug（调试版）</option>
            </select>
          </div>
        </div>
        <div style="margin-bottom:14px;">
          <label for="changelog">更新日志</label>
          <textarea id="changelog" placeholder="输入本次更新说明，将展示在 App 更新弹窗中…"></textarea>
        </div>
        <button id="btn-upload" class="btn" type="button">上传并发布</button>
        <div id="progress-wrap" class="progress-wrap">
          <div class="progress-bar"><div id="progress-fill"></div></div>
          <div id="progress-text" class="muted">准备上传…</div>
        </div>
        <div id="upload-msg" class="msg"></div>
      </section>

      <section class="card">
        <div class="version-head" style="margin-bottom:12px;">
          <h2 style="margin:0;">已发布版本</h2>
          <button id="btn-refresh" class="btn btn-ghost" type="button">刷新列表</button>
        </div>
        <div id="versions-list"><div class="muted">加载中…</div></div>
      </section>
    </main>
  </div>

  <script>
    const el = (id) => document.getElementById(id);
    let selectedFile = null;

    function fmtBytes(n) {
      if (!n || n <= 0) return "0 B";
      const units = ["B", "KB", "MB", "GB"];
      let idx = 0;
      let val = n;
      while (val >= 1024 && idx < units.length - 1) {
        val /= 1024;
        idx++;
      }
      return `${val.toFixed(idx === 0 ? 0 : 2)} ${units[idx]}`;
    }

    function escapeHtml(s) {
      return String(s || "")
        .replaceAll("&", "&amp;")
        .replaceAll("<", "&lt;")
        .replaceAll(">", "&gt;")
        .replaceAll('"', "&quot;")
        .replaceAll("'", "&#39;");
    }

    async function checkSession() {
      const res = await fetch("/api/admin/session", { credentials: "same-origin" });
      const data = await res.json();
      if (data.authenticated) {
        el("login-card").classList.add("hidden");
        el("admin-main").classList.remove("hidden");
        el("btn-logout").classList.remove("hidden");
        await loadVersions();
      } else {
        el("login-card").classList.remove("hidden");
        el("admin-main").classList.add("hidden");
        el("btn-logout").classList.add("hidden");
      }
    }

    el("btn-login").addEventListener("click", async () => {
      const pwd = el("login-password").value;
      el("login-msg").textContent = "";
      el("login-msg").className = "msg";
      const res = await fetch("/api/admin/login", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        credentials: "same-origin",
        body: JSON.stringify({ password: pwd }),
      });
      if (res.ok) {
        el("login-password").value = "";
        await checkSession();
      } else {
        const err = await res.json().catch(() => ({}));
        el("login-msg").textContent = err.error || "密码错误";
        el("login-msg").className = "msg err";
      }
    });

    el("login-password").addEventListener("keydown", (e) => {
      if (e.key === "Enter") el("btn-login").click();
    });

    el("btn-logout").addEventListener("click", async () => {
      await fetch("/api/admin/logout", { method: "POST", credentials: "same-origin" });
      await checkSession();
    });

    const dz = el("dropzone");
    const fileInput = el("apk-file");
    dz.addEventListener("click", () => fileInput.click());
    dz.addEventListener("dragover", (e) => { e.preventDefault(); dz.classList.add("dragover"); });
    dz.addEventListener("dragleave", () => dz.classList.remove("dragover"));
    dz.addEventListener("drop", (e) => {
      e.preventDefault();
      dz.classList.remove("dragover");
      const f = e.dataTransfer?.files?.[0];
      if (f) pickFile(f);
    });
    fileInput.addEventListener("change", () => {
      if (fileInput.files?.[0]) pickFile(fileInput.files[0]);
    });

    function pickFile(file) {
      selectedFile = file;
      el("dropzone-text").innerHTML = `已选择: <strong>${escapeHtml(file.name)}</strong>`;
      el("file-info").textContent = `大小: ${fmtBytes(file.size)}`;
    }

    el("btn-upload").addEventListener("click", () => {
      if (!selectedFile) {
        el("upload-msg").textContent = "请先选择 .apk 文件";
        el("upload-msg").className = "msg err";
        return;
      }
      const btn = el("btn-upload");
      btn.disabled = true;
      el("upload-msg").textContent = "";
      el("upload-msg").className = "msg";
      el("progress-wrap").style.display = "block";
      el("progress-fill").style.width = "0%";
      el("progress-text").textContent = "正在上传…";

      const params = new URLSearchParams();
      params.set("filename", selectedFile.name);
      params.set("channel", el("channel").value);
      const vn = el("version-name").value.trim();
      const vc = el("version-code").value.trim();
      const cl = el("changelog").value;
      if (vn) params.set("versionName", vn);
      if (vc) params.set("versionCode", vc);

      const xhr = new XMLHttpRequest();
      xhr.open("POST", `/api/admin/upload?${params.toString()}`, true);
      xhr.withCredentials = true;
      xhr.setRequestHeader("Content-Type", "application/vnd.android.package-archive");
      xhr.setRequestHeader("X-Changelog-B64", btoa(unescape(encodeURIComponent(cl))));

      xhr.upload.onprogress = (ev) => {
        if (ev.lengthComputable && ev.total > 0) {
          const pct = Math.round((ev.loaded / ev.total) * 100);
          el("progress-fill").style.width = `${pct}%`;
          el("progress-text").textContent = `上传进度：${pct}%（${fmtBytes(ev.loaded)} / ${fmtBytes(ev.total)}）`;
        }
      };

      xhr.onload = async () => {
        btn.disabled = false;
        const body = (() => { try { return JSON.parse(xhr.responseText); } catch { return {}; } })();
        if (xhr.status >= 200 && xhr.status < 300) {
          el("progress-fill").style.width = "100%";
          el("progress-text").textContent = "上传并解析完成";
          el("upload-msg").textContent = `发布成功：${body.version?.versionName || ""} (code=${body.version?.versionCode || ""})`;
          el("upload-msg").className = "msg ok";
          selectedFile = null;
          fileInput.value = "";
          el("dropzone-text").innerHTML = '点击或拖拽 <strong>.apk</strong> 文件到此处';
          el("file-info").textContent = "上传后服务端将自动解析包名与版本信息";
          el("version-name").value = "";
          el("version-code").value = "";
          el("changelog").value = "";
          await loadVersions();
        } else {
          el("upload-msg").textContent = `发布失败：${body.error || xhr.statusText || xhr.status}`;
          el("upload-msg").className = "msg err";
          if (xhr.status === 401) await checkSession();
        }
      };

      xhr.onerror = () => {
        btn.disabled = false;
        el("upload-msg").textContent = "网络错误，上传中断";
        el("upload-msg").className = "msg err";
      };

      xhr.send(selectedFile);
    });

    async function loadVersions() {
      const box = el("versions-list");
      const res = await fetch("/api/admin/versions", { credentials: "same-origin" });
      if (res.status === 401) {
        await checkSession();
        return;
      }
      const data = await res.json();
      const list = data.versions || [];
      if (!list.length) {
        box.innerHTML = '<div class="muted">暂无已发布版本，请先在上方上传 APK。</div>';
        return;
      }
      box.innerHTML = list.map((v, idx) => `
        <div class="version-item">
          <div class="version-head">
            <div>
              <div class="version-title">
                <span>v${escapeHtml(v.versionName)}</span>
                <span class="tag">code: ${escapeHtml(v.versionCode)}</span>
                <span class="tag">${escapeHtml(v.channel)}</span>
                ${idx === 0 ? '<span class="tag latest">最新</span>' : ''}
              </div>
              <div class="meta-line">
                包名: ${escapeHtml(v.packageName || '-')} · 大小: ${fmtBytes(v.fileSize)} · 下载次数: ${v.downloadCount || 0} · 发布时间: ${escapeHtml(v.uploadedAt)}
              </div>
              <div class="meta-line">SHA-256: ${escapeHtml(v.sha256)}</div>
            </div>
            <div class="actions">
              <a class="btn btn-ghost" href="${escapeHtml(v.apkPath)}" download>下载 APK</a>
              <button class="btn btn-ghost" type="button" data-action="edit" data-id="${escapeHtml(v.id)}">编辑日志</button>
              <button class="btn btn-danger" type="button" data-action="delete" data-id="${escapeHtml(v.id)}" data-version-name="${escapeHtml(v.versionName)}">删除</button>
            </div>
          </div>
          <pre class="changelog" id="cl-${escapeHtml(v.id)}">${escapeHtml(v.changelog || "暂无更新日志")}</pre>
        </div>
      `).join("");
    }

    async function editChangelog(id) {
      const current = el(`cl-${id}`)?.textContent || "";
      const next = prompt("请输入新的更新日志：", current === "暂无更新日志" ? "" : current);
      if (next === null) return;
      const res = await fetch(`/api/admin/versions/${encodeURIComponent(id)}`, {
        method: "PATCH",
        headers: { "Content-Type": "application/json" },
        credentials: "same-origin",
        body: JSON.stringify({ changelog: next }),
      });
      if (res.ok) await loadVersions();
      else alert("保存失败");
    }

    async function deleteVersion(id, versionName) {
      if (!confirm(`确定删除版本 ${versionName} 吗？对应 APK 文件也将被移除。`)) return;
      const res = await fetch(`/api/admin/versions/${encodeURIComponent(id)}`, {
        method: "DELETE",
        credentials: "same-origin",
      });
      if (res.ok) await loadVersions();
      else alert("删除失败");
    }

    el("versions-list").addEventListener("click", (ev) => {
      const btn = ev.target.closest("button[data-action]");
      if (!btn) return;
      const action = btn.getAttribute("data-action");
      const id = btn.getAttribute("data-id") || "";
      if (!id) return;
      if (action === "edit") {
        editChangelog(id);
      } else if (action === "delete") {
        deleteVersion(id, btn.getAttribute("data-version-name") || "");
      }
    });

    el("btn-refresh").addEventListener("click", loadVersions);
    checkSession();
  </script>
</body>
</html>
__BZBZ_EOF_WEB_INDEX__

chmod 755 "${INSTALL_DIR}/server.py"
chmod 644 "${INSTALL_DIR}/apk_manifest.py" "${INSTALL_DIR}/web/index.html"

PASSWORD_FILE="${INSTALL_DIR}/data/admin_password.txt"
if [[ -z "${ADMIN_PWD}" ]]; then
  if [[ -f "${PASSWORD_FILE}" ]]; then
    ADMIN_PWD="$(tr -d '\r\n' < "${PASSWORD_FILE}")"
  fi
fi
if [[ -z "${ADMIN_PWD}" ]]; then
  ADMIN_PWD="$("${PYTHON_BIN}" -c 'import secrets; print(secrets.token_urlsafe(12))')"
fi
(umask 077; printf '%s\n' "${ADMIN_PWD}" > "${PASSWORD_FILE}")
chmod 600 "${PASSWORD_FILE}"

open_firewall_port

if command -v systemctl >/dev/null 2>&1 && [[ -d /run/systemd/system ]]; then
  cat > "/etc/systemd/system/${SERVICE_NAME}.service" <<EOF
[Unit]
Description=bzbz Android APK Update Server
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
WorkingDirectory=${INSTALL_DIR}
Environment="BZBZ_HOST=${HOST}"
Environment="BZBZ_PORT=${PORT}"
Environment="BZBZ_PUBLIC_BASE_URL=${PUBLIC_URL}"
Environment="BZBZ_DATA_DIR=${INSTALL_DIR}/data"
ExecStart=${PYTHON_BIN} ${INSTALL_DIR}/server.py
Restart=always
RestartSec=3

[Install]
WantedBy=multi-user.target
EOF

  systemctl daemon-reload
  systemctl enable "${SERVICE_NAME}.service" >/dev/null 2>&1 || true
  systemctl restart "${SERVICE_NAME}.service"
else
  echo "未检测到 systemd，改用后台进程启动..."
  if [[ -f "${INSTALL_DIR}/server.pid" ]]; then
    old_pid="$(cat "${INSTALL_DIR}/server.pid" 2>/dev/null || true)"
    if [[ -n "${old_pid}" ]] && kill -0 "${old_pid}" >/dev/null 2>&1; then
      kill "${old_pid}" >/dev/null 2>&1 || true
      sleep 1
    fi
  fi
  nohup env BZBZ_HOST="${HOST}" BZBZ_PORT="${PORT}" BZBZ_PUBLIC_BASE_URL="${PUBLIC_URL}" BZBZ_DATA_DIR="${INSTALL_DIR}/data" "${PYTHON_BIN}" "${INSTALL_DIR}/server.py" > "${INSTALL_DIR}/server.log" 2>&1 &
  echo $! > "${INSTALL_DIR}/server.pid"
fi

HEALTH_OK=0
for _ in 1 2 3 4 5 6 7 8 9 10; do
  if "${PYTHON_BIN}" -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:${PORT}/health', timeout=2).read()" >/dev/null 2>&1; then
    HEALTH_OK=1
    break
  fi
  sleep 0.5
done

if [[ "${HEALTH_OK}" -ne 1 ]]; then
  echo "警告：服务健康检查暂未响应，请执行以下命令排查：" >&2
  if command -v systemctl >/dev/null 2>&1 && [[ -d /run/systemd/system ]]; then
    echo "  systemctl status ${SERVICE_NAME} --no-pager" >&2
    echo "  journalctl -u ${SERVICE_NAME} -n 50 --no-pager" >&2
  else
    echo "  cat ${INSTALL_DIR}/server.log" >&2
  fi
  exit 1
fi

echo "=========================================="
echo "bzbz 更新服务一键安装并启动成功！"
echo "安装目录:     ${INSTALL_DIR}"
echo "监听端口:     ${HOST}:${PORT}"
echo "Web 管理后台: ${PUBLIC_URL}/"
echo "更新检查接口: ${PUBLIC_URL}/api/update/latest"
echo "云同步接口:   ${PUBLIC_URL}/api/v1/sync/config"
echo "管理员密码:   ${ADMIN_PWD}"
echo "密码保存路径: ${PASSWORD_FILE}"
echo "同步令牌路径: ${INSTALL_DIR}/data/sync_token.txt"
echo "------------------------------------------"
echo "如使用阿里云/腾讯云，请在安全组入方向放行 TCP ${PORT} 端口。"
echo "常用命令: systemctl status ${SERVICE_NAME} | journalctl -u ${SERVICE_NAME} -f"
echo "=========================================="
