# Configuration reference

The plugin reads one file, `plugins/AntiSpeedrun/config.yml`, which is created from the
jar on first start. This page lists every section, its keys, and their defaults; for
installation, commands and troubleshooting see [administration.md](administration.md).

A default below is the value used when the key is absent from `config.yml`. It is
the same as the value in the shipped `CORE` file unless noted. Item and trim
progression ship off in CORE, but retain a `true` missing-key fallback for existing
configurations. Updating never replaces an existing `config.yml`.

## 1. Sections at a glance

| Section | Status | Purpose |
| :--- | :--- | :--- |
| `config-version` | Live | Schema version of the file. Maintained by the plugin. |
| `profile` | Live (label only) | Names the preset the file was written from. |
| `dimension-gates` | Live | Requirements to enter the Nether and the End. |
| `item-progression` | Live | Tier-gated items. |
| `trim-progression` | Live | Armor trim and smithing template gating. |
| `idle-reminder` | Live | Standing-still reminder of the next goal. |
| `progress-card` | Live | How `/progress` renders. |
| `journey-book` | Live | The Journey Guide Book. |
| `boss-scaling` | Live (ships off) | The multi-dragon fight, the resummoned-fight exit portal lock and the dragon trophies. `enabled` is `false` by default. |
| `anti-cheese` | Live | The Eye of Ender block and the personal dragon-fight requirement for the outer End are on by default. The single-hit cap, the exit portal crystal block, the bed and anchor damage block and the first-kill outer End boundary are off by default. |
| `villager-progression` | Live | Optional Mending trade gate. |
| `custom-gates` | Live (ships off) | Permission gates for custom items and the blocks placed from them. `enabled` is `false` by default. |

"Partly live" means some keys in the section are parsed and validated at load but no
code acts on them yet; setting those keys has no effect on the server. The section
names the ones that do nothing.

## 2. Precedence

There is one source of configuration: the file. There are no per-world or per-player
overrides, no environment overrides and no layering of profiles. In detail:

1. **The file wins over defaults.** An absent key uses the default on this page.
2. **A profile is a whole file, not a layer.** `/asr profile apply` replaces
   `config.yml` with the preset after backing the old one up. Nothing from the old file
   is merged in. The `profile` key itself does not change any behavior; setting
   `profile: HARDCORE` by hand without changing the other keys does nothing except
   change the label. `profile` is one of `CORE`, `CASUAL`, `SMP_STANDARD`, `HARDCORE` or
   `CUSTOM`.
