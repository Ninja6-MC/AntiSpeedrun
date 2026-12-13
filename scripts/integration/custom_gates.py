"""Gameplay probes for the custom item and block gates (#308): a `custom-gates` rule over a test
item that carries a persistent data key, enforced on a real player on Paper and Folia.

The player is granted or denied the rule's permission through the probe plugin's attachment, so
every refusal has a control by the same player with the permission. The verdicts come from what
the server reports: the probe plugin's pickup, click, place and break lines, the container's
slots, the block in the world and the plugin's own custom block record, read by
`/asrprobe custom-block`. Waits poll for the state they need and fail when it does not come,
rather than sleeping a fixed time.

The module runs last because its final case restarts the server.
"""

import time

from harness import ProbeError
from probes import OVERWORLD, Probes

PROBES = ("custom_gates",)
RULE = "custom gates"

# The probe's own box, away from every other fixture.
BX, BY, BZ = 800, 100, 0
STAND = (BX + 0.5, BY, BZ + 0.5)
CHEST = (BX - 4, BY, BZ + 4)
HOPPER_CHEST = (BX + 4, BY, BZ + 4)
FLOOR = (BX + 3, BY - 1, BZ - 3)        # the floor block a protected block is placed on
PLACED = (FLOOR[0], BY, FLOOR[2])
PISTON_FROM = (BX - 4, BY, BZ - 4)       # pushed east by a piston one block west of it
BLAST = (BX - 8, BY, BZ - 8)

KEY = "asrprobe:relic"
PERMISSION = "asrprobe.relic"
RULE_ID = "probe_relic"
TAG = f'"minecraft:custom_data":{{PublicBukkitValues:{{"{KEY}":"relic"}}}}'
RELIC = f'id:"minecraft:amethyst_shard",count:1,components:{{{TAG}}}'
BLOCK = "white_wool"
SHULKER = ('id:"minecraft:shulker_box",count:1,components:{"minecraft:container":'
           f'[{{slot:0,item:{{{RELIC}}}}}]}}')
BUNDLE = f'id:"minecraft:bundle",count:1,components:{{"minecraft:bundle_contents":[{{{RELIC}}}]}}'
# The same block as a /give item argument.
GIVEN_BLOCK = f'minecraft:{BLOCK}[minecraft:custom_data={{PublicBukkitValues:{{"{KEY}":"relic"}}}}]'
ENTRY = f"minecraft:{BLOCK}:{RULE_ID}"
SECTION = ("custom-gates:\n"
           "  enabled: {enabled}\n"
           "  rules:\n"
           f"    {RULE_ID}:\n"
           f"      pdc-key: {KEY}\n"
           "      pdc-value: relic\n"
           f"      permission: {PERMISSION}\n")


def with_section(text, enabled):
    """config.yml with the probe's custom-gates section, replacing any earlier one."""
    head = text.split("\ncustom-gates:\n", 1)[0].rstrip("\n")
    return head + "\n\n" + SECTION.format(enabled=str(enabled).lower())


