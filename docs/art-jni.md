# JNI in the optional DEX interpreter

The [standalone interpreter](art.md) leaves APK native code disabled by default. An app can catch
`UnsatisfiedLinkError` and use its Java implementation. To run native code, pass **both** `--engine art`
and `--allow-native` for a trusted APK. Native code can read or change host files, use the network, start
processes and crash the whole simulator. The in-memory guest filesystem does not constrain native code.
The launcher refuses `--allow-native` with `--no-network`.

## ARM64 Android libraries on Linux amd64 and Windows x64

Build the interpreter with JDK 17 or later. It includes an experimental AArch64 interpreter written
in Java. It runs Android ELF code from `lib/arm64-v8a/` without QEMU, a separate ELF bridge, a
Windows DLL or an APK rebuild. Use only APKs you trust.

```bash
scripts/build-art.sh
./apksim --engine art --allow-native --headless --control 7400 app.apk
```

```powershell
.\scripts\build-art.ps1
.\apksim.ps1 --engine art --allow-native --headless --control 7400 app.apk
```

On x64 Linux and Windows, an APK with ARM64 libraries automatically takes this path when it has
no matching host JNI build or usable host ABI directory. Linux prefers the x86-64 directory when
present. Pass `--translate-arm64` alongside `--allow-native` to select ARM64 explicitly, including
for a mixed APK. The VM chooses one ABI for the whole process. Its startup log says
`interpreting ARM64 Android libraries`. Check `stats` for actual execution. `arm64Calls` counts JNI
calls, `arm64Instructions` counts execution steps including bridge traps, and `arm64Bytes` counts
live guest mappings. Those mappings are already included in heap and process memory.

The interpreter streams ELF segments from the APK, resolves dependencies and relocations, and
executes constructors and `JNI_OnLoad`. It implements integer and floating-point instructions, a
subset of NEON, atomic operations and per-thread stacks and TLS. JNI covers exported functions,
`RegisterNatives`, references, strings, arrays, fields and callbacks into DEX. The guest C library
provides selected memory, string, thread and file mapping operations. Guest pointers address
VM-local memory. The translator does not pass guest syscalls through to the host kernel.

Limits include 128 MiB of mapped guest data and code per VM, 16 million steps per call by default and 32
nested calls. This is an interpreter with no growing code cache. Unsupported instructions or imports
can stop execution. Coverage excludes SVE, full pthread support, arbitrary
system libraries, hardware acceleration and the Android graphics stack. Some native-created workers, sparse virtual reservations, software surface posting
and Flutter startup paths work. Apps without DEX remain unsupported. A mapped library alone gives no indication of API coverage.

## Same-architecture Android shared libraries on Linux

On a Linux host with a JDK 17+ and a C compiler, build the optional ELF loader once alongside the jar.

```bash
scripts/build-art.sh
scripts/build-art-elf.sh
./apksim --engine art --allow-native --headless --control 7400 app.apk
```

The bridge uses apksim's ELF loader and Bionic compatibility code. An x86-64 JVM takes
`lib/x86_64/libNAME.so`, an arm64 JVM takes `lib/arm64-v8a/libNAME.so`. The bridge resolves dependencies in
the same ABI directory. Without `work/art-elf.so` an APK library must already be loadable by the host linker.
This generally excludes Android libraries that depend on Bionic.

The first request for an Android library with the bridge extracts that ABI's shared objects to a private
temporary directory. Allow disk space for them. The limit is 256 MiB per library and 1 GiB for the directory.
The engine maps the code into the Java process. Its resident memory contributes to `stats`'s
`footprintMb`, outside `heapUsedMb`.

## Host builds on Windows, macOS and Linux

An app with its own JNI code can include a host build under `assets/apksim/jni/`. For example,
`System.loadLibrary("mathdemo")` looks for the file below. On Linux this asset takes precedence over
the Android library. Use `arm64` in place of `x86_64` or vice versa to match the JVM's architecture.

| Host | APK entry |
|---|---|
| Windows x64 | `assets/apksim/jni/windows-x86_64/mathdemo.dll` |
| Apple Silicon | `assets/apksim/jni/macos-arm64/libmathdemo.dylib` |
| Linux x86-64 | `assets/apksim/jni/linux-x86_64/libmathdemo.so` |

Use the host's JNI headers and linker. Only the selected host asset is extracted, so its dependencies
must already be available to the host. Windows x64 can also interpret Android ARM64 libraries as described above.

```powershell
.\scripts\build-art.ps1
.\apksim.ps1 --engine art --allow-native --headless --control 7400 app.apk
```

## Supported calls on the host JNI path

- Static and instance native methods can take and return Java primitives, strings and arrays of those
  types. The interpreter preserves a receiver's identity for calls on the same declaring class.
- The JVM supplies JNI operations on these values. The library can export JNI `Java_*` functions or call
  `RegisterNatives` from `JNI_OnLoad`. A native exception reaches guest code.
- With `FindClass`, `GetStaticMethodID` and `CallStatic*Method`, a library can call an ordinary DEX
  method, including one in a class without native declarations. Instance methods work on the receiver
  passed to a native call. The same restrictions on parameter and return types apply in both directions.
  Looking up the class alone leaves the DEX initializer untouched.
- The loader looks up a library by name inside this APK. A guest cannot request an arbitrary host file
  through `System.load`. Native code itself is unrestricted.
