#!/usr/bin/env python3
"""Exercise diff privacy checks with a synthetic denylist in an isolated repository."""
import os
from pathlib import Path
import subprocess
import tempfile

HOOK = Path(__file__).resolve().parent / "hooks/check-private"


def main():
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        env = dict(PATH=os.environ["PATH"], HOME=tmp, GIT_CONFIG_NOSYSTEM="1",
                   PRIVATE_DENYLIST="fixture-forbidden\n^exact-value$")

        def git(*args):
            return subprocess.check_output(["git", *args], cwd=root, env=env, text=True).strip()

        def check(*args, expected=()):
            result = subprocess.run([HOOK, *args], cwd=root, env=env, text=True, capture_output=True, timeout=15)
            if result.returncode != int(bool(expected)) or any(s not in result.stderr for s in expected):
                raise AssertionError((args, result.returncode, result.stderr))
            if "fixture-forbidden" in (result.stdout + result.stderr).lower():
                raise AssertionError("printed matching content")

        git("init", "-q")
        git("config", "user.name", "fixture")
        git("config", "user.email", "fixture@users.noreply.github.com")
        path = root / "with spaces"
        path.write_text("ok\n" * 10)
        git("add", ".")
        git("commit", "-qm", "base")
        path.write_text("ok\nexact-value\n" + "ok\n" * 7 + "++ FIXTURE-FORBIDDEN\n")
        (root / "other").write_text("ok\nlast: fixture-forbidden")
        git("add", ".")
        locations = ("with spaces:2", "with spaces:10", "other:2")
        check("--staged", expected=locations)
        git("commit", "-qm", "add")
        path.write_text("ok\n" * 20000)
        (root / "other").unlink()
        git("add", "-A")
        check("--staged")
        git("commit", "-qm", "remove")
        check("--commits", "HEAD~2..HEAD", expected=locations)
        check("--commits", "HEAD~1..HEAD")
        (root / "exact-value").touch()
        git("add", ".")
        check("--staged", expected=("file name",))
    print("Diff privacy checks passed")


if __name__ == "__main__":
    main()
