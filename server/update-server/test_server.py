#!/usr/bin/env python3
"""End-to-end tests for bzbz update server."""

from __future__ import annotations

import base64
import hashlib
import http.cookiejar
import json
import os
import struct
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
import zipfile
from pathlib import Path

from apk_manifest import parse_axml_manifest
from server import create_server

SERVER_DIR = Path(__file__).resolve().parent


def _build_test_axml(package_name: str, version_code: int, version_name: str) -> bytes:
    """Construct a minimal valid Android binary XML (AXML) manifest chunk."""
    strings = ["versionCode", "versionName", "package", "manifest", package_name, version_name]

    # Build UTF-16LE string pool
    pool_entries = bytearray()
    offsets = []
    for s in strings:
        offsets.append(len(pool_entries))
        encoded = s.encode("utf-16-le")
        pool_entries += struct.pack("<H", len(s))
        pool_entries += encoded
        pool_entries += b"\x00\x00"
    while len(pool_entries) % 4 != 0:
        pool_entries.append(0)

    strings_start = 28 + len(strings) * 4
    sp_size = strings_start + len(pool_entries)
    sp = bytearray(
        struct.pack(
            "<HHIIIIII",
            0x0001,  # CHUNK_STRING_POOL
            28,
            sp_size,
            len(strings),
            0,  # styleCount
            0,  # UTF-16LE
            strings_start,
            0,  # stylesStart
        )
    )
    for off in offsets:
        sp += struct.pack("<I", off)
    sp += pool_entries

    # Resource map matching strings[0..2]
    res_map = struct.pack("<HHIIII", 0x0180, 8, 20, 0x0101021B, 0x0101021C, 0)

    # Start element <manifest> with 3 attributes (20 bytes each)
    def attr(name_idx: int, raw_idx: int, val_type: int, data: int) -> bytes:
        return struct.pack("<iiiHBBi", -1, name_idx, raw_idx, 8, 0, val_type, data)

    attrs = (
        attr(0, -1, 0x10, version_code)  # versionCode (int dec)
        + attr(1, 5, 0x03, 5)           # versionName (string)
        + attr(2, 4, 0x03, 4)           # package (string)
    )
    # 16-byte ResXMLTree_node header + 20-byte ResXMLTree_attrExt = 36 bytes
    start_elem = struct.pack(
        "<HHIIiiiHHHHHH",
        0x0102,  # START_ELEMENT
        16,
        36 + len(attrs),
        1,
        -1,
        -1,
        3,       # name = "manifest"
        0x14,    # attrStart
        20,      # attrSize
        3,       # attrCount
        0,
        0,
        0,
    ) + attrs

    body = bytes(sp) + res_map + start_elem
    root_header = struct.pack("<HHI", 0x0003, 8, 8 + len(body))
    return root_header + body


def _make_fake_apk(path: Path, package_name: str, version_code: int, version_name: str) -> bytes:
    axml = _build_test_axml(package_name, version_code, version_name)
    with zipfile.ZipFile(path, "w") as zf:
        zf.writestr("AndroidManifest.xml", axml)
        zf.writestr("classes.dex", b"dex\n035\x00" + b"payload" * 100)
    return path.read_bytes()


