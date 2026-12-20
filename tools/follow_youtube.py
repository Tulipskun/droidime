#!/usr/bin/env python3
"""Follow a YouTube walkthrough by its MINIMAP route, through DroidIME MCP.

Method (minimap segments sampled every 2 seconds, camera never rotated,
full screen only when stuck):
  1. SAMPLE. ffmpeg extracts the minimap crop (top-left HUD circle) from the
     video every `--sample-sec` seconds (default 2). Two seconds apart the
     landmark shift on the player-centered minimap is large enough to read
     unambiguously, unlike dense per-frame crops where the arrow barely moves.
  2. PLAN ROUTE. For each consecutive pair of sampled minimaps, Gemini
     Decision 2 (via the device-stored key) reads the segment: which compass
     direction the player travelled (landmarks shifting down on the minimap
     means the player moved up/north, etc.). The plan is cached as
     route.json in the output directory.
  3. CALIBRATE. The camera is never rotated. Instead, one probe pulse
     (joystick up) measures which minimap direction that screen direction
     actually produces, giving a fixed joystick->minimap offset for the
     current camera orientation. Every later minimap direction is converted
     through that offset, and the offset is re-checked at segment checkpoints
     (the arrow heading after a known joystick pulse reveals the mapping).
  4. ALIGN START. The current game minimap is matched to the first sampled
     minimap using calibrated pulses. A different map area stops the run
     (teleport to the video's start anchor first); it never walks blind.
  5. WALK SEGMENTS. Each planned segment is walked continuously in its
     planned minimap direction for the segment's duration, then verified
     once at the end crop. One full-screen avoidance (sidestep/back only)
     is allowed per segment if the minimap stops improving; after that the
     segment aborts instead of looping.

No marker tracking and no full-screen guessing: the sampled video minimap
sequence is the route, and progress is measured on minimap crops.

Usage:
    python3 tools/follow_youtube.py --video soulglad.webm \
        --start 6 --end 16 --url http://127.0.0.1:47837/neo-3t \
        --token "$DROIDIME_MCP_TOKEN"
    python3 tools/follow_youtube.py --video soulglad.webm --start 6 --end 16 --extract-only
    python3 tools/follow_youtube.py --video soulglad.webm --start 6 --end 16 --plan-only

Requires: ffmpeg on PATH, DroidIME MCP at --url (or $DROIDIME_MCP_URL) with its
bearer token in --token (or $DROIDIME_MCP_TOKEN), and a
Gemini API key saved in DroidIME settings (used by the device `decision`
tool; no key needed on this host). The device app must support the
`decision` tool's `images` parameter (pair-of-crops judging).
"""

from __future__ import annotations

import argparse
import base64
import json
import os
import subprocess
import sys
import time
import urllib.request

PROTOCOL_VERSION = "2025-11-25"

# Clockwise compass order starting at minimap-up (screen y grows downward).
HEADINGS = [
    "up", "up_right", "right", "down_right",
    "down", "down_left", "left", "up_left",
]
HEADING_VECTORS = {
    "up": (0.0, -1.0),
    "up_right": (0.7071, -0.7071),
    "right": (1.0, 0.0),
    "down_right": (0.7071, 0.7071),
    "down": (0.0, 1.0),
    "down_left": (-0.7071, 0.7071),
    "left": (-1.0, 0.0),
    "up_left": (-0.7071, -0.7071),
}
HEADING_CRITERIA = {name: f"player arrow pointing {name.replace('_', ' ')}" for name in HEADINGS}
MOVE_CRITERIA = {
    name: f"player travelled {name.replace('_', ' ')}" for name in HEADINGS
}


