#!/usr/bin/env python3
"""Exercise the standalone DEX VM, both launchers and optionally the existing idle footprint budget.

Run scripts/build-art.sh or scripts/build-art.ps1 first. --compare N needs a working default Linux or Mac runtime.
"""
import argparse
import json
import os
import platform
from pathlib import Path
import re
import runpy
import socket
import statistics
import struct
import subprocess
import tempfile
import time
import zipfile

ROOT = Path(__file__).resolve().parents[1]
JAR = ROOT / "work/art.jar"
FOCUS = ROOT / "testapks/focus-fixture/focus-fixture.apk"
KEYBOARD = ROOT / "testapks/keyboard-fixture/keyboard-fixture.apk"
LOCALE = ROOT / "testapks/locale-fixture/locale-fixture.apk"
COMPOSE = ROOT / "testapks/composeapp/app/build/outputs/apk/debug/app-debug.apk"


def check(condition, detail):
    if not condition:
        raise AssertionError(detail)


def test_jar(tmp):
    with zipfile.ZipFile(JAR) as jar:
        sqlite = "dev/apksim/art/Sqlite.class" in jar.namelist()
        for name in jar.namelist():
            check(name.startswith(("META-INF/", "dev/")), name)
            check("Translator" not in name and "robolectric" not in name, name)
    jdk = os.getenv("APKSIM_JDK") or os.getenv("JAVA_HOME")
    if not jdk and os.name != "nt" and (ROOT / "work/jdk.path").exists():
        jdk = (ROOT / "work/jdk.path").read_text().strip()
    java, javac = [str(Path(jdk, "bin", x)) if jdk else x for x in ("java", "javac")]
    sources = list((ROOT / "art/test").rglob("*.java"))
    subprocess.run([javac, "--release", "17", "-encoding", "UTF-8", "-cp", JAR, "-d", tmp, *sources], check=True)
    tests = ["ArmCpuTest", "ArmElfTest", "ArmJniTest", "StartupApiTest", "InterpreterTest", "FrameworkTest", "GuestFilesTest", "ResourcesTest", "ThreadTest", "GraphicsTest"]
    if COMPOSE.exists():
        tests.append("TimerTest")
    if sqlite:
        tests.append("DatabaseTest")
        if COMPOSE.exists():
            tests.append("ComposeTest")
    for test in tests:
        extra = [COMPOSE] if test in ("FrameworkTest", "GuestFilesTest", "ComposeTest", "TimerTest", "DatabaseTest") and COMPOSE.exists() else []
        subprocess.run([java, "@art/jvm.options", "-Djava.awt.headless=true", "-cp", os.pathsep.join(map(str, [JAR, tmp])),
                        "dev.apksim.art." + test, *extra], check=True, timeout=90)
    if sqlite and COMPOSE.exists():
        with zipfile.ZipFile(COMPOSE) as apk:
            if "lib/arm64-v8a/libdepjavaparent.so" in apk.namelist():
                subprocess.run([java, "@art/jvm.options", "-Djava.awt.headless=true",
                                "-cp", os.pathsep.join(map(str, [JAR, tmp])), "dev.apksim.art.ComposeTest",
                                COMPOSE, "--translate-arm64"], check=True, timeout=90)
    return sqlite


