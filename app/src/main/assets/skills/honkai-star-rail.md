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

## HUD top-right menu bar (2400x1080 measured)
Count FROM THE RIGHT (user's convention). Verified on-device 2026-12-18:
- 1st from right: Character (head icon)
- 2nd: Party (people icon)
- 3rd: Backpack (bag icon)
- **4th: Interastral Peace Guide / Survival Index icon (with `+` badge and often a red `!`) — used often. Tap at approx (1887, 85) px = fractions (0.786, 0.079). Opens Build Target / Ornament Extraction / Calyx / Stagnant Shadow.**
- 5th: Warp (X-shaped icon) — spending-related, do not tap Warp buttons without explicit confirmation.
- 6th: emblem/shield icon
- 7th: hand/quest icon (often red `!`)
- 8th (leftmost of the row): store/bag-with-clock icon
To re-verify: crop the top-right HUD strip (x 55%-100%, y 0%-22%) and count icons right-to-left before tapping.
- Verified flow (2026-12-18): tap the 4th-from-right icon -> Survival Index opens on the Character Build tab (2nd tab, highlighted).
- Survival Index top tab bar, count FROM THE LEFT: 1 emblem, 2 swirl (Character Build), **3 planet/ring = Cosmic Strife**, 4 fan/shell, 5 circled with "New" badge.
- Verified tap for tab 3 (Cosmic Strife): **(825, 168) px** on 2400x1080 (locate bounds [750,135,900,202]). Manual fraction estimates from screenshots missed by ~50px vertically twice — prefer `locate` bounds for thin tab bars.
- Cosmic Strife tab shows Currency Wars (left column) with Accumulated Points; its **Go button at (1756, 944) px** opens the "Currency Wars: Voyage Into the Canvas Season Update Details" popup (Details button + X close) — it does not start matchmaking directly.

## Currency Wars: Voyage Into the Canvas (researched from wiki 2026-12-18, not yet verified in-run)
- Auto-chess mode: 3 Planes; per node: Preparation Phase (buy/sell/deploy from Store with Gold Coins, buy EXP to raise slot/cost cap, refresh store) -> auto Battle. Team HP 80; lose nodes to lose HP; boss at Plane end. On-Field slots limited (0/3 at start, grows with EXP Level); Off-Field units still grant partial support.
- Two Bond families drive team building:
  - Faction Bonds (thresholds e.g. Intertwined Dreamscapes 2/4 = Black Swan/Evernight/Sparkle/The Dahlia/Acheron "Dance of Two" joint attacks; Galactic Voyager = per-member stat boosts, Fugue +20% Off-Field Strength; Trailblaze Silver Rail = earn Trailblaze Power after combat, spend in Trailblaze Store; Astropolis Merchant Guild = scales with 3-star units; Xianzhou Fleet, Beast Garden, Phantasmoon Games, High-Cloud Quintet, Stellaron Hunters, Grand Restaurant, Little Giant, Girls Band).
  - School Bonds (DoT 5/7 summons Crimson Thorns; Break 4/6 Multi-Toughness Bar; AoE ATK 4/6 Soul damage transfer + boss damage taken; Follow-Up ATK 5/7; Combo 4/6; Elation 5/6 summons Aha with equipment; Counter, Summon, Energy, Heal, Defender).
- Plot Armor: special buffs for 15 specific characters (+ own bonds: Joint Follow-Up ATK, Four-Dimensional Frenzy, Star Hunt Oath, Deliverer, Apprenticeship) — pick one carry and build around it.
- Investment Strategy (chosen at nodes) and Investment Environment (chosen at run start; "Scent of Gunpowder" = start with 2 Basic Weapon Boxes) shape the run economy; Weapon Boxes upgrade equipment.
- Voyage Companion (Escapade): random companion effect revealed at match start (e.g. Ashwolf); check it before locking the plan.
- Starting hand observed 2026-12-18: Welt (Trailblaze Silver Rail + AoE ATK School), Fugue (Galactic Voyager + Break), Black Swan (Intertwined Dreamscapes + DoT, Off-Field). Team rule: commit to ONE School (DoT or Break) to threshold + ONE Faction with a low threshold (Dreamscapes at 2); don't spread. 1-cost Trial cards are placeholders — sell/replace when the core trait pieces appear in the Store.
- Points rewards reset every 2 weeks (Mon 04:00 server time); winning one Standard Gambit clears the reward track.

### Community meta findings (2026-12-18: Game8 Best Teams, Timesaver guide, TwinB/Yuniquely videos)
- **Top comps per Game8 (4.7)**: (1) Elation / Aha — Silver Wolf Lv.999 + Waveflair + Aeon Aha + Sparkle, off-field Yao Guang/Sparxie/Evanescia/Lightning Trailblazer/Mortenax Blade/Pearl; core investment strategies Aha is Amused, Phantasmoon Assemble, Triple Threes; most damage from Aha's Instant + Silver Wolf Top Player. (2) Combo Aglaea — Aglaea + Anaxa + Sunday + Hyacine, off-field Jingliu/Huohuo/Hanya/Cerydra/Summeretto; stack Anti-Grav Boots/Anti-Spiral Step on Aglaea. (3) Trailblaze Silver Rail — Himeko Nova + IL + Summeretto + Sunday, off-field Welt/Huohuo/March 7th Imaginary/Permansor Terrae/Lightning TB; get Perpetual Engine, Starfaring Boots. (4) AoE ATK Acheron — Acheron + The Herta + Mortenax Blade + Sparkle, off-field Welt/Black Swan/Jade/Lingsha/Cipher/The Dahlia; take Intertwined Dreamscapes for Acheron ult; strategies Hit Where It Hurts, Procurement Specialist, Lucky One.
- **Community caution**: Game8 comments say DoT is weak in Season 2 ("Dot is terrible now") — do NOT default to DoT off a Black Swan starter; treat Break/AoE/Break-style comps or pivot per shop.
- **Economy / high-roll (TwinB, Yuniquely)**: Currency Wars is an econ game — the win condition is usually a 3-star 5-cost (e.g. 3-star Jade, 3-star Aha) or a hard Bond cheese. Key levers: **Procurement Specialist** (Investment Strategy, reroll for it in Plane 1 — mandatory for 3-star 5-costs), **Long-Term Gains / Rainbow Age** environments (cheaper refreshes vs all-prismatic strategies), emblems (Astropolis emblems, 3-star Jade yields a free refresh → infinite money loop, can be sold for furnaces). Astropolis Merchant Guild bond only activates with **3-star** members (9 copies) and its lvl-4 shop offers 8 gold / refresh / 3 gold / 2 emblem codexes; lvl-6 auto-wins. 3-star Aha makes everyone Elation + Phantasmoon and maxes the store.
- **Voyage Companion (Escapade)** and **Plot Armor** are the season levers: best Plot Armors are Social Expert/Social Master (after 2 refreshes guarantee a unit sharing the bond), Self-Copy/Self-Copy Overload, the 5-cost one that guarantees a 3-star Wavein by halfway through Plane 3, and difficulty-+8 pick for power. Escapade companions are RNG — Evan Fox is the generally useful one; reroll-plan around what you get.
- **Practical takeaway for low-rank Standard Gambit (A8)**: follow the shop, pick ONE carry (Aha/Elation if Aha appears early; AoE ATK with Welt/Mortenax if not; Trailblaze if offered) and go for the 4/6-member threshold; buy cheap Plot Armor early (also ticks Jade challenges); buy EXP to open board slots; don't over-refresh without Procurement Specialist or interest.

### Currency Wars in-game controls (verified on-device 2026-12-18)
- Coordinates assume 2400x1080 game (MCP observe screenshot is 1080 wide -> multiply displayed px by 2.222). In-game game can report rotation=90 after returning from portrait Chrome; tap coordinates still map as observed-image fractions * 2400/1080.
- Entry: in Dewlight Pavilion use the "Currency Wars" interaction prompt (~(1644,629) actual) -> main page -> Start "Currency Wars" (~(1844,958)) -> if a run is "In Progress" press Continue (End and Finalize is the red/quitting path), then Plane screen "Tap anywhere in the blank area to continue".
- **Deploy from bench = long-press drag** via `gesture` with ~800ms delay on the card, then intermediate points, ~300-400ms hold on the slot. Plain swipe or tap-tap does NOT place. Bench cards bottom row; on-field slots ~y=400 actual (4 slots, centers x≈1000/1149/1295/1444); off-field slots ~y=684-693 actual (6 slots, centers x≈842/989/1137/1284/1431/1578).
- **Field cap is TOTAL units deployed** (e.g. "3/3" counted Welt+Fugue on-field + Black Swan off-field). To deploy when full, tap the unit you want to remove -> panel bottom-right "Sell +N" (actual ≈(2089,980)) or buy EXP (4 gold) to raise Lv (Lv3->Lv4 opens 4th unit). Selling Fugue refunded 1 gold.
- Bench/store: bottom row is your bench (cards placed here belong to you); "Store" button actual (2067,889) opens the 5-card shop (hide = same button). Card purchase: tap card in store strip (~y=244 actual, 5 card centers x≈689/1067/1433/1778/2089). Purchase Experience button bottom-left actual (311,889) costs 4 gold for +1 Lv (cap rises).
- Free gold orbs: during Preparation, round blue and gray orbs appear on the right side of the arena (actual ≈(1791,267)/(1811,411)) — tap both, each gives gold (3->5).
- Equipment: Basic Weapon Box Activate buttons sit in bench row; pick an item (Photon Cell etc.), then **drag from right-side inventory column (x≈2196, vertical slots y≈270/370/470) onto a board unit** to equip. Two identical Photon Cells on the same unit combine into Perpetual Engine (recommended for Welt).
- Bond choice popups interrupt deployment (e.g. Intertwined Dreamscapes 2 -> "Select 2 characters for Dance of Two": tap both cards, then Confirm actual ≈(1990,700)). Bonds panel on left shows active levels/progress.
- Battle screen: fast-forward button top-right actual ≈(1893,58) (yellow highlight when active); **Auto Battle is the button immediately right/next to it actual ≈(2000,58)** (blue underline/highlight when on); pause further right. Manual combat also shows action buttons bottom-right (in this mode manual is not needed — enable auto + fast-forward).
- Starting hand seen 2026-12-18: 2 Basic Weapon Box, Welt, Fugue, Black Swan, +1 other 1-cost trial (bench). Store first shop had Cerydra, Lingsha x2, Evernight, Sparxie at 1 gold each.
- **Battle end detection**: when auto battle is on, the screen eventually becomes static on the summary screen (`Challenge Completed` or `Challenge Ended`); repeated frames stop changing = battle over. With MCP tool `wait_still` (on-device still-frame waiter: `min_still_ms`, `max_wait_ms`, `threshold`) you wait once instead of calling screenshots/observe repeatedly. After the summary: tap blank area ("Tap Blank to Speed Up"), then press `Continue Challenge` (~actual (1200,993)).
- **Gold/interest**: do NOT spend every round — hold gold to build an interest cushion (keep >=10 when possible) and only buy units that complete a Bond/star-up or key upgrades. Reward breakdown shows `Gold Coin Overview: Basic Rewards + Winning Streak + interest`; saving at 1-4 raised gold from 8 to 11.
- **Free crystal orbs** during Preparation (blue/gray) grant gold and/or cards/equipment; tap all of them quickly in one `click_sequence` or sequential taps rather than one round trip per orb (positions shift up as orbs disappear, so re-check after each batch or tap top-to-bottom).
- **Store batches**: first shop 1-4 had Silver Wolf Lv.999 (3), Sunday (2), Fugue (1), Guinaifen (1). Market Vitality strategy makes 2-star 1-2-cost characters appear in the Store.
- **Battle controls confirmed**: fast-forward `>>` ≈ (1947,42), **Auto Battle = infinity/bird icon next to it ≈ (2078,42)** (turns yellow when on; pressing Auto can turn off fast-forward — re-tap >> after Auto). Pause ≈ (2206,42). Both should be lit yellow/boxed. Then wait via `wait_still`.
- **Losing a battle**: `Challenge Ended` screen shows lost HP (e.g. -5) and `Squad HP 78`; still continue — HP is shared across run, not instant loss.
- **Layout at Lv.5+**: Field cap is total deployed = Lv (5/5 at Lv.5); bench cards at bottom, store Purchase Experience costs 4 gold for +1 Lv (Lv5 needs 20 exp total, slow).

## Known first-run flow (update as screens are observed)
- App launch -> HoYoverse/Cognosphere splash -> possible resource download/update screen (wait, check percentage) -> login/account or notice dialogs -> main menu / lobby.
- Once the main HUD is visible, identify the user's requested task (menu navigation, daily claims, battle, etc.) and confirm with the user before spending stamina/currency or making irreversible choices.

## Currency Wars rules — verified from the wiki (2026-12-20)
Source: honkai-star-rail.fandom.com `Currency Wars/Nodes`, `.../Voyage Into the Canvas/Characters`.

- **Positions matter most.** Characters are `on-field`, `off-field` or `on/off-field`. An on-field unit placed in the back **does nothing** in battle (only its bond/support item counts); an off-field unit placed in front loses its whole kit. Off-field dealers target the strongest enemy, off-field buffers buff the strongest on-field unit, shields/heals favour low-HP front units. Put tanks/DPS in the **front row (y≈400)** and supports (Robin, Black Swan, Pearl, Lingsha…) in the **back row (y≈684–693)**. The game shows a warning icon on a mis-placed card.
- **Star levels**: 3 copies of the same character at the same rarity merge into 2★ (9 copies → 3★). Shop always sells 1★.
- **Shop cost by rarity**: grey 1, green 2, blue 3, purple 4, gold 5 gold.
- **Store drop rates by Level** — 1: 100% 1-cost; 4: 65/25/10 (1/2/3-cost); 5: 45/33/20/2% (adds 4-cost); 7: 19/30/40/10/1%; 9: 15/20/25/30/10%; 10: 5/10/20/40/25%. **Buying EXP to Lv4 is the single biggest power spike** (2-costs at 25%, 3-costs at 10%).
- **Node pattern**: Plane 1 = Reward, Reward, Strategy/Combat, Combat, Supply, Combat, Encounter, Reward, Boss. Planes 2–3 = Combat, Strategy/Combat, Supply, Combat, Encounter, Reward, Boss.
- **Supply node is free value**: always take it — pick 1 of 5 characters + a basic equipment; offers scale with Level. Never skip.
- **Two cycles per combat/boss node** (Action Value 150/180 plane 1, 125/150 plane 2, 100/150 plane 3). If a node isn't cleared you still take HP damage: 5 (10 boss) plane 1, 10 (15) plane 2, 15 (20) plane 3. A fallen unit revives for 15 AV (35 after A3) — sustain/shields save cycles.
- **Reward nodes** are free: easy enemies, no time limit, drop gold and ores. They keep your win streak but don't increase it.
- **Encounter nodes** offer easy vs hard; from A3/A4 a minimum clear % is required and missing it costs much more HP. On a fragile run pick easy.
- **Bosses**: 2 phases planes 1–2, 3 phases plane 3; under 1 cycle left the squad gets Ultimate Instant (200% dmg).
- **Strategy pick** comes after the first Combat of each plane (3 options, one rarity band). Gold/prismatic strategies raise enemy difficulty by 3/6; only take them when the squad is ahead.

## Interaction pitfalls found on this device (2026-12-20)
- Tap coordinates must be read from a **max_edge 2400 screenshot**; reading the 1080-wide preview and scaling by ×2.22 landed ~60px high (hit the reward row instead of the button). Buttons sit lower than their caption.
- Bench→field is a long-press drag (`gesture`, ~900ms hold at source, intermediate points, hold 400–500ms on the slot). A plain tap or a short swipe leaves the card on the bench.
- A single tap can be swallowed during animations; if a screen doesn't change, re-observe before tapping again rather than repeating blind taps.

## Map and treasure workflow (Penacony snapshot)
- Open the map from the minimap icon at top-left of the HUD. The map opens on Penacony (`ภาพรวม Penacony`).
- Tap an area in the right-hand area list, then tap the chest counter at the top-left of the map to expand its breakdown:
  - `สมบัติ` = Basic Treasures
  - `Warp Trotter` = Warp Trotter
  - `เจ้าหน้าที่...` = Lordly Trashcans
  The map total is Basic + Warp Trotter + Lordly Trashcan.
- Teleport: tap a blue Space Anchor marker on the floor plan, then tap `เทเลพอร์ต` at the bottom-right.
- Snapshot found on this device (2026-12-18):
  - `SoulGlad™ Scorchsand Audition Venue` (สถานที่อื้อฉาว... SoulGlad™): 24/32 -> missing Basic 5 (24/29), Warp Trotter 1 (0/1), Lordly Trashcans 2 (0/2). Other collectibles: 4 Dream Tickers, 20 Origami Birds.
  - `Penacony Grand Theater` (โรงละคร Penacony): 28/31 -> missing Basic 3 (25/28); Warp Trotter 1/1 and Lordly Trashcans 2/2 complete. Also 3 Dream Tickers, 3 Formidable Foes, 20 Origami Birds.
  - All other Penacony areas were complete: 27/27, 27/27, 19/19, 18/18, 17/17, 14/14.

### Puzzle / NPC solutions (from Honkai Star Rail Wiki)
- Grand Theater `Trashcan of Order`: choose `"Oh! Embrace Order!"` then `"No Sundays!"` -> Stellar Jade 20 + Clock Credits 120. Wrong answers trigger a battle.
- SoulGlad `Trashcan Bandit Uno and Dos` (Dreamplay Fantasia: Acting Challenge, map marker ~[1079,463]): requires finishing mission `Scorchsand Vacation` and accepting Mr. Soda #2's hidden Audition Shuttle challenge. Dialogue: `"Yeah, curse The Family!"` then pay 1,000 Credits -> Stellar Jade 40 + Clock Credits 240.
- SoulGlad hidden treasures: talk to Mr. Soda #1-#6 after `Scorchsand Vacation` for `Treasure Clues Provided by Someone Mysterious`; go to Audition Shuttle at Audition Plaza and choose the third option for hidden challenges. Locations: Mr. Soda #1 Acting Challenge, #2 Action Challenge, #3 Gunfire Trial, #4 Time Trial, #5 Arena I, #6 Arena II.
- Warp Trotter: if startled and it escapes, leave the map and return to respawn it.
- Dream Ticker: repair mini-game (Emoscape) at markers on the wiki map; Grand Theater has Lonely/Awake/Starchaser Tickers; SoulGlad has Superstar/Sly/Hanu Tickers (+ Big Ticker that does not count).
- `Wealth Keeper's Dream` (Penacony Treasure Gadget, from Clockie Statue Lv.20) is reusable and reveals 1 Basic Treasure location on the map per use.

### Map marker data source (offline-friendly)
Fandom map pages in namespace 2900 contain JSON markers with `position` and `popup` (coordinates on the map image):
- `Map:SoulGlad™ Scorchsand Audition Venue Floor 1`
- `Map:Dreamplay Fantasia: Acting Challenge`
- `Map:Dreamplay Fantasia: Action Challenge`
- `Map:Gunfire Time: Gunfire Trial Floor 1` / `Floor 2` / `Basement 1` / `Basement 2`
- `Map:Gunfire Time: Time Trial`
- `Map:Superstar Showdown: Arena I` / `Arena II`
- `Map:Penacony Grand Theater`
Fetch via `https://honkai-star-rail.fandom.com/api.php?action=query&titles=<map page>&prop=revisions&rvprop=content&rvslots=*&format=json`; strip trailing commas before parsing JSON. Categories include `basic_treasures`, `bountiful_treasures`, `precious_treasures`, `puzzles`, `lordly_trashcans`, `warp_trotters`, `scorchsand_treasure_keepers`, `entrances`.
- Useful wiki pages: `Dream Ticker`, `Lordly Trashcan`, `Treasure Clues Provided by Someone Mysterious`, `Wealth Keeper's Dream`, `Dream Jigsaw`.

## Speed and token tips
- Use `screenshot` / `observe` default fast JPEG (1080px) for visual checks; use `decision` with `resolution="low"` when the question only needs layout/state recognition.
- Avoid requesting PNG or max resolution unless small text must be read.
- Keep questions narrow and checkable; combine independent checks in one `decision` call.
