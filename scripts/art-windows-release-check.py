#!/usr/bin/env python3
"""Smoke-test a packaged standalone Windows ART directory (read-only, spaces in path, CDS, MCP)."""
import argparse
import base64
import json
import os
from pathlib import Path
import runpy
import shutil
import stat
import subprocess
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))
READY = runpy.run_path(str(ROOT / "scripts/art-ready.py"))


def set_readonly(root, readonly):
    for dirpath, _, filenames in os.walk(root):
        for name in filenames:
            p = Path(dirpath) / name
            mode = p.stat().st_mode
            p.chmod(mode & ~stat.S_IWRITE if readonly else mode | stat.S_IWRITE)


def run_ps(shell, script, args, *, cwd, env, input_text=None, timeout=120):
    cmd = [shell, "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", str(script), *map(str, args)]
    return subprocess.run(cmd, cwd=cwd, env=env, input=input_text, capture_output=True,
                          text=True, encoding="utf-8", errors="replace", timeout=timeout)


def launch(shell, install, home, state):
    shot = state / "first frame.png"
    shot.unlink(missing_ok=True)
    env = dict(os.environ)
    env["LOCALAPPDATA"] = str(state.parent)
    env["APKSIM_HOME"] = str(state)
    env["APKSIM_DOCKER"] = "no-docker-for-this-check"
    # Broken host JAVA_HOME must be ignored in favor of the bundled JRE.
    env["JAVA_HOME"] = str(home / "broken host jdk")
    env.pop("APKSIM_JDK", None)
    env.pop("APKSIM_JAVA", None)
    env["JAVA_TOOL_OPTIONS"] = "-Xlog:class+load=info"
    result = run_ps(shell, install / "apksim.ps1", [
        "--engine", "art", "--headless", "--no-network", "--timeout", "60",
        "--exit-after-first-frame", "--shot", shot, home / "keyboard.apk"
    ], cwd=home, env=env, timeout=120)
    log = result.stdout + "\n" + result.stderr
    entry = "dev.apksim.art.Main source: shared objects file"
    if result.returncode != 0 or entry not in log or "[apksim] first-frame" not in log or not shot.is_file():
        lines = [ln for ln in log.splitlines() if "[class,load]" not in ln or ".Main source:" in ln]
        raise SystemExit(f"Windows packaged ART launch failed (exit {result.returncode})\n" + "\n".join(lines[-60:]))
    picture = READY["read_png"](shot.read_bytes())
    reason = READY["empty"](READY["measure"](picture))
    if reason:
        raise SystemExit(f"Packaged Windows ART first frame: {reason}")
    print(f"Packaged Windows ART drew keyboard fixture ({picture[0]}x{picture[1]}) via {shell}")


