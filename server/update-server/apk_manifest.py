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