def launch(command, apk, tmp, *, idle=0, cycles=0, home=False):
    log = tmp / "launch.log"
    token = tmp / "test token"
    secret = "private-control-check"
    token.write_text(secret)
    args = ["--no-network", "--headless", "--control", "auto", "--timeout", str(max(180, cycles * 6)) if cycles else "60"]
    if not idle:
        args += ["--activity", ".Main", "--control-token-file", token]
    env = dict(os.environ, APKSIM_T0=str(int(time.time() * 1000)), APKSIM_STANDBY="0",
               APKSIM_NO_DEFAULTS="1", APKSIM_DEVICE_PROFILE="")
    with log.open("wb") as out:
        p = subprocess.Popen([*command, *args, apk], stdout=out, stderr=subprocess.STDOUT, env=env)
    try:
        deadline = time.monotonic() + 60
        while True:
            lines = log.read_text(errors="replace")
            port = re.search(r"control port (\d+)", lines)
            frame = re.search(r"first-frame\s+(\d+) ms", lines)
            if port and frame:
                break
            check(p.poll() is None and time.monotonic() < deadline, lines)
            time.sleep(0.05)
        endpoint = ("127.0.0.1", int(port[1]))
        if idle:
            time.sleep(idle)
        else:
            with socket.create_connection(endpoint, 10) as client:
                client.sendall(b"GET / HTTP/1.1\r\n")
                check(not client.recv(4096), "control accepted HTTP")
            with socket.create_connection(endpoint, 10) as client:
                client.sendall(b"quit\n")
                check(b"error" in client.recv(4096), "unauthenticated quit")
        with socket.create_connection(endpoint, 10) as client, client.makefile("rw", encoding="utf-8") as f:
            def send(line, expect):
                f.write(line + "\n")
                f.flush()
                reply = f.readline().strip()
                check(expect in reply, (line, expect, reply))
                return reply

            if not idle:
                send("auth " + secret, "ok")
                send("checked ping", "ok pong")
                send("checked unsupported", "failed ")
                send("nodes", "ime: not checked")
                send("type two words", "ok")
                send("nodes", "two words")
                send("keyboard soft on", "software keyboard on")
                send("keyboard show", "showing")
                send("tap-text Check keyboard", "tapped")
                send("nodes", "ime: visible=true")
                send("tap-text Hide keyboard", "tapped")
                time.sleep(0.8)
                send("nodes", "ime: visible=false")
            stats = send("stats", "footprintMb=")
            if idle and apk == COMPOSE:
                send("nodes", "FAB clicks: 0" if home else "Stack 1: 0 taps")
            fields = dict(re.findall(r"(\w+)=(-?\d+)", stats))
            for key in ("frames", "footprintMb", "pid"):
                check(int(fields[key]) > 0, stats)
            for key in ("heapUsedMb", "cpuMs"):
                check(int(fields[key]) >= 0, stats)
            if "art" in command:
                check("engine=art" in stats and int(fields["instructions"]) > 0, stats)
            if cycles:
                print("before navigation", stats, flush=True)
                for n in range(1, cycles + 1):
                    if home:
                        send("checked tap-text Add", "ok tapped")
                        send("checked tap-text Save Item 1", "ok tapped")
                        send("nodes", "Saved 1")
                        send("checked tap-text Saved", "ok tapped")
                        send("nodes", "Saved 0")
                        send("checked tap-text Trips", "ok tapped")
                        before, after = ("Italian", "Roman") if n % 2 else ("Roman", "Italian")
                        send("nodes", f"Packing for {before} vacation")
                        send("checked tap-text Rename", "ok tapped")
                        send("nodes", f"Packing for {after} vacation")
                        send("checked tap-text Home", "ok tapped")
                        send("checked tap-text More options", "ok tapped")
                        send("checked tap-text About", "ok tapped")
                        send("nodes", "About ComposeApp")
                        send("checked tap-text Close", "ok tapped")
                        send("nodes", f'FAB clicks: {n}"')
                        if n % 25 == 0:
                            print("after", n, "home cycles", send("stats", "engine=art"), flush=True)
                        continue
                    send("checked tap-text Tap 1", "ok tapped")
                    send("checked recreate", "ok ")
                    send("checked tap-text Deeper", "ok tapped")
                    send("checked back", "ok ")
                    send("nodes", f"Stack 1: {n} taps")
                print("after", cycles, "cycles", send("stats", "engine=art"), flush=True)
                time.sleep(32)  # Include the interpreter's idle trim cooldown.
                end = send("stats", "engine=art")
                print("idle after navigation", end, flush=True)
                cooled = dict(re.findall(r"(\w+)=(-?\d+)", end))
                check(int(cooled["frames"]) > int(fields["frames"]), "no navigation frames")
                check(0 < int(cooled["footprintMb"]) <= int(fields["footprintMb"]) + 32,
                      "idle footprint grew by more than the 32 MiB trim threshold")
            send("quit", "ok" if "art" in command else "")
        check(p.wait(15) == 0, log.read_text(errors="replace"))
        return int(frame[1]), int(fields["footprintMb"]), int(fields["heapUsedMb"])
    finally:
        if p.poll() is None:
            p.terminate()
            p.wait(15)