def check_mcp(shell, install, home, state):
    env = dict(os.environ)
    env["LOCALAPPDATA"] = str(state.parent)
    env["APKSIM_HOME"] = str(state)
    env["APKSIM_DOCKER"] = "no-docker-for-this-check"
    env.pop("APKSIM_JDK", None)
    env.pop("APKSIM_JAVA", None)
    env.pop("JAVA_TOOL_OPTIONS", None)
    requests = [
        ("list", {}),
        ("launch", {"apk": str(home / "keyboard.apk")}),
        ("type", {"text": "win art"}),
        ("nodes", {"selector": "field=true textContains=win"}),
        ("screenshot", {}),
        ("quit", {}),
    ]
    data = "".join(json.dumps({"jsonrpc": "2.0", "id": i, "method": "tools/list" if i == 1 else "tools/call",
                               "params": {"name": name, "arguments": args}}) + "\n"
                   for i, (name, args) in enumerate(requests, 1))
    result = run_ps(shell, install / "apksim.ps1", [
        "mcp", "--engine", "art", "--apps", home
    ], cwd=home, env=env, input_text=data, timeout=120)
    if result.returncode != 0:
        raise SystemExit(f"Windows MCP failed (exit {result.returncode}):\n{result.stderr[-1000:]}")
    replies = [json.loads(ln) for ln in result.stdout.splitlines() if ln.strip()]
    if len(replies) != len(requests):
        raise SystemExit(f"Expected {len(requests)} MCP replies, got {len(replies)}\n{result.stderr[-1000:]}")
    for i, reply in enumerate(replies, 1):
        if reply["id"] != i or reply.get("error") or reply["result"].get("isError"):
            raise SystemExit(f"MCP step {i} failed: {reply}")
    if "win art" not in replies[3]["result"]["content"][0]["text"]:
        raise SystemExit(f"MCP typed text missing: {replies[3]}")
    png = base64.b64decode(replies[4]["result"]["content"][0]["data"], validate=True)
    if png[:8] != b"\x89PNG\r\n\x1a\n":
        raise SystemExit("MCP screenshot is not a PNG")
    print(f"Packaged Windows ART offline MCP passed via {shell}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("install", type=Path, help="unpacked Windows ART directory or .zip archive")
    parser.add_argument("--shell", default="powershell.exe" if os.name == "nt" else "pwsh",
                        help="PowerShell executable to exercise (powershell.exe or pwsh)")
    args = parser.parse_args()
    source = args.install.resolve()
    with tempfile.TemporaryDirectory(prefix="apksim win release ") as tmp:
        home = Path(tmp).resolve()
        install = home / "installed apksim"
        if source.is_file() and source.suffix.lower() == ".zip":
            extract = home / "unzipped"
            with zipfile.ZipFile(source) as zf:
                zf.extractall(extract)
            children = list(extract.iterdir())
            if len(children) != 1 or not children[0].is_dir():
                raise SystemExit(f"Expected one top-level folder in {source}, found {children}")
            shutil.move(str(children[0]), str(install))
        else:
            shutil.copytree(source, install)

        exe = "java.exe" if os.name == "nt" else "java"
        required = [
            "apksim.ps1", "apksim.cmd", "LICENSE", "NOTICE", "THIRD-PARTY-NOTICES.md",
            "work/release", "work/art.jar", "work/art-plugin.jar", "work/art-plugin-api.jar",
            "work/art.classlist", "art/jvm.options", "art/jvm-native.options", "art/jvm-c2.options",
            "scripts/mcp.py", "scripts/maestro.py", "scripts/ArtMaestro.java", "scripts/art_jdk.py",
            f"work/jre/bin/{exe}",
        ]
        for rel in required:
            path = install / rel
            if not path.is_file() or path.stat().st_size == 0:
                raise SystemExit(f"Missing from Windows ART package: {rel}")
        for forbidden in ("work/art.options", "work/art.jsa"):
            if (install / forbidden).exists():
                raise SystemExit(f"Forbidden build-path file in package: {forbidden}")
        with zipfile.ZipFile(install / "work/art.jar") as jar:
            names = set(jar.namelist())
            for cls in ("dev/apksim/art/Sqlite.class", "dev/apksim/art/WindowsMemory.class"):
                if cls not in names:
                    raise SystemExit(f"Missing {cls} in packaged art.jar")

        broken_jdk = home / "broken host jdk/bin"
        broken_jdk.mkdir(parents=True)
        (broken_jdk / exe).write_text("not a jvm", encoding="utf-8")
        shutil.copyfile(ROOT / "testapks/keyboard-fixture/keyboard-fixture.apk", home / "keyboard.apk")

        state_root = home / "local app data"
        state = state_root / "apksim"
        set_readonly(install, True)
        try:
            launch(args.shell, install, home, state)
            archive = state / "cache/cds/art.jsa"
            if not archive.is_file() or archive.stat().st_size == 0:
                raise SystemExit("First launch did not create user-state CDS archive")
            before = archive.stat()
            launch(args.shell, install, home, state)
            after = archive.stat()
            if (before.st_size, before.st_mtime_ns) != (after.st_size, after.st_mtime_ns):
                raise SystemExit("Second launch rebuilt user-state CDS archive unexpectedly")

            # Relocate the read-only installation folder (like an upgrade) and confirm CDS rebuilds cleanly.
            set_readonly(install, False)
            moved = home / "moved apksim install"
            install.rename(moved)
            install = moved
            set_readonly(install, True)
            launch(args.shell, install, home, state)
            check_mcp(args.shell, install, home, state)
        finally:
            set_readonly(install, False)


if __name__ == "__main__":
    main()
