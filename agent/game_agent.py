#!/usr/bin/env python3
"""Play an Android game through DroidIME's MCP server with Gemini Decision 2.

The decision model never writes text. It returns calibrated probabilities for a
small, fixed set of questions, and this script turns the winning answer into MCP
input tools (gesture for the joystick, tap for jump/dash).

Environment:
    GEMINI_API_KEY       Gemini API key (required unless --api-key is given)
    DROIDIME_MCP_URL     full device endpoint, e.g.
                         https://mcp.aixodia.dpdns.org/pixel

Example:
    python3 game_agent.py --url "$DROIDIME_MCP_URL" --max-steps 300
    python3 game_agent.py --url "$DROIDIME_MCP_URL" --dry-run
"""

from __future__ import annotations

import argparse
import base64
import json
import os
import sys
import time
import urllib.error
import urllib.request

DECISION_URL = "https://generativelanguage.googleapis.com/v1beta/decisions"
DECISION_MODEL = "gemini-decision-2"
PROTOCOL_VERSION = "2025-11-25"

DIRECTIONS = {
    "forward": "Move toward the top of the screen: walking, running, or climbing toward the goal.",
    "back": "Move toward the bottom of the screen: retreat, back away, or return from where the agent came.",
    "left": "Move toward the left edge of the screen.",
    "right": "Move toward the right edge of the screen.",
    "stay": "No movement is better right now: wait, line up a jump, or interact without walking.",
}


class McpError(RuntimeError):
    pass


class McpClient:
    def __init__(self, url: str, timeout: float = 30.0) -> None:
        self.url = url
        self.timeout = timeout
        self._next_id = 0

    def _post(self, payload: dict) -> dict:
        body = json.dumps(payload).encode("utf-8")
        request = urllib.request.Request(
            self.url,
            data=body,
            headers={
                "Content-Type": "application/json",
                "MCP-Protocol-Version": PROTOCOL_VERSION,
                "Accept": "application/json",
            },
            method="POST",
        )
        try:
            with urllib.request.urlopen(request, timeout=self.timeout) as response:
                raw = response.read().decode("utf-8")
        except urllib.error.HTTPError as error:
            detail = error.read().decode("utf-8", "replace")
            raise McpError(f"MCP HTTP {error.code}: {detail[:500]}") from error
        except urllib.error.URLError as error:
            raise McpError(f"MCP connection failed: {error.reason}") from error

        try:
            decoded = json.loads(raw)
        except json.JSONDecodeError as error:
            raise McpError(f"MCP returned non-JSON: {raw[:300]}") from error
        if "error" in decoded:
            raise McpError(f"MCP error: {decoded['error']}")
        return decoded

    def initialize(self) -> None:
        self._next_id += 1
        self._post({
            "jsonrpc": "2.0",
            "id": self._next_id,
            "method": "initialize",
            "params": {
                "protocolVersion": PROTOCOL_VERSION,
                "capabilities": {},
                "clientInfo": {"name": "droidime-game-agent", "version": "1.0"},
            },
        })

    def call(self, name: str, arguments: dict | None = None) -> dict:
        self._next_id += 1
        decoded = self._post({
            "jsonrpc": "2.0",
            "id": self._next_id,
            "method": "tools/call",
            "params": {"name": name, "arguments": arguments or {}},
        })
        result = decoded.get("result") or {}
        if result.get("isError"):
            raise McpError(f"MCP tool {name} failed: {result.get('content')}")
        return result

    def screenshot(self) -> bytes:
        result = self.call("screenshot")
        for item in result.get("content", []):
            if item.get("type") == "image" and item.get("data"):
                return base64.b64decode(item["data"])
        raise McpError("screenshot returned no image")

    def screen_size(self) -> tuple[int, int]:
        result = self.call("screen_size")
        structured = result.get("structuredContent") or {}
        if "width" in structured and "height" in structured:
            return int(structured["width"]), int(structured["height"])
        for item in result.get("content", []):
            text = item.get("text", "")
            parts = text.replace("=", " ").split()
            if len(parts) >= 4 and parts[0] == "width" and parts[2] == "height":
                return int(parts[1]), int(parts[3])
        raise McpError("screen_size returned no size")

    def gesture(self, points: list[dict]) -> None:
        self.call("gesture", {"points": points})

    def tap(self, x: int, y: int) -> None:
        self.call("tap", {"x": x, "y": y})


