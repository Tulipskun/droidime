# General Android control skill

## Loop
1. Observe first: call `observe` (one call) or `device_state` + `screenshot` / `inspect_ui`.
2. Plan one small step with a clear expected result.
3. Act with `tap`, `find_and_tap`, `gesture`, `swipe`, `input_text`, `key_event`, or `click_sequence`.
4. Verify by observing again. Never claim success from an action response alone.

## Observation choices
- Apps with accessible nodes: prefer `inspect_ui` or `observe(include_ui=true)` for exact text, resource IDs, bounds and clickability. Use `find_and_tap` for semantic targets.
- Canvas games or screens with no accessible nodes: use `observe(include_image=true)` / `screenshot` and `decision`. Do not rely on `inspect_ui` there.
- `observe` defaults to fast JPEG (max edge 1080, quality 70). Raise `max_edge` or use `format="png"` only when fine visual detail is necessary.

## Acting safely
- Coordinates are pixels from the top-left; call `device_state` or `screen_size` before coordinate work and check rotation after orientation changes.
- Use `launch_app` to open an app instead of navigating the launcher.
- For long holds (joystick, slider, drag): `gesture(points=[start, end], hold_ms=1000)` holds the final point.
- For deterministic multi-step paths use `click_sequence`; for one action plus verification use `act_and_observe`.
- Ask the user before destructive, financial, account, or irreversible actions unless they explicitly requested them.
- If a wait is needed, prefer `wait_for_ui` (text-based) rather than guessing; for canvas screens verify with another `observe`.

## Decision model
`decision` calls Gemini Decision 2 with closed-ended questions (`noul`, `choice`, `score`) over the current screen. It returns calibrated probabilities, not text. Use it to choose between a small fixed set of actions or verify state, then map the answer to MCP actions.