- The JVM classes the library sees contain native declarations and forwarding methods. Guest fields,
  class inheritance, object construction by JNI, callbacks from native-created threads, Android framework
  JNI and hardware graphics are unsupported.
  A library relying on these can fail to initialize or crash. An app requiring them may still run on
  the default engine.

## Host JNI checks

After building, `python3 scripts/art-jni-check.py` compiles a small host library using the JDK headers and
a C compiler. It runs the checked-in gaps fixture's DEX with this library, including duplicate loads, two
independent VMs, a thrown exception and refusal when disabled. An existing local ComposeApp build adds
instance method checks. The test library calls the activity's own `say(String)` during `JNI_OnLoad`.

On Linux, after building the ELF bridge and the repository's ComposeApp debug APK, run
`python3 scripts/art-jni-check.py --compose` to also exercise that **unmodified APK's own Android libraries**.
On Linux x86-64 the file fixture opened, read, wrote and closed a temporary file. A second fixture verified
that loading a dependent library preserved an earlier explicit native registration. Five Android libraries
exercised dependency lookup and callbacks into the APK's Kotlin code. A late registration test called
back during class initialization, then repeated the lookup and registration 127 more times and checked
the resulting method each time. Builds with the optional `onloadresult` libraries also test retries after
a rejected `JNI_OnLoad` result. These checks exercise individual classes in isolation.

## ARM64 checks and measurements

```bash
python3 scripts/art-arm64-check.py --compare 3 --cycles 500
python3 scripts/art-arm64-apks.py --fetch --rounds 1000
```

The first command needs Linux x86-64, a C compiler, JDK headers and a working default engine.
It compares the same DEX with the same two C libraries compiled for each architecture. The check
requires at least a 50% reduction in median idle RSS, checks the on-screen result after every
recreation, and fails on guest mapping growth or more than 32 MiB of idle process growth.
For a Windows run use `python scripts/art-arm64-check.py --windows powershell --cycles 500`
without the Linux comparison.

On Linux amd64 with JDK 24, the three-pair median was **72 MiB** for ART with ARM64 translation
and **176 MiB** for the default engine with x86-64 libraries, a **59.1% reduction**. Over 500
recreations, the two-worker fixture made 16,533 JNI calls and executed 2,602,247 ARM64 steps.
Live guest mappings stayed at 337,828 bytes. Idle process RSS went from 72 to 76 MiB after cooldown.
Windows x64 Java 17 and 25 under Wine 10 also passed 500 recreations. A native Windows run and
working-set measurement still need verification. The Windows workflow exercises the fixture on
Windows with both PowerShell launchers.

The second command downloads three public releases from GitHub to `work/arm-corpus/` and
checks their pinned SHA-256 digests. Omit `--fetch` for cached runs. The script first maps and
relocates all 18 ARM64 libraries with placeholder imports. It then executes selected functions
with the real interpreter and checks outputs in separate JVMs. The final stage attempts a normal
headless app launch. Use `--launch-rounds 3 --require-start` to require three cold launches and a
non-blank PNG from each app. A single-color screenshot fails even if the framework logs a frame. The strict run also exercises the Gallery media permission flow
and the Clock alarm tab through the controller whenever those apps reach a frame. Each attempt prints exit statistics, including attempts stopped by
unsupported operations. These samples measure the process at exit and can differ from idle memory.

For LocalSend only, the probe sets Flutter's launch extras `--ez enable-software-rendering true`
and `--ez enable-impeller false` to avoid EGL. It also gives the trusted snapshot reader more
time with `-Dapksim.art.arm64.instructionLimit=256000000` on the JVM. Normal launches retain
the default budget. The guest Android connectivity services report an offline device. LAN
discovery and file transfers are unverified.

| Release | Translated code checked over 1,000 rounds | App startup |
|---|---|---|
| Fossify Gallery 1.14.3, ARM64 only | Brightness, contrast, AndroidX conics and 400 Brotli decompressions | Media permission flow reaches the search field on Linux |
| Fossify Clock 1.6.0, ARM64 selected | AndroidX conic conversion | Displays the current time and changes tabs on Linux |
| LocalSend 1.19.1, ARM64 only | Dart JNI reference round trips and 4,000 atomic increments across four threads | Starts the Dart VM and enters the AOT snapshot in software mode |

Gallery and Clock use their own DEX bindings. LocalSend uses its DEX for Dart JNI and calls
the DataStore JNI exports directly because its release omits those DEX declarations. All three
kept the same live guest bytes after a warm-up. A second Linux run with `--rounds 10000` completed
90,012 JNI calls across the three APKs, including warm-up, plus 4,000 measured Brotli decompressions.
The live mappings after each test matched the warm-up exactly. The process RSS samples at the
end of these native tests were 63 MiB for Gallery, 59 MiB for Clock and 63 MiB for LocalSend.
On Linux amd64, Gallery and Clock each produced first frames on three consecutive cold launches.
These tests exercise the APK's actual views. They do not establish Gallery thumbnail display,
alarm delivery, stopwatch timing or LocalSend transfers. The LocalSend snapshot has run Dart code
and exchanged platform messages. The framework logged a frame but the captured surface was blank. The fixture's
idle savings cannot be extrapolated to these releases. See the Windows wrapper workflow for the
manual, read-only Windows x64 run with the `release_apks` input.

With the repository's debug ComposeApp and JDK 22+ SQLite support, `scripts/art-check.py` also
runs the Compose UI suite with ARM64 selected. It calls the APK's JNI methods for dependency
lookup, Kotlin callbacks, registration during class initialization and a file-backed shared
counter in the guest filesystem.
