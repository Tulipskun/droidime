"""Currency Wars driver for DroidIME.

Turns "move the character from bench slot 2 to front slot 3" into the MCP calls
the device needs, and reports the board as named slots instead of pixels.

All input goes through the DroidIME MCP endpoint (tap_ratio / drag / screenshot /
decision), so nothing here bypasses the phone-side server. Card names come from
the on-device Decision API using the Gemini key already saved in DroidIME, so no
local OCR or third-party library is needed.

Usage:
    python3 tools/cw_driver.py state
    python3 tools/cw_driver.py board [--crops DIR] [--name]
    python3 tools/cw_driver.py drag bench:2 front:3
    python3 tools/cw_driver.py tap front:4
    python3 tools/cw_driver.py name front:1 bench:2 store:3
    python3 tools/cw_driver.py battle | store | close | refresh | exp | wait | continue
"""

from __future__ import annotations

import argparse
import base64
import json
import os
import subprocess
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from follow_youtube import Mcp  # noqa: E402

URL = os.environ.get("DROIDIME_URL", "http://127.0.0.1:47837/neo-3t")
TOKEN = os.environ.get("DROIDIME_MCP_TOKEN") or ""

# Slot centres are found from the frame itself: a card is a bright box in an
# otherwise flat row band, so per-column luma spread gives its edges. Hard-coded
# pixels went stale as soon as the layout moved, which is what produced wrong
# drops in earlier runs.
BANDS = {
    # name:    (top,   bottom, min width, max width)
    "front": (0.300, 0.450, 0.030, 0.075),
    "back": (0.490, 0.640, 0.030, 0.075),
    "bench": (0.760, 0.910, 0.045, 0.075),
    "store": (0.090, 0.290, 0.045, 0.075),
}

# Card box, as a fraction of the frame. Wide enough to include the name plate.
CARD_W, CARD_H = 0.052, 0.115
STORE_W, STORE_H = 0.050, 0.095

FLAT_THRESHOLD = 16.0  # luma spread below this = empty slot
COLUMN_THRESHOLD = 14.0  # column spread above this belongs to a card


def client(timeout: float = 120.0) -> Mcp:
    mcp = Mcp(URL, token=TOKEN, timeout=timeout)
    mcp.initialize()
    return mcp


def call(mcp: Mcp, name: str, args: dict | None = None) -> dict:
    return mcp.call(name, args or {})


def text_of(result: dict) -> str:
    return "\n".join(
        item.get("text", "") for item in result.get("content", [])
        if item.get("type") == "text"
    )


def grab(mcp: Mcp, path: str, max_edge: int = 2400) -> dict:
    result = call(mcp, "screenshot", {"max_edge": max_edge, "quality": 85})
    geometry, data = {}, None
    for item in result.get("content", []):
        if item.get("type") == "text" and item.get("text", "").startswith("frame "):
            geometry = json.loads(item["text"][len("frame "):])
        elif item.get("type") == "image":
            data = item.get("data")
    if data:
        with open(path, "wb") as handle:
            handle.write(base64.b64decode(data))
    geometry["path"] = path
    return geometry


def crop(path: str, out: str, cx: float, cy: float, w: float, h: float,
         width: int, height: int) -> str:
    pw, ph = int(w * width), int(h * height)
    px, py = int(cx * width - pw / 2), int(cy * height - ph / 2)
    subprocess.run(
        ["ffmpeg", "-v", "error", "-y", "-i", path, "-vf",
         f"crop={pw}:{ph}:{max(0, px)}:{max(0, py)}", out],
        check=True,
    )
    return out


def luma_rows(path: str, width: int, height: int) -> list[bytes]:
    """Decode to WxH 8-bit luma without third-party libraries."""
    raw = subprocess.run(
        ["ffmpeg", "-v", "error", "-i", path, "-vf",
         f"scale={width}:{height},format=gray", "-f", "rawvideo", "-"],
        capture_output=True, check=True,
    ).stdout
    if len(raw) < width * height:
        raise RuntimeError("ffmpeg returned a short frame")
    return [raw[y * width:(y + 1) * width] for y in range(height)]