class DecisionClient:
    def __init__(self, api_key: str, model: str = DECISION_MODEL, timeout: float = 30.0) -> None:
        self.api_key = api_key
        self.model = model
        self.timeout = timeout

    def decide(self, state: str, image_png: bytes | None, step: int) -> dict:
        input_blocks: list[dict] = [{"type": "text", "text": state}]
        if image_png:
            input_blocks.append({
                "type": "image",
                "data": base64.b64encode(image_png).decode("ascii"),
                "mime_type": "image/png",
                "resolution": "low",
            })

        payload = {
            "model": self.model,
            "input": input_blocks,
            "questions": {
                "direction": {
                    "type": "choice",
                    "instructions": (
                        "This is one frame of a third-person Android game. The agent wants to "
                        "collect the golden star shards and make progress. Which direction should "
                        "the joystick be pushed for the next short step? Pick the option that best "
                        "moves the agent toward the nearest reachable goal while avoiding hazards."
                    ),
                    "criteria": DIRECTIONS,
                },
                "jump": {
                    "type": "noul",
                    "instructions": (
                        "Should the jump button be pressed in this step? Answer yes only when a "
                        "jump would help cross a gap, climb an obstacle, or reach something above."
                    ),
                },
                "dash": {
                    "type": "noul",
                    "instructions": (
                        "Should the dash button be pressed in this step? Answer yes only when a "
                        "burst of speed is safe and useful, not when it would run into a hazard."
                    ),
                },
                "stuck": {
                    "type": "noul",
                    "instructions": (
                        "Does the agent look stuck against an obstacle or facing away from the "
                        "goal, so that changing direction is more useful than repeating the last move?"
                    ),
                },
            },
        }

        body = json.dumps(payload).encode("utf-8")
        request = urllib.request.Request(
            DECISION_URL,
            data=body,
            headers={
                "Content-Type": "application/json",
                "x-goog-api-key": self.api_key,
            },
            method="POST",
        )
        try:
            with urllib.request.urlopen(request, timeout=self.timeout) as response:
                decoded = json.loads(response.read().decode("utf-8"))
        except urllib.error.HTTPError as error:
            detail = error.read().decode("utf-8", "replace")
            raise RuntimeError(f"Decision HTTP {error.code}: {detail[:500]}") from error
        except urllib.error.URLError as error:
            raise RuntimeError(f"Decision connection failed: {error.reason}") from error

        answers = decoded.get("answers") or {}
        if not answers:
            raise RuntimeError(f"Decision returned no answers: {decoded}")

        direction = answers["direction"]
        jump = answers["jump"]
        dash = answers["dash"]
        stuck = answers.get("stuck", {})
        return {
            "step": step,
            "direction": direction.get("choice", "stay"),
            "direction_confidence": float(direction.get("confidence", 0.0)),
            "jump": float(jump.get("noul", 0.0)),
            "dash": float(dash.get("noul", 0.0)),
            "stuck": float(stuck.get("noul", 0.0)),
            "usage": decoded.get("usage", {}).get("total_tokens", 0),
        }


def direction_points(width: int, height: int, direction: str) -> list[dict]:
    """Build a held joystick gesture in the game's floating-joystick zone."""
    if direction not in DIRECTIONS or direction == "stay":
        return []

    center_x = int(width * 0.115)
    center_y = int(height * 0.76)
    radius = int(min(width, height) * 0.12)
    vectors = {
        "forward": (0, -1),
        "back": (0, 1),
        "left": (-1, 0),
        "right": (1, 0),
    }
    dx, dy = vectors[direction]
    edge_x = max(0, min(width - 1, center_x + dx * radius))
    edge_y = max(0, min(height - 1, center_y + dy * radius))

    return [
        {"x": center_x, "y": center_y, "delay_ms": 0},
        {"x": edge_x, "y": edge_y, "delay_ms": 40},
        {"x": edge_x, "y": edge_y, "delay_ms": 80},
        {"x": edge_x, "y": edge_y, "delay_ms": 80},
    ]


def action_buttons(width: int, height: int) -> tuple[tuple[int, int], tuple[int, int]]:
    jump = (int(width * 0.912), int(height * 0.785))
    dash = (int(width * 0.808), int(height * 0.875))
    return jump, dash


def describe(decision: dict) -> str:
    return (
        f"step={decision['step']} direction={decision['direction']} "
        f"({decision['direction_confidence']:.2f}) "
        f"jump={decision['jump']:.2f} dash={decision['dash']:.2f} "
        f"stuck={decision['stuck']:.2f} tokens={decision['usage']}"
    )


def main() -> int:
    parser = argparse.ArgumentParser(description="Drive an Android game over DroidIME MCP with Gemini Decision 2.")
    parser.add_argument("--url", default=os.environ.get("DROIDIME_MCP_URL", ""), help="full MCP device endpoint")
    parser.add_argument("--api-key", default=os.environ.get("GEMINI_API_KEY", ""), help="Gemini API key")
    parser.add_argument("--model", default=DECISION_MODEL, help="decision model id")
    parser.add_argument("--max-steps", type=int, default=300)
    parser.add_argument("--loop-delay", type=float, default=0.25, help="seconds between decisions")
    parser.add_argument("--min-confidence", type=float, default=0.55, help="minimum direction confidence")
    parser.add_argument("--jump-threshold", type=float, default=0.60)
    parser.add_argument("--dash-threshold", type=float, default=0.65)
    parser.add_argument("--dry-run", action="store_true", help="decide and log, but never touch the phone")
    parser.add_argument("--no-image", action="store_true", help="send only the text state, for debugging")
    args = parser.parse_args()

    if not args.url:
        print("error: --url or DROIDIME_MCP_URL is required", file=sys.stderr)
        return 2
    if not args.api_key:
        print("error: --api-key or GEMINI_API_KEY is required", file=sys.stderr)
        return 2

    mcp = McpClient(args.url)
    decision = DecisionClient(args.api_key, args.model)

    mcp.initialize()
    width, height = mcp.screen_size()
    jump_button, dash_button = action_buttons(width, height)
    print(f"MCP ready: {width}x{height}, jump={jump_button}, dash={dash_button}", flush=True)

    for step in range(1, args.max_steps + 1):
        try:
            image = None if args.no_image else mcp.screenshot()
            state = (
                f"Game: Assume It's a Game on Android. Goal: collect golden star shards. "
                f"Screen: {width}x{height} pixels. Step {step}. The screen image is the current frame."
            )
            result = decision.decide(state, image, step)
        except (McpError, RuntimeError) as error:
            print(f"error: {error}", file=sys.stderr, flush=True)
            return 1

        print(describe(result), flush=True)
        if args.dry_run:
            time.sleep(args.loop_delay)
            continue

        if result["direction"] != "stay" and result["direction_confidence"] >= args.min_confidence:
            mcp.gesture(direction_points(width, height, result["direction"]))
        if result["jump"] >= args.jump_threshold:
            mcp.tap(*jump_button)
        if result["dash"] >= args.dash_threshold:
            mcp.tap(*dash_button)

        time.sleep(args.loop_delay)

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
