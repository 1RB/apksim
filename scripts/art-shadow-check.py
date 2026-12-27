#!/usr/bin/env python3
"""Run the comparison end to end against two local control servers. No APK, display or GitHub needed."""
import contextlib
import io
import json
import os
from pathlib import Path
import runpy
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

SCRIPT = Path(__file__).with_name("art-shadow.py")


def serve():
    import socket
    import time

    def option(name):
        return sys.argv[sys.argv.index(name) + 1]

    for flag in ("--no-network", "--no-autofill", "--fresh", "--headless"):
        assert flag in sys.argv
    assert "--allow-native" not in sys.argv
    folder = Path(os.environ["APKSIM_HOME"])
    token = Path(option("--control-token-file"))
    assert folder == token.parent and option("--control") == "auto"
    kind = option("--engine")
    art = kind == "art"
    mode = os.environ["SCENARIO"]
    with Path(sys.argv[-1]).open("a") as events:
        def record(message):
            print(kind, message, file=events, flush=True)

        record("start")
        if art and mode == "crash":
            print("private app exception", file=sys.stderr)
            sys.exit(10)
        server = socket.socket()
        server.bind(("127.0.0.1", 0))
        server.listen()
        print("[apksim] control port", server.getsockname()[1])
        print("[apksim] first-frame 100 ms", flush=True)
        sock, _ = server.accept()
        stream = sock.makefile("rw")
        assert stream.readline().strip() == "auth " + token.read_text()
        print("ok", file=stream, flush=True)
        text = "initial"
        for line in stream:
            cmd = line.strip()
            if cmd == "quit":
                record("quit")
                return
            if cmd == "nodes":
                reply = f'[0,0,100,200] field text="{text}" ;'
            elif cmd == "activity":
                reply = "privateActivity"
            elif cmd == "stats":
                reply = f"engine={kind} pid=987654 frames=2 heapUsedMb=3 footprintMb=45 cpuMs=-1"
            elif cmd == "type privateText":
                record("type")
                if art and mode == "timeout":
                    time.sleep(15)
                text = "different" if art and mode == "diverge" else "privateText"
                reply = "ok"
            elif cmd.startswith("settle "):
                reply = "settled in 100 ms"
            else:
                raise AssertionError
            print(reply, file=stream, flush=True)


class ShadowTest(unittest.TestCase):
    def run_session(self, mode, *options):
        with tempfile.TemporaryDirectory(prefix="shadow checks ") as tmp:
            path = Path(tmp)
            launcher = path / "launcher"
            launcher.write_text(f'#!/bin/sh\nexec "{sys.executable}" "{Path(__file__).resolve()}" --fake "$@"\n')
            launcher.chmod(0o700)
            apk = path / "private.apk"
            apk.touch()
            journey = path / "journey.json"
            journey.write_text(json.dumps({"steps": [{"do": "type", "text": "privateText"}]}))
            out = path / "out.json"
            result = subprocess.run([sys.executable, SCRIPT, "--launcher", launcher, "--journey", journey,
                                     "--timeout", "1", "--out", out, apk, *options], capture_output=True,
                                    stdin=subprocess.DEVNULL, text=True, timeout=12, env=dict(os.environ, SCENARIO=mode))
            self.assertEqual(result.returncode, int(mode != "match"), result.stderr + result.stdout)
            report = json.loads(result.stdout)
            self.assertEqual(report, json.loads(out.read_text()))
            for secret in ("private", "987654", "initial", "different", tmp):
                self.assertNotIn(secret, result.stderr + result.stdout)
            self.assertEqual(report["apksim"]["completed"], 1)
            self.assertNotIn("cpuMs", report["apksim"])
            return report, apk.read_text().splitlines()

    def test_deferred(self):
        report, events = self.run_session("match")
        self.assertEqual(events, [name + " " + event for name in ("apksim", "art")
                                  for event in ("start", "type", "quit")])
        self.assertEqual(report["matched"], 2)

    def test_live_difference(self):
        report, _ = self.run_session("diverge", "--live")
        self.assertEqual(report["firstDifference"]["step"], 1)
        self.assertEqual(report["firstDifference"]["fields"], ["labels"])

    def test_live_crash(self):
        report, events = self.run_session("crash", "--live")
        self.assertIn("apksim quit", events)
        self.assertEqual(report["art"]["status"], "guest-exception")

    def test_timeout(self):
        report, _ = self.run_session("timeout")
        self.assertEqual(report["art"]["status"], "timeout")
        self.assertEqual(report["art"]["step"], 1)

    def test_analysis(self):
        runner = runpy.run_path(str(SCRIPT))
        left = [("home", ("title",), b"\x00"), ("home", ("title", "result"), b"\x00")]
        right = [("home", (), b"\xff"), ("home", ("result",), b"\x00")]
        report = runner["compare"](left, right)
        self.assertEqual(report["visualDifferences"], 1)
        self.assertNotIn("firstTransitionDifference", report)
        right[1] = ("elsewhere", ("result",), b"\x00")
        self.assertEqual(runner["compare"](left, right)["firstTransitionDifference"], 1)
        with tempfile.TemporaryDirectory() as tmp:
            log = Path(tmp) / "log"
            log.write_text("[apksim] art: Landroid/credentials/private")
            self.assertEqual(runner["classify"](log), "android.credentials")
            log.write_text("[apksim] art: Lprivate/secret")
            self.assertEqual(runner["classify"](log), "unknown")

    def test_publish(self):
        send = runpy.run_path(str(SCRIPT))["send"]
        with patch("subprocess.run") as gh, patch("sys.stdin.isatty", return_value=True), \
                patch("builtins.input", side_effect=["no", "publish"]), contextlib.redirect_stderr(io.StringIO()):
            report = {"art": {"status": "timeout"}}
            send(report)
            gh.assert_not_called()
            send(report)
            gh.assert_called_once()
            self.assertEqual(gh.call_args.args[0][:5], ["gh", "issue", "create", "--repo", "aglose/apksim"])
            self.assertIn(json.dumps(report, indent=2), gh.call_args.kwargs["input"])


if __name__ == "__main__":
    if "--fake" in sys.argv:
        serve()
    else:
        unittest.main()