class UpdateServerTest(unittest.TestCase):
    def test_install_sh_embeds_matching_lf_sources(self) -> None:
        install_sh = (SERVER_DIR / "install.sh").read_bytes()
        self.assertNotIn(b"\r\n", install_sh, "install.sh must use LF line endings for Linux")
        text = install_sh.decode("utf-8")

        def extract_heredoc(marker: str) -> str:
            start_tag = f"<<'{marker}'"
            tag_pos = text.index(start_tag)
            s = text.index("\n", tag_pos) + 1
            e = text.index(f"\n{marker}\n", s)
            return text[s:e] + "\n"

        self.assertEqual(
            (SERVER_DIR / "apk_manifest.py").read_text(encoding="utf-8").replace("\r\n", "\n"),
            extract_heredoc("__BZBZ_EOF_APK_MANIFEST__"),
        )
        self.assertEqual(
            (SERVER_DIR / "server.py").read_text(encoding="utf-8").replace("\r\n", "\n"),
            extract_heredoc("__BZBZ_EOF_SERVER_PY__"),
        )
        self.assertEqual(
            (SERVER_DIR / "web" / "index.html").read_text(encoding="utf-8").replace("\r\n", "\n"),
            extract_heredoc("__BZBZ_EOF_WEB_INDEX__"),
        )

    def test_axml_parser_reads_manifest_fields(self) -> None:
        axml = _build_test_axml("blbl.flagz", 10000, "1.0.0")
        parsed = parse_axml_manifest(axml)
        self.assertEqual("blbl.flagz", parsed.package_name)
        self.assertEqual(10000, parsed.version_code)
        self.assertEqual("1.0.0", parsed.version_name)

    def test_upload_latest_range_download_and_delete(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            os.environ["BZBZ_ADMIN_PASSWORD"] = "test-pass-123"
            srv = create_server(host="127.0.0.1", port=0, data_dir=tmp_dir / "data", public_base_url="")
            port = srv.server_address[1]
            t = threading.Thread(target=srv.serve_forever, daemon=True)
            t.start()
            try:
                base = f"http://127.0.0.1:{port}"
                cj = http.cookiejar.CookieJar()
                opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(cj))

                # Unauthenticated upload should be rejected
                apk_file = tmp_dir / "bzbz-v1.0.1.apk"
                apk_bytes = _make_fake_apk(apk_file, "blbl.flagz", 10001, "1.0.1")
                unauth_req = urllib.request.Request(f"{base}/api/admin/upload?filename=test.apk", data=apk_bytes, method="POST")
                with self.assertRaises(urllib.error.HTTPError) as ctx:
                    opener.open(unauth_req)
                self.assertEqual(401, ctx.exception.code)

                # Login
                login_req = urllib.request.Request(
                    f"{base}/api/admin/login",
                    data=json.dumps({"password": "test-pass-123"}).encode("utf-8"),
                    headers={"Content-Type": "application/json"},
                    method="POST",
                )
                with opener.open(login_req) as resp:
                    self.assertEqual(200, resp.status)

                # Upload APK relying on AXML manifest auto-detection
                cl_b64 = base64.b64encode("修复广告跳过与评论大图".encode("utf-8")).decode("ascii")
                up_req = urllib.request.Request(
                    f"{base}/api/admin/upload?filename=bzbz-release.apk&channel=release",
                    data=apk_bytes,
                    headers={"X-Changelog-B64": cl_b64},
                    method="POST",
                )
                with opener.open(up_req) as resp:
                    self.assertEqual(201, resp.status)
                    created = json.loads(resp.read().decode("utf-8"))["version"]
                self.assertEqual(10001, created["versionCode"])
                self.assertEqual("1.0.1", created["versionName"])
                self.assertEqual("blbl.flagz", created["packageName"])
                self.assertEqual("修复广告跳过与评论大图", created["changelog"])
                self.assertEqual(hashlib.sha256(apk_bytes).hexdigest(), created["sha256"])

                # Query /api/update/latest
                with opener.open(f"{base}/api/update/latest?channel=release") as resp:
                    latest_data = json.loads(resp.read().decode("utf-8"))
                self.assertEqual("1.0.1", latest_data["latest"]["versionName"])
                dl_url = latest_data["latest"]["apkUrl"]

                # Full download + Range download
                with opener.open(dl_url) as resp:
                    self.assertEqual(apk_bytes, resp.read())

                range_req = urllib.request.Request(dl_url, headers={"Range": "bytes=0-15"})
                with opener.open(range_req) as resp:
                    self.assertEqual(206, resp.status)
                    self.assertEqual(apk_bytes[:16], resp.read())

                # Delete version
                del_req = urllib.request.Request(f"{base}/api/admin/versions/{created['id']}", method="DELETE")
                with opener.open(del_req) as resp:
                    self.assertEqual(200, resp.status)

                with opener.open(f"{base}/api/update/latest?channel=release") as resp:
                    empty_data = json.loads(resp.read().decode("utf-8"))
                self.assertIsNone(empty_data["latest"])
            finally:
                srv.shutdown()
                srv.server_close()
                os.environ.pop("BZBZ_ADMIN_PASSWORD", None)


if __name__ == "__main__":
    unittest.main()
