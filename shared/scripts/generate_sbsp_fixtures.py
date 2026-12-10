#!/usr/bin/env python3
"""
Deterministic generator and parser/verifier for Synkro Binary Stream Protocol (SBSP/1)
golden test vectors under shared/fixtures/sbsp/.

Reference specification: shared/protocols/STREAM_BINARY_PROTOCOL.md
All multi-byte integers are big-endian (network byte order).
"""

from __future__ import annotations

import argparse
import hashlib
import json
import pathlib
import struct
import sys
from typing import Any

MAGIC = b"SBSP"
HEADER_FMT = ">BBHII"  # msg_type:u8, flags:u8, reserved:u16, payload_len:u32, seq:u32 (12 bytes)
CLIENT_HELLO_FMT = ">4sBBH32sQ"  # 48 bytes
SERVER_HELLO_FMT = ">4sBBHBBHHBB Q".replace(" ", "")  # 24 bytes

MSG_VIDEO_CONFIG = 0x01
MSG_VIDEO_FRAME = 0x02
MSG_INPUT_TOUCH = 0x81
MSG_INPUT_KEY = 0x82

FLAG_KEYFRAME = 0x01
FLAG_DISCONTINUITY = 0x02


def encode_frame(msg_type: int, flags: int, seq: int, payload: bytes, reserved: int = 0) -> bytes:
    header = struct.pack(HEADER_FMT, msg_type, flags, reserved, len(payload), seq)
    return header + payload


def decode_frame(data: bytes) -> dict[str, Any]:
    if len(data) < 12:
        raise ValueError(f"Frame shorter than 12-byte header: {len(data)}")
    msg_type, flags, reserved, payload_len, seq = struct.unpack(HEADER_FMT, data[:12])
    payload = data[12:]
    if len(payload) != payload_len:
        raise ValueError(f"Header payload_len={payload_len} does not match actual payload={len(payload)}")
    return {
        "msg_type": msg_type,
        "flags": flags,
        "reserved": reserved,
        "payload_len": payload_len,
        "seq": seq,
        "payload": payload,
    }


