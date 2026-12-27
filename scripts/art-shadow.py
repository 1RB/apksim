#!/usr/bin/env python3
"""Compare a trusted offline APK on apksim and the optional ART engine.

Run from a checkout with both runtimes built. See docs/replay.md for the supported journey subset.
"""
import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
import contextlib
import json
import os
from pathlib import Path
import queue
import re
import secrets
import socket
import subprocess
import sys
import tempfile
import time

from shadow_steps import StepError, perform, snapshot, validate
from shadow_window import WindowError, actions

ROOT = Path(__file__).resolve().parents[1]
REPO = "aglose/apksim"
METRICS = ("footprintMb", "heapUsedMb", "cpuMs", "frames")


def classify(log):
    # Match fixed categories only. A guest can put arbitrary data in its log.
    with log.open("rb") as f:
        f.seek(max(0, log.stat().st_size - 65536))
        text = f.read()
    if b"--engine takes apksim or droidsim" in text or b"optional engine missing" in text:
        return "missing-engine"
    if b"[apksim] art: no classes.dex" in text:
        return "no-dex"
    for category in ("app", "content", "credentials", "graphics", "opengl", "view", "webkit", "widget"):
        if b"[apksim] art: Landroid/" + category.encode() + b"/" in text:
            return "android." + category
    if b"[apksim] art: Landroid/" in text:
        return "android"
    if b"[apksim] art: boot type " in text:
        return "boot-type"
    return "unknown"


def connect(proc, log, timeout):
    end = time.monotonic() + timeout
    with log.open("rb") as stream:
        output = b""
        while time.monotonic() < end:
            output += stream.read(65536)
            port = re.search(rb"^\[apksim\] control port (\d+)\s", output, re.M)
            frame = re.search(rb"^\[apksim\] first-frame\s+(\d+) ms", output, re.M)
            if port and frame:
                break
            if proc.poll() is not None or len(output) > 4 * 1024 * 1024:
                raise ConnectionError
            time.sleep(.03)
        else:
            raise TimeoutError
    sock = socket.create_connection(("127.0.0.1", int(port[1])), timeout=timeout)
    return sock, int(frame[1])


@contextlib.contextmanager
def engine(args, name, directory, summary):
    token = directory / "token"
    secret = secrets.token_hex(32)
    token.write_text(secret)
    log = directory / "runtime.log"
    launcher = args.art_launcher if name == "art" else args.launcher
    cmd = [launcher, "--engine", name, "--headless", "--no-network", "--no-autofill",
           "--fresh", "--control", "auto", "--control-token-file", token]
    if args.activity:
        cmd.extend(["--activity", args.activity])
    env = dict(os.environ, APKSIM_HOME=str(directory), APKSIM_NO_DEFAULTS="1", APKSIM_NO_PIN="1",
               APKSIM_NO_TRAIN="1", APKSIM_STANDBY="0", APKSIM_DEVICE_PROFILE="")
    with log.open("wb") as output:
        proc = subprocess.Popen([*cmd, args.apk], stdin=subprocess.DEVNULL, stdout=output,
                                stderr=subprocess.STDOUT, env=env)
    try:
        sock, summary["firstFrameMs"] = connect(proc, log, args.start_timeout)
        with sock, sock.makefile("rb") as reader:
            sock.settimeout(args.timeout)

            def control(line):
                if "\r" in line or "\n" in line:
                    raise ValueError("expected one command")
                sock.sendall((line + "\n").encode())
                reply = reader.readline(4 * 1024 * 1024)
                if not reply.endswith(b"\n"):
                    raise ConnectionError
                return reply.decode(errors="replace").strip()

            if control("auth " + secret) != "ok":
                raise ConnectionError
            if name == "art" and "engine=art" not in control("stats").split():
                raise ConnectionError
            yield control
            # The default runtime exits before acknowledging quit.
            sock.sendall(b"quit\n")
        proc.wait(timeout=3)
        if proc.returncode:
            raise ConnectionError
    except (OSError, subprocess.TimeoutExpired):
        with contextlib.suppress(subprocess.TimeoutExpired):
            proc.wait(timeout=.2)
        if proc.returncode is not None:
            summary["exit"] = proc.returncode
            if name == "art" and proc.returncode == 2:
                summary["category"] = classify(log)
        raise
    finally:
        if proc.poll() is None:
            proc.kill()
            proc.wait()


