# Real-server integration harness

Gameplay probes that run the built AntiSpeedrun jar on a real Paper or Folia server, with a
scripted player doing what a player does, and assert on what the server reports: which world
the player is in, what is in their inventory and in a container, whether an item is still on
the ground, boss health before and after a hit, and the damage type and final damage each hit
carried. A server that merely boots proves none of that; the `Server Boot` CI legs
(`scripts/boot-smoke.py`) cover startup only.

CI runs every probe on every pull request (`Gameplay Probes` in `.github/workflows/ci.yml`)
against the plugin jar that run built, on Paper 26.2, 26.3 and 26.4.1, Folia 26.2 and 26.3, and
Paper 1.21.11. Each server runs the two suites in `run.py` (`SUITES`: `progression` and
`endgame`) as separate jobs; `--suite <name>` runs one by hand. A failing leg uploads
`results.json`, `client.log` and `server.log` as an artifact. Run it by hand for any other
server version before claiming a rule works there.

Minecraft 26.3 and newer need mineflayer 4.39.1 or later, which `client/package.json` pins.
4.39.0 is kicked about 2 seconds after joining with
`multiplayer.disconnect.invalid_player_movement` ("Invalid move player packet received"): on
Paper 26.3 through ViaVersion 5.12.0, 5.12.1, 5.12.2-SNAPSHOT and 5.13.2, and on Folia 26.3
and Paper 26.4.1 through 5.13.2 (#240). For a client a server still rejects that way,
`--probe dispensers --stationary-client` suppresses its movement packets for the stationary
`dispensers` fixture only: server teleports place the player and actual redstone drives
dispensing. The harness sets `white-list=false`, which Paper 26.3 turns on by default.

## What it covers

`gates.py` covers the dimension and item gates (#58). Each case sets the player's progression
itself (every advancement and personal credit revoked, then only what the case needs granted,
with `/asr credit grant` beside `/advancement grant` for a key answered from credits, then
`/asr reload` so no cached evaluation survives), and each refusal has a control that must
succeed:

| Probe | What it does |
| :--- | :--- |
| `portals` | An ineligible player walks into a Nether portal (stays in the Overworld and is told why); an eligible one reaches the Nether. |
| `credit_unlock` | With no reload or rejoin, `/asr credit grant` of the Nether credit announces the Nether to the online player and lets them through the portal; revoking it refuses them again (#216). |
| `vehicles` | The same, riding a boat steered into the portal. On Folia, also with the first return made to fail by keeping the rider in the boat; the retry must return them (#315). |
| `operator` | An operator holds no bypass node, is refused at the portal and cannot pick up a diamond. |
| `bypass` | `/asr bypass` lets an ineligible player through the portal and pick up a diamond; revoked, and once a 5-second grant expires, both are refused again. |
| `teleports` | Vanilla console, real loopback RCON and operator `/tp` commands and `expectTeleport` vouchers are honoured. Actual remote events dispatched through Bukkit cover allowed, cancelled and permission-denied senders. Unannounced plugin teleports for ineligible players are refused on Paper and returned on Folia, also when the player is moved across the Nether before the return runs (#315); eligibility and bypass controls succeed. Turning `gate-plugin-teleports` off restores Paper's exemption while Folia still checks arrivals. |
| `login` | Reconnects an ineligible player parked in the Nether and End and checks the return to the Overworld; an eligible Nether reconnect stays. A charged Nether respawn anchor also returns an ineligible player after respawn. |
| `pickups` | An ineligible player walks over a diamond, silk-touched deepslate diamond ore (C-11) and a diamond sword carrying the retired natural-origin tag (C-01): each is refused and stays on the ground. Control: an eligible player picks up the diamond. |
| `dispensers` | An actual powered dispenser keeps gated armor for a locked player without equipping it or spawning an item. Repeated refusal, qualified equip, no target, disabled dispenser gate and ordinary-item controls also run; final armor/drop events are recorded. |
| `containers` | An ineligible player cannot shift-click or pick diamonds out of a chest; an eligible one can. |
| `container_break` | An ineligible player breaks a chest and a Decorated Pot holding diamonds rather than opening them (C-02): the spilled diamonds are refused. |
| `merchant` | An ineligible player cannot buy a diamond chestplate from an Armorer (C-09); an eligible one can. |
| `recall` | No false positives: an ineligible player re-collects the diamond they dropped and their own death pile, and an eligible player who mines diamond ore keeps the diamond. |
| `gate_snapshot` | Pauses the actual pickup handler at a proxy item's stack getter across a real file reload, then checks eligibility, pickup delay and feedback from the retained publication. Covers reassignment, removal, disabled progression, protected-credit policy, cache isolation, rejected parse/compilation, duplicate-feedback throttling, and four concurrent proxy-player readers during 20 real reloads (#287). Proxy entities hold no live region state; `reload_active` supplies complementary real-player evidence. |
| `reload_active` | With the player online, a reload that switches the Nether gate or item progression off lets them through at once, and back on refuses them again; then ten reloads in quick succession while they stand on a gated stack, every pickup attempt refused. |

`presentation.py` runs before these gate fixtures, so it can inspect the untouched first-join
inventory. Its assertions use the server's inventory and metadata, alongside the messages the
scripted player received:

| Probe | What it does |
| :--- | :--- |
| `journey_book` | First join supplies one marked guide with readable pages, title and author; rejoining and requesting a carried copy do not duplicate it. After removal, `/journeybook`, `/rulesbook` and `/asr book` supply a replacement. A full inventory refuses without adding or dropping a guide. |
| `progress_card` | A fresh player's simple card marks the Nether in progress and the End locked, with an actionable next step. Earning the Nether credit updates the same online player's card to Nether complete and End in progress. The configured simple output uses printable ASCII. This is a Java protocol assertion, not a native Bedrock rendering test. |
| `bundles` | An actual right-click extracts a diamond from a bundle in the player's own inventory (R-14). The unqualified case retains the contents and gets no diamond; a qualified control extracts it. The server records the bundle extraction action even in the personal crafting view. |

The named audit mapping is `pickups` (C-01, C-11), `container_break` (C-02), `merchant`
(C-09), `bundles` (R-14), `operator` (R-22), and `recall` (S-02). These probes complement
the focused unit tests; a passing current fixture alone does not establish that it fails at
every historical pre-fix revision. The holder publication stress test and `reload_active`
remain complementary checks. `gate_snapshot` covers #287's production decision boundary:
configuration and material-table identity, policy-aware eligibility and cache reuse,
feedback throttling, and bounded readers crossing actual reloads. Completing #58 still
requires reconciling every remaining acceptance item with its named evidence.

Item gating is material-only (#52, `docs/provenance-model.md`). The audit fixtures #58 first
listed for the retired provenance model are kept as what they still guard against: a stack
handed over by someone else, or carrying the old natural-origin tag, is judged by its material
alone; breaking a container rather than opening it gives its contents no owner; only the
player's own drop or death pile comes back to them. Nothing reintroduces a provenance tag.

`credits.py` covers the personal-action credits (#210, #218). Each case revokes every credit
with `/asr credit`, waiting for each reply, grants back only those that keep the item gates out
of the way, does the action, and reads the result from the plugin's credit store through
`/asrprobe credits`: each credit's sources and whether it counts under the live
`count-structure-loot`. A second scripted player, `AsrHelper`, joins for the cases about
someone else's hand. Loot cases go through vanilla's own path (a chest with a loot table opened
for the first time, a trial vault unlocked with a key, suspicious sand brushed), with
`/asrprobe loot` choosing what that one generation yields, so no case depends on a roll:

| Probe | What it does |
| :--- | :--- |
| `credit_iron_tier` | Gifted cobblestone earns no `mine-stone`; natural stone mined with a pickaxe does; cobblestone the player placed and mined does not. |
| `credit_nether` | An unopened chest holding raw iron, then one holding an ingot, earns the mined half of `smelt_iron` from loot; the Nether stays shut until a hand-loaded smelt, then opens (`/asr inspect`). With `count-structure-loot` off the loot is recorded, does not count, and the Nether stays shut after the smelt. Natural iron ore mined and hand-loaded raw iron smelted open it; a smelt with no ore mined does not. Iron ore the helper placed does not count as mined. An ingot the helper loaded credits the player who took it out nothing and the helper the smelted half. A hopper collecting the output still credits the loader. A hopper feeding iron after a one-item hand-load credits nothing past the first ingot. |
| `credit_iron_pickaxe` | Crafting one in a crafting table earns `iron-tools`; a gifted one, a looted one and one a Crafter block makes do not. |
| `credit_stone_pickaxe` | Crafting one earns `upgrade-tools`; a gifted one does not. |
| `credit_diamond` | Natural diamond ore mined with an iron pickaxe earns `mine-diamond`; with a stone pickaxe, with silk touch, in creative mode and with the break's drops disabled (`/asrprobe nodrops`) it does not, nor do gifted diamonds or ore the player placed. An unopened chest and a trial vault yielding a diamond earn it from loot, which stops counting while `count-structure-loot` is off. Diamonds taken from a chest the helper opened first earn nothing (the helper is credited). Breaking an unopened loot chest and brushing desert-pyramid suspicious sand credit nobody; what each produced is noted in `results.json` and recorded in the Amendment of `docs/provenance-model.md`. |
| `credit_wither` | Actual melee participation earns `kill-wither` only when the Wither dies; a nearby spectator earns nothing. Nether Star and Beacon pickup follows that credit. Actual beacon pulses follow credit revocation, permission scope, administrative bypass and the item master switch. |
| `credit_blaze` | Gifted blaze rods earn no `obtain-blaze-rod`; killing a blaze does. |
| `credit_npc` | The player carrying `NPC` metadata, as an NPC plugin sets it, mines natural stone and earns nothing; without it, the same break earns `mine-stone`. |

`trims.py` covers the structure trim unlocks (#221). The verdict is the natural loot lock,
switched on for the run: an unopened chest whose loot the probe plugin replaces with one gated
template keeps it only for a player who has explored the template's structure. The overworld's
one biome is the Deep Dark and its one structure set the Ancient Cities, so cities generate far
below every fixture; the probe finds one from the world seed with vanilla's placement rule and
`/asrprobe structure` confirms it through Paper's structure API:

| Probe | What it does |
| :--- | :--- |
| `trim_ancient_city` | Sneaking past a Sculk Sensor set down in the player's box earns `adventure/avoid_vibration` and does not unlock Silence; nor does that advancement granted by command (Ward). Standing at Deep Dark depth under a city, outside its pieces, does not. Opening an Ancient City chest first unlocks them while `count-structure-loot` is on, and stops counting once it is off. `/asrprobe enter` then moves the player into the city's largest piece, which unlocks Silence and Ward; what the structure API reported is noted in `results.json`. |
| `trim_bastion_end_city` | Without `nether/find_bastion` and `end/find_end_city`, Snout and Spire are removed; each advancement unlocks its own templates (with the netherite upgrade for the Bastion) and not the other's. |

`towers.py` covers the tower restore (#273) in the End's first fight, so it runs before the
anti-cheese probes win that fight. A second player, `AsrHelper`, makes a party of two:

| Probe | What it does |
| :--- | :--- |
| `towers` | With `boss-scaling` on, `multiplier: 1.0` and `reset-towers-on-scale: true`, both players enter the End. During the countdown every crystal is killed, one bar of a caged pillar is removed and another replaced with end stone (which the dragon cannot destroy), and the helper stands on an open pillar's bedrock inside a barrier box. Nothing is restored before the extra dragon spawns (control). Then each free pillar has one crystal again, the removed bar is back and the end stone stays, while the occupied pillar has none; once the helper leaves it gets its crystal, and no pillar holds two. |

`anti_cheese.py` covers the three section 7 boss rules (#197), each switched on alone through
`config.yml` and `/asr reload`:

| Rule | Probes |
| :--- | :--- |
| `block-exit-portal-crystal-place` | Kills the End's first dragon, places a crystal on the exit portal's centre pillar with the rule off (placed) and on (refused, crystal kept), then on each of the four ritual positions with the rule on, and waits for the ritual to resummon the dragon. |
| `cap-single-hit-boss-damage` | With the cap off and on: a Sharpness 255 sword hit on a Wither and on the dragon's head and body parts, an 8-TNT-minecart stack, and a Mace smash from about 25 blocks. With the cap on, `/kill` on both bosses. On Folia the TNT stack also shows whether the per-tick budget (#203) holds when the stack lands in one region tick. |
| `block-bed-anchor-boss-damage` | With the rule off and on: a bed (in the Nether) and a charged Respawn Anchor (in the Overworld) detonated beside a Wither and a dragon, checking the reported damage type is `BAD_RESPAWN_POINT`. With the rule on, a TNT control beside each boss. |

`outer_end.py` covers the personal dragon-fight requirement for the outer End (#278), with
`anti-cheese.outer-end-requires-dragon-fight` on and the first-kill rule off. The player holds every
advancement and every credit but `dragon-fight`, and is moved beyond the radius by command:

| Probe | What it does |
| :--- | :--- |
| `outer_end` | An unqualified player arriving beyond the radius with no position inside is returned to standing ground beside the exit portal; crossing again returns them to the last position inside. With `dragon-fight` granted they stay out; revoking it while they are out returns them. With the rule off an unqualified player stays out, and switching it on returns them. In the End, a dragon killed without the player's damage credits nothing, a hit secondary's death credits nothing, the primary's later death credits the player who hit only the secondary, and a hit primary's death credits its attacker. |

`dragon_respawn.py` covers respawning a dead dragon on End entry (#271). It kills the End's
dragon if one is alive, removes every End crystal, and moves the player from the Overworld into
the End by command for each case:

| Probe | What it does |
| :--- | :--- |
| `respawn_on_entry` | An entry starts nothing with `respawn-on-entry` off, with `boss-scaling.enabled` off, or by a creative player. A player the End gate refuses, logging in already in the End, starts nothing. A survival player's entry through an End portal logs one started respawn with no crystal placed by a player; leaving and entering again by command while it runs starts no second one. The sequence summons a dragon and rebuilds the pillars' End crystals, which verifies on that server that `initiateRespawn` with the four ritual crystals the plugin sets completes. An entry while the dragon lives starts nothing. With the dragon killed again, the participant cooldown (#272) is checked in the dragonless End: two won fights in a row, each a hit on a summoned dragon then `/kill`, the second restarting the cooldown (`/asr cooldown show`); an entry on cooldown starts nothing and tells the player how long is left; `/asr cooldown clear` ends it and keeps `dragon-fight`; and a cooldown running out while the player stays in the End starts nothing, after which that player's own next entry, alone, starts the respawn. With that dragon killed, a second scripted player, `AsrHelper`, and the probing player are moved into the End by one command, and only one respawn starts. |

`custom_gates.py` covers the custom item and block gates (#308). It adds a `custom-gates` rule
for an Amethyst Shard or White Wool carrying the persistent data key `asrprobe:relic`, and gives
or takes the rule's permission through `/asrprobe permission`, so each refusal has a control by
the same player holding the permission. Verdicts come from the probe plugin's pickup, click,
place and break lines, the container's slots and AntiSpeedrun's own custom block record, read
with `/asrprobe custom-block`. Its waits poll for the state they need rather than sleeping:

| Probe | What it does |
| :--- | :--- |
| `custom_gates` | Without and with the permission: ground pickup; withdrawal from a chest by number key, shift-click and click; a shulker box and a bundle holding the item, picked up and shift-clicked out; placing the block and breaking it. A hopper moves the item with no player involved. A piston push carries the block's record to its new cell, where breaking is still refused. TNT removes a recorded block and clears its record. With the section switched off, the item is picked up and a recorded block broken without the permission, while the item gate still refuses a diamond as it does with the section on. Last, the server restarts with a recorded block in place: the record is still there and breaking is still refused. |

The gate probes run first, then the credit probes, then the trim probes, and the custom gate
probes last, because they restart the server. The probing player is never an operator except where `operator`
and `teleports` make it one for a case, and never holds a bypass node; a check asserts it. For
the anti-cheese probes it is given every advancement, so the dimension and item gates stay out
of the way. It always has Resistance V, so explosions beside it do not end the run.

## Layout

| Path | What it is |
| :--- | :--- |
| `run.py` | Entry point: boots the server, joins the player, runs the probes, writes the results. |
| `harness.py` | Server and client lifecycle, console commands, log matching and platform detection. |
| `probes.py` | What every probe module shares: results, `KNOWN_ISSUES`, and the console helpers. |
| `gates.py` | The dimension and item gate probes. |
| `presentation.py` | First-join guide delivery, progression-card output and own-inventory bundle extraction. |
| `credits.py` | The personal-credit probes. |
| `trims.py` | The trim structure probes. |
| `anti_cheese.py` | The section 7 probes. |
| `towers.py` | The End tower restore probe; runs before the anti-cheese probes. |
| `outer_end.py` | The outer End dragon-fight probes. |
| `dragon_respawn.py` | The respawn-on-entry probes. |
| `custom_gates.py` | The custom item and block gate probes; run last, as they restart the server. |
| `client/` | The scripted player: a [mineflayer](https://github.com/PrismarineJS/mineflayer) client that takes one JSON request per line from `run.py`. |
| `src/probe/` (repository root) | `AntiSpeedrunProbe`, a test-only plugin that logs one `ASRPROBE` line per boss damage event, crystal click, pickup attempt, container click, block place and break, trade selection, portal event, world change and loot generation, and answers the harness's console queries (`/asrprobe`), a player's personal credits and advancements, explored trim structures, what the structure API reports among them and what the custom block record holds for a block. Apart from the plugin teleports `teleports` and the trim probes' `enter` ask of it, announced through `expectTeleport` for one of them, the one-shot loot replacement and the `NPC` metadata the credit probes ask of it, and the permission the custom gate probes grant, it changes nothing. Never install it on a real server. |

## Running it

Needs Java 25 for 26.x servers (21 for 1.21.x), Python 3 and Node.js 20 or newer.

```bash
./gradlew build probeJar
npm ci --prefix scripts/integration/client
python3 scripts/fetch-server.py --project paper --version 1.21.11 --build <build> --sha256 <sha256> --out paper.jar
python3 scripts/integration/run.py --server-jar paper.jar \
    --plugin-jar build/libs/AntiSpeedrun-<version>.jar \
    --probe-jar build/libs/AntiSpeedrunProbe.jar \
    --client-version 1.21.11 --workdir run-probes/1.21.11 --label "Paper 1.21.11"
```

The same command runs a Folia jar (`--project folia`); the harness reads the platform from the
server's own startup line and records it in `results.json`.

Disposable worlds use seed `1` by default. It provides a real, naturally generated End Ship for
the collection fixture on every server pinned in the `Gameplay Probes` matrix. `--seed <value>`
overrides it for reproductions; the requested seed and the actual seed reported by the server
are written to `results.json`. The fixture records each located city, its loaded bounds and the
selected generation-marked frame. It waits for frame evidence within a bounded eight-second
window rather than sleeping after a frame has already appeared. Unsuccessful cities release
their forced chunks immediately; the selected city and frame areas remain loaded until every
collection control finishes, then both are released.

A seed override can legitimately make the natural-ship fixture unavailable. For example,
`--seed -2715710956452478949 --probe elytra_collection` exhausts eight genuinely shipless
cities on Paper 1.21.11-132 (#291), on both the failed candidate and its actual parent. Such
a run remains a failed availability control with its city evidence. An observed natural
frame without its provenance marker is a separate failure and is never retried away or
treated as unavailable terrain. No qualifying frame is summoned or marked by the harness.

`--client-version` must be a version mineflayer supports. For a newer server, pass the newest
one it has and add `--via`: the harness then fetches the pinned ViaVersion and ViaBackwards
releases from Hangar, checks their SHA-256 and installs them on the test server so the
older client can join. For every server from 26.2 on, that is `--client-version 26.1 --via`.

`--probe <name>` (repeatable) runs a subset; the names are the first column of the gate and
credit tables above, and `crystal`, `damage_cap` and `bed_anchor` for the anti-cheese rules.

## Results

Everything lands in `--workdir`. Each run rebuilds `server/` from scratch and deletes any
earlier `results.json` before it starts; `cache/` (the pinned Via jars) is kept:

* `results.json`: the platform, server build, the embedded AntiSpeedrun version, the client
  version, requested and actual world seed, the suite if one was chosen, every check with its
  evidence, and notes;
* `server/server.log`: the full console log, `ASRPROBE` lines included;
* `client.log`: the scripted player's own output, including what it was told; `helper.log`
  is the same for `AsrHelper`.

The exit status is 0 only when every check passed. Any exception, not only a probe failure,
is recorded as a failed `harness` check, so `results.json` is always written. A probe that
cannot reach the state it asserts on (a boss that never spawns, a hit that never lands) is a
failure, never a pass. The whole run is bounded by `--deadline` (2,400 seconds / 40 minutes
by default), including server startup and every collection-credit probe. When it expires,
the server and client are killed and the run reports a failing deadline result. Both are
also killed on any exception. Focused runs can select a shorter bound, for example
`--probe evoker_totems --deadline 600`.

One suite takes about 20 minutes in CI, and every suite in one run 38 to 39, so give a full run
by hand a longer `--deadline`. Add a new module to one suite. It may rely on state only from
modules in the same suite, because the others run on another server.

CI gives the gameplay step 45 minutes, leaving five minutes beyond the harness budget for
cleanup and reporting. Its 55-minute job limit leaves another ten minutes around that
step for setup, downloads and result/log uploads. Keep these enclosing limits above the
harness deadline when changing the full-suite budget.

A check that fails today because of an open bug passes `known_issue=<n>` and lists the issue in
`KNOWN_ISSUES` in `probes.py`. It is still run and recorded, with status `known-failure`, but
does not fail the run. Once the bug is fixed the check passes, is recorded as
`unexpected-pass` and fails the run until its `KNOWN_ISSUES` entry is removed. No check is
marked so today.

The snapshot probe captures and asserts deliberate rejection diagnostics locally during its two
invalid reloads; all other server output remains subject to the normal clean-log assertion. The
original configuration is restored and reloaded in a `finally` block, and every reader has a
bounded wait and executor shutdown.

## Writing a probe

Build every piece of state from console commands in a place the probe owns, so the result
does not depend on terrain or an earlier probe. Run the action through the client, and
assert on what the server reports, not on a log line saying a handler ran. Each new check
gets a control where one is possible: the same action with the rule off, or by a player who
qualifies, must have the effect the rule refuses, or a refusal could just be the probe failing
to act.

Server behaviours that already cost a cycle:

* a `NoAI` Ender Dragon never positions its parts, which stay at the world origin where no hit
  reaches them; summon it with `DragonPhase:10` (hovering) instead;
* Paper colours command feedback on the console even when it writes to a file; `harness.py`
  strips the codes before matching;
* Folia has no `/data` command; read health and whereabouts with `Probes.health` and
  `Probes.where`, which ask the probe plugin;
* Folia refuses a positional entity selector (`x=`, `distance=`) from the console, which runs on
  no region, and logs an `IllegalStateException` instead of an answer; count or remove entities
  near a point with `Probes.near`, and keep `kill` and `execute if entity` selectors free of a
  position;
* Folia raises no `PlayerChangedWorldEvent`, so its `world` lines are missing there; assert on
  `Probes.where` instead;
* block light does not stop Nether spawns, so a lit arena still fills with mobs, and Paper keeps
  gamerules per world; `run.py` sets `spawn_mobs` false in each dimension through
  `execute in`, reads each back, and fails the run if one did not take;
* vanilla refuses an End Crystal, with no event and nothing consumed, while any entity is in
  the two blocks above the target; endermen wander onto the exit portal, so the crystal probe
  removes endermen, items and XP orbs beside each target first;
* `/advancement revoke` fires no event, so the plugin's progression cache only forgets on a
  reload; `GateProbes.progression` reloads after every change.
* `/asr credit` applies on the async scheduler, so two sent back to back can land in either
  order; wait for each reply, as `GateProbes.credit` and `CreditProbes.credit` do;
* through ViaVersion, mineflayer cannot work out how long an enchanted tool takes to break a
  block and throws; pass `ms` to the client's `dig`, which then sends the dig packets itself;
* mineflayer's own craft chooses each click from its model of the window, and a full resync
  answering an earlier click arrives late and rolls that model back, so the rest land on a
  grid the server does not have; the client's `craft` plans every click once from a synced
  window and, after each, syncs until the server's copy shows the click landed;
* a Crafter ejects what it makes within pickup reach of a player standing beside it; count
  what it made on the ground and in the inventory, and poll rather than wait a fixed time;
* a player crouching on the ground makes no vibration at all, so walking past a Sculk Sensor
  while sneaking earns `adventure/avoid_vibration` only when the player also jumps; the
  client's `walk` takes `sneak` and `jump`;
* from 1.21.3 mineflayer reports sneaking only in `player_input`, which servers before 1.21.6
  ignore, so the server never sees the player sneak; `walk` also sends the older
  `entity_action` there;
* the world spawn can land inside an Ancient City, so a player may be recorded as having
  explored one on joining; the trim probes clear the record with `/asrprobe explored ... clear`
  first and check after each negative case that nothing recorded it, and `--seed` repeats a
  run's world;
* the arena's light blocks resist explosions as bedrock does, so an explosion in the
  arena removes nothing past them; `custom_gates` clears the light around its TNT first;
* mineflayer reports an action bar only when it comes as system chat, and ignores the separate
  action-bar packet Paper's `sendActionBar` uses, so a refusal shown only there is asserted from
  the server's own event instead (`block-place`, `block-break`, `pickup`);
* the probe's Ancient City is placed by vanilla's random spread rule for the
  `minecraft:ancient_cities` set (spacing 24, separation 8, salt 20083232) from the seed
  `/seed` reports, which `trims.city_chunk` reproduces, so the probe enters a generated city.



`elytra_collection` loads newly located End Cities and checks that actual generated ship
frames receive provenance. A real player removes the original Elytra, including a cancelled
attempt first, then refills the frame. Unmarked frames and loose gifts cannot earn credit;
the successful collector and an operator-restored credit can pick up Elytra. The probe uses
`/asrprobe frame <player> inspect|cancel-next|stage|approach <query>` for observation, protection-plugin cancellation and approaches from the frame's actual facing,
and the player's normal attack and interact packets for removals and refills.
Nearby shulkers and their bullets are removed through the region-scheduled probe helper;
Folia rejects positional entity selectors from the global console. The observer logs each
frame query's server inventory and player position, nearby Elytra drops and pickup delays,
and frame-break causes, so a missed pickup can be distinguished from a refused one.

`potion_brewing` checks real brewing with two players: converting a gifted Speed potion to
splash earns nothing, hand-loading Sugar credits only its loader, a player without the
credit cannot pick up Speed, and brewing Speed themselves permits that same pickup. A
mixed Speed-and-Poison drink withholds Speed while retaining Poison.


`shulker_collection` checks actual player attacks and final Shulker death drops, including
shell-free deaths, environmental kills, NPCs and spectators. The existing `loot` and
`nodrops` controls modify only tagged Shulker death drops before the recorder runs, making
both outcomes deterministic. Observation confirms credit before pickup of that original
drop. Gift pickup and container withdrawals exercise the optional shell/box gates, normal
tier prerequisites, credit scope, bypass and the disabled switch.


`evoker_totems` checks default Totem availability, optional-tier gift and withdrawal refusal,
ordinary and drop-independent personal kill credit, NPC/environmental/spectator controls,
scoping, bypass and disabled enforcement. It creates an occupied village bed and triggers a
real raid with Raid Omen, then attaches the tagged test Evoker to that active raid before a
real player kills it. The observer reports actual raid membership and persisted credit at
death. Unit checks compile every profile with the optional tier off and on, and verify that
an old custom Totem entry survives migration and must be separated before opt-in.