class Mcp:
    def __init__(self, url: str, token: str | None = None, timeout: float = 60.0) -> None:
        self.url = url
        self.token = token or os.environ.get("DROIDIME_MCP_TOKEN", "").strip()
        self.timeout = timeout
        self.next_id = 0

    def _post(self, payload: dict) -> dict:
        request = urllib.request.Request(
            self.url,
            data=json.dumps(payload).encode("utf-8"),
            headers={
                "Content-Type": "application/json",
                "MCP-Protocol-Version": PROTOCOL_VERSION,
                "Authorization": f"Bearer {self.token}",
            },
            method="POST",
        )
        with urllib.request.urlopen(request, timeout=self.timeout) as response:
            decoded = json.loads(response.read().decode("utf-8"))
        if "error" in decoded:
            raise RuntimeError(f"MCP error: {decoded['error']}")
        return decoded

    def initialize(self) -> None:
        self.next_id += 1
        self._post({
            "jsonrpc": "2.0",
            "id": self.next_id,
            "method": "initialize",
            "params": {
                "protocolVersion": PROTOCOL_VERSION,
                "capabilities": {},
                "clientInfo": {"name": "droidime-follow-minimap", "version": "1.0"},
            },
        })

    def call(self, name: str, arguments: dict | None = None) -> dict:
        self.next_id += 1
        decoded = self._post({
            "jsonrpc": "2.0",
            "id": self.next_id,
            "method": "tools/call",
            "params": {"name": name, "arguments": arguments or {}},
        })
        result = decoded.get("result") or {}
        if result.get("isError"):
            raise RuntimeError(f"MCP tool {name} failed: {result.get('content')}")
        return result

    def structured(self, name: str, arguments: dict | None = None) -> dict:
        result = self.call(name, arguments)
        info = result.get("structuredContent")
        if isinstance(info, dict) and info:
            return info
        for item in result.get("content", []):
            try:
                parsed = json.loads(item.get("text", ""))
            except (ValueError, TypeError):
                continue
            if isinstance(parsed, dict):
                return parsed
        return info if isinstance(info, dict) else {}

    def screenshot_file(self, path: str) -> str:
        result = self.call("screenshot", {"format": "jpeg", "max_edge": 1080, "quality": 70})
        for item in result.get("content", []):
            if item.get("type") == "image" and item.get("data"):
                with open(path, "wb") as handle:
                    handle.write(base64.b64decode(item["data"]))
                return path
        raise RuntimeError("screenshot returned no image")

    def decision_pair(self, first: str, second: str, questions: dict, context: str) -> dict:
        """Judge two minimap crops with the on-device Decision model."""
        payload = {
            "questions": questions,
            "input": context,
            "include_image": False,
            "resolution": "low",
            "images": [
                {"data": b64_file(first), "mime_type": "image/jpeg"},
                {"data": b64_file(second), "mime_type": "image/jpeg"},
            ],
        }
        answers = self.structured("decision", payload)
        if isinstance(answers.get("answers"), dict):
            answers = answers["answers"]
        out: dict = {}
        for key, value in (answers or {}).items():
            if isinstance(value, dict):
                out[key] = value.get("choice", value.get("noul", value.get("score")))
                if "confidence" in value:
                    out[key + "_confidence"] = value["confidence"]
        return out

    def decision_fullscreen(self, questions: dict, context: str) -> dict:
        """Judge the live full screen. Used ONLY for stuck recovery."""
        answers = self.structured("decision", {
            "questions": questions,
            "input": context,
            "include_image": True,
            "resolution": "low",
        })
        if isinstance(answers.get("answers"), dict):
            answers = answers["answers"]
        out: dict = {}
        for key, value in (answers or {}).items():
            if isinstance(value, dict):
                out[key] = value.get("choice", value.get("noul", value.get("score")))
        return out


def b64_file(path: str) -> str:
    with open(path, "rb") as handle:
        return base64.b64encode(handle.read()).decode("ascii")


def mm_crop_filter(mm: tuple[float, float, float, float]) -> str:
    x, y, w, h = mm
    return f"crop=iw*{w}:ih*{h}:iw*{x}:ih*{y},scale=320:320"


