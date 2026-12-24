#!/usr/bin/env python3
"""Run the real-server gameplay probes against one server jar and the AntiSpeedrun jar.

  python scripts/integration/run.py --server-jar paper.jar \
      --plugin-jar build/libs/AntiSpeedrun-<version>.jar \
      --probe-jar build/libs/AntiSpeedrunProbe.jar --client-version 1.21.11 --workdir run-probes

The server boots in a fresh <workdir>/server with only the plugins named here, a scripted player
joins as a non-operator, and each probe asserts on what the server reports. --deadline bounds the
whole run: when it passes, the server and the client are killed and the run fails. Whatever
happens, <workdir> keeps server/server.log, client.log and results.json (server build, plugin
version, every check and its evidence). The exit status is 0 only when every check passed.

The client speaks the protocols mineflayer supports. For a newer server, --via fetches the pinned
ViaVersion and ViaBackwards releases from Hangar into <workdir>/cache and installs them, so an
older --client-version can join.
"""

import argparse
import hashlib
import importlib.util
import json
import os
import re
import sys
import threading
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from harness import Client, ProbeError, Server  # noqa: E402
import anti_cheese  # noqa: E402
import outer_end  # noqa: E402
import dragon_respawn  # noqa: E402
import credits  # noqa: E402
import potions  # noqa: E402
import gates  # noqa: E402
import trims  # noqa: E402
import elytra  # noqa: E402
import shulkers  # noqa: E402
import evokers  # noqa: E402
import towers  # noqa: E402
import custom_gates  # noqa: E402
import presentation  # noqa: E402
from probes import Probes, Results, disable_natural_spawning  # noqa: E402

USER_AGENT = "AntiSpeedrun-CI/1.0 (+https://github.com/Ninja6-MC/AntiSpeedrun)"
# Pinned by version and SHA-256, as Hangar publishes them. Test servers only.
VIA = (
    ("ViaVersion-5.13.2.jar",
     "https://hangarcdn.papermc.io/plugins/ViaVersion/ViaVersion/versions/5.13.2/PAPER/ViaVersion-5.13.2.jar",
     "76868b1f77c0dfafe844120ff8048e26f899b21e3e8e1653111e4ffdff7cf67e"),
    ("ViaBackwards-5.13.2.jar",
     "https://hangarcdn.papermc.io/plugins/ViaVersion/ViaBackwards/versions/5.13.2/PAPER/ViaBackwards-5.13.2.jar",
     "160582b694ceb3353bcaec726bab11570c52b5349e5dec457f2ce8263c00dc85"),
)
PLAYER = "AsrProbe"
# Disposable worlds need the same natural structures on every run; --seed retains reproduction.
DEFAULT_SEED = "1"
# The gate probes run first: they set the player's progression case by case. The credit probes
# set the player's credits the same way, the trim probes its advancements, and the anti-cheese
# probes then grant every advancement and credit once and leave them so. The tower probes need
# the End's first fight and run before the anti-cheese probes win it. The outer End probes
# run next, in an End the anti-cheese probes have already loaded, and the respawn probes after
# them, because they leave a respawned fight behind. The custom gate probes run last, because
# their final case restarts the server.
#
# CI runs each suite as its own job on a fresh server, so a module may rely on an earlier one
# only inside its suite. A run without --suite plays every suite in this order on one server.
SUITES = {
    "progression": (presentation, gates, credits, potions),
    "endgame": (trims, elytra, shulkers, evokers, towers, anti_cheese, outer_end, dragon_respawn,
                custom_gates),
}
MODULES = tuple(module for suite in SUITES.values() for module in suite)
PROBES = tuple(name for module in MODULES for name in module.PROBES)
SERVER_BUILD = re.compile(r"This server is running (?P<build>[^\r\n]+)")
PLUGIN_VERSION = re.compile(r"Enabling AntiSpeedrun v(?P<version>\S+)")
PROBE_SERVER = re.compile(r"ASRPROBE server (?P<line>[^\r\n]+)")


