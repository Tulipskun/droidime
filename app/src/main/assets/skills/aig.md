# AIG — Assume It's a Game

## Goal
Collect the 30 golden star shards (yellow diamond shapes) scattered around the island. Score is shown at the top-left (`★ N / 30`).

## Screen layout (landscape 2400x1080)
- Floating joystick: bottom-left zone. Rest center ~ (11.5% width, 76% height); drag radius ~12% of min(width, height).
- Jump button: ~ (91.2% width, 78.5% height).
- Dash button: ~ (80.8% width, 87.5% height).
- Camera: drag on the right half of the screen (away from buttons).

## Controls
- Joystick direction: forward = up-screen, back = down-screen, left/right = screen left/right.
- Hold the joystick for ~1 second per decision instead of short taps; `gesture(points=[center, edge], hold_ms=1000)`.
- Jump to cross gaps/climb; dash for fast travel in open ground (cooldown ~0.9 s).
- If no golden shard is visible, rotate the camera with a right-half swipe to search; do not stay still.

## Loop
1. `observe` or `decision` with the current frame.
2. Ask `star_visible` (noul), `direction` (choice), `turn` (choice), `jump` (noul), `dash` (noul).
3. If visible: hold joystick toward the shard, tap jump/dash only above threshold.
4. If not visible: rotate the camera left/right and re-check.
5. Verify score occasionally from the top-left HUD.
- Built-in alternative: `autoplay(action="start", max_steps=300)` runs the same loop inside DroidIME without per-step MCP round trips; `autoplay(action="status"|"stop")`.

## Safety
This is a single-player game: no purchases or account changes are needed.