def extract_minimaps(video: str, start: float, end: float, sample_sec: float,
                     outdir: str, mm: tuple[float, float, float, float]) -> list[str]:
    duration = max(0.1, end - start)
    pattern = os.path.join(outdir, "mm_%05d.jpg")
    command = [
        "ffmpeg", "-y", "-loglevel", "error",
        "-ss", str(start), "-t", str(duration), "-i", video,
        "-vf", f"fps={1.0 / sample_sec},{mm_crop_filter(mm)}", "-q:v", "3", pattern,
    ]
    subprocess.run(command, check=True)
    frames = sorted(
        os.path.join(outdir, name)
        for name in os.listdir(outdir)
        if name.startswith("mm_") and name.endswith(".jpg")
    )
    if not frames:
        raise RuntimeError("ffmpeg produced no reference minimap crops")
    return frames


def crop_minimap(full_path: str, out_path: str, mm: tuple[float, float, float, float]) -> str:
    subprocess.run(
        [
            "ffmpeg", "-y", "-loglevel", "error", "-i", full_path,
            "-vf", mm_crop_filter(mm), "-frames:v", "1", "-q:v", "3", out_path,
        ],
        check=True,
    )
    return out_path


def signature(image_path: str) -> bytes:
    result = subprocess.run(
        [
            "ffmpeg", "-loglevel", "error", "-i", image_path,
            "-vf", "scale=16:16,format=gray", "-f", "rawvideo", "-",
        ],
        check=True,
        stdout=subprocess.PIPE,
    )
    return result.stdout[:256]


def pixel_diff(first: bytes, second: bytes) -> float:
    if not first or not second:
        return 1.0
    return sum(abs(a - b) for a, b in zip(first, second)) / (255.0 * min(len(first), len(second)))


def pair_questions() -> dict:
    return {
        "same_area": {
            "type": "noul",
            "instructions": "Do both minimaps show the same general map area (same zone/landmarks, even if the player arrow is elsewhere)?",
        },
        "aligned": {
            "type": "noul",
            "instructions": "Is the blue player arrow in image 1 at the same minimap position AND facing the same direction as the blue player arrow in image 2?",
        },
        "heading_current": {
            "type": "choice",
            "instructions": "In image 1, which direction is the blue player arrow pointing?",
            "criteria": HEADING_CRITERIA,
        },
        "heading_target": {
            "type": "choice",
            "instructions": "In image 2, which direction is the blue player arrow pointing?",
            "criteria": HEADING_CRITERIA,
        },
        "move_dir": {
            "type": "choice",
            "instructions": "The minimap is centered on the player, so when the player walks one way the landmarks shift the opposite way (landmarks shifting down means the player moved up). In minimap compass directions, which way must the player in image 1 travel to reach the position shown in image 2?",
            "criteria": MOVE_CRITERIA,
        },
    }


def plan_route(mcp: Mcp, frames: list[str], route_path: str) -> list[dict]:
    """Read one travel segment per consecutive sampled minimap pair."""
    route: list[dict] = []
    for index in range(len(frames) - 1):
        info = mcp.decision_pair(
            frames[index], frames[index + 1], pair_questions(),
            "Image 1 and image 2 are minimap crops from a walkthrough video, "
            "sampled 2 seconds apart. Image 1 is earlier.",
        )
        # For a video pair, "current" = earlier frame, "target" = later frame;
        # move_dir is the travel direction from image 1 to image 2.
        segment = {
            "index": index,
            "from": os.path.basename(frames[index]),
            "to": os.path.basename(frames[index + 1]),
            "direction": str(info.get("move_dir") or "up"),
            "heading_start": str(info.get("heading_current") or "up"),
            "heading_end": str(info.get("heading_target") or "up"),
            "same_area": info.get("same_area"),
        }
        route.append(segment)
        print(f"  segment {index + 1}: {segment['from']} -> {segment['to']} "
              f"travel={segment['direction']} heading {segment['heading_start']}->{segment['heading_end']}", flush=True)
    with open(route_path, "w", encoding="utf-8") as handle:
        json.dump(route, handle, indent=2)
    return route