def load_boot_smoke():
    path = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "boot-smoke.py")
    spec = importlib.util.spec_from_file_location("boot_smoke", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def fetch_pinned(cache, name, url, sha256):
    os.makedirs(cache, exist_ok=True)
    path = os.path.join(cache, name)
    if not os.path.exists(path):
        request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
        with urllib.request.urlopen(request, timeout=60) as response, open(path + ".part", "wb") as out:
            out.write(response.read())
        os.replace(path + ".part", path)
    with open(path, "rb") as handle:
        actual = hashlib.sha256(handle.read()).hexdigest()
    if actual != sha256:
        os.remove(path)
        raise ProbeError(f"{name}: expected SHA-256 {sha256}, got {actual}")
    return path


def enable_progression_fixture(text):
    """Opt in to the item and trim systems exercised by the gameplay probes."""
    for section in ("item-progression", "trim-progression"):
        text, changed = re.subn(rf"(?m)^({section}:\n  enabled:) (?:true|false)$",
                                r"\1 true", text, count=1)
        if changed != 1:
            raise ProbeError(f"missing {section}.enabled in the integration fixture")
    return text


def plugin_failures(log):
    """AntiSpeedrun errors, warnings about config.yml and stack traces anywhere in the log."""
    smoke = load_boot_smoke()
    return [message for pattern, message in smoke.FORBIDDEN if pattern.search(log)]


def main(argv=None):
    # Check details quote what the player was told, emoji included, whatever the console encoding.
    sys.stdout.reconfigure(errors="backslashreplace")
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--server-jar", required=True)
    parser.add_argument("--plugin-jar", required=True)
    parser.add_argument("--probe-jar", required=True)
    parser.add_argument("--client-version", required=True,
                        help="the protocol version the scripted player speaks, e.g. 1.21.11")
    parser.add_argument("--workdir", required=True)
    parser.add_argument("--via", action="store_true",
                        help="install the pinned ViaVersion and ViaBackwards on the server")
    parser.add_argument("--stationary-client", action="store_true",
                        help="suppress client movement packets for dispenser-only fixtures on newer servers")
    parser.add_argument("--java", default="java")
    parser.add_argument("--node", default="node")
    parser.add_argument("--memory", default="3G")
    parser.add_argument("--port", type=int, default=25599)
    parser.add_argument("--boot-timeout", type=int, default=300)
    parser.add_argument("--deadline", type=int, default=2400,
                        help="seconds the whole run may take (default: 2400; use a shorter bound for focused runs)")
    parser.add_argument("--label", default="server")
    parser.add_argument("--seed", default=DEFAULT_SEED,
                        help="the world seed (default: 1); override to reproduce another world's generation")
    selection = parser.add_mutually_exclusive_group()
    selection.add_argument("--probe", action="append", choices=PROBES,
                           help="run only this probe; repeatable (default: all)")
    selection.add_argument("--suite", choices=tuple(SUITES),
                           help="run only this suite's probes (default: every suite)")
    args = parser.parse_args(argv)
    if args.stationary_client and args.probe != ["dispensers"]:
        parser.error("--stationary-client requires exactly --probe dispensers")

    workdir = os.path.abspath(args.workdir)
    os.makedirs(workdir, exist_ok=True)
    results_path = os.path.join(workdir, "results.json")
    # A previous run's verdict must never be mistaken for this one's.
    if os.path.exists(results_path):
        os.remove(results_path)

    results = Results()
    summary = {"label": args.label, "client_version": args.client_version, "via": args.via,
               "requested_seed": args.seed, "suite": args.suite}
    plugins = [args.plugin_jar, args.probe_jar]
    server = Server(os.path.join(workdir, "server"), args.server_jar, plugins, java=args.java,
                    memory=args.memory, port=args.port,
                    properties={"level-seed": args.seed})
    client = Client("127.0.0.1", args.port, PLAYER, args.client_version,
                    os.path.join(workdir, "client.log"), node=args.node)
    if args.stationary_client:
        client.args += ["--stationary", "true"]
        summary["stationary_client"] = True
    expired = threading.Event()

    def abort():
        expired.set()
        for process in (client.process, server.process):
            if process is not None and process.poll() is None:
                process.kill()

    watchdog = threading.Timer(args.deadline, abort)
    watchdog.daemon = True
    watchdog.start()
    try:
        if args.via:
            plugins += [fetch_pinned(os.path.join(workdir, "cache"), *via) for via in VIA]
            server.plugins = plugins
        with server:
            server.wait_started(args.boot_timeout)
            summary["seed"] = int(server.query("seed", r"Seed: \[(-?\d+)\]").group(1))
            results.note(f"Gameplay world seed: {summary['seed']} (requested {args.seed}).")
            disable_natural_spawning(server)
            results.note("Natural mob spawning is off in every dimension.")
            # CORE ships both optional progression systems off; these probes exercise them.
            Probes(server, None, PLAYER, results).reload(enable_progression_fixture)
            with client:
                client.wait_event("spawn", 120)
                server.wait_for(rf"ASRPROBE join name={PLAYER}", 30)
                for module in SUITES[args.suite] if args.suite else MODULES:
                    module.run_all(server, client, PLAYER, results, args.probe or PROBES)
                client.request("quit", timeout=10)
    except Exception as error:  # noqa: BLE001 - any failure still writes results.json
        if expired.is_set():
            reason = "the run passed its deadline"
        elif isinstance(error, ProbeError):
            reason = str(error)
        else:
            reason = f"{type(error).__name__}: {error}"
        results.check("harness", "run completed", False, reason)
    finally:
        watchdog.cancel()
        client.close()
        server.stop()

    log = server.log()
    for name, pattern, group in (("server_build", SERVER_BUILD, "build"),
                                 ("plugin_version", PLUGIN_VERSION, "version"),
                                 ("probe_server", PROBE_SERVER, "line")):
        match = pattern.search(log)
        summary[name] = match.group(group) if match else None
    failures = plugin_failures(log)
    results.check("harness", "the server log shows no AntiSpeedrun error, config warning or stack trace",
                  not failures, "; ".join(failures) or "clean")
    summary["platform"] = server.platform
    summary["checks"] = results.checks
    summary["notes"] = results.notes
    summary["passed"] = results.passed
    with open(results_path, "w", encoding="utf-8") as handle:
        json.dump(summary, handle, indent=2)

    print(f"{args.label}: {summary['server_build']}; AntiSpeedrun {summary['plugin_version']}; "
          f"client {args.client_version}{' via ViaVersion' if args.via else ''}")
    failed = [check for check in results.checks if not check["passed"]]
    known = [check for check in results.checks if check.get("status") == "known-failure"]
    print(f"{len(results.checks) - len(failed)} of {len(results.checks)} checks passed"
          f"{f', {len(known)} of them known failures' if known else ''}.")
    for check in failed:
        print(f"::error::{args.label}: {check['rule']}: {check['check']} -- {check['detail']}")
    return 0 if results.passed else 1


if __name__ == "__main__":
    sys.exit(main())