def pixels(control, directory):
    from PIL import Image
    shot = directory / "frame.png"
    if control("shot " + str(shot)) != "ok":
        raise OSError
    with Image.open(shot) as im:
        sample = im.convert("RGB").resize((32, 64)).tobytes()
    shot.unlink()
    return sample


def observe(control, directory, args, summary):
    activity, labels = snapshot(control)
    image = pixels(control, directory) if args.visual else None
    stats = dict(re.findall(r"\b(\w+)=(-?\d+)\b", control("stats")))
    for key in METRICS:
        if key in stats and int(stats[key]) >= 0:
            summary[key] = int(stats[key])
    if "footprintMb" in summary:
        summary["peakSampleMb"] = max(summary.get("peakSampleMb", 0), summary["footprintMb"])
    return activity, labels, image


def changes(before, after):
    # A constant extra window title should not hide a later change in app behaviour.
    a, b = set(before[1]), set(after[1])
    return before[0] != after[0], a - b, b - a


def compare(primary, shadow):
    result = {"compared": 0, "matched": 0, "differences": 0}
    for i, (left, right) in enumerate(zip(primary, shadow)):
        result["compared"] += 1
        fields = [field for field, a, b in zip(("activity", "labels"), left, right) if a != b]
        if left[2] is not None:
            # Advisory only. The two renderers use different fonts and Material styles.
            delta = sum(abs(a - b) for a, b in zip(left[2], right[2])) / (255 * len(left[2]))
            if delta > .05:
                result.setdefault("firstVisualDifference", i)
                result["visualDifferences"] = result.get("visualDifferences", 0) + 1
        if i and changes(primary[i - 1], left) != changes(shadow[i - 1], right):
            result.setdefault("firstTransitionDifference", i)
            result["transitionDifferences"] = result.get("transitionDifferences", 0) + 1
        if fields:
            if "firstDifference" not in result:
                first = result["firstDifference"] = {"step": i, "fields": fields}
                if "labels" in fields:
                    a, b = Counter(left[1]), Counter(right[1])
                    first["primaryOnly"] = sum((a - b).values())
                    first["artOnly"] = sum((b - a).values())
            result["differences"] += 1
        else:
            result["matched"] += 1
    return result


def run(args, name, steps, observations, summary, publish=None):
    summary.update(status="starting", completed=0, step=0)
    try:
        with tempfile.TemporaryDirectory(prefix="apksim-shadow-") as tmp:
            directory = Path(tmp).resolve()
            with engine(args, name, directory, summary) as control:
                summary["status"] = "running"
                observations.append(observe(control, directory, args, summary))
                if args.interactive and name == "apksim":
                    steps = actions(control, directory)
                for step in steps:
                    summary["step"] = summary["completed"] + 1
                    validate(step)
                    summary["action"] = step["do"]
                    start = time.monotonic()
                    perform(control, step, args.timeout)
                    duration = round((time.monotonic() - start) * 1000)
                    summary["slowestStepMs"] = max(duration, summary.get("slowestStepMs", 0))
                    observations.append(observe(control, directory, args, summary))
                    summary["completed"] += 1
                    summary.pop("action")
                    if publish:
                        publish(step)
                summary["status"] = "ok"
        summary.pop("step")
    except WindowError as error:
        print(error, file=sys.stderr)
        summary["status"] = "window-unavailable"
    except StepError as error:
        summary["status"] = str(error)
    except (TimeoutError, socket.timeout, subprocess.TimeoutExpired):
        summary["status"] = "timeout"
    except OSError:
        code = summary.get("exit")
        summary["status"] = {2: "rejected", 10: "guest-exception", 124: "timeout"}.get(
            code, "launch-failed" if summary["status"] == "starting" else "interrupted")


def shadow(args, steps):
    primary, candidate = [], []
    report = {"version": 1, "mode": "live" if args.live else "deferred",
              "apksim": {}, "art": {}, "visual": args.visual}
    # Only actions that completed on the primary reach ART. A broken shadow must never
    # block input or interrupt the primary. Keep the actions in memory for deferred mode.
    pending = queue.Queue()

    def replay():
        run(args, "art", iter(pending.get, None), candidate, report["art"])

    with ThreadPoolExecutor(max_workers=1) as pool:
        worker = pool.submit(replay) if args.live else None
        try:
            run(args, "apksim", steps, primary, report["apksim"], pending.put)
        finally:
            pending.put(None)
        if worker:
            worker.result()
        elif primary:
            replay()
        else:
            report["art"]["status"] = "skipped"
    report.update(compare(primary, candidate))
    return report