3. **Gate decisions are layered on top of the configuration** for a given player, in
   this order of waivers (any one waives the gate): the standing `antispeedrun.bypass*`
   permission, an unexpired `/asr bypass` grant, and an `/asr unlock` of the
   dimension. These do not modify the configuration; see
   [administration.md](administration.md#4-commands-and-permissions).

## 3. Validation, fallback and refusal

Every value is checked when the file is loaded, at startup and on `/asr reload`. Three
outcomes exist.

**Silent default.** A key that is absent uses its default without a message.

**Warning and fallback.** The plugin keeps running and logs a `WARNING` line prefixed
`config.yml:`. The reload reply says how many warnings there were. This happens when:

- a key is not recognised (it is ignored);
- a value has the wrong type, is not a number, or is not one of the allowed options
  (the default is used);
- a number is below its minimum (the default is used; minimums are in the tables
  below);
- a message is not valid MiniMessage (the default is used);
- a list entry is not a string (the entry is dropped);
- a dimension gate's `require-advancements` is written as a single value rather than a
  list (the shipped advancements are used);
- an item tier's id contains a colon (the tier works but one of its refusal messages is
  suppressed while the other's cooldown runs; rename it);
- `item-progression.enabled` is true and `gated-items` declares no tiers (nothing is
  gated).

A bad value inside a section whose gate is switched off (`enabled: false`,
`item-progression.enabled: false`, or `gate-mending-trade: false`) is a warning, never
a refusal, because a gate that is off gates nothing.

**Refusal.** These are errors, not warnings. On a reload the previous configuration
stays live and the plugin is not disabled. At startup they behave as follows:

| Condition | Startup | Reload |
| :--- | :--- | :--- |
| The YAML cannot be parsed, or has no root mapping | Runs on built-in defaults (no item tiers, so item gating is off) | Rejected; previous configuration stays live |
| An enabled gate or tier names an advancement key that is not a valid namespaced key (upper case, inner space, stray character) | Plugin refuses to start | Rejected; previous configuration stays live |
| A `require-advancements` list whose entries are all blank | Plugin refuses to start | Rejected |
| An item tier's `require-advancements` written on one line as a plain value | Plugin refuses to start | Rejected |
| `villager-progression.gate-mending-trade: true` with a blank `required-advancement` | Plugin refuses to start | Rejected |
| Two item tiers claim one material and neither dominates the other | Plugin refuses to start | Rejected |
| The item gate table cannot be built from a file that parsed | Plugin refuses to start | Rejected |

The reason startup refuses rather than falling back is that the defaults declare no
item tiers: falling back would silently turn item gating off. A malformed advancement
key is refused because it can never be resolved, and an unresolvable requirement is
waived at runtime, so a gate naming it would report itself armed and let everyone
through. To require no advancement, write an empty list: `[]`.

A key that is well formed but names no advancement on the server (a typo in the path,
or an unloaded datapack) is not checked at load. It is waived at runtime and logged.
Check spelling against the game's advancement names.

Advancement keys are `namespace:path`. The `minecraft:` namespace is added when you
leave it off, so `story/smelt_iron` and `minecraft:story/smelt_iron` are the same. Spaces
around a key are ignored.

MiniMessage settings (`rejection-message`, `early-eye-rejection-message`, `message`
and `title`) accept MiniMessage tags such as `<red>` and `<gold>`. A section-sign
(`§`) code is not MiniMessage: it is refused with a warning and the default is used.
An `&` code is not detected; it loads without a warning and is shown as written.

Hints (`hint` on an item tier and on `villager-progression`) are plain text. They are
checked at load like the settings above, but a tag in a hint is shown to the player
literally. A `§` code in a tier hint drops that hint; in the villager hint it is
replaced by the default.

### 3.1 Reload behavior

`/asr reload` parses the whole file, builds the item gate table and only then swaps
the new configuration in as one unit, so no player is ever judged by a mix of old and
new settings. A rejected reload changes nothing. Changes take effect on the next event
that reads them; there is nothing to restart. A change to an advancement-driven gate
that makes it time-driven applies to players already online after the reload.

Reload does not read `state.yml` or player data. Editing the jar or `plugin.yml` needs
a restart.

### 3.2 Upgrading an older `config.yml`

Each version of the file's shape has a number, `config-version`. On every load, at
startup and on `/asr reload`, the plugin reads that number before it parses anything:

- **No `config-version`** is the shape released as v0.1.x. It is migrated to the
  current version.
- **An older number** is migrated forward one version at a time.
- **The current number** is read as it is. Nothing is rewritten.
- **A newer number, or one that is not a whole number of at least 1,** is refused. At
  startup the plugin does not start and says so; on reload nothing changes. The file is
  not touched. A newer number means a newer version of the plugin wrote the file:
  install that version, or restore an older file from `backups/`. It does not fall back
  to the defaults, because the file may describe gating this build cannot enforce.

A migration adds the keys the file is missing, each with its shipped default. A key you
already have is left alone even when its value differs from the default, with the one
exception below. Every key added so far ships switched off, so a migrated server
enforces what it enforced before. A section you deleted is not recreated: an absent
section already behaves as the defaults. Your comments, key order and line endings are
kept.

**The one exception: three rules are switched off once.** v0.1.x shipped
`anti-cheese.block-bed-anchor-boss-damage`, `block-exit-portal-crystal-place` and
`block-gateway-pre-dragon` as `true`, in `config.yml` and in the `HARDCORE` and
`SMP_STANDARD` presets (`CASUAL` had the first two), but no code enforced them, so a
v0.1.x server never applied them. Carrying `true` forward would switch on three rules
your server has never run. The migration from the unversioned shape therefore sets each
of the three to `false` where it reads `true`, editing the value in place and keeping
any comment on the line, and logs a `WARNING` naming each key it changed. The backup
holds the old values. To turn a rule on, set it back to `true` and run `/asr reload`; a
file that already has `config-version` is never changed this way again.

Before it writes, the plugin copies the old file to
`plugins/AntiSpeedrun/backups/config-<yyyyMMdd-HHmmss>.yml` and logs the name, the version
change and the keys added. The new file is staged and moved into place, so a failure
leaves the original as it was and the server reads it as it is.

Version 1 is the first numbered version. Going from v0.1.x to it adds
`config-version` and `anti-cheese.cap-single-hit-boss-damage: false`, and switches the
three rules above off. The version header is written after any `%YAML` directive or
`---` document-start line, so the file stays one YAML document.

The state files the plugin writes carry their own `state-version`; see
[administration.md](administration.md#63-state-file-versions). Player persistent data
is not versioned.

## 4. Keys

### 4.1 `config-version` and `profile`

| Key | Default | Notes |
| :--- | :--- | :--- |
| `config-version` | `2` | The schema version of the file, written by the plugin. Do not edit or remove it. See [section 3.2](#32-upgrading-an-older-configyml). |

| Key | Default | Notes |
| :--- | :--- | :--- |
| `profile` | `CORE` | `CORE`, `CASUAL`, `SMP_STANDARD`, `HARDCORE` or `CUSTOM`. Label only. |

### 4.2 `dimension-gates`

Two gates: `nether` and `the_end`. Each has the same keys. A player must satisfy all
of the requirements that are set.

| Key | Default | Notes |
| :--- | :--- | :--- |
| `enabled` | `true` | `false` admits everyone. |
| `require-playtime-hours` | `0` | Decimal hours of playtime. `0` means no time requirement. |
| `require-account-age-days` | `0` | Whole days since the player's first join on this server. `0` means none. A player the server has no first-join time for is waived rather than blocked. |
| `require-advancements` | Nether: `minecraft:story/smelt_iron`. End: `minecraft:story/mine_diamond`, `minecraft:nether/obtain_blaze_rod`, `minecraft:nether/find_fortress` | A list of advancement keys, all required. `[]` requires none. |
| `rejection-message` | A built-in message pointing at `/progress` | MiniMessage. Shown when a player is refused. |

`dimension-gates.gate-plugin-teleports` defaults to `true`. On Paper, cross-dimension
`PLUGIN` and `COMMAND` teleports need the same destination voucher as on Folia when
the player is ineligible. Vanilla `/tp` commands and plugin `expectTeleport` vouchers
remain supported. Setting it to `false` restores the previous Paper exemptions;
Folia still checks unannounced arrivals. EssentialsX's own `/tp` needs a gate bypass
or `/asr unlock`. Gates use world kind, including custom Nether and End worlds.

Covered transits: portals, teleports across dimensions, vehicles and stasis.
`/asr unlock` overrides these gates server-wide (see
[administration.md](administration.md#53-dimension-unlock)).

The End gate's shipped `require-account-age-days` and `require-playtime-hours` are `0`
so that progression is advancement-driven by default.

### 4.3 `item-progression`

| Key | Default | Notes |
| :--- | :--- | :--- |
| `enabled` | `true` (CORE: `false`) | Master switch for item tiers. |
| `drop-recall-enabled` | `true` | A player can always re-collect an item entity they dropped or died with. |
| `gate-dispensers` | `true` | Refuse dispenser-fired tier-locked armor onto an unqualified player. |
| `gate-nested-bundles` | `true` | Refuse extracting locked items from bundles. |
| `feedback-cooldown-seconds` | `3` | Minimum `0`. Throttle between refusal messages. |
| `rejection-message` | A built-in message | MiniMessage with `{ITEM}` and `{REQUIREMENT}` placeholders. |
| `require-personal-credit` | `true` | Answer the six possession-triggered advancements from personal credits. Applies to every gate, dimension gates included, whatever `enabled` says. |
| `require-elytra-collection` | `false` | Require personal collection from an original natural End Ship frame before acquiring or equipping Elytra. Independent of `require-personal-credit`, follows `personal-credit-scope`, and needs item progression enabled. Ships generated before installation cannot earn credit; see the [upgrade limitation](provenance-model.md#optional-personal-elytra-collection). |
| `require-shulker-collection` | `false` | Add personal `kill-shulker` credit to shell acquisition. Independent of the personal-credit master, follows its scope, and requires item progression enabled. |
| `gate-shulker-boxes` | `false` | Also add that credit to undyed and all dyed Shulker Boxes while Shulker collection is enabled. Existing tier requirements remain. |
| `count-structure-loot` | `true` | Loot the player generates may stand in for mining iron or diamonds, never for smelting or crafting. |
| `personal-credit-scope` | `ALL` | Who `require-personal-credit` applies to. `ALL`: every player. `PERMISSION`: only holders of `antispeedrun.credit.required`; everyone else is gated on vanilla advancements, as with the toggle off. |
| `gated-items` | none | A map of tier id to tier. There is no code default: with none declared, no item is gated. |

Vanilla completes `story/mine_stone`, `story/smelt_iron`, `story/iron_tools`,
`story/upgrade_tools`, `story/mine_diamond` and `nether/obtain_blaze_rod` as soon as the
player holds the item, however it arrived. While `require-personal-credit` is on, a gate
on one of them is satisfied only by the player's own mining, smelting, crafting or blaze
kill, recorded in `personal-credits.yml`; the vanilla advancement is ignored, so
`/advancement grant` and `revoke` change nothing. A key the server cannot resolve is
still waived. To keep credits for a group of players only, such as testers, set
`personal-credit-scope: PERMISSION` and grant `antispeedrun.credit.required` to that
group; nobody else needs a node. Players outside the scope are answered from vanilla
advancements and see advancement wording in progress, reminders, generated item and
dimension refusal details, and newly issued guide books. Admin inspection uses the
target player's scope. Existing books keep their text; request a fresh copy after a
scope or permission change. Operator-written messages and tier hints are preserved.
The credit definitions
are the Amendment of
[`provenance-model.md`](provenance-model.md). With it on, a switched-on gate that requires
any other advancement vanilla completes on possession, such as `story/obtain_armor` or
`end/elytra`, is reported as a warning at load, since a gift still satisfies it. Both
settings take effect on `/asr reload`.

A credit opens its gate the moment it is recorded, with no reload or rejoin, and an online
player is told the gate is open just as an advancement would tell them; a player who is
offline is told on their next join. `/asr credit` revoke closes it the same way. While
`require-personal-credit` is on, `/progress`, the idle reminder, the Journey Guide Book and
an item refusal with no `hint` name the action that earns each of these six (for example
"mine iron ore and smelt iron in a furnace you loaded yourself") instead of the
advancement. While `count-structure-loot` is also on they name the loot alternative, and
the book adds that loot counts only from a chest the player opens first, so a friend
should not open it for them.

Set `item-progression.require-shulker-collection: true` to require `kill-shulker` for
Shulker Shell pickup and withdrawal. The option is off by default and independent of
`require-personal-credit`; item progression must be enabled. The same personal-credit scope,
item bypasses and normal tier requirements still apply. Credit is recorded only when a real
player kills a Shulker and its final death-event drops contain a shell, before pickup.
Kills with no shell drop, environmental deaths and NPC killers earn nothing. Recording
continues while the gate is off, and `/asr credit grant|revoke <player> kill-shulker` restores
or removes the persistent credit.

Shulker Boxes, including every dyed color, keep only their existing tier requirements by
default. Also set `item-progression.gate-shulker-boxes: true` to add the same collection
credit to boxes. This switch takes effect only while `require-shulker-collection` is true;
it never removes an operator's existing advancement, credit or time requirements.

Item tiers can require a personal action without a vanilla advancement using
`require-credits: [kill-shulker]`. The IDs `kill-shulker`, `kill-wither` and `kill-evoker`
are available for configuration and `/asr credit grant|revoke`; their automatic kill
recorders are separate features. Existing credit IDs also work, including the individual
`mined-iron` and `smelted-iron` sub-credits. The command alias `smelt-iron` is not a credit
ID in configuration: list both sub-credits instead. All listed credits are required.
These requirements use `require-personal-credit` and `personal-credit-scope`: when the
toggle is off or the viewer is outside the scope, explicit credits impose no requirement.
They persist in `personal-credits.yml` and appear as actions in generated guidance.
Unlike vanilla advancements, explicit credits are never waived for lack of an advancement.

Schema version 2 adds this optional list. Migration from version 1 changes only the version
stamp, preserving custom tier text, comments and requirements; absent lists default to `[]`.
No existing item gains a new credit requirement during the upgrade.

To require Wither participation for Nether Stars and Beacons, uncomment the optional
`wither-tier` example under `item-progression.gated-items` in any shipped profile, or add:

```yaml
    wither-tier:
      items: [NETHER_STAR, BEACON]
      require-credits: [kill-wither]
      hint: "Help kill a Wither yourself"
```

Enable `item-progression.enabled` and `require-personal-credit`, then reload. This gate
is off in every shipped profile. Beacon effects use the Beacon material's active tier,
including its other configured requirements, personal-credit scope and item bypasses.
Disabling item progression also disables the effect gate. Revoking a credit blocks future
pulses; an effect already applied expires on its normal timer.

Every real player who deals positive, uncancelled damage to a Wither earns `kill-wither`
when that Wither dies, including projectile damage attributed to its player shooter.
Nearby spectators, NPCs and players whose damage was cancelled or zero earn nothing.
Contributors are kept on the Wither across unloads and restarts; death records credits
for offline contributors too. Recording runs even while the gate is off. Existing
`/asr credit grant|revoke <player> kill-wither` commands manage the persisted credit.

Totems have a separate optional `totem-tier` example in every shipped profile. They are
no longer listed in the bundled `end-tier`, and the example is commented out, so fresh
configs leave Totems ungated. To enable the personal Evoker requirement, enable item
progression and `require-personal-credit`, then uncomment:

```yaml
    totem-tier:
      items: ["TOTEM_OF_UNDYING"]
      require-credits: ["kill-evoker"]
      hint: "Kill an Evoker yourself (raid kills count)"
```

A real player's personal Evoker kill records `kill-evoker` before item pickup. Raid Evokers
count, and unlike Shulker credit no particular death drop is required. NPCs, spectators
and deaths without a player killer earn nothing. Recording runs with the gate off. The
credit persists in `personal-credits.yml`; `/asr credit grant|revoke <player> kill-evoker`
restores or removes it. The tier uses the existing scope, bypass and explicit-credit rules.

**Upgrade and opt-in:** upgrades preserve the operator's entire existing tier table.
An older `end-tier` may still list `TOTEM_OF_UNDYING`, and upgrading does not silently
remove it or add the optional tier. Before adding or uncommenting `totem-tier`, remove the
Totem from its old tier's `items` (and any custom matching pattern), or explicitly exclude
it there. Keeping the old End requirements alongside the new personal credit can create
an incomparable tier collision; reload rejects that configuration. Applying a shipped
preset replaces the table after taking a backup, so its Totem is already separated; the
optional tier still needs enabling. Carry other custom requirements into the new tier
explicitly if the server should retain them.

Each tier under `gated-items` takes:

| Key | Default | Notes |
| :--- | :--- | :--- |
| `match-patterns` | `[]` | Material name patterns with `*` wildcards, for example `IRON_*`. |
| `exclude-materials` | `[]` | Material names removed from the tier. |
| `items` | `[]` | Exact material names. |
| `require-advancements` | `[]` | List of advancement keys, all required. There is no built-in default, so an empty list requires nothing for the tier. |
| `require-credits` | `[]` | List of personal credit IDs, all required alongside advancement and time requirements. Unknown IDs or malformed lists reject the load while item progression is enabled; otherwise they warn. |
| `require-playtime-hours` | `0` | Decimal hours. |
| `require-account-age-days` | `0` | Whole days. |
| `hint` | empty | Plain text shown as `{REQUIREMENT}`. |

The shipped file defines `iron-tier`, `diamond-tier`, `nether-tier`, `end-tier` and
`netherite-tier`. When two tiers claim one material, the tier whose requirements are a
superset of the others' wins. If none dominates, the plugin refuses to load the
file (section 3).

#### Shipped unlock progression

The Nether gate and the diamond and Nether tiers each unlock at their own step, so no
single advancement opens all three:

| Step | Advancement | Unlocks |
| :--- | :--- | :--- |
| 1 | `story/smelt_iron` (Acquire Hardware) | The Nether gate |
| 2 | `story/iron_tools` (Isn't It Iron Pick) | `diamond-tier` |
| 3 | `story/enter_the_nether` (We Need to Go Deeper) | `nether-tier` |

Iron smelting is the only cost of the portal, so a player can reach the Nether as soon as
they have iron. Diamonds wait for the iron pickaxe, the tool that mines them, which keeps
diamonds from arriving in the same moment as the Nether. Blaze, wart and ghast items are
gated on having entered the Nether, not on being allowed to, so they cannot be hoarded
before the first visit. Uncolored and all 16 dyed shulker boxes belong to the
End tier; existing files must add `"*_SHULKER_BOX"` under that tier's `match-patterns`
to cover dyed boxes, or apply a preset. Exception: `BREEZE_ROD` and `WIND_CHARGE` are in `nether-tier` but come from overworld trial chambers, so a player who finds them before entering the Nether meets the lock. The `HARDCORE` profile uses the same diamond and Nether-tier keys and
adds its playtime requirement; `CASUAL` and `SMP_STANDARD` match the table above.

### 4.4 `trim-progression`

With `enabled` and `block-unearned-template-duplication` set to `true`, a player cannot
copy a gated template in a crafting table until they have earned its structure
advancement. Crafters use the advancement record of the player who placed them; they
continue to work while that player is offline. A Crafter without a recorded owner
refuses gated template recipes. Smithing and wearing locks also apply to unearned trims.
The three locks `block-unearned-template-duplication`, `block-unearned-smithing` and
`block-wearing-unearned-trims` default to `true`.

With `gate-natural-trim-chests` (default `false`) also `true`, a gated template that
generates in a naturally generated chest or chest minecart is removed from the loot when
the player opening or breaking it has not earned its structure. Loot generated with no
player, such as a hopper pulling from an unopened chest, never keeps a gated template,
the same rule as a Crafter without an owner. The removal is permanent for that container.
`antispeedrun.bypass.items` and `/asr bypass` waive it; loot a plugin generates is not
affected. See [administration.md](administration.md#8-a-structure-chest-had-no-trim-template).

The structure each lock requires is fixed, not configured:

| Structure | Gates | Proven by |
| :--- | :--- | :--- |
| Ancient City | Silence and Ward trims | Standing inside one of its pieces; with `item-progression.count-structure-loot` on, also opening one of its chests first |
| Bastion Remnant | Snout trim, netherite upgrade template | `minecraft:nether/find_bastion` |
| End City | Spire trim | `minecraft:end/find_end_city` |

Every other trim is ungated.

The Bastion and End City advancements are location triggers: vanilla grants them only to a
player inside the structure. Vanilla has no Ancient City advancement, so the plugin records
it itself, in `explored-structures.yml`: about every 2 seconds it checks each player in an
overworld below y 0 (not in spectator mode) against the pieces of any Ancient City around
them. `adventure/avoid_vibration` (Sneak 100) no longer counts, because it is earned beside
any Sculk Sensor, including one placed in a base. A player recorded as having explored an
Ancient City keeps it; the record is never cleared by the plugin.

### 4.5 `idle-reminder`

| Key | Default | Notes |
| :--- | :--- | :--- |
| `enabled` | `true` (CORE: `false`) | Master switch for trim progression. |
| `stand-still-seconds` | `15` | Minimum `1`. Standing still this long triggers a reminder. |
| `cooldown-minutes` | `10` | Minimum `0`. Minimum gap between reminders. |
| `display-duration-seconds` | `5` | Minimum `1`. |
| `display-type` | `ACTIONBAR` | `ACTIONBAR`, `TITLE` or `CHAT`. |
| `message` | A built-in message | MiniMessage with a `{NEXT_STEP}` placeholder. |

### 4.6 `progress-card`

| Key | Default | Notes |
| :--- | :--- | :--- |
| `simple-card` | `AUTO` | `AUTO` uses the plain-ASCII card for Bedrock players detected through Floodgate; `ALWAYS` uses it for everyone; `NEVER` uses the glyph card for everyone. |

### 4.7 `journey-book`

| Key | Default | Notes |
| :--- | :--- | :--- |
| `give-on-first-join` | `true` | Gives the book once, a tick after a player joins, to anyone who has not received one. This includes players who joined before the plugin was installed. |
| `title` | `<gold>Ninja6 Survival Guide` | MiniMessage. |
| `author` | `Ninja6-MC` | Plain text. |

The book's content is generated from the live configuration: the dimension gates and
their requirements, the item tiers with their hints, and the Eye of Ender and Mending
rules while they are on. A requirement answered from a personal credit is written as the
action that earns it (section 4.3). `/journeybook` refuses while the player already
carries a copy or has no room for one.

### 4.8 `boss-scaling`

The default config and every bundled profile set `enabled: false`. Set it to `true` to
turn the multi-dragon fight on.

The reinforcement window is live. The first player to enter an End whose dragon has
never been killed starts a countdown of `battle-prep-seconds`; the dragon is not held
back and fights from the start. When the countdown ends, every survival or adventure
player within 300 blocks of the centre is counted, and the party fights
`max(1, min(max-dragons, round(players * multiplier)))` dragons: the extra ones spawn
above the main island at that moment. A party of one always fights exactly one dragon,
even with a `multiplier` above `1.0`. With `enabled: false` nothing happens, and with
`multi-dragon.enabled: false` the count is always one. `battle-prep-seconds: 0` counts
on entry.

`round` is `multi-dragon.rounding-mode`. The product is taken on the multiplier as
written, so `10 * 0.7` is exactly `7`.

| `rounding-mode` | Rounds | 3 players at `0.5` | 4 players at `0.3` | 4 players at `0.7` |
| :--- | :--- | :--- | :--- | :--- |
| `HALF_UP` (default) | A half or more up, less than a half down | 2 | 1 | 3 |
| `CEIL` | Any fraction up | 2 | 2 | 3 |
| `FLOOR` | Any fraction down, but never below one dragon | 1 | 1 | 2 |

Case and hyphens are ignored (`ceil` is `CEIL`). Any other value logs a warning at load
and falls back to `HALF_UP`. The solo rule wins over every mode: a party of one fights
one dragon even under `CEIL` with a `multiplier` above `1.0`.

The first fight's window opens once per End world. That it has run is recorded in
`dragon-fights.yml` (see [administration.md](administration.md#6-persisted-state)), so a
restart during the fight does not spawn a second set of dragons. An extra dragon found
when its chunk loads also marks the window as run, in case that file is lost.

**Resummoned fights.** With `scale-resummoned-dragons: true` (and `enabled: true`), a
dragon brought back by placing four End crystals on the exit portal opens a window of
its own the moment it appears: the same `battle-prep-seconds` countdown, the same
count on the main island and the same dragon formula, so each resummon is scaled to the
party that is there for it. `/summon`, spawn eggs and other plugins' dragons do not open
one. The window ends early, with nothing spawned, if the resummoned dragon dies first.
Resummoned windows are not recorded in `dragon-fights.yml`: a restart during a
resummoned fight never opens a second window, but a restart during its countdown loses
that fight's extra dragons.

Vanilla treats the End as a one-dragon fight: the exit portal, the egg, the 12,000 XP
first-kill award and the "dragon killed" flag all belong to the original dragon. While
any extra dragon is alive, the original one cannot die. A killing blow leaves it on one
health, and players in the End are told how many extra dragons remain. Once the last
extra dragon is dead, the original can be killed and vanilla's victory runs once: the
portal opens, the egg forms, the 12,000 XP drops and the flag is set. Anything keyed to
that flag, such as the outer-End boundary, holds for the whole fight. The primary's XP
is untouched: 12,000 on the world's first kill and 500 on a resummoned kill. With
`multi-dragon.balanced-xp: true` (the default), each extra dragon drops 1,000 XP.
With it off, each extra dragon drops at most 500 XP, vanilla's repeat-kill amount.
An extra dragon drops no XP when `doMobLoot` disables the vanilla reward. This applies
to extra dragons already alive even after `enabled` is set to `false`.

Vanilla's fight follows its dragon by identity. If that dragon goes unloaded for 1,200
ticks, for example after flying out of every loaded chunk, the fight adopts another loaded
dragon, which would be an extra one. The plugin notices within a second and swaps the
roles: the adopted dragon becomes the original, held until the extra dragons are dead, and
the dragon it replaced counts as an extra one at once, even while its chunk is unloaded, so
the fight cannot end until it has been found and killed. It carries the extra-dragon tag
from its next chunk load. A WARNING is logged when this happens. The swap is not saved, so
after a restart the replaced dragon is not counted until its chunk loads, and then comes
back as a dragon the fight ignores: it is held like the original while extra dragons live,
and its death ends nothing.

**Crystal healing.** Extra dragons do not heal from End crystals; the original dragon
still does. The pillar crystals are sized for one dragon. If every dragon could heal
from them, each crystal destroyed would cut off healing for several dragons at once,
and a larger party would face an easier fight per dragon. Without it, each extra dragon
has a fixed 200 health however the crystals go. The client may still draw a crystal
beam to an extra dragon; the beam heals nothing.

**Tower restore.** With `multi-dragon.reset-towers-on-scale: true` (default `false`),
the moment a window's first extra dragon enters the world every pillar gets back what
vanilla put on top of it: its End crystal, and the iron-bar cage on the two caged pillars.
It applies to the first fight's window and to resummoned ones, once per window that
spawns extra dragons; a window that counts a party of one, or whose extra dragons all
fail to spawn, restores nothing. Obsidian is never rebuilt, and a crystal or bar goes
only into empty space, so blocks players placed stay. A crystal already standing on a
pillar is left, so no pillar ever holds two. A pillar with a player (other than a
spectator) inside its 5 by 4 by 5 cage space, standing on the pillar top for example,
is skipped and checked again every second. It is restored once they leave, or left as
it is if the fight's last extra dragon dies first. Crystal healing is unchanged: only
the original dragon heals from the restored crystals. Each pillar is restored on the
thread that owns it, and the console logs what was restored or skipped. Vanilla's own
respawn sequence, when the four-crystal ritual runs, rebuilds the whole pillars itself.

During a resummoned fight, `exit-portal-lock-during-battle: true` keeps the existing
exit portal a solid bedrock basin. Portal transit is refused even if another plugin
reopens its blocks. The first fight has no exit portal until victory, so it keeps
vanilla's first-entry behaviour. The lock ends when the resummoned primary dies,
after every extra dragon has fallen. `exit-portal-lock-release-minutes` opens the
portal early after that many minutes without a successful player hit on any dragon;
`0` disables this escape. Turning the lock off with `/asr reload` also opens it.
After a server restart or plugin reload, a sealed exit is reopened on startup using
the durable marker in `portal-locks.yml`; a new resummon must start to lock it again.

On a resummoned victory, `exit-portal-egg.enabled` awards another egg. Placement
mode `TOP_PILLAR` puts it above the centre pillar if the space is empty, and drops
the item there if that space is occupied. `ITEM_DROP` always drops the item, and
`NONE` awards no egg. The first victory's egg is still vanilla's. Each dragon death
independently rolls `skull-drop-chance` for a Dragon Head, respecting `doMobLoot`.
These features run only with `boss-scaling.enabled: true`.

#### 4.8.1 Respawn on entry

`respawn-on-entry.enabled` (default `false`, and `false` in every bundled profile) brings
the dragon back for a server whose fight has already been won. With it and
`boss-scaling.enabled` both `true`, a survival or adventure player entering an End whose
dragon has been killed before starts vanilla's respawn. That happens only when no dragon
is alive and no respawn is already running. Entering by portal, by teleport, by respawn
and by logging in already in the End all count. It works in every End world, including
ones Multiverse creates. Creative and spectator players never trigger it. Nor does a
player the End's dimension gate does not admit on their own account, including one who
logs in already in the End before the gate returns them. A staff teleport that lets an
unqualified player in does not count either. Players who are not allowed to start a
respawn can still join a fight someone else starts.

The plugin does what the four-crystal ritual does: it sets an End Crystal on each of the
four ritual positions of the exit portal's rim and starts vanilla's sequence with them.
The crystals explode at the end of the sequence, as the ritual's do, so keep clear of the
portal. If a ritual position is broken or built over, nothing starts, the log says why,
and the next entry tries again. The respawned dragon is a resummoned fight, so
`scale-resummoned-dragons`, the reinforcement window, the exit portal lock and the
resummon egg apply as they do after the ritual. Players who help win it earn
`dragon-fight` ([4.9.1](#491-the-personal-dragon-fight-requirement)).

**Vanilla rebuilds the towers.** The respawn regenerates every obsidian pillar with its
End crystal and the iron cages on the caged pillars. Blocks a player placed in or around
a pillar's column can be replaced, and a player standing inside a pillar's footprint
when it regrows can be trapped. Tell players before you turn this on.

**One respawn at a time.** The battle is checked on the region that owns it, each time
from its own state, so two players entering together start one respawn. Nothing about
it is saved: if the server stops partway through the sequence, the dragon is still dead
and no respawn is running after the restart, so the next entry starts it again. A
respawn starts only on entry. A player already in the End does not start one later
without leaving and entering again.

**The participant cooldown.** `respawn-on-entry.participant-cooldown-hours` (default `6`,
decimals allowed, `0` turns it off) stops players who just helped win a fight from
waking the next dragon straight away. Everyone who earns `dragon-fight` from a won fight
([4.9.1](#491-the-personal-dragon-fight-requirement)) has that victory recorded. For the
configured hours after it, their entry starts no respawn. If they enter an End whose
dragon is dead, they are told how long is left. They can still join a fight someone else
starts, and a fight already running is unaffected. A later won fight restarts the
cooldown from its own victory, even while the earlier one is still running. Running out
while the player is in the End starts nothing; their next entry can. The hours are read
live, so a reload applies at once to every recorded victory. Victories are recorded per
player in `respawn-cooldowns.yml` and survive restarts, other End worlds and daily End
replacement. The cooldown is separate from the `dragon-fight` credit. Its running out,
or `/asr cooldown clear <player>`
([administration.md](administration.md#57-dragon-respawn-cooldowns)), never removes
that credit, and revoking the credit never clears the cooldown.

Validation still applies:
`battle-prep-seconds` and `exit-portal-lock-release-minutes` have minimum `0`,
`respawn-on-entry.participant-cooldown-hours` must be `0` or more,
`multi-dragon.multiplier` must be greater than `0.0`, `multi-dragon.max-dragons` has
minimum `1`, and `rounding-mode` and `placement-mode` must be one of their options.

### 4.9 `anti-cheese`

| Key | Default | Status |
| :--- | :--- | :--- |
| `enabled` | `true` | Live. Master switch for the Eye of Ender block. |
| `block-early-eye-throwing` | `true` | Live. Refuse an Eye of Ender throw until the player has earned `minecraft:nether/find_fortress`. Setting an eye in an End portal frame is not a throw and is not affected. |
| `early-eye-rejection-message` | A built-in message | Live. MiniMessage. |
| `block-gateway-pre-dragon` | `false` | Live. Hold players inside `outer-end-radius` of the origin in an End until that world's first dragon has been killed. Refuses ender pearls and chorus fruit that would land beyond it, and a poll every `outer-end-poll-seconds` sends anyone found beyond it (bridging, Elytra, Wind Charges) back to the last position they held inside. Creative and spectator players and holders of `antispeedrun.bypass.anticheese` or a bypass grant are exempt. Off by default for now; once the first dragon is killed the outer End stays open. Also needs `enabled`. |
| `outer-end-requires-dragon-fight` | `true` | Live. Hold each player inside `outer-end-radius` of the origin in every End until they hold the `dragon-fight` credit, whoever killed that world's dragon. See [4.9.1](#491-the-personal-dragon-fight-requirement). Also needs `enabled`. |
| `outer-end-radius`, `outer-end-poll-seconds` | `500`, `2` | Live with `block-gateway-pre-dragon` or `outer-end-requires-dragon-fight`. Both have minimum `1`. Keep the radius at `12` or more: a player with no remembered position inside is returned to a column 11 blocks from the origin. |
| `cap-single-hit-boss-damage` | `false` | Live. Enforces `max-single-hit-boss-damage` against the Ender Dragon and the Wither. Off by default. |
| `max-single-hit-boss-damage` | `12.0` | Live when `cap-single-hit-boss-damage` is `true`. The most a single hit may do after armour and resistance. A time-to-kill budget: against the dragon's 200 HP, `12.0` is roughly a 17-hit fight. Hits on the dragon's parts count, and hits landing in the same tick share one cap, so a stack of explosions removes at most this much. `/kill` is not capped. |
| `block-exit-portal-crystal-place` | `false` | Live. Refuses an End Crystal placed on the exit portal's centre column, block (0, 0) of an End world, which duplicates crystals. The four crystals of the resummon ritual go on the portal rim, at (+-3, 0) and (0, +-3), and are not affected. Holders of `antispeedrun.bypass.anticheese` or a bypass grant are exempt. Off by default for now. Also needs `enabled`. |
| `block-bed-anchor-boss-damage` | `false` | Live. Cancels bed and Respawn Anchor explosion damage to the Ender Dragon (including hits on its parts) and the Wither, detected by damage type `BAD_RESPAWN_POINT`. TNT, arrows and melee are unaffected. The damage has no causing entity, so this rule cannot be bypassed, including by `antispeedrun.bypass.anticheese` or an `/asr bypass` grant. Off by default for now. Also needs `enabled`. |

The early Eye block is waived by `antispeedrun.bypass.anticheese`, an `/asr bypass`
grant, or `/asr unlock end`. The damage cap is waived for a hit caused by a player with
`antispeedrun.bypass.anticheese` or an `/asr bypass` grant.

#### 4.9.1 The personal dragon-fight requirement

With `outer-end-requires-dragon-fight` on, a player stays inside `outer-end-radius` of an
End's origin until they hold the `dragon-fight` credit. Another player's kill does not
release them, and nor does the world's dragon having died before they arrived. The credit
is per player, not per world, so one fight won in any End opens the outer End of every End,
including a replacement End created later. It is kept in `personal-credits.yml` and
survives restarts.

**Earning it.** Every real player who deals positive, uncancelled damage to any Ender
Dragon of a fight earns `dragon-fight` when that fight is won: when its primary dragon
dies. Damage to the extra dragons of a scaled fight counts. Projectile damage counts for
its shooter. Being nearby, a cancelled hit, a hit for zero, damage with no player behind
it and players carrying `NPC` metadata earn nothing. An extra dragon's death does not win
the fight: the primary cannot die while one lives. The world's first fight, a fight
resummoned with four End crystals and a fight scaled by `boss-scaling` all count, with or
without `boss-scaling.enabled`. Contributors waiting for a fight to be won are kept per
End world in `dragon-contributors.yml`, so a restart mid-fight loses nothing. A primary
removed by another plugin, rather than killed, abandons its fight and its contributors
earn nothing. Recording runs while the rule is off. A dragon summoned by command in an End
is treated as that End's fight.

**What is blocked.** Ender pearls and chorus fruit that would land beyond the radius are
refused; the player keeps nothing but the throw. Everything else, such as walking,
bridging, Elytra, Wind Charges, End gateways entered on foot or by pearl, and a command
or another plugin's teleport, is caught by a poll every `outer-end-poll-seconds` that
sends the player back to the last position they stood on the ground inside. Positions in
mid-air, gliding or flying are not remembered, so a return never drops anyone into the
void. A player found outside with
no such position, after logging in out there, losing the credit out there or the rule
being switched on while they were out there, goes to standing ground beside the exit
portal. If there is none, the player goes to the Overworld spawn and the log says so.

**Who is exempt.** Creative and spectator players, holders of
`antispeedrun.bypass.anticheese`, and players with an `/asr bypass` grant. An End world
with no dragon battle holds nobody.

**Granting and revoking.** `/asr credit grant <player> dragon-fight` qualifies a player;
`/asr credit revoke <player> dragon-fight` removes the credit, and the next poll returns
them if they are outside. See [administration.md](administration.md#56-personal-credits).

**Turning it off.** `false` removes the personal requirement at the next `/asr reload`.
Credits already earned are kept, so switching it back on later does not hold anyone who
had qualified. The rule is independent of `block-gateway-pre-dragon`, which keeps holding
everyone until that world's first dragon dies, and of item progression and `boss-scaling`.

**Upgrading.** A `config.yml` without the key reads it as `true`, so the rule applies as
soon as the new version starts; add `outer-end-requires-dragon-fight: false` under
`anti-cheese` first to keep the outer End open. Nobody holds the credit for fights won
before the upgrade, because no contributor was recorded then. Grant it with
`/asr credit grant` to players who have already fought the dragon, or they will be held
until they help win another fight. An explicit `false` is never changed by an upgrade or a
reload.

### 4.10 `villager-progression`

| Key | Default | Notes |
| :--- | :--- | :--- |
| `gate-mending-trade` | `false` | When true, the Mending trade is refused until the player has earned `required-advancement`. |
| `required-advancement` | `minecraft:story/cure_zombie_villager` | Must not be blank while `gate-mending-trade` is true. |
| `hint` | `Cure a Zombie Villager (Zombie Doctor)` | Plain text. A warning is logged if you change `required-advancement` and leave the shipped hint. |

### 4.11 `custom-gates`

Restricts custom items, and blocks placed from them, to players who hold a permission.
Custom items are the ones another plugin hands out: a sword or a block that shares its
material with the vanilla item but carries its own identity. A material tier cannot tell
the two apart, so these rules match on that identity instead. They are permission gates,
not progression: no advancement or playtime unlocks them, and they stay on with
`item-progression.enabled: false`.

| Key | Default | Notes |
| :--- | :--- | :--- |
| `enabled` | `false` | When false, no rule is applied and rule problems are warnings. |
| `rules` | none | Named rules, below. Enabled with no rules logs a warning and gates nothing. |
| `rejection-message` | `<red>🔒 You do not have permission to {ACTION} <yellow>{ITEM}<red>.` | MiniMessage. `{ITEM}` is the item's name and `{ACTION}` is `pick up`, `take` or `use`. Shown on the action bar at most once per `item-progression.feedback-cooldown-seconds` for each rule and action. |

Each entry under `rules` is one rule. Its key names it in every message.

| Key | Required | Notes |
| :--- | :--- | :--- |
| `pdc-key` | yes | The persistent data key the custom-content plugin writes on the item, as `namespace:key` in lower case. The namespace is required. |
| `pdc-value` | no | The string the key must hold. Left out, the key matches with any value of any type. Given, only a string value equal to it matches. |
| `item-model` | no | The item's `item_model` component, as `namespace:path`. `minecraft:` is assumed when the namespace is left out. Left out, any model matches. |
| `permission` | yes | The permission a player needs. Holding or receiving the item never grants it. AntiSpeedrun does not declare it, so the server grants it to operators unless a permissions plugin sets it to false for them. |
| `restrict` | no | A list of `pickup`, `withdraw`, `use`, `place` and `break`. Left out, all five. |

An item that matches no rule is never restricted. An item that matches two rules, by
carrying two configured keys, needs the permission of each one that restricts the action.

```yaml
custom-gates:
  enabled: true
  rules:
    example-blade:
      pdc-key: "example:item_id"
      pdc-value: "example_blade"
      permission: "example.items.blade"
    example-lamp:
      pdc-key: "example:item_id"
      pdc-value: "example_lamp"
      item-model: "example:lamp"
      permission: "example.blocks.lamp"
      restrict: [place, break, use]
```

The names here are placeholders. Use the key and values your custom-content plugin
writes; its documentation, or `/data get entity @s SelectedItem` while holding the item,
shows them under `components."minecraft:custom_data".PublicBukkitValues`.

#### Identity

A rule reads the item's persistent data and, optionally, its `item_model`. Display names,
lore and custom model data are not read. Any player can rename an item in an anvil, so a
name proves nothing, and lore and custom model data are presentation values that unrelated
items can share. A persistent data key is written by the plugin that made the item and
cannot be set in survival.

#### What each restriction refuses

- `pickup`: picking the item up from the ground, whoever dropped it, including a thrown
  trident or a stuck arrow. Unlike the item tiers, a player cannot recover a protected item
  they dropped.
- `withdraw`: taking the item out of a container, a bundle, a crafting or workstation result,
  a trade, an armor stand, an item frame or an Allay.
- `use`: right-clicking with the item in either hand, hitting an entity or breaking a block
  with it, and equipping it. A block item clicked against a block is being placed, so it is
  governed by `place`, not `use`.
- `place`: placing the item as a block.
- `break`: breaking a block placed from the item, or placing another block over it.

A right-click on a block placed from the item is a `use` of that block. The block's own
interaction is refused, while the item in the player's hand still works, so they can build
against it. Changing the block with a tool (waxing, stripping, tilling) is also a `use`.

Pickup and withdrawal look inside bundles and container items such as shulker boxes, to four
levels deep, so a box holding a protected item is refused as a whole. Other items in an open
container stay accessible. `use` reads only the item itself: holding a box is not using its
contents.

The item restrictions show `rejection-message`. The block restrictions (`place`, `break`
and the use of a placed block) show a fixed line, "You do not have permission to
\<action\> this block."

#### What is never refused

- **Automation.** Hoppers, droppers, Allays collecting from the ground and any other move
  with no player acting are not acquisition. The rule applies when a player picks the item
  up or takes it out.
- **Getting rid of an item.** Dropping it, putting it in a container, bundle or item frame,
  or handing it to an Allay. A player who loses a permission keeps what they hold and can
  part with it, but cannot use or place it. Nothing is deleted or moved.
- **Another plugin's refusal.** A protection plugin that cancels an action keeps it cancelled.
  Holding a rule's permission never grants building or breaking rights.

#### Placed blocks

Placing a matching item records the block's position, its material and the ids of every
rule the item matched, in the chunk's persistent data. The record is kept even for players
who hold the permission or the bypass, so the block stays protected after it changes hands.
It survives unloads and restarts, moves with the block when a piston pushes it, and is
cleared whenever the block is broken, burned, exploded, decayed, flooded or otherwise
removed. A block found with a different material from the one recorded was replaced by
something the plugin did not see, and the stale record is ignored and cleared.

Only the rule ids are recorded. `break` and `use` are checked against the rules as they
stand at that moment, so adding `break` to a rule and reloading applies to recorded blocks
placed before the reload. A record whose rule was removed, or whose section is disabled,
restricts nothing.

A block is recorded only if its item matched a rule when it was placed. Blocks placed while
`enabled` was false, or before a rule for their item existed, have no record and stay
unrestricted after you enable the section or add the rule.

Because the record holds rule ids, renaming a rule releases every block placed under the old
name, and giving a new rule an old name puts the blocks placed under that name under the
new rule.

What the block drops is not changed. A vanilla block placed from a custom item drops the
vanilla item; restoring the custom identity on the drop is the custom-content plugin's job.

#### Bypass

`antispeedrun.bypass.custom` waives every rule. It is a child of `antispeedrun.bypass`, so
the full bypass includes it. `antispeedrun.bypass.items` and a temporary `/asr bypass`
grant do not waive custom gates, because these are permissions rather than progression.

#### Validation and reload

While `enabled` is true, any of the following stops the load: a missing or malformed
`pdc-key`, a malformed `item-model`, a blank `pdc-value` or `permission`, a permission
containing whitespace, an unknown or empty `restrict` entry, a value that is not a string,
and two rules that can match the same item (the same key, with no `pdc-value` or
`item-model` that tells them apart). Every problem is reported in one message that names
the rules. A reload keeps the running configuration; at startup the plugin does not enable.
While `enabled` is false the same problems are warnings, and no rule is kept.

Quote every value. YAML reads `007` as the number 7 and `yes` as true, so an unquoted value
would not be the text you wrote; it is refused rather than converted.

Rules apply from the next check after `/asr reload`, including to blocks already recorded
(see Placed blocks).
`/asr profile apply` replaces `config.yml` with a preset that has no `custom-gates` section,
so copy your rules back from the backup it takes.

#### Limitations

There is no direct integration with custom-content plugins in this version. A rule only
recognises what the plugin writes on the item, and AntiSpeedrun does not read that
plugin's own item registry or configuration.

## 5. Profiles

The four presets are `src/main/resources/profiles/<name>.yml`, and each is a complete
file. `CORE` is the fresh-install default: dimension gates and anti-cheese stay on,
while item and trim progression, boss scaling and the Mending trade gate are off.
Personal-action credits still apply to dimension gates. CORE keeps the complete
tier and trim rules so either feature can be enabled with its `enabled` key.
`SMP_STANDARD` keeps the previous item and trim gating behavior. Existing servers
keep their files; to adopt CORE, run `/asr profile apply CORE` (this backs up and
replaces the whole file). The differences among the other presets:

| Setting | `CASUAL` | `SMP_STANDARD` | `HARDCORE` |
| :--- | :--- | :--- | :--- |
| Nether gate | `story/smelt_iron` | `story/smelt_iron` | `story/smelt_iron`, `story/upgrade_tools`, 2 hours |
| Diamond tier | `story/iron_tools` | `story/iron_tools` | `story/iron_tools`, 2 hours |
| Nether tier | `story/enter_the_nether` | `story/enter_the_nether` | `story/enter_the_nether`, 2 hours |
| End gate | `nether/obtain_blaze_rod` | `story/mine_diamond`, `nether/obtain_blaze_rod`, `nether/find_fortress` | those three plus `story/enchant_item`, 10 hours |
| `item-progression.enabled` | `false` | `true` | `true` |
| `item-progression.feedback-cooldown-seconds` | 3 | 3 | 5 |
| Item tier playtime | 0 | 0 | 2 hours (diamond, nether), 10 hours (end, netherite) |
| `idle-reminder` | 20 s stand, 15 min cooldown | 15 s, 10 min | 15 s, 5 min |
| `anti-cheese.block-early-eye-throwing` | `false` | `true` | `true` |
| `villager-progression.gate-mending-trade` | `false` | `false` | `true` |
| `trim-progression.enabled` and the three locks (`block-unearned-template-duplication`, `block-unearned-smithing`, `block-wearing-unearned-trims`) | `false` | `true` | `true` |
| `trim-progression.gate-natural-trim-chests` | `false` | `false` | `true` |
| `boss-scaling.multi-dragon.enabled` | `false` | `true` | `true` |

Because a preset overwrites `config.yml`, apply one before you customize, not after.

## 6. Example: enable the Mending gate and add a time requirement to the End

```yaml
villager-progression:
  gate-mending-trade: true
  required-advancement: "minecraft:story/cure_zombie_villager"

dimension-gates:
  the_end:
    require-playtime-hours: 5.0
```

Run `/asr reload`. The reply says "Configuration reloaded" and shows the item gate
count, or reports warnings. To confirm the effect, run `/asr inspect <player>`: the
End line now lists hours of playtime still missing.