def load_route(route_path: str, frames: list[str]) -> list[dict] | None:
    if not os.path.exists(route_path):
        return None
    try:
        with open(route_path, encoding="utf-8") as handle:
            route = json.load(handle)
    except (ValueError, OSError):
        return None
    names = [os.path.basename(p) for p in frames]
    if len(route) != len(frames) - 1:
        return None
    for segment, src, dst in zip(route, names, names[1:]):
        if segment.get("from") != src or segment.get("to") != dst:
            return None
    return route


class Actor:
    def __init__(self, mcp: Mcp, width: int, height: int) -> None:
        self.mcp = mcp
        self.width = width
        self.height = height
        # Measured on-device: the joystick base (small ring with N/E/S/W
        # ticks) sits at fractions (0.217, 0.772) of the screen. Starting a
        # drag off-center biases the deflection direction (walking veers).
        self.joy_x = int(width * 0.217)
        self.joy_y = int(height * 0.772)
        self.radius = int(min(width, height) * 0.16)

    def screen_vector(self, screen_idx: int) -> tuple[float, float]:
        return HEADING_VECTORS[HEADINGS[screen_idx % 8]]

    def move_map_dir_calibrated(self, move_dir: str, offset_steps: int, hold_ms: int) -> int:
        """Pulse the joystick so the player arrow travels `move_dir` on the minimap.

        `offset_steps` is the calibrated mapping: screen-up (index 0) produces
        minimap direction HEADINGS[offset_steps]. Returns the screen direction
        index used, so checkpoints can re-derive the offset from the arrow
        heading observed after the pulse.
        """
        if move_dir not in HEADINGS:
            move_dir = "up"
        screen_idx = (HEADINGS.index(move_dir) - offset_steps) % 8
        vx, vy = self.screen_vector(screen_idx)
        self._joystick(vx, vy, hold_ms)
        return screen_idx

    def move_screen(self, vx: float, vy: float, hold_ms: int) -> None:
        self._joystick(vx, vy, hold_ms)

    def _joystick(self, vx: float, vy: float, hold_ms: int) -> None:
        length = max(0.01, (vx * vx + vy * vy) ** 0.5)
        ux, uy = vx / length, vy / length
        points = [
            {"x": self.joy_x, "y": self.joy_y, "delay_ms": 0},
            {
                "x": int(self.joy_x + ux * self.radius),
                "y": int(self.joy_y + uy * self.radius),
                "delay_ms": 60,
            },
        ]
        self.mcp.call("gesture", {"points": points, "hold_ms": hold_ms})

