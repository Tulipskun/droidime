# Game agent

`game_agent.py` plays an Android game through DroidIME's MCP endpoint. Gemini
Decision 2 reads the current frame and returns probabilities for a fixed set of
questions; plain code turns the winning answer into joystick and button input.

## Usage

```bash
export GEMINI_API_KEY="..."
export DROIDIME_MCP_URL="https://mcp.aixodia.dpdns.org/<device-name>"
python3 agent/game_agent.py --max-steps 300
```

Start with `--dry-run` to watch the decisions without sending input, and
`--no-image` to send text only while debugging.

The joystick coordinates match `AIG`'s floating joystick:
`x=width*0.115`, `y=height*0.76`, drag radius `min(width,height)*0.12`.
Jump and dash use the same button centers as `TouchOverlay.kt`. Pass different
coordinates by editing `direction_points()` and `action_buttons()` when the game
layout changes.