def bad_inputs(cmd, tmp):
    for flags in (["--translate-arm64"], ["--allow-native", "--no-network"], ["--instrument", FOCUS], ["--activity", "Missing"], ["--device", "unsupported"],
                  ["--control-token-file", tmp / "test token"], ["--timeout", "0"]):
        result = subprocess.run([*cmd, "--headless", *flags, FOCUS], capture_output=True, timeout=30)
        check(result.returncode == 2, (flags, result.stderr))
    with zipfile.ZipFile(FOCUS) as z:
        manifest, original = z.read("AndroidManifest.xml"), z.read("classes.dex")
    for offset, value in [(4, b"099\0"), (56, struct.pack("<I", 0x7fffffff))]:
        dex = bytearray(original)
        dex[offset:offset + 4] = value
        apk = tmp / "broken input.apk"
        with zipfile.ZipFile(apk, "w", zipfile.ZIP_DEFLATED) as z:
            z.writestr("AndroidManifest.xml", manifest)
            z.writestr("classes.dex", dex)
        result = subprocess.run([*cmd, "--headless", "--exit-after-first-frame", apk], capture_output=True, timeout=30)
        check(result.returncode == 2 and b"bad DEX header" in result.stderr, result.stderr)
    result = subprocess.run([*cmd, "--headless", "--timeout", "1", FOCUS], capture_output=True, timeout=30)
    check(result.returncode == 124, result.stderr)