class Follower:
    def __init__(self, mcp: Mcp, actor: Actor, outdir: str, mm, args) -> None:
        self.mcp = mcp
        self.actor = actor
        self.outdir = outdir
        self.mm = mm
        self.args = args
        self.full_path = os.path.join(outdir, "current_full.jpg")
        self.current_mm = os.path.join(outdir, "current_mm.jpg")
        # Calibrated joystick->minimap offset (in 45-degree steps). The camera
        # is never rotated; this offset is the whole steering model.
        self.cal_offset: int | None = None
        self.last_screen_idx: int | None = None

    def capture(self) -> None:
        self.mcp.screenshot_file(self.full_path)
        crop_minimap(self.full_path, self.current_mm, self.mm)

    def diff_to(self, target_mm: str) -> float:
        return pixel_diff(signature(self.current_mm), signature(target_mm))

    def pair_info(self, target_mm: str) -> dict:
        return self.mcp.decision_pair(
            self.current_mm, target_mm, pair_questions(),
            "Image 1 is the current game minimap. Image 2 is the target "
            "walkthrough minimap. Judge only the minimaps.",
        )

    def calibrate(self, target_mm: str) -> bool:
        """Probe joystick-up once and measure its minimap direction.

        Returns True if an offset was measured. The probe pulse is short and
        immediately reversed, so the player ends roughly where they started.
        """
        self.capture()
        self.actor.move_screen(0, -1, 350)
        self.last_screen_idx = 0
        time.sleep(0.3)
        self.capture()
        info = self.pair_info(target_mm)
        heading = str(info.get("heading_current") or "")
        if heading in HEADINGS:
            self.cal_offset = HEADINGS.index(heading)
            print(f"  calibrate: screen-up -> minimap {heading} (offset {self.cal_offset})", flush=True)
        else:
            self.cal_offset = 0
            print("  calibrate: heading unreadable, assuming offset 0 (screen-up = minimap-up)", flush=True)
        self.actor.move_screen(0, 1, 350)
        self.last_screen_idx = 4
        time.sleep(0.3)
        return True

    def recalibrate_from(self, info: dict) -> None:
        """Re-derive the offset from the arrow heading after a known pulse."""
        heading = str(info.get("heading_current") or "")
        if heading in HEADINGS and self.last_screen_idx is not None:
            self.cal_offset = (HEADINGS.index(heading) - self.last_screen_idx) % 8

    def recover_stuck(self) -> None:
        """The ONLY full-screen look: one avoidance sidestep/back, then minimap."""
        answers = self.mcp.decision_fullscreen({
            "avoid": {
                "type": "choice",
                "instructions": "The character is stuck against an obstacle while walking. Choose one immediate maneuver to get free; sidestep if furniture/walls block the path. Do not rotate the camera.",
                "criteria": {
                    "left": "Move toward the left side of the screen",
                    "right": "Move toward the right side of the screen",
                    "back": "Move backward, away from the obstacle",
                },
            }
        }, "Android game camera view, character stuck on obstacle.")
        action = str(answers.get("avoid") or "right")
        print(f"  STUCK: full-screen avoidance -> {action}", flush=True)
        if action == "left":
            self.actor.move_screen(-1, 0, max(700, self.args.hold_ms))
            self.last_screen_idx = 6
        elif action == "right":
            self.actor.move_screen(1, 0, max(700, self.args.hold_ms))
            self.last_screen_idx = 2
        else:
            self.actor.move_screen(0, 1, max(700, self.args.hold_ms))
            self.last_screen_idx = 4
        time.sleep(0.3)

    def align_start(self, target_mm: str) -> bool:
        print("phase 1: align to video start minimap", flush=True)
        best = float("inf")
        stale = 0
        for attempt in range(1, self.args.align_attempts + 1):
            self.capture()
            diff = self.diff_to(target_mm)
            print(f"  align {attempt}: minimap diff={diff:.4f}", flush=True)
            if diff <= self.args.threshold:
                print("  aligned (pixel diff)", flush=True)
                return True
            if self.args.dry_run:
                print("  dry-run: would judge minimap pair", flush=True)
                return False
            if self.cal_offset is None:
                self.calibrate(target_mm)
            info = self.pair_info(target_mm)
            if info.get("same_area") in (0, 0.0, False):
                print("  NOT ALIGNED: different map area -- teleport to the same "
                      "anchor the video starts from, then re-run.", flush=True)
                return False
            if info.get("aligned") in (1, 1.0, True):
                print("  aligned (Decision)", flush=True)
                return True
            if diff <= 0.27:
                # At the start anchor area: pixel diff cannot separate the
                # landing spot from the first sampled frame (overlay floor),
                # and Decision flips direction around the anchor icon. Close
                # enough -- the first segment walk converges the route.
                print("  aligned (near start anchor)", flush=True)
                return True
            move_dir = str(info.get("move_dir") or "up")
            self.last_screen_idx = self.actor.move_map_dir_calibrated(
                move_dir, self.cal_offset or 0, min(self.args.hold_ms, 500))
            print(f"  move minimap-dir={move_dir} (calibrated, offset={self.cal_offset})", flush=True)
            if diff < best - 0.005:
                best = diff
                stale = 0
            else:
                stale += 1
                if stale >= max(3, self.args.stuck_after):
                    print("  align aborted: minimap not converging; teleport to the "
                          "video start anchor and re-run.", flush=True)
                    return False
            time.sleep(0.25)
        return False

    def walk_segment(self, segment: dict, target_mm: str) -> bool:
        """Walk ONE planned segment, then verify once at its end checkpoint.

        The camera is never rotated: the planned minimap direction is turned
        into joystick pulses through the calibrated offset. The segment
        lasted --sample-sec seconds in the video and game walking speed
        matches, so the same hold time covers the same ground. Decision is
        consulted only at checkpoints, never per pulse.
        """
        label = f"segment {segment['index'] + 1} ({segment['direction']})"
        self.capture()
        start_diff = self.diff_to(target_mm)
        print(f"  {label}: start diff={start_diff:.4f}", flush=True)
        if self.args.dry_run:
            print(f"  {label}: dry-run, would walk {segment['direction']}", flush=True)
            return False
        # Pixel diff alone is too loose to skip a segment (neighboring route
        # positions differ by less than the overlay noise floor): only skip
        # when Decision judges the current minimap already aligned with the
        # segment end.
        if self.cal_offset is None:
            self.calibrate(target_mm)
        start_info = self.pair_info(target_mm)
        if start_info.get("aligned") in (1, 1.0, True) or (
            isinstance(start_info.get("aligned"), (int, float))
            and start_info["aligned"] >= 0.75
        ):
            print(f"  {label}: already at end crop (Decision aligned)", flush=True)
            return True

        pulses = max(1, round(self.args.sample_sec * 1000 / self.args.hold_ms))
        recovered = False
        for attempt in range(2):
            for pulse in range(1, pulses + 1):
                self.last_screen_idx = self.actor.move_map_dir_calibrated(
                    segment["direction"], self.cal_offset or 0, self.args.hold_ms)
                print(f"  {label} pulse {pulse}/{pulses}: walk {segment['direction']} (offset={self.cal_offset})", flush=True)
                time.sleep(0.2)
            self.capture()
            diff = self.diff_to(target_mm)
            info = self.pair_info(target_mm)
            self.recalibrate_from(info)
            print(f"  {label} checkpoint: diff={diff:.4f} heading={info.get('heading_current')} aligned={info.get('aligned')} offset={self.cal_offset}", flush=True)
            aligned_score = info.get("aligned")
            if aligned_score in (1, 1.0, True) or (
                isinstance(aligned_score, (int, float)) and aligned_score >= 0.75
            ) or (diff <= self.args.threshold and diff < start_diff - 0.01):
                return True
            if diff < start_diff - 0.01:
                # Real progress but not arrived: one more pass at the segment
                # (same planned direction, recalibrated offset) is allowed.
                start_diff = diff
                continue
            if not recovered:
                # Minimap stopped improving: the one full-screen look.
                self.recover_stuck()
                recovered = True
                self.capture()
                self.recalibrate_from(self.pair_info(target_mm))
                continue
            print(f"  {label}: aborted -- no progress toward end crop (loop detected)", flush=True)
            return False
        print(f"  {label}: aborted -- segment not converged after 2 passes", flush=True)
        return False

    def follow(self, frames: list[str], route: list[dict]) -> bool:
        print(f"phase 2: walk {len(route)} minimap segments", flush=True)
        for segment, target_mm in zip(route, frames[1:]):
            if not self.walk_segment(segment, target_mm):
                print(f"result: aborted_at_segment_{segment['index'] + 1}", flush=True)
                return False
        return True


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Follow a YouTube walkthrough by sampled minimap segments (2s apart), via DroidIME MCP. Full screen is only consulted when stuck."
    )
    parser.add_argument("--video", required=True)
    parser.add_argument("--start", type=float, default=0.0, help="video timestamp where walking starts (after teleport)")
    parser.add_argument("--end", type=float, default=10.0)
    parser.add_argument("--sample-sec", type=float, default=2.0, help="seconds between sampled minimap crops")
    parser.add_argument("--url", default=os.environ.get("DROIDIME_MCP_URL", ""))
    parser.add_argument("--token", default=os.environ.get("DROIDIME_MCP_TOKEN", ""), help="MCP bearer token (DroidIME Settings → Copy MCP token)")
    parser.add_argument("--threshold", type=float, default=0.20, help="minimap pixel diff considered matched (video overlays/resolution keep the floor well above 0)")
    parser.add_argument("--align-attempts", type=int, default=8)
    parser.add_argument("--max-pulses", type=int, default=6, help="joystick pulses per segment before giving up")
    parser.add_argument("--stuck-after", type=int, default=2, help="non-improving pulses before one full-screen recovery")
    parser.add_argument("--hold-ms", type=int, default=800)
    parser.add_argument("--max-segments", type=int, default=0, help="limit walked segments (0 = all); useful for tests")
    parser.add_argument("--mm-x", type=float, default=0.05)
    parser.add_argument("--mm-y", type=float, default=0.05)
    parser.add_argument("--mm-w", type=float, default=0.15)
    parser.add_argument("--mm-h", type=float, default=0.27)
    parser.add_argument("--extract-only", action="store_true")
    parser.add_argument("--plan-only", action="store_true", help="extract samples and plan/print the route, then stop")
    parser.add_argument("--align-only", action="store_true")
    parser.add_argument("--no-align", action="store_true", help="skip start alignment (already teleported to the video start)")
    parser.add_argument("--no-plan", action="store_true", help="reuse cached route.json without re-planning (fails if missing/stale)")
    parser.add_argument("--dry-run", action="store_true", help="capture and measure diffs but never move or ask Decision")
    parser.add_argument("--outdir", default="/tmp/opencode/follow_minimap")
    args = parser.parse_args()

    mm = (args.mm_x, args.mm_y, args.mm_w, args.mm_h)
    os.makedirs(args.outdir, exist_ok=True)
    for stale in os.listdir(args.outdir):
        if stale.startswith("mm_"):
            os.remove(os.path.join(args.outdir, stale))
    frames = extract_minimaps(args.video, args.start, args.end, args.sample_sec, args.outdir, mm)
    print(f"extracted {len(frames)} video minimap crops (every {args.sample_sec:g}s) -> {args.outdir}", flush=True)
    if args.extract_only:
        return 0
    if not args.url:
        print("error: --url (or $DROIDIME_MCP_URL) is required", file=sys.stderr)
        return 2

    mcp = Mcp(args.url, args.token)
    mcp.initialize()
    route_path = os.path.join(args.outdir, "route.json")
    route = None
    if not args.dry_run and not args.no_plan:
        print("planning route from sampled minimap pairs...", flush=True)
        route = plan_route(mcp, frames, route_path)
    elif args.no_plan or args.dry_run:
        route = load_route(route_path, frames)
        if route is None and not args.dry_run:
            print("error: no cached route.json for these samples (drop --no-plan to plan it)", file=sys.stderr)
            return 2
    if args.plan_only:
        print("result: route planned (see above)", flush=True)
        return 0

    size = mcp.structured("screen_size")
    width = int(size.get("width") or 2400)
    height = int(size.get("height") or 1080)
    follower = Follower(mcp, Actor(mcp, width, height), args.outdir, mm, args)

    if not args.no_align:
        if not follower.align_start(frames[0]):
            print("result: start_not_aligned", flush=True)
            return 1
    if args.align_only:
        print("result: aligned", flush=True)
        return 0

    if args.dry_run:
        for segment, target_mm in zip(route or [], frames[1:]):
            follower.capture()
            print(f"  segment {segment['index'] + 1} dry-run walk {segment['direction']}: diff={follower.diff_to(target_mm):.4f}", flush=True)
            return 1

    walk_route = route if args.max_segments <= 0 else route[: args.max_segments]
    ok = follower.follow(frames, walk_route)
    print(f"result: {'finished' if ok else 'aborted'}", flush=True)
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