def spread(rows: list[bytes], cx: float, cy: float, w: float, h: float,
           width: int, height: int) -> float:
    x0, x1 = int((cx - w / 2) * width), int((cx + w / 2) * width)
    y0, y1 = int((cy - h / 2) * height), int((cy + h / 2) * height)
    values = [rows[y][x] for y in range(max(0, y0), min(height, y1))
              for x in range(max(0, x0), min(width, x1))]
    if not values:
        return 0.0
    mean = sum(values) / len(values)
    return (sum((v - mean) ** 2 for v in values) / len(values)) ** 0.5


def detect_row(rows: list[bytes], band: tuple, width: int, height: int,
               left: float = 0.0, right: float = 1.0) -> list[float]:
    """Card centres (fractions of width) along one row band."""
    top, bottom = int(band[0] * height), int(band[1] * height)
    min_w = band[2] * width
    max_w = band[3] * width
    x_from, x_to = int(left * width), int(right * width)

    columns = []
    for x in range(x_from, x_to):
        column = [rows[y][x] for y in range(top, bottom)]
        mean = sum(column) / len(column)
        columns.append((sum((v - mean) ** 2 for v in column) / len(column)) ** 0.5)

    # Group bright columns into boxes, bridging the few-pixel gaps inside a
    # single card (art, divider, name plate).
    spans, start, last = [], None, None
    gap_limit = 0.022 * width
    for offset, value in enumerate(columns):
        if value >= COLUMN_THRESHOLD:
            if start is None:
                start = offset
            last = offset
        elif start is not None and offset - last > gap_limit:
            spans.append((start, last))
            start = None
    if start is not None:
        spans.append((start, last))

    centres = []
    for span_start, span_end in spans:
        width_px = span_end - span_start + 1
        if width_px < min_w:
            continue
        if width_px <= max_w:
            centres.append((x_from + (span_start + span_end) / 2) / width)
        else:
            # A box wider than one card is two cards sharing an edge.
            count = max(1, round(width_px / ((min_w + max_w) / 2)))
            step = width_px / count
            for i in range(count):
                centres.append((x_from + span_start + step * (i + 0.5)) / width)
    return centres


def store_is_open(rows: list[bytes], width: int, height: int) -> bool:
    # The store strip has a portrait where an empty bench would be flat.
    top, bottom = BANDS["store"][0], BANDS["store"][1]
    mid = (top + bottom) / 2
    return spread(rows, 0.34, mid, STORE_W, STORE_H, width, height) > FLAT_THRESHOLD


def scan(rows: list[bytes], width: int, height: int) -> dict:
    """Named slots with card centres, found from the frame itself."""
    groups = ["front", "back", "bench"]
    if store_is_open(rows, width, height):
        groups.append("store")

    slots = {}
    for group in groups:
        band = BANDS[group]
        # The store strip lives on the right half; the bench spans the middle.
        left, right = (0.20, 0.80) if group == "store" else (0.10, 0.90)
        mid = (band[0] + band[1]) / 2
        centres = detect_row(rows, band, width, height, left, right)
        size = (STORE_W, STORE_H) if group == "store" else (CARD_W, CARD_H)
        for index, cx in enumerate(centres, start=1):
            value = spread(rows, cx, mid, size[0], size[1], width, height)
            if value <= FLAT_THRESHOLD:
                continue
            slots[f"{group}:{index}"] = {
                "x": round(cx, 4), "y": round(mid, 4),
                "spread": round(value, 1),
            }
    return {"layout": "store_open" if "store" in groups else "store_closed",
            "slots": slots}


def board(mcp: Mcp, path: str, crops: str | None = None) -> dict:
    frame = grab(mcp, path)
    width, height = frame["image_width"], frame["image_height"]
    rows = luma_rows(path, width, height)
    report = scan(rows, width, height)
    report["frame"] = {k: frame[k] for k in (
        "image_width", "image_height", "device_width", "device_height", "scale")}
    if crops:
        os.makedirs(crops, exist_ok=True)
        for key, slot in report["slots"].items():
            group = key.partition(":")[0]
            size = (STORE_W, STORE_H) if group == "store" else (CARD_W, CARD_H)
            slot["crop"] = crop(path, os.path.join(crops, key.replace(":", "-") + ".jpg"),
                                slot["x"], slot["y"], size[0], size[1], width, height)
    return report


