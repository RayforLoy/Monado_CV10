#!/usr/bin/env python3
"""Extract bright frames from a CV10 .hvrds capture into raw 640x480 gray frames.

Record layout (see ~/hvrg/mercury-probe/probe.cpp, hand-pointer stereo_unpacker):
  40-byte header | 615680-byte payload
  header: u64 frame_number @8, u64 device_ts @16, u16 exposure_us @36
  payload: 480 rows x (640 B left | 640 B right) + 1280 B metadata
Bright frame = exposure_us >= 500 (dark A-frame frames are ~121 us and black).

usage:
  extract_bright_frames.py <clip.hvrds> <out.gray> [--eye left|right]
                           [--limit N] [--stride K] [--min-exp 500]
"""
import argparse
import struct
import sys

try:
    import numpy as np
except ImportError:  # pragma: no cover
    np = None

HEADER = 40
PAYLOAD = 615680
W, H = 640, 480
PLANE = W * H


def unpack_left(payload: bytes):
    if np is not None:
        rows = np.frombuffer(payload, dtype=np.uint8, count=H * W * 2).reshape(H, W * 2)
        return rows[:, :W].tobytes()
    out = bytearray(PLANE)
    for r in range(H):
        off = r * W * 2
        out[r * W:(r + 1) * W] = payload[off:off + W]
    return bytes(out)


def unpack_right(payload: bytes):
    if np is not None:
        rows = np.frombuffer(payload, dtype=np.uint8, count=H * W * 2).reshape(H, W * 2)
        return rows[:, W:].tobytes()
    out = bytearray(PLANE)
    for r in range(H):
        off = r * W * 2
        out[r * W:(r + 1) * W] = payload[off + W:off + 2 * W]
    return bytes(out)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("clip")
    ap.add_argument("out")
    ap.add_argument("--eye", choices=("left", "right"), default="left")
    ap.add_argument("--limit", type=int, default=60, help="max bright frames (0 = all)")
    ap.add_argument("--stride", type=int, default=1, help="keep every K-th bright frame")
    ap.add_argument("--min-exp", type=int, default=500)
    args = ap.parse_args()

    unpack = unpack_left if args.eye == "left" else unpack_right
    seen = kept = 0
    with open(args.clip, "rb") as fin, open(args.out, "wb") as fout:
        while True:
            hdr = fin.read(HEADER)
            if len(hdr) < HEADER:
                break
            exp = struct.unpack_from("<H", hdr, 36)[0]
            payload = fin.read(PAYLOAD)
            if len(payload) < PAYLOAD:
                break
            if exp < args.min_exp:
                continue
            bright_index = seen
            seen += 1
            if bright_index % args.stride != 0:
                continue
            fout.write(unpack(payload))
            kept += 1
            if args.limit and kept >= args.limit:
                break
    print(f"{args.clip}: bright_seen={seen} kept={kept} eye={args.eye} -> {args.out}")
    if kept == 0:
        print("no bright frames extracted", file=sys.stderr)
        sys.exit(1)


if __name__ == "__main__":
    main()
