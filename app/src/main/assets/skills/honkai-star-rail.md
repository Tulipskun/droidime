# Honkai: Star Rail (Android) — operating skill

## Status
Installed from Google Play (`COGNOSPHERE PTE. LTD.`). The first launch may take a long time for asset downloads and login. Do not force-close while it is updating unless the user asks.

## Safety boundaries
- Never spend premium currency, buy packs, change account/email/password, accept new legal agreements, or make purchases without explicit user confirmation.
- Prefer default options; if a dialog asks for an important account/security choice, stop and ask the user.
- Do not disable security features or change system settings.

## General loop (complex RPG UI)
1. Call `device_state` / `observe` to see what is on screen. Honkai is mostly Unity/canvas-like: expect little accessibility text, so use screenshots + `decision`.
2. Use `decision` for closed-ended checks such as "is a loading/download bar visible?", "is a login/notice dialog present?", "is the game at the main menu?", "is a battle action prompt visible?".
3. Tap only after confirming coordinates from the current frame; re-observe after every screen change.
4. For long loads or downloads: wait, re-observe periodically, and report progress to the user. Do not loop blindly when a screen looks stuck; ask the user if an unexpected login/captcha/verification appears.
5. Use `launch_app(app="Honkai: Star Rail")` to bring the game to foreground.
6. For multi-step UI paths consider `click_sequence` only when coordinates are already verified; otherwise one tap + observe.

## Known first-run flow (update as screens are observed)
- App launch -> HoYoverse/Cognosphere splash -> possible resource download/update screen (wait, check percentage) -> login/account or notice dialogs -> main menu / lobby.
- Once the main HUD is visible, identify the user's requested task (menu navigation, daily claims, battle, etc.) and confirm with the user before spending stamina/currency or making irreversible choices.

## Speed and token tips
- Use `screenshot` / `observe` default fast JPEG (1080px) for visual checks; use `decision` with `resolution="low"` when the question only needs layout/state recognition.
- Avoid requesting PNG or max resolution unless small text must be read.
- Keep questions narrow and checkable; combine independent checks in one `decision` call.