class CustomGateProbes(Probes):

    # ------------------------------------------------------------------ helpers

    def until(self, what, read, done, timeout=10):
        """Polls read() until done(value) holds and returns the value; fails with the last one."""
        deadline = time.monotonic() + timeout
        while True:
            value = read()
            if done(value):
                return value
            if time.monotonic() >= deadline:
                raise ProbeError(f"{what}: still {value!r} after {timeout}s")
            time.sleep(0.25)

    def allow(self, on):
        value = self.server.query(f"asrprobe permission {self.player} {PERMISSION} {'on' if on else 'off'}",
                                  r"ASRPROBE permission player=\S+ (?:node=\S+ value=(?P<value>\S+)|offline)")
        if value.group("value") != str(on).lower():
            raise ProbeError(f"{PERMISSION} did not turn {'on' if on else 'off'}: {value.group(0)}")

    def go(self, x, y, z, yaw=0, pitch=30):
        """Teleports the player and waits until the client stands there."""
        self.run(f"execute in {OVERWORLD} run tp {self.player} {x} {y} {z} {yaw} {pitch}")
        self.until(f"the player reaching {x} {y} {z}", lambda: self.client.request("state")["position"],
                   lambda at: abs(at[0] - x) < 0.6 and abs(at[1] - y) < 0.6 and abs(at[2] - z) < 0.6)

    def setblock(self, at, block):
        x, y, z = at
        self.run(f"execute in {OVERWORLD} run setblock {x} {y} {z} minecraft:air")
        if block != "air":
            self.run(f"execute in {OVERWORLD} run setblock {x} {y} {z} minecraft:{block}")

    def record(self, at):
        """(block material, recorded entry or "none") at a cell, as the server has them."""
        query = f"b{next(self._queries)}"
        match = self.server.query(f"asrprobe custom-block {OVERWORLD} {at[0]} {at[1]} {at[2]} {query}",
                                  rf"ASRPROBE custom-block query={query} (?:block=(?P<block>\S+) "
                                  r"entry=(?P<entry>\S+)|unknown)")
        if match.group("block") is None:
            raise ProbeError("the probe plugin could not read the custom block record")
        return match.group("block"), match.group("entry")

    def slots(self, at):
        query = f"s{next(self._queries)}"
        match = self.server.query(f"asrprobe container {OVERWORLD} {at[0]} {at[1]} {at[2]} {query}",
                                  rf"ASRPROBE container query={query} [^\r\n]*slots=(?P<slots>\S+)")
        return match.group("slots")

    def tidy(self):
        self.run(f"clear {self.player}")
        self.run(f"execute in {OVERWORLD} run kill @e[type=minecraft:item]")
        self.run(f"execute in {OVERWORLD} run kill @e[type=minecraft:tnt]")
        self.client.request("messages")

    def give(self, item, name):
        self.run(f"give {self.player} {item}")
        self.until(f"{name} reaching the client", lambda: self.count(name), lambda held: held >= 1)

    # ------------------------------------------------------------------ setup

    def prepare(self):
        for line in (f"gamemode survival {self.player}",
                     f"effect give {self.player} minecraft:resistance infinite 4 true",
                     f"effect give {self.player} minecraft:saturation infinite 0 true",
                     f"effect give {self.player} minecraft:regeneration infinite 4 true"):
            self.run(line)
        self.arena(OVERWORLD, BX, BY, BZ, half=12, height=8)
        self.tidy()
        self.go(*STAND)

    # ------------------------------------------------------------------ cases

    def pickup(self, label, item, name, allowed):
        """The player stands on one stack of item (SNBT) whose client name is name."""
        self.tidy()
        self.go(*STAND)
        mark = self.server.mark()
        self.run(f"execute in {OVERWORLD} run summon minecraft:item {STAND[0]} {BY} {STAND[2]} "
                 f"{{Item:{{{item}}},PickupDelay:0}}")
        if allowed:
            held = self.until(f"{label}: the pickup", lambda: self.count(name), lambda count: count >= 1)
            ground = self.near(OVERWORLD, *STAND, 3, "item", name)
            self.results.check(RULE, f"{label}: picked up", held == 1 and ground == 0,
                               f"in inventory {held}, on the ground {ground}")
            return
        refusal = self.server.wait_for(rf"ASRPROBE pickup player={self.player} item={name.upper()} "
                                       r"count=1 cancelled=true", 10, since=mark)
        held = self.count(name)
        ground = self.near(OVERWORLD, *STAND, 3, "item", name)
        self.results.check(RULE, f"{label}: refused and left on the ground", held == 0 and ground == 1,
                           f"{refusal.group(0).split('ASRPROBE ')[1]}, in inventory {held}, on the ground {ground}")

    def withdraw(self, items, gestures, allowed):
        """Opens a chest holding items, one (SNBT, material) per slot, and takes each out by its
        gesture: (label, slot, button, mode), a window click where mode 0 is a pick-up click, 1 a
        shift-click and 2 a number key. One check per gesture, on that slot as the server has it;
        a refusal also needs the server's cancelled click on that slot."""
        self.tidy()
        contents = ",".join(f"{{Slot:{slot}b,{item}}}" for slot, (item, _) in enumerate(items))
        self.setblock(CHEST, f"chest{{Items:[{contents}]}}")
        self.go(CHEST[0] + 0.5, BY, CHEST[2] + 2.5, 180, 30)
        self.seen(CHEST, "chest")
        opened = self.client.request("open_block", x=CHEST[0], y=CHEST[1], z=CHEST[2])
        if len(opened["slots"]) != len(items):
            raise ProbeError(f"the chest opened with {opened['slots']}")
        mark = self.server.mark()
        for _, slot, button, mode in gestures:
            self.client.request("window_click", slot=slot, button=button, mode=mode)
        self.client.request("close_window")
        left = self.slots(CHEST).split(",")
        suffix = "with" if allowed else "without"
        for label, slot, _, _ in gestures:
            material = items[slot][1]
            kept = f"{slot}:{material}:1" in left
            if allowed:
                self.results.check(RULE, f"{label}, {suffix} the permission: taken out", not kept,
                                   f"chest slots {left}")
            else:
                click = self.server.wait_for(rf"ASRPROBE click player={self.player} top=CHEST slot={slot} "
                                             rf"action=\S+ item={material} cancelled=true", 10, since=mark)
                self.results.check(RULE, f"{label}, {suffix} the permission: refused and kept in the chest",
                                   kept, f"{click.group(0).split('ASRPROBE ')[1]}, chest slots {left}")
        self.setblock(CHEST, "air")

    def place(self, allowed):
        self.tidy()
        self.setblock(PLACED, "air")
        self.give(GIVEN_BLOCK, BLOCK)
        self.go(PLACED[0] + 0.5, BY, PLACED[2] + 2.5, 180, 40)
        self.client.request("hold", item=BLOCK)
        mark = self.server.mark()
        self.client.request("use_block", x=FLOOR[0], y=FLOOR[1], z=FLOOR[2], face="up")
        if allowed:
            block, entry = self.until("the placed block's record", lambda: self.record(PLACED),
                                      lambda state: state[0] != "AIR" and state[1] != "none")
            self.results.check(RULE, "place with the permission: placed and recorded",
                               block == BLOCK.upper() and entry == ENTRY, f"block {block}, record {entry}")
        else:
            refusal = self.server.wait_for(self.event("place", PLACED), 10, since=mark)
            held = self.until("the refused block back in the inventory", lambda: self.count(BLOCK),
                              lambda count: count == 1)
            block, entry = self.record(PLACED)
            self.results.check(RULE, "place without the permission: refused, item kept",
                               block == "AIR" and entry == "none" and held == 1,
                               f"{refusal.group(0)}, block {block}, record {entry}, in inventory {held}")

    def event(self, kind, at):
        """The probe plugin's line for a refused place or break of the protected block at at."""
        return (rf"block-{kind} player={self.player} block=\w+ at={at[0]},{at[1]},{at[2]} "
                r"cancelled=true")

    def seen(self, at, name):
        """Waits until the client sees the block name at at, so it can act on it."""
        self.until(f"the client seeing {name} at {at}",
                   lambda: self.client.request("column", x=at[0], z=at[2], ymin=at[1], ymax=at[1])["names"][0],
                   lambda seen: seen == name)

    def dig(self, at):
        self.seen(at, BLOCK)
        self.client.request("hold", item=None)
        self.client.request("dig", x=at[0], y=at[1], z=at[2], ms=1500, timeout=20)

    def break_case(self, label, at, allowed):
        self.go(at[0] + 0.5, BY, at[2] + 2.5, 180, 40)
        mark = self.server.mark()
        self.dig(at)
        if allowed:
            block, entry = self.until(f"{label}: the block breaking", lambda: self.record(at),
                                      lambda state: state[0] == "AIR")
            self.results.check(RULE, f"{label}: broken and the record cleared", entry == "none",
                               f"block {block}, record {entry}")
        else:
            refusal = self.server.wait_for(self.event("break", at), 10, since=mark)
            block, entry = self.record(at)
            self.results.check(RULE, f"{label}: refused, block and record kept",
                               block == BLOCK.upper() and entry == ENTRY,
                               f"{refusal.group(0)}, block {block}, record {entry}")

    def recorded_block(self, at):
        """A protected block placed at at by the player, with the permission, and recorded."""
        self.allow(True)
        self.tidy()
        self.setblock(at, "air")
        self.give(GIVEN_BLOCK, BLOCK)
        self.go(at[0] + 0.5, BY, at[2] + 2.5, 180, 40)
        self.client.request("hold", item=BLOCK)
        self.client.request("use_block", x=at[0], y=at[1] - 1, z=at[2], face="up")
        self.until("the protected block's record", lambda: self.record(at),
                   lambda state: state == (BLOCK.upper(), ENTRY))
        self.allow(False)

    def hopper(self):
        self.tidy()
        x, y, z = HOPPER_CHEST
        self.setblock(HOPPER_CHEST, "chest")
        self.setblock((x, y + 1, z), f"hopper[facing=down]{{Items:[{{Slot:0b,{RELIC}}}]}}")
        moved = self.until("the hopper moving the relic", lambda: self.slots(HOPPER_CHEST),
                           lambda slots: slots != "empty")
        hopper = self.slots((x, y + 1, z))
        self.results.check(RULE, "a hopper moves a protected item: not blocked",
                           moved == "0:AMETHYST_SHARD:1" and hopper == "empty",
                           f"chest {moved}, hopper {hopper}")
        self.setblock((x, y + 1, z), "air")
        self.setblock(HOPPER_CHEST, "air")

    def piston(self):
        x, y, z = PISTON_FROM
        to = (x + 1, y, z)
        self.setblock(to, "air")
        self.recorded_block(PISTON_FROM)
        self.setblock((x - 1, y, z), "piston[facing=east]")
        self.setblock((x - 2, y, z), "redstone_block")
        moved = self.until("the piston pushing the protected block", lambda: self.record(to),
                           lambda state: state[0] == BLOCK.upper())
        source = self.record(PISTON_FROM)
        self.results.check(RULE, "a piston moves a protected block: the record moves with it",
                           moved[1] == ENTRY and source[1] == "none",
                           f"pushed-to {moved}, pushed-from {source}")
        self.break_case("break of a piston-moved protected block without the permission", to, False)
        self.allow(True)
        self.break_case("break of a piston-moved protected block with the permission", to, True)
        self.allow(False)
        for at in ((x - 2, y, z), (x - 1, y, z), to):
            self.setblock(at, "air")

    def explosion(self):
        x, y, z = BLAST
        # The arena's light blocks resist any blast; none may stand between the TNT and the block.
        self.run(f"execute in {OVERWORLD} run fill {x - 3} {y} {z - 3} {x + 3} {y + 3} {z + 3} "
                 "minecraft:air replace minecraft:light")
        self.recorded_block(BLAST)
        self.go(*STAND)
        self.run(f"execute in {OVERWORLD} run summon minecraft:tnt {x + 1.5} {y} {z + 0.5} {{fuse:0}}")
        block, entry = self.until("the explosion removing the protected block", lambda: self.record(BLAST),
                                  lambda state: state[0] != BLOCK.upper())
        self.results.check(RULE, "an explosion removes a protected block: the record is cleared",
                           block == "AIR" and entry == "none", f"block {block}, record {entry}")
        self.tidy()

    def progression_off(self):
        self.run(f"advancement revoke {self.player} everything")
        reply = self.server.query(f"asr credit revoke {self.player} all", r"Revoked |held none of ", timeout=15)
        self.reload()
        return reply

    def progression_on(self):
        self.run(f"advancement grant {self.player} everything")
        self.server.query(f"asr credit grant {self.player} all", r"Granted |already held ", timeout=15)
        self.reload()

    def disabled(self):
        """custom-gates.enabled false: nothing the section names is refused, and the item gate
        refuses what it refused with the section on."""
        self.recorded_block(PLACED)
        self.progression_off()
        try:
            self.pickup("item gate with custom gates on: a diamond, no progression",
                        'id:"minecraft:diamond",count:1', "diamond", False)
            self.reload(lambda text: with_section(text, False))
            self.pickup("custom gates off: the protected item without the permission", RELIC,
                        "amethyst_shard", True)
            self.break_case("custom gates off: break of a recorded block without the permission",
                            PLACED, True)
            self.pickup("item gate with custom gates off: a diamond, no progression",
                        'id:"minecraft:diamond",count:1', "diamond", False)
        finally:
            self.reload(lambda text: with_section(text, True))
            self.progression_on()

    def restart(self):
        self.recorded_block(PLACED)
        self.tidy()
        self.client.request("leave")
        self.server.restart(300)
        mark = self.server.mark()
        self.client.request("join", timeout=40)
        self.server.wait_for(rf"ASRPROBE join name={self.player}", 30, since=mark)
        block, entry = self.record(PLACED)
        self.results.check(RULE, "after a restart the placed protected block is still recorded",
                           block == BLOCK.upper() and entry == ENTRY, f"block {block}, record {entry}")
        self.client.request("messages")
        self.break_case("after a restart, break without the permission", PLACED, False)
        self.allow(True)
        self.break_case("after a restart, break with the permission", PLACED, True)
        self.allow(False)

    def custom_gates(self):
        with open(self.config_path, encoding="utf-8") as handle:
            original = handle.read()
        self.reload(lambda text: with_section(text, True))
        try:
            # Ground pickup.
            self.allow(False)
            self.pickup("pickup without the permission", RELIC, "amethyst_shard", False)
            self.allow(True)
            self.pickup("pickup with the permission", RELIC, "amethyst_shard", True)

            # Withdrawal by number key into hotbar slot 0, shift-click and a pick-up click.
            relics = [(RELIC, "AMETHYST_SHARD")] * 3
            gestures = (("withdraw by number key", 2, 0, 2), ("withdraw by shift-click", 1, 0, 1),
                        ("withdraw by click", 0, 0, 0))
            for allowed in (False, True):
                self.allow(allowed)
                self.withdraw(relics, gestures, allowed)

            # Nested in a shulker box and in a bundle.
            for allowed in (False, True):
                self.allow(allowed)
                suffix = "with" if allowed else "without"
                self.pickup(f"a shulker box holding the protected item, {suffix} the permission",
                            SHULKER, "shulker_box", allowed)
                self.pickup(f"a bundle holding the protected item, {suffix} the permission",
                            BUNDLE, "bundle", allowed)
                self.withdraw([(SHULKER, "SHULKER_BOX"), (BUNDLE, "BUNDLE")],
                              (("shift-click a shulker box holding the protected item out of a chest", 0, 0, 1),
                               ("shift-click a bundle holding the protected item out of a chest", 1, 0, 1)),
                              allowed)

            self.allow(False)
            self.hopper()

            # Place and break.
            self.place(False)
            self.allow(True)
            self.place(True)
            self.allow(False)
            self.break_case("break without the permission", PLACED, False)
            self.allow(True)
            self.break_case("break with the permission", PLACED, True)

            self.piston()
            self.explosion()
            self.disabled()
            self.restart()
        finally:
            self.reload(lambda text: original)
            self.allow(False)
            self.tidy()


def run_all(server, client, player, results, only=PROBES):
    if "custom_gates" not in only:
        return
    probes = CustomGateProbes(server, client, player, results)
    try:
        probes.prepare()
        probes.custom_gates()
    except ProbeError as error:
        results.check(RULE, "probe completed", False, str(error))