def compare(tmp, runs, sqlite, min_saving):
    # Same metric and tolerance as the idle check. There is no standby and no meaningful warm mode.
    config = json.loads((ROOT / "scripts/footprint-gate.json").read_text())
    gate = runpy.run_path(str(ROOT / "scripts/startup-gate.py"))
    metric = "idle footprint"
    budget = config["metrics"][metric]
    cases = [(FOCUS, None), (KEYBOARD, None)]
    if COMPOSE.exists():
        cases.append((COMPOSE, "SecondActivity"))
        if sqlite:
            cases.append((COMPOSE, "MainActivity"))
    for apk, activity in cases:
        label = activity or apk.name
        options = ["--activity", activity] if activity else []
        commands = [[str(ROOT / "apksim"), *options, "--engine", engine] for engine in ("apksim", "art")]
        for cmd in commands:
            subprocess.run([*cmd, "--headless", "--no-network", "--exit-after-first-frame", apk],
                           check=True, timeout=60, env=dict(os.environ, APKSIM_STANDBY="0",
                                                          APKSIM_NO_DEFAULTS="1", APKSIM_DEVICE_PROFILE=""))
        samples = {"apksim": [], "art": []}
        for i in range(runs):
            for cmd in commands[::1 if i % 2 == 0 else -1]:
                sample = launch(cmd, apk, tmp, idle=gate["MEMORY_HOLD"], home=activity == "MainActivity")
                samples[cmd[-1]].append(sample)
                print(label, cmd[-1], "first-frame ms, idle footprint MiB, heap MiB", sample, flush=True)
        medians = {e: list(map(statistics.median, zip(*s))) for e, s in samples.items()}
        print(label, "medians", medians, flush=True)
        pairs = {side: {"memory": {metric: [sample[1] for sample in samples[engine]]}}
                 for side, engine in (("base", "apksim"), ("head", "art"))}
        row, = gate["judge"]({metric: budget}, pairs, config["alpha"])
        print(label, metric, row, flush=True)
        check(row["head_median"] <= row["limit"], f"{label} exceeds {row['limit']:.1f} MiB")
        if min_saving is not None:
            check(row["head_median"] <= row["base_median"] * (1 - min_saving / 100),
                  f"{label} saved less than {min_saving}% idle memory")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--windows", metavar="SHELL")
    parser.add_argument("--compare", type=int, metavar="PAIRS")
    parser.add_argument("--cycles", type=int, help="repeat recreation, navigation and Back on the Compose sample's SecondActivity")
    parser.add_argument("--compose-cycles", type=int, help="repeat Home, saved places, Trips, SQLite writes and dialogs")
    parser.add_argument("--min-saving", type=float, help="also require this percent idle footprint reduction for each pair of medians")
    args = parser.parse_args()
    if args.min_saving is not None and (not args.compare or not 0 <= args.min_saving < 100):
        parser.error("--min-saving needs --compare and a percentage in [0, 100)")
    os.chdir(ROOT)
    launcher = ([args.windows, "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", str(ROOT / "apksim.ps1")]
                if args.windows else [str(ROOT / "apksim")])
    with tempfile.TemporaryDirectory(dir=ROOT / "work", prefix="art checks ") as temp:
        tmp = Path(temp)
        sqlite = test_jar(tmp)
        cmd = [*launcher, "--engine", "art"]
        arm = ROOT / "testapks/arm64-fixture/arm64-fixture.apk"
        automatic = platform.system() in ("Linux", "Windows") and platform.machine().lower() in ("amd64", "x86_64")
        flags = [] if automatic else ["--translate-arm64"]
        result = subprocess.run([*cmd, "--headless", "--allow-native", *flags, "--exit-after-first-frame", arm],
                                capture_output=True, timeout=60)
        check(result.returncode == 0 and b"interpreting ARM64" in result.stderr
              and b"first-frame" in result.stderr, result.stderr)
        shot = tmp / "focus screen.png"
        subprocess.run([*cmd, "--headless", "--exit-after-first-frame", "--shot", shot, FOCUS], check=True, timeout=60)
        data = shot.read_bytes()
        check(data[:8] == b"\x89PNG\r\n\x1a\n" and struct.unpack(">II", data[16:24]) == (822, 1782), "phone screenshot")
        print("keyboard first-frame ms, footprint MiB, heap MiB", launch(cmd, KEYBOARD, tmp))
        for tag, greeting in [("pt-BR", "Oi"), ("en-US", "Hello")]:
            result = subprocess.run([*cmd, "--headless", "--locale", tag, LOCALE], capture_output=True, text=True, timeout=30)
            check(result.returncode == 0 and f"default={tag} configuration={tag} greeting={greeting}" in result.stderr
                  and f"system={tag}" in result.stderr, result.stderr)
        bad_inputs(cmd, tmp)
        if args.windows:
            print("focus first-frame ms, idle footprint MiB, heap MiB", launch(cmd, FOCUS, tmp, idle=6))
        if args.cycles is not None:
            check(args.cycles > 0 and COMPOSE.exists(), "--cycles needs the debug Compose sample APK and a positive count")
            launch([*cmd, "--activity", "SecondActivity"], COMPOSE, tmp, idle=6, cycles=args.cycles)
        if args.compose_cycles is not None:
            check(args.compose_cycles > 0 and sqlite and COMPOSE.exists(),
                  "--compose-cycles needs the debug Compose APK, JDK 22+ SQLite adapter and a positive count")
            launch(cmd, COMPOSE, tmp, idle=6, cycles=args.compose_cycles, home=True)
        if args.compare is not None:
            check(not args.windows and args.compare > 0, "--compare needs the local default engine and a positive count")
            compare(tmp, args.compare, sqlite, args.min_saving)
    print("art engine checks passed")


if __name__ == "__main__":
    main()