def build_vectors() -> list[dict[str, Any]]:
    # 1. Client Hello (48 bytes)
    stream_token = bytes(range(0x10, 0x30))  # 32 deterministic bytes
    client_hello_fields = {
        "magic": "SBSP",
        "protocol_major": 1,
        "protocol_minor": 0,
        "client_flags": 0x0005,  # H.265 (0x01) + Clipboard (0x04)
        "stream_token_hex": stream_token.hex(),
        "reserved": 0,
    }
    client_hello_bin = struct.pack(
        CLIENT_HELLO_FMT,
        MAGIC,
        client_hello_fields["protocol_major"],
        client_hello_fields["protocol_minor"],
        client_hello_fields["client_flags"],
        stream_token,
        client_hello_fields["reserved"],
    )
    assert len(client_hello_bin) == 48

    # 2. Server Hello (24 bytes)
    server_hello_fields = {
        "magic": "SBSP",
        "protocol_major": 1,
        "status": 0x00,  # OK
        "negotiated_flags": 0x0005,
        "codec_id": 0x01,  # H.264 (AVC)
        "backend_mode": 0x01,  # SHIZUKU_SCRCPY
        "initial_width": 1080,
        "initial_height": 2400,
        "initial_rotation": 0,
        "input_capabilities": 0x3F,  # touch|keycodes|text_utf8|scroll|clipboard|display_power
        "server_time_us": 1_765_361_730_123_456,
    }
    server_hello_bin = struct.pack(
        SERVER_HELLO_FMT,
        MAGIC,
        server_hello_fields["protocol_major"],
        server_hello_fields["status"],
        server_hello_fields["negotiated_flags"],
        server_hello_fields["codec_id"],
        server_hello_fields["backend_mode"],
        server_hello_fields["initial_width"],
        server_hello_fields["initial_height"],
        server_hello_fields["initial_rotation"],
        server_hello_fields["input_capabilities"],
        server_hello_fields["server_time_us"],
    )
    assert len(server_hello_bin) == 24

    # 3. VIDEO_CONFIG (0x01): 12-byte header + 8-byte fixed fields + minimal Annex-B SPS/PPS
    sps_pps_annex_b = bytes.fromhex(
        "000000016742c01fd900b43de4"  # Synthetic H.264 Baseline SPS NAL
        "0000000168ce3c80"            # Synthetic H.264 PPS NAL
    )
    video_config_fields = {
        "msg_type": MSG_VIDEO_CONFIG,
        "flags": 0x00,
        "reserved": 0,
        "seq": 1,
        "width": 1080,
        "height": 2400,
        "rotation": 0,
        "codec_id": 1,
        "config_reserved": 0,
        "extradata_hex": sps_pps_annex_b.hex(),
    }
    video_config_payload = (
        struct.pack(
            ">HHBBH",
            video_config_fields["width"],
            video_config_fields["height"],
            video_config_fields["rotation"],
            video_config_fields["codec_id"],
            video_config_fields["config_reserved"],
        )
        + sps_pps_annex_b
    )
    video_config_bin = encode_frame(MSG_VIDEO_CONFIG, 0x00, 1, video_config_payload)

    # 4. VIDEO_FRAME (0x02, IDR keyframe): 12-byte header + 8-byte pts_us + Annex-B IDR NAL
    idr_nal_annex_b = bytes.fromhex("000000016588840033ff")
    video_frame_fields = {
        "msg_type": MSG_VIDEO_FRAME,
        "flags": FLAG_KEYFRAME,
        "reserved": 0,
        "seq": 2,
        "pts_us": 33_333,
        "encoded_bytes_hex": idr_nal_annex_b.hex(),
    }
    video_frame_payload = struct.pack(">Q", video_frame_fields["pts_us"]) + idr_nal_annex_b
    video_frame_bin = encode_frame(MSG_VIDEO_FRAME, FLAG_KEYFRAME, 2, video_frame_payload)

    # 5. INPUT_TOUCH (0x81): 12-byte header + 24-byte payload
    input_touch_fields = {
        "msg_type": MSG_INPUT_TOUCH,
        "flags": 0x00,
        "reserved": 0,
        "seq": 10,
        "action": 0,  # DOWN
        "pointer_id": 1,
        "x": 540,
        "y": 1200,
        "width": 1080,
        "height": 2400,
        "pressure": 65535,
        "buttons": 1,  # primary
    }
    input_touch_payload = struct.pack(
        ">BQIIHHHB",
        input_touch_fields["action"],
        input_touch_fields["pointer_id"],
        input_touch_fields["x"],
        input_touch_fields["y"],
        input_touch_fields["width"],
        input_touch_fields["height"],
        input_touch_fields["pressure"],
        input_touch_fields["buttons"],
    )
    assert len(input_touch_payload) == 24
    input_touch_bin = encode_frame(MSG_INPUT_TOUCH, 0x00, 10, input_touch_payload)
    assert len(input_touch_bin) == 36

    # 6. INPUT_KEY (0x82): 12-byte header + 13-byte payload
    input_key_fields = {
        "msg_type": MSG_INPUT_KEY,
        "flags": 0x00,
        "reserved": 0,
        "seq": 11,
        "action": 0,           # DOWN
        "android_keycode": 66, # KEYCODE_ENTER
        "repeat": 0,
        "meta_state": 0x00000001,  # META_SHIFT_ON
    }
    input_key_payload = struct.pack(
        ">BIII",
        input_key_fields["action"],
        input_key_fields["android_keycode"],
        input_key_fields["repeat"],
        input_key_fields["meta_state"],
    )
    assert len(input_key_payload) == 13
    input_key_bin = encode_frame(MSG_INPUT_KEY, 0x00, 11, input_key_payload)
    assert len(input_key_bin) == 25

    return [
        {"name": "client_hello", "file": "client_hello.bin", "kind": "handshake_client_hello", "fields": client_hello_fields, "bytes": client_hello_bin},
        {"name": "server_hello", "file": "server_hello.bin", "kind": "handshake_server_hello", "fields": server_hello_fields, "bytes": server_hello_bin},
        {"name": "video_config", "file": "video_config.bin", "kind": "frame_video_config", "fields": video_config_fields, "bytes": video_config_bin},
        {"name": "video_frame_idr", "file": "video_frame_idr.bin", "kind": "frame_video_frame", "fields": video_frame_fields, "bytes": video_frame_bin},
        {"name": "input_touch", "file": "input_touch.bin", "kind": "frame_input_touch", "fields": input_touch_fields, "bytes": input_touch_bin},
        {"name": "input_key", "file": "input_key.bin", "kind": "frame_input_key", "fields": input_key_fields, "bytes": input_key_bin},
    ]


