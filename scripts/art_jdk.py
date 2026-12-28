"""JDK and runtime resolution for standalone interpreter checks and launchers."""
from functools import lru_cache
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]


def state_dir():
    if os.getenv("APKSIM_HOME"):
        return Path(os.environ["APKSIM_HOME"])
    if os.name == "nt":
        if os.getenv("LOCALAPPDATA"):
            return Path(os.environ["LOCALAPPDATA"]) / "apksim"
        return ROOT / "work"
    if (ROOT / "work/release").is_file():
        if sys.platform == "darwin":
            return Path.home() / "Library/Application Support/apksim"
        return Path(os.environ.get("XDG_STATE_HOME") or (Path.home() / ".local/state")) / "apksim"
    return ROOT / "work"


@lru_cache(maxsize=1)
def home():
    if os.name != "nt":
        path = subprocess.check_output(["bash", ROOT / "scripts/art-jdk.sh", ROOT], text=True).strip()
        if path:
            return Path(path).resolve()
    else:
        if os.getenv("APKSIM_JDK"):
            return Path(os.environ["APKSIM_JDK"]).resolve()
        bundled = ROOT / "work/jre"
        if (ROOT / "work/release").is_file() and (bundled / "bin/java.exe").is_file():
            return bundled.resolve()
        saved = ROOT / "work/jdk.path"
        candidates = []
        if os.getenv("JAVA_HOME"):
            candidates.append(Path(os.environ["JAVA_HOME"]))
        if saved.is_file():
            entry = saved.read_text(encoding="utf-8").strip()
            if entry:
                candidates.append(Path(entry) if Path(entry).is_absolute() else ROOT / entry)
        candidates.append(ROOT / "work/jdk-24")
        for exe in ("javac.exe", "java.exe"):
            found = shutil.which(exe)
            if found:
                candidates.append(Path(found).resolve().parents[1])
        fallback = None
        for path in candidates:
            if not (path / "bin/java.exe").is_file():
                continue
            has_javac = (path / "bin/javac.exe").is_file()
            fallback = fallback or path
            release = path / "release"
            if release.is_file():
                version = re.search(r'^JAVA_VERSION="(\d+)', release.read_text(encoding="utf-8"), re.M)
                if version and int(version[1]) >= 22 and has_javac:
                    return path.resolve()
        if fallback:
            return fallback.resolve()
    raise SystemExit("Set APKSIM_JDK to a JDK 17+ home or put javac on PATH")


def tool(name):
    if name == "java" and os.getenv("APKSIM_JAVA"):
        return os.environ["APKSIM_JAVA"]
    return str(home() / "bin" / (name + ".exe" if os.name == "nt" else name))


def computes_natively(apk):
    """Whether native code draws each of the app's frames (Flutter) or compiles a bundle of plain JavaScript (React Native
    without Hermes bytecode), which is worth the JVM's optimizing compiler."""
    try:
        with zipfile.ZipFile(apk) as z:
            names = set(z.namelist())
            if "lib/arm64-v8a/libflutter.so" in names:
                return True
            if "assets/index.android.bundle" not in names:
                return False
            with z.open("assets/index.android.bundle") as bundle:
                return bundle.read(4) not in (b"", bytes.fromhex("c61fbc03"))
    except (OSError, zipfile.BadZipFile):
        return False


def stop_launcher(proc):
    """Clean up our launch after a failed check. PowerShell's JVM inherits the open log."""
    if proc.poll() is not None:
        return
    if os.name == "nt" and "-File" in proc.args:
        # Terminating just the wrapper leaves Java running and locks the temporary directory.
        taskkill = Path(os.environ["SystemRoot"]) / "System32/taskkill.exe"
        try:
            subprocess.run([taskkill, "/PID", str(proc.pid), "/T", "/F"], timeout=10,
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        except (OSError, subprocess.TimeoutExpired):
            pass
    if proc.poll() is None:
        proc.kill()
    proc.wait(15)


def package_archive(java_cmd, state=None):
    """Create or reuse a user-state CDS archive for a packaged ART release."""
    release = ROOT / "work/release"
    classlist = ROOT / "work/art.classlist"
    jar = ROOT / "work/art.jar"
    if os.getenv("APKSIM_NOCACHE") or not release.is_file() or not classlist.is_file() or not jar.is_file():
        return []
    state = Path(state) if state else state_dir()
    cache = state / "cache"
    cds = cache / "cds"
    jsa = cds / "art.jsa"
    stamp_file = cds / "art.jsa.root"
    if cache.is_symlink() or cds.is_symlink() or jsa.is_symlink():
        return []
    st = jar.stat()
    stamp = f"{ROOT.resolve()}|{java_cmd}|{st.st_size}|{st.st_mtime_ns}|{release.read_text(encoding='utf-8').strip()}"
    if jsa.is_file() and jsa.stat().st_size > 0 and stamp_file.is_file() and stamp_file.read_text(encoding="utf-8").strip() == stamp:
        return ["-XX:ArchiveRelocationMode=0", f"-XX:SharedArchiveFile={jsa}"]
    try:
        cds.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=cds, prefix="art-") as tmp:
            made = Path(tmp) / "art.jsa"
            dump = [java_cmd, f"@{ROOT / 'art/jvm.options'}"]
            if sys.platform == "darwin":
                dump.append("-XX:SharedBaseAddress=0x100000000000")
            dump += ["-Xshare:dump", "-Xlog:cds*=error", f"-XX:SharedClassListFile={classlist}",
                     f"-XX:SharedArchiveFile={made}", "-cp", str(jar)]
            proc = subprocess.run(dump, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=120)
            if proc.returncode == 0 and made.is_file() and made.stat().st_size > 0:
                os.replace(made, jsa)
                stamp_file.write_text(stamp + "\n", encoding="utf-8")
                return ["-XX:ArchiveRelocationMode=0", f"-XX:SharedArchiveFile={jsa}"]
    except (OSError, subprocess.SubprocessError):
        pass
    return []


def windows_launcher(native=False, apk=None, state=None):
    # Own the JVM directly so a timeout cannot leave a PowerShell child running.
    java_cmd = tool("java")
    options = ["art/jvm.options"] + (["art/jvm-native.options"] if native else [])
    if native and apk and computes_natively(apk):
        options.append("art/jvm-c2.options")
    vm = ["@" + str(ROOT / name) for name in options]
    if not (ROOT / "work/release").is_file() and (ROOT / "work/art.options").is_file():
        vm.append("@" + str(ROOT / "work/art.options"))  # the build's class archive (ClassArchive.java)
    else:
        vm.extend(package_archive(java_cmd, state=state))
    resolved_state = Path(state) if state else state_dir()
    vm.append(f"-Dapksim.state={resolved_state}")
    return [java_cmd, *vm, "-jar", ROOT / "work/art.jar"]
