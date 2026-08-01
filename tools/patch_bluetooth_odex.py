#!/usr/bin/env python3
"""为 MagicCast_M18C 的 Bluetooth.odex 安全启用 A2DP profile。

该工具只接受已确认的 46 设备固件。它不会重签 Bluetooth.apk，也不会原地修改输入文件。
补丁把 Config.PROFILE_SERVICES_FLAG 中 A2DP 使用的 false 资源 ID 替换为固件中 HID
使用的 true 资源 ID，并只重算优化 DEX 的 Adler32 checksum。

Dalvik dexopt 会保留原始 DEX 的 SHA-1 signature，用它标识优化前的来源。因此这里有意不
重算 SHA-1；原始 ODEX 中该 signature 与优化后字节的 SHA-1 本来就不相等。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import stat
import struct
import sys
import tempfile
import zlib


ODEX_SIZE = 971_880
ODEX_MAGIC = b"dey\n036\x00"
DEX_MAGIC = b"dex\n035\x00"

DEX_OFFSET = 0x28
DEX_LENGTH = 883_556
DEPS_OFFSET = 0xD7B90
DEPS_LENGTH = 0x52E
OPT_OFFSET = 0xD80C0
OPT_LENGTH = 0x153A8
OUTER_CHECKSUM = 0x74CC3271

PROFILE_ARRAY_OFFSET = 0x2AF90
PROFILE_ARRAY_ORIGINAL = bytes.fromhex(
    "0200047f"  # Headset -> profile_supported_hs_hfp (false)
    "0000047f"  # A2DP    -> profile_supported_a2dp (false)
    "0300047f"  # HID     -> profile_supported_hid (true)
    "0100047f"
    "0500047f"
    "0700047f"
    "0a00047f"
)
PROFILE_ARRAY_PATCHED = (
    PROFILE_ARRAY_ORIGINAL[:4]
    + bytes.fromhex("0300047f")  # A2DP now reads the known-true HID resource
    + PROFILE_ARRAY_ORIGINAL[8:]
)

DEX_SOURCE_SIGNATURE = bytes.fromhex(
    "ffb4f464a67172eafc740356ee8ec663db250062"
)
ORIGINAL_SHA256 = "9eaa9a8215dfb92540c2cb77eacbb2fd343be15cc633941f3f40ff0fd06dfe2a"
PATCHED_SHA256 = "1f1f39238c2824057a4e4e8e2d7a6dbacfacbb4d2ace9cf7568f517b79a875d0"
ORIGINAL_DEX_CHECKSUM = 0xFAFB1049
PATCHED_DEX_CHECKSUM = 0x60D2104C


class ValidationError(ValueError):
    """输入不是受支持且完整的目标固件 ODEX。"""


def u32(data: bytes | bytearray, offset: int) -> int:
    return struct.unpack_from("<I", data, offset)[0]


def sha256(data: bytes | bytearray) -> str:
    return hashlib.sha256(data).hexdigest()


def dex_checksum(data: bytes | bytearray) -> int:
    dex_end = DEX_OFFSET + DEX_LENGTH
    return zlib.adler32(data[DEX_OFFSET + 12 : dex_end]) & 0xFFFFFFFF


def outer_checksum(data: bytes | bytearray) -> int:
    return zlib.adler32(data[DEPS_OFFSET : OPT_OFFSET + OPT_LENGTH]) & 0xFFFFFFFF


def detect_state(data: bytes | bytearray) -> str:
    digest = sha256(data)
    if digest == ORIGINAL_SHA256:
        return "original"
    if digest == PATCHED_SHA256:
        return "patched"
    raise ValidationError(
        "SHA-256 不属于已确认的原始或补丁固件: " + digest
    )


def validate(data: bytes | bytearray, expected_state: str = "either") -> dict[str, object]:
    if len(data) != ODEX_SIZE:
        raise ValidationError(f"文件大小错误: {len(data)}，预期 {ODEX_SIZE}")
    if data[:8] != ODEX_MAGIC:
        raise ValidationError(f"ODEX magic/version 错误: {bytes(data[:8])!r}")

    header = struct.unpack_from("<8I", data, 8)
    expected_header = (
        DEX_OFFSET,
        DEX_LENGTH,
        DEPS_OFFSET,
        DEPS_LENGTH,
        OPT_OFFSET,
        OPT_LENGTH,
        0,
        OUTER_CHECKSUM,
    )
    if header != expected_header:
        raise ValidationError(
            "ODEX 布局或外层 checksum 与目标固件不一致: "
            f"actual={tuple(hex(value) for value in header)}"
        )
    if data[DEX_OFFSET : DEX_OFFSET + 8] != DEX_MAGIC:
        raise ValidationError("内层 DEX magic/version 错误")
    if u32(data, DEX_OFFSET + 32) != DEX_LENGTH:
        raise ValidationError("内层 DEX fileSize 与 ODEX dexLength 不一致")
    if u32(data, DEX_OFFSET + 40) != 0x12345678:
        raise ValidationError("内层 DEX endianTag 错误")
    if outer_checksum(data) != OUTER_CHECKSUM:
        raise ValidationError("deps/opt 外层 Adler32 校验失败")

    state = detect_state(data)
    if expected_state != "either" and state != expected_state:
        raise ValidationError(f"文件状态是 {state}，预期 {expected_state}")

    expected_array = (
        PROFILE_ARRAY_ORIGINAL if state == "original" else PROFILE_ARRAY_PATCHED
    )
    actual_array = bytes(
        data[PROFILE_ARRAY_OFFSET : PROFILE_ARRAY_OFFSET + len(expected_array)]
    )
    if actual_array != expected_array:
        raise ValidationError("PROFILE_SERVICES_FLAG 数组内容不符合已确认模式")

    stored_dex_checksum = u32(data, DEX_OFFSET + 8)
    calculated_dex_checksum = dex_checksum(data)
    expected_dex_checksum = (
        ORIGINAL_DEX_CHECKSUM if state == "original" else PATCHED_DEX_CHECKSUM
    )
    if stored_dex_checksum != calculated_dex_checksum:
        raise ValidationError(
            "内层 DEX Adler32 校验失败: "
            f"stored={stored_dex_checksum:08x}, calculated={calculated_dex_checksum:08x}"
        )
    if stored_dex_checksum != expected_dex_checksum:
        raise ValidationError(
            f"内层 DEX checksum 非预期值: {stored_dex_checksum:08x}"
        )

    stored_signature = bytes(data[DEX_OFFSET + 12 : DEX_OFFSET + 32])
    if stored_signature != DEX_SOURCE_SIGNATURE:
        raise ValidationError("原始 DEX SHA-1 source signature 被修改")
    optimized_sha1 = hashlib.sha1(
        data[DEX_OFFSET + 32 : DEX_OFFSET + DEX_LENGTH]
    ).hexdigest()

    return {
        "state": state,
        "size": len(data),
        "sha256": sha256(data),
        "dexOffset": DEX_OFFSET,
        "dexLength": DEX_LENGTH,
        "dexAdler32": f"{stored_dex_checksum:08x}",
        "sourceDexSha1": stored_signature.hex(),
        "optimizedBytesSha1": optimized_sha1,
        "sourceSignatureRetained": stored_signature.hex() != optimized_sha1,
        "outerAdler32": f"{OUTER_CHECKSUM:08x}",
        "a2dpFlagResource": (
            "0x7f040000 (false)" if state == "original" else "0x7f040003 (true)"
        ),
    }


def patch_odex(data: bytes) -> bytes:
    validate(data, "original")
    patched = bytearray(data)
    patched[
        PROFILE_ARRAY_OFFSET : PROFILE_ARRAY_OFFSET + len(PROFILE_ARRAY_PATCHED)
    ] = PROFILE_ARRAY_PATCHED

    # dexopt 后的 signature 是优化前来源标识，必须保留；只更新覆盖 signature+DEX 内容的
    # Adler32。外层 checksum 仅覆盖 deps/opt，此补丁没有触及这些区域。
    struct.pack_into("<I", patched, DEX_OFFSET + 8, dex_checksum(patched))
    validate(patched, "patched")

    changed_offsets = [
        index for index, (before, after) in enumerate(zip(data, patched)) if before != after
    ]
    # 旧、新 checksum 的第二个字节刚好都为 0x10，所以实际只改变其中 3 字节。
    expected_changed_offsets = [
        DEX_OFFSET + 8,
        DEX_OFFSET + 10,
        DEX_OFFSET + 11,
        PROFILE_ARRAY_OFFSET + 4,
    ]
    if changed_offsets != expected_changed_offsets:
        raise ValidationError(
            f"补丁修改范围异常: {[hex(offset) for offset in changed_offsets]}"
        )
    return bytes(patched)


def load(path: Path) -> bytes:
    try:
        return path.read_bytes()
    except OSError as exc:
        raise ValidationError(f"无法读取 {path}: {exc}") from exc


def write_new_file(path: Path, data: bytes, mode: int, force: bool) -> None:
    if path.exists() and not force:
        raise ValidationError(f"输出已存在，拒绝覆盖: {path}（需要时显式使用 --force）")
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, temporary_name = tempfile.mkstemp(prefix=f".{path.name}.", dir=str(path.parent))
    temporary = Path(temporary_name)
    try:
        with os.fdopen(fd, "wb") as stream:
            stream.write(data)
            stream.flush()
            os.fsync(stream.fileno())
        os.chmod(temporary, mode)
        os.replace(temporary, path)
    except BaseException:
        temporary.unlink(missing_ok=True)
        raise


def make_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    subparsers = parser.add_subparsers(dest="command", required=True)

    verify_parser = subparsers.add_parser("verify", help="验证原始或已补丁的 ODEX")
    verify_parser.add_argument("input", type=Path)
    verify_parser.add_argument(
        "--state", choices=("original", "patched", "either"), default="either"
    )

    patch_parser = subparsers.add_parser("patch", help="由原始 ODEX 生成补丁文件")
    patch_parser.add_argument("input", type=Path)
    patch_parser.add_argument("output", type=Path)
    patch_parser.add_argument("--force", action="store_true", help="覆盖已有输出文件")
    return parser


def main() -> int:
    args = make_parser().parse_args()
    try:
        input_path = args.input.expanduser().resolve()
        data = load(input_path)
        if args.command == "verify":
            report = validate(data, args.state)
        else:
            output_path = args.output.expanduser().resolve()
            if input_path == output_path:
                raise ValidationError("拒绝原地修改；请选择不同的输出路径")
            patched = patch_odex(data)
            mode = stat.S_IMODE(input_path.stat().st_mode)
            write_new_file(output_path, patched, mode, args.force)
            report = validate(patched, "patched")
            report["output"] = str(output_path)
        print(json.dumps(report, ensure_ascii=False, indent=2))
        return 0
    except ValidationError as exc:
        print(f"错误: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