def send(report):
    # The only outbound path. Show the same freshly built, allowlisted data that gh receives.
    body = json.dumps(report, indent=2)
    print(f"Public issue on github.com/{REPO}\n{body}", file=sys.stderr)
    print("Type publish to submit this public issue.", file=sys.stderr)
    if not sys.stdin.isatty() or input() != "publish":
        print("No issue sent.", file=sys.stderr)
        return
    reason = report["art"].get("category", report["art"]["status"])
    if reason == "ok" and report["differences"]:
        reason = " and ".join(report["firstDifference"]["fields"]) + " differ"
    title = "ART shadow comparison: " + reason
    subprocess.run(["gh", "issue", "create", "--repo", REPO, "--title", title, "--body-file", "-"],
                   text=True, input="```json\n" + body + "\n```\n", check=True, stdout=sys.stderr)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("apk", type=Path, help="trusted local APK")
    p.add_argument("--launcher", type=Path, default=ROOT / "apksim", help="path to the apksim launcher")
    p.add_argument("--art-launcher", type=Path, help="separate apksim launcher with --engine art")
    p.add_argument("--activity")
    mode = p.add_mutually_exclusive_group()
    mode.add_argument("--journey", type=Path, help="journey.json to run from a clean launch")
    mode.add_argument("--interactive", action="store_true", help="drive the primary in a Tk window")
    p.add_argument("--live", action="store_true", help="run ART alongside the primary instead of afterwards")
    p.add_argument("--visual", action="store_true", help="also compare downsampled screenshots (Pillow)")
    p.add_argument("--start-timeout", type=int, default=60)
    p.add_argument("--timeout", type=int, default=5, help="seconds per control read or expectation")
    p.add_argument("--out", type=Path, help="save the JSON report to a new file")
    p.add_argument("--send", action="store_true", help="preview and confirm a public GitHub issue via gh")
    args = p.parse_args()
    args.apk, args.launcher = args.apk.resolve(), args.launcher.resolve()
    args.art_launcher = (args.art_launcher or args.launcher).resolve()
    if not args.apk.is_file() or any(not path.is_file() or not os.access(path, os.X_OK)
                                     for path in (args.launcher, args.art_launcher)):
        p.error("expected a local APK and an executable apksim launcher")
    if not 1 <= args.timeout <= 300 or not 1 <= args.start_timeout <= 600:
        p.error("expected --timeout 1..300 and --start-timeout 1..600")
    if args.activity is not None and not re.fullmatch(r"[a-zA-Z0-9_.$/]+", args.activity):
        p.error("expected an activity class name")
    if args.visual:
        try:
            from PIL import Image
        except ImportError:
            p.error("--visual requires Pillow")
    steps = []
    if args.journey:
        try:
            steps = json.loads(args.journey.read_text(encoding="utf-8"))["steps"]
            if not isinstance(steps, list) or not steps:
                raise ValueError
            for step in steps:
                validate(step)
        except (ValueError, OSError, KeyError, TypeError, StepError):
            p.error("invalid or unsupported journey, see docs/replay.md")
    report = shadow(args, steps)
    if report["art"].get("category") == "missing-engine":
        print("Build the optional ART runtime or point --art-launcher at a checkout with ART.", file=sys.stderr)
    encoded = json.dumps(report, indent=2)
    print(encoded, flush=True)
    if args.out:
        try:
            with args.out.open("x", encoding="utf-8") as f:
                f.write(encoded + "\n")
        except OSError:
            p.error("cannot create report (choose a new file)")
    if args.send:
        try:
            send(report)
        except (OSError, EOFError, subprocess.CalledProcessError):
            p.error("could not confirm GitHub issue creation")
    if report["apksim"]["status"] != "ok":
        return 2
    return int(report["art"]["status"] != "ok" or report["differences"] > 0)


if __name__ == "__main__":
    sys.exit(main())