def decode_and_verify(kind: str, raw: bytes, expected_fields: dict[str, Any]) -> None:
    if kind == "handshake_client_hello":
        assert len(raw) == 48, f"Expected 48 bytes, got {len(raw)}"
        magic, major, minor, flags, token, reserved = struct.unpack(CLIENT_HELLO_FMT, raw)
        decoded = {
            "magic": magic.decode("ascii"),
            "protocol_major": major,
            "protocol_minor": minor,
            "client_flags": flags,
            "stream_token_hex": token.hex(),
            "reserved": reserved,
        }
    elif kind == "handshake_server_hello":
        assert len(raw) == 24, f"Expected 24 bytes, got {len(raw)}"
        magic, major, status, nflags, codec, backend, w, h, rot, icaps, ts = struct.unpack(SERVER_HELLO_FMT, raw)
        decoded = {
            "magic": magic.decode("ascii"),
            "protocol_major": major,
            "status": status,
            "negotiated_flags": nflags,
            "codec_id": codec,
            "backend_mode": backend,
            "initial_width": w,
            "initial_height": h,
            "initial_rotation": rot,
            "input_capabilities": icaps,
            "server_time_us": ts,
        }
    elif kind == "frame_video_config":
        frame = decode_frame(raw)
        assert frame["msg_type"] == MSG_VIDEO_CONFIG
        w, h, rot, codec, cfg_res = struct.unpack(">HHBBH", frame["payload"][:8])
        extradata = frame["payload"][8:]
        decoded = {
            "msg_type": frame["msg_type"],
            "flags": frame["flags"],
            "reserved": frame["reserved"],
            "seq": frame["seq"],
            "width": w,
            "height": h,
            "rotation": rot,
            "codec_id": codec,
            "config_reserved": cfg_res,
            "extradata_hex": extradata.hex(),
        }
    elif kind == "frame_video_frame":
        frame = decode_frame(raw)
        assert frame["msg_type"] == MSG_VIDEO_FRAME
        (pts_us,) = struct.unpack(">Q", frame["payload"][:8])
        encoded = frame["payload"][8:]
        decoded = {
            "msg_type": frame["msg_type"],
            "flags": frame["flags"],
            "reserved": frame["reserved"],
            "seq": frame["seq"],
            "pts_us": pts_us,
            "encoded_bytes_hex": encoded.hex(),
        }
    elif kind == "frame_input_touch":
        frame = decode_frame(raw)
        assert frame["msg_type"] == MSG_INPUT_TOUCH
        assert frame["payload_len"] == 24
        action, pointer_id, x, y, width, height, pressure, buttons = struct.unpack(">BQIIHHHB", frame["payload"])
        decoded = {
            "msg_type": frame["msg_type"],
            "flags": frame["flags"],
            "reserved": frame["reserved"],
            "seq": frame["seq"],
            "action": action,
            "pointer_id": pointer_id,
            "x": x,
            "y": y,
            "width": width,
            "height": height,
            "pressure": pressure,
            "buttons": buttons,
        }
    elif kind == "frame_input_key":
        frame = decode_frame(raw)
        assert frame["msg_type"] == MSG_INPUT_KEY
        assert frame["payload_len"] == 13
        action, keycode, repeat, meta_state = struct.unpack(">BIII", frame["payload"])
        decoded = {
            "msg_type": frame["msg_type"],
            "flags": frame["flags"],
            "reserved": frame["reserved"],
            "seq": frame["seq"],
            "action": action,
            "android_keycode": keycode,
            "repeat": repeat,
            "meta_state": meta_state,
        }
    else:
        raise ValueError(f"Unknown SBSP fixture kind: {kind}")

    if decoded != expected_fields:
        raise AssertionError(f"Decoded {kind} mismatch:\n  got:      {decoded}\n  expected: {expected_fields}")