def name_cards(mcp: Mcp, keys: list[str], slots: dict, frame: dict) -> dict:
    """Ask the on-device Decision API to read the cards we cropped."""
    images, order = [], []
    for key in keys:
        slot = slots[key]
        group = key.partition(":")[0]
        size = (STORE_W, STORE_H) if group == "store" else (CARD_W, CARD_H)
        out = f"/tmp/opencode/cw_card_{key.replace(':', '-')}.jpg"
        crop(frame["path"], out, slot["x"], slot["y"], size[0], size[1],
             frame["image_width"], frame["image_height"])
        with open(out, "rb") as handle:
            images.append({"data": base64.b64encode(handle.read()).decode(),
                           "mime_type": "image/jpeg"})
        order.append(key)
    questions = {
        "name": {
            "prompt": "For each image, read the character name printed on the "
                      "card's bottom name plate. Reply with the exact name text "
                      "only, one per image, in the same order.",
            "options": [],
        }
    }
    result = call(mcp, "decision", {
        "include_image": False,
        "questions": questions,
        "images": images,
        "input": f"{len(images)} Currency Wars card crops, in slot order.",
    })
    payload = json.loads(text_of(result))
    return {"order": order, "answer": payload}


def slot_point(slots: dict, spec: str) -> tuple[float, float]:
    if spec not in slots:
        available = ", ".join(sorted(slots)) or "none"
        raise SystemExit(f"{spec}: no card there (occupied slots: {available})")
    return slots[spec]["x"], slots[spec]["y"]


BUTTONS = {
    "battle": (0.891, 0.684),
    "store_toggle": (0.861, 0.823),
    "buy_exp": (0.133, 0.821),
    "refresh": (0.860, 0.470),
    "continue": (0.500, 0.909),
}


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("command", choices=[
        "state", "board", "drag", "tap", "name", "battle", "store", "close",
        "refresh", "exp", "wait", "continue",
    ])
    parser.add_argument("args", nargs="*")
    parser.add_argument("--crops", help="write a card crop per occupied slot here")
    parser.add_argument("--name", action="store_true",
                        help="with board: also read every occupied card's name")
    parser.add_argument("--max-edge", type=int, default=2400)
    args = parser.parse_args()

    mcp = client()
    frame_path = "/tmp/opencode/cw_state.jpg"

    if args.command in ("state", "board"):
        report = board(mcp, frame_path, args.crops)
        if args.command == "board" and args.name and report["slots"]:
            report["names"] = name_cards(
                mcp, list(report["slots"]), report["slots"], report["frame"])
        print(json.dumps(report, indent=1))
        return 0

    if args.command == "drag":
        if len(args.args) != 2:
            raise SystemExit("drag needs a source and a target, e.g. drag bench:2 front:3")
        frame = grab(mcp, frame_path, args.max_edge)
        slots = scan(luma_rows(frame_path, frame["image_width"], frame["image_height"]),
                     frame["image_width"], frame["image_height"])["slots"]
        (fx, fy), (tx, ty) = slot_point(slots, args.args[0]), slot_point(slots, args.args[1])
        print(text_of(call(mcp, "drag", {
            "from_x": int(fx * frame["device_width"]),
            "from_y": int(fy * frame["device_height"]),
            "to_x": int(tx * frame["device_width"]),
            "to_y": int(ty * frame["device_height"]),
        })))
        return 0

    if args.command == "tap":
        frame = grab(mcp, frame_path, args.max_edge)
        slots = scan(luma_rows(frame_path, frame["image_width"], frame["image_height"]),
                     frame["image_width"], frame["image_height"])["slots"]
        (x, y) = slot_point(slots, args.args[0])
        print(text_of(call(mcp, "tap_ratio", {"x": x, "y": y})))
        return 0

    if args.command == "name":
        frame = grab(mcp, frame_path, args.max_edge)
        slots = scan(luma_rows(frame_path, frame["image_width"], frame["image_height"]),
                     frame["image_width"], frame["image_height"])["slots"]
        print(json.dumps(name_cards(mcp, args.args, slots, frame), indent=1))
        return 0

    if args.command == "wait":
        threshold = float(args.args[0]) if args.args else 0.02
        print(text_of(call(mcp, "wait_still", {
            "max_wait_ms": 180000, "min_still_ms": 2500, "poll_ms": 600,
            "threshold": threshold,
        })))
        return 0

    key = {"store": "store_toggle", "close": "store_toggle",
           "exp": "buy_exp", "continue": "continue"}.get(args.command, args.command)
    if key not in BUTTONS:
        raise SystemExit(f"unknown button: {args.command}")
    x, y = BUTTONS[key]
    print(text_of(call(mcp, "tap_ratio", {"x": x, "y": y})))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
