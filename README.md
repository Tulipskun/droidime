# DroidIME

Native Android keyboard with Thai (Kedmanee) and English layouts.

## Features

- Thai and English layouts, switched with the 🌐 key. Long-press 🌐 to pick another keyboard.
- Shift with caps lock (double-tap), plus automatic capitalization in English when the field asks for it.
- Top strip like Gboard's: tool icons (keyboard picker, undo, switch language, clipboard, settings, select all) that turn into three word suggestions while you type, in Thai and English. A correctly typed word stays first, but a likely correction or completion outranks a typo while the literal text remains available ("teh" offers "the"). Thai and English learn next words from what you commit. Tapping a suggestion completes the word.
- Glide typing in Thai and English: slide a finger across the letters and lift to type the word (English adds a space); the strip then offers the runner-up words. Thai words also match without their vowel and tone marks. Pressing delete right after a glide takes the whole word back, not just its last character.
- Clipboard panel like Gboard's: tap the clipboard icon to see what you have copied, newest first with pinned clips on top. Tap a clip to paste it, long-press for Pin/Unpin and Delete, and use Edit to select and delete several. Long-press the cursor tool to copy the selection without leaving the keyboard.
- Two pages of numbers and symbols.
- Field-aware layouts: number and phone fields open on digits; email, URL and password fields use English, with `@` or `/` next to the space bar.
- Enter key shows the field's action (Go, Search, Send, Next, Done).
- Delete replaces a selection, removes one visible character at a time (Thai vowel and tone marks stay with their consonant and emoji sequences stay together), repeats when held, and swiping left from Delete removes the word before the caret.
- Corner hints on keys; long-press types them (English: symbols, Thai: the shift-layer character).
- Settings: enabled languages, keyboard height, one-handed mode (off/left/right, also cycled by the Resize button in the long-press tools panel), light/dark/system theme, vibration (with strength), key sound, auto-capitalization, double-space period, key hints, a number row per language, and the clipboard panel.
- After accepting a correction, the toolbar briefly offers Undo correction to restore the word as it was typed; typing anything else dismisses it.
- In-app update check against the latest GitHub release, and a local crash log viewer.

## Remote control (MCP)

DroidIME includes the Android control MCP server and provisions its own Cloudflare Named Tunnel. It does not depend on AIxodia Engine.

1. Start Shizuku and authorize DroidIME.
2. Set a unique device name in **Remote control · MCP**.
3. Create a Cloudflare API Token with Account permissions **Cloudflare Tunnel Edit/Write**, **Workers KV Storage Edit/Write**, and **Access: Apps and Policies Edit/Write**, plus Zone permission **DNS Edit/Write** for aixodia.dpdns.org.
4. Save the token as CF_TOKEN in DroidIME, then tap **Provision Named Tunnel** or **Start Named Tunnel**.
5. DroidIME creates or reuses the device's Named Tunnel, configures ingress to the configured local MCP port (default 47837), creates/updates its DNS CNAME, applies the gateway service-token-only Access policy, and registers the device hostname in the gateway KV namespace.
6. The public endpoint is https://mcp.aixodia.dpdns.org/<device-name>. MCP tools include tap, long press, swipe, gesture (with hold_ms), multi-touch, key events, text input, screenshots (fast 1080px JPEG by default, with format/max_edge/quality options), observe (combined state/UI/image), device_state, launch_app, UI hierarchy inspection, find_and_tap, locate (vision grid search with Gemini Decision 2, optional region crop), navigate (closed-loop minimap marker walking with stuck detection and Decision-guided avoidance/camera scan), decision (asks Gemini Decision 2 closed-ended questions about the current screen), autoplay (built-in Decision game loop), and skills (list_skills/get_skill plus MCP resources droidime://skills/<name> for playbooks such as honkai-star-rail and aig). Local MCP port defaults to 47837 and is configurable in Settings → MCP.

CF_TOKEN and the generated Tunnel Token are encrypted separately using Android Keystore. The API token is sent only to Cloudflare's API and is not embedded in the APK or sent to AIxodia Engine. Re-running provisioning reuses the existing tunnel for the same device name; changing the device name creates a separate tunnel and leaves the previous tunnel untouched.

The cloudflared binaries for arm64-v8a, armeabi-v7a and x86_64 are built in CI and published as `cloudflared-binaries.zip` next to the APK, with `cloudflared-version.txt` recording the cloudflared build. The app downloads the binary for the device on first tunnel start, verifies its SHA-256 against the manifest, and reuses the cached copy across app updates unless that build changes. Android 7.0 (API 24) or later is required.

**Security:** Use a dedicated Cloudflare API Token with only the permissions above. Gateway requests are protected by Cloudflare Access and the Worker injects its service-token credentials when proxying to the device origin.

On top of the gateway, the endpoint itself requires `Authorization: Bearer <token>` on every request except CORS preflights. The token is 32 random bytes generated per install, kept in the app's `droid_mcp` preferences, never in the APK, and rotateable from **Remote control · MCP → Rotate MCP token** (which restarts the MCP server). Copy it with **Copy MCP token** and send it from every client:

```json
"droidime": {
  "type": "remote",
  "url": "http://<host>:<port>/<device-name>",
  "headers": { "Authorization": "Bearer <token>" }
}
```

Clients that do not send it get `401 Unauthorized`.

The Worker that answers `mcp.aixodia.dpdns.org` is not built here: it lives in [Tulipskun/aixodia-workers](https://github.com/Tulipskun/aixodia-workers) (`mcp-gateway/`), which owns the `DEVICE_TUNNELS` namespace the provisioning above writes to.

## Install

1. Install the APK.
2. Open DroidIME and tap **Enable DroidIME**.
3. Enable DroidIME in the system list.
4. Tap **Select DroidIME** and choose it as the current keyboard.

## Build

```bash
gradle assembleDebug
```

APK: `app/build/outputs/apk/debug/app-debug.apk`

## Release

Pushes to `main` build a signed APK plus `cloudflared-binaries.zip` and replace the single `latest` GitHub release. In-app updates download the APK and install it through Shizuku (`pm install -r -S`) instead of the system package installer. The signing key and the `signing.properties` that describes it — alias, store password, key password — are checked out together from the private `droidime-key` repository over the read-only `DROIDIME_KEY_SSH_KEY` deploy key. There are no signing secrets on this repository. Pull requests only build a debug APK.

## Credits

- Thai suggestions use a 54,236-entry merged word list: Thai National Corpus frequencies, the 19,069-entry Royal Institute word list, 14,381 curated supplementary entries (including slang, loanwords, domain terms and names), and Thai profanity and abbreviation vocabularies. Sources and licenses are documented in `THIRD_PARTY_NOTICES.md`.
- English suggestions combine wordfreq frequencies (CC BY-SA 4.0), the SCOWL-derived en_US Hunspell word list (SCOWL permissive word-list terms; see `THIRD_PARTY_NOTICES.md`), an MIT profanity list, and an MIT modern slang list.