def write_fixtures(out_dir: pathlib.Path) -> None:
    out_dir.mkdir(parents=True, exist_ok=True)
    manifest_vectors = []
    for vec in build_vectors():
        raw: bytes = vec["bytes"]
        decode_and_verify(vec["kind"], raw, vec["fields"])
        bin_path = out_dir / vec["file"]
        bin_path.write_bytes(raw)
        manifest_vectors.append({
            "name": vec["name"],
            "file": vec["file"],
            "kind": vec["kind"],
            "byte_length": len(raw),
            "sha256": hashlib.sha256(raw).hexdigest(),
            "hex": raw.hex(),
            "fields": vec["fields"],
        })

    manifest = {
        "protocol": "SBSP/1",
        "byte_order": "big-endian",
        "vectors": manifest_vectors,
    }
    (out_dir / "vectors.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    print(f"Generated {len(manifest_vectors)} SBSP/1 golden fixtures in {out_dir}")


def verify_fixtures(out_dir: pathlib.Path) -> int:
    vectors_path = out_dir / "vectors.json"
    if not vectors_path.exists():
        print(f"ERROR: Missing {vectors_path}", file=sys.stderr)
        return 1

    manifest = json.loads(vectors_path.read_text(encoding="utf-8"))
    expected_generated = {v["file"]: v["bytes"] for v in build_vectors()}

    for entry in manifest["vectors"]:
        bin_path = out_dir / entry["file"]
        if not bin_path.exists():
            print(f"ERROR: Missing binary fixture {bin_path}", file=sys.stderr)
            return 1
        raw = bin_path.read_bytes()
        if len(raw) != entry["byte_length"]:
            print(f"ERROR: {entry['file']} length {len(raw)} != {entry['byte_length']}", file=sys.stderr)
            return 1
        actual_sha = hashlib.sha256(raw).hexdigest()
        if actual_sha != entry["sha256"]:
            print(f"ERROR: {entry['file']} sha256 mismatch: {actual_sha} != {entry['sha256']}", file=sys.stderr)
            return 1
        if raw.hex() != entry["hex"]:
            print(f"ERROR: {entry['file']} hex mismatch", file=sys.stderr)
            return 1
        if entry["file"] in expected_generated and raw != expected_generated[entry["file"]]:
            print(f"ERROR: {entry['file']} drifted from canonical generator", file=sys.stderr)
            return 1
        decode_and_verify(entry["kind"], raw, entry["fields"])
        print(f"OK   SBSP/1 {entry['file']} ({len(raw)} bytes, sha256={actual_sha[:12]}...)")

    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Generate or verify SBSP/1 binary golden fixtures.")
    parser.add_argument("--write", action="store_true", help="Write/regenerate binary fixtures and vectors.json")
    parser.add_argument("--verify", action="store_true", help="Verify existing binary fixtures and vectors.json")
    parser.add_argument(
        "--dir",
        type=pathlib.Path,
        default=pathlib.Path(__file__).resolve().parents[1] / "fixtures" / "sbsp",
        help="Target directory for SBSP/1 fixtures",
    )
    args = parser.parse_args()
    if args.write:
        write_fixtures(args.dir)
        return 0
    return verify_fixtures(args.dir)


if __name__ == "__main__":
    sys.exit(main())
