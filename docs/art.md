# Optional DEX interpreter

Run a trusted APK without Robolectric or the Android CLI using `--engine art`. This experimental engine
executes the APK's DEX instructions in apksim's own interpreter. It provides a subset of Android
activities, Views, Compose and services. The host JDK provides memory management, core library operations and desktop graphics.
It does **not** run AOSP's native ART, Android's full framework, or Google's [droidsim](droidsim-engine.md).

Choose it per launch. Omitting `--engine` keeps the normal apksim runtime and its APK compatibility. An unsupported
call ends the run with a diagnostic. Neither runtime switches to the other after a failure.

## First launch

Use a source checkout and a HotSpot JDK 17 or newer. No Android SDK, Gradle build or apksim setup is needed.
On macOS and Linux run

```bash
scripts/build-art.sh
./apksim --engine art --headless --control 7400 testapks/keyboard-fixture/keyboard-fixture.apk
```

On [Windows](windows.md) run locally in PowerShell without Docker or WSL.

```powershell
.\scripts\build-art.ps1
.\apksim.ps1 --engine art --headless --control 7400 .\testapks\keyboard-fixture\keyboard-fixture.apk
```

In another terminal, use Python 3 to drive the same activity on either platform.

```bash
python3 scripts/drive.py 7400 'type Hello' 'keyboard soft on' 'keyboard show' 'tap-text Check keyboard' nodes stats 'shot screen.png' quit
```

On Windows the Python command may be `python`. The APK's click listener reads the keyboard insets and updates
the text to `ime: visible=true`. Omit `--headless` for a Swing window where a display is available.
Click to tap, use Tab or the arrow keys for focus, Enter to click and Escape for Back.

## Run the Compose sample

Build the interpreter with a **HotSpot JDK 22 or newer** to include the SQLite adapter. It uses
the system library (`libsqlite3.so.0`, `libsqlite3.dylib` or Windows' `winsqlite3.dll`). A JDK 17–21
build can still run apps that do not use SQLite. Build the [sample app](https://github.com/aglose/apksim/tree/main/testapks/composeapp)
with the Android SDK if the debug APK is missing. Then run

```bash
./apksim --engine art --headless --control 7400 testapks/composeapp/app/build/outputs/apk/debug/app-debug.apk
```

In another shell, tap the floating button, save a place, rename the first trip in SQLite and capture a screenshot.

```bash
python3 scripts/drive.py 7400 'tap-text Add' 'tap-text Save Item 1' 'tap-text Trips' 'tap-text Rename' nodes 'shot trips.png' stats quit
```

The app's Kotlin code runs from the APK, including event handlers, filters, database operations and state
updates. The interpreter supplies a small implementation of the Compose compiler interface. A state change
reruns the content function. The resulting tree drives both Java2D rendering and the control channel.
The same APK also has a View-based screen at `--activity SecondActivity` and a timer demo at
`--activity TimerActivity`.

## Scope

- Single local APK, binary Android manifest, multidex, programmatic Views, explicit activity launches,
  bundles, activity results and lifecycle callbacks. Software Canvas drawing covers a subset of paths,
  images and animations. Touch listeners can receive taps, drags and two-finger pinches. Gesture controls
  deliver a short event sequence without replaying every intermediate position. Font metrics and pixels vary with the host.
- Compose support includes common layouts and Material slots, lazy lists, text fields, state, dialogs,
  activity results, the date picker, basic `AndroidView` factory and update callbacks, and a subset of
  coroutine effects. Recomposition covers the whole
  tree. The renderer approximates Material styles and animation. Compatibility depends on the compiled
  library signatures and the APIs used by the app. The sample's Shader tab runs a subset of AGSL on
  the CPU. Rendering a full frame can take seconds. Headless tests render on demand.
- Real worker threads, monitors, wait and notify, handler threads with separate queues, executors,
  futures and a subset of atomic and concurrent classes. The main thread handles UI and control
  commands. A guest can block it. The engine limits one VM to 64 live guest workers.
- The app looper reports the process ID through `Process.myTid()` and `Os.gettid()`. Workers
  use Linux thread IDs when available and distinct guest IDs elsewhere.
- Numeric `Parcel` operations include 32-bit and 64-bit integers, byte positions, size and available
  byte queries and `appendFrom`. Storage grows up to 16 MiB per parcel. Binder transactions,
  descriptors, object tables and arbitrary Parcelable classes remain unsupported.
- [JNI](art-jni.md) needs a separate `--allow-native` opt-in. Linux can load some same-architecture
  Android ELF libraries with the optional bridge. Linux amd64 and Windows x64 can interpret ARM64
  libraries directly from an APK. Pass `--translate-arm64` to select ARM64 in a multi-ABI app.
  The [coverage and release APK checks](art-jni.md) describe which calls work. Host JNI builds also work
  on Windows, macOS and Linux.
- The inflater reads binary XML layouts, including nested views, custom constructors, factories,
  includes and merges. Resource support includes style bags, theme attributes, color selectors
  and vector paths. Custom measurement, scroll containers, view callbacks and software surfaces
  have partial support. Complex AppCompat and Material layouts can still fail during launch.
- Android instrumentation, GPU shaders, WebView and many device APIs remain
  unsupported. Missing calls can prevent launch or interrupt an interaction after the first frame.
  Use the default runtime for broader coverage.
- `--locale TAG` selects the device locale (default `en-US`). The resource reader handles scalar strings,
  integers, booleans and colors with default, language, region and SDK qualifiers. Asset reads are capped
  at 8 MiB per file. Try `--locale pt-BR testapks/locale-fixture/locale-fixture.apk` to see the application
  log its localized greeting and finish.
- **Use trusted APKs only.** The interpreter lacks Android's verifier and process isolation. It bypasses the
  default engine's sandbox and data slots. Guest files, SQLite databases and preferences live in memory for one launch.
  The guest filesystem allows 8 MiB and 1,024 entries. The interpreter provides no network stack. Native code has unrestricted host access.
  The control client can write a screenshot to a path on the host. Use a token on a shared machine.
- Supported launch options include `--activity NAME`, `--ez KEY true|false`, `--device phone|tv`, `--headless`, `--shot FILE`,
  `--exit-after-first-frame`, `--control PORT|auto`, `--control-token-file FILE` and `--timeout SEC`.
  Each launch starts fresh without autofill. Use `--no-network` only with native code disabled. There is no standby, translation cache or dependency on the normal runtime's jars.
- Control listens on IPv4 loopback. Try `ping`, `activity`, `stack`, `nodes`, `tap X Y`, `tap-text LABEL`,
  `drag X Y X2 Y2`, `pinch CX CY FROM TO`, `key NAME`, `type TEXT`, `keyboard status`, `back`, `recreate`, `logcat on|off`, `shot FILE`, `stats` and `quit`.
  `open URI` can deliver a matching scheme to the current exported singleTop activity. It does not
  open a host browser. Prefix a command with `checked` to get an explicit `ok` or `failed`. Exit status is 0 for completion,
  2 for invalid options, input or unsupported APIs, 10 for an uncaught guest exception and 124 for a timeout.

## Measuring it

`stats` includes `frames`, `heapUsedMb`, `footprintMb`, `cpuMs`, `pid`, `engine=art`, loaded DEX classes and
executed instructions. Heap and footprint are in MiB. The footprint covers the Java process, including native
graphics allocations. It uses Linux RSS, macOS physical footprint or the Windows working set. An unavailable
reading is -1. A separate shell used to start the process is outside this figure.
With ARM64 translation, `arm64Calls` counts JNI method invocations, `arm64Instructions` counts guest
execution steps including bridge traps, and `arm64Bytes` counts live guest mappings in bytes. These
mappings use the Java heap and are already included in the process footprint.

```bash
python3 scripts/bench.py 5 --engine art --cold --headless --mem testapks/focus-fixture/focus-fixture.apk
python3 scripts/art-check.py
python3 scripts/art-check.py --compare 3 --min-saving 50
```

The last command also needs a working default runtime on Linux or macOS. It alternates cold headless launches
of each engine after warming their caches. It samples `stats` six seconds after the first frame, using the
idle interval and comparison from `scripts/startup-gate.py`. For each APK the median must stay within the
`scripts/footprint-gate.json` idle allowance of 5% plus 2 MiB above the local default engine. The optional
`--min-saving 50` also requires the interpreter's median to be at least 50% lower on **each** screen. Build the sample and enable SQLite for
both of the sample's activities to take part. The Mac startup gate, warm starts and standby measurements
remain separate.

An example on Linux x86-64 with JDK 24.0.2, using three pairs per screen and standby disabled, gave these
process medians. Results depend on the host, JDK and APK.

| Screen | Default idle RSS | Interpreter idle RSS | Default used heap | Interpreter used heap |
|---|---:|---:|---:|---:|
| Focus fixture | 169 MiB | 70 MiB | 11 MiB | 4 MiB |
| Keyboard fixture | 175 MiB | 70 MiB | 12 MiB | 4 MiB |
| Sample APK, `SecondActivity` | 210 MiB | 91 MiB | 18 MiB | 4 MiB |
| Sample APK, Compose home | 227 MiB | 107 MiB | 20 MiB | 7 MiB |

These screens ran with native code disabled. The [ARM64 comparison](art-jni.md) uses a separate
two-worker APK with native code enabled and checks the result after each recreation.

## Stress and compatibility checks

```bash
python3 scripts/art-check.py --cycles 200 --compose-cycles 500
python3 scripts/art-corpus.py --rounds 2 --jobs 3 --sample-activities --report work/art-corpus.json
python3 scripts/art-corpus.py --rounds 10 --require-all path/to/trusted.apk
python3 scripts/art-corpus.py --pinned markor,notepad --rounds 3 --report work/art-pinned.json
```

The first command checks activity recreation, deeper navigation and Back, then repeatedly saves and
unsaves a place, changes tabs, renames a trip, opens a dialog and checks state. It records memory after
32 seconds of quiet and fails on growth over 32 MiB. On Windows add `--windows pwsh` or
`--windows powershell` to `art-check.py`.

On the same Linux host, 200 recreation and navigation cycles took the View screen from 91 to
93 MiB RSS. In a separate 500-cycle Compose run, RSS rose from 108 to 117 MiB and stayed at
117 MiB through the final 32-second idle interval. The interpreter processed 4,501 layout frames.
Used heap measured 7 MiB initially, 18 MiB at the end of the loop and 6 MiB after the idle trim.
These checks use the control channel and headless layout. They do not measure sustained GPU load.

The corpus check runs each case in a fresh process with APK native code disabled. It distinguishes
a rendered first frame, an app finishing before a frame, unsupported input or APIs, guest exceptions,
timeouts and engine errors. Inconsistent outcomes, engine errors and timeouts fail the run. Use
`--require-all` to fail on unsupported cases and guest exceptions too. With no APK arguments or pinned names it uses
tracked fixtures, excluding test APKs. With `--pinned` it reuses or downloads the named builds
from `scripts/corpus.json` using the [corpus](corpus.md) cache and SHA-256 checks. A missing download
fails the command before any launches. Select only apps you trust. `--sample-activities` adds the compiled sample's enabled
components. Some need special intents or services. A first frame alone says nothing about later
interaction or pixel fidelity.

In a Linux x86-64 check with JDK 24 and the debug APK whose SHA-256 starts with `4c6a36504d46`,
each target produced the same outcome on both runs. There were no timeouts or uncaught guest exceptions.
This sample measures the repository's own fixtures and activities. It cannot predict an unrelated app's compatibility.

| Target | First frame | Finished before drawing | Unsupported |
|---|---:|---:|---:|
| 23 fixture APKs, default activity | 11 | 2 | 10 |
| 76 sample activities and aliases | 43 | 0 | 33 |

The two early finishes were the Kotlin reflection and locale fixtures. The unsupported cases include
APKs without DEX, credential requests, manifest property queries, XML inflation, WebView, Binder,
accessibility providers and media playback. See the JSON report for the first failure of each target.

## Recent issue reproductions

These headless checks compare a source build at `218cc95b` with the optional engine on Linux x86-64
and JDK 24. The tests exercise the reported operations in small APKs. They do not establish that
the reporters' complete apps run, or that other platforms have the same results.

| Report and operation | Default engine | Optional engine |
|---|---|---|
| [#1455](https://github.com/aglose/apksim/issues/1455) Main-thread guard | Posted back to the blocked looper and timed out | Took the immediate branch. Two workers had distinct IDs |
| [#1565](https://github.com/aglose/apksim/pull/1565) and [#1566](https://github.com/aglose/apksim/issues/1566) Parcel reads and copies | Failed all four checks on this revision | Read zero at the end, past the end and on a short read without advancing. Overwrote the selected bytes on append |
| [#1366](https://github.com/aglose/apksim/issues/1366) Older NDK lookup of `ro.build.version.sdk` | Returned an empty value | Returned 37, matching Java and the native API level function |
| [#1190](https://github.com/aglose/apksim/issues/1190) Exported JNI method in a dependency | Resolved after only the parent was loaded | Resolved after only the parent was loaded |
| [#1194](https://github.com/aglose/apksim/issues/1194) Raise the core pool size before the maximum | Passed | Passed |
| [#1519](https://github.com/aglose/apksim/issues/1519) Inspect three small view IDs ten times with `nodes` | No invalid-ID warnings | No invalid-ID warnings |
| [#1269](https://github.com/aglose/apksim/issues/1269) App hides the software keyboard | Stayed hidden | Stayed hidden |
| [#1221](https://github.com/aglose/apksim/issues/1221) D-pad and Tab on a phone and TV | 21 checks passed | 21 checks passed |

Run the comparisons from a checkout with both engines built. The issue runner exits nonzero when any
tested behavior differs from the expected Android result, including the differences above. Logs go to
`work/art-issues/ENGINE/`. Omit `--native` to skip compiling and loading the test ELF libraries.
The same-architecture native check needs Linux, a C compiler and the [optional bridge](art-jni.md).
To exercise ARM64 translation on Linux x86-64, set `ZIG` to the absolute path of Zig 0.13 and run
`python3 scripts/art-issues.py --arm64 --case NativeIds --cycles 500`. This cross-compiles the
same C source, packages only ARM64 libraries and checks that the interpreter executed JNI.
It covers the native thread ID, SDK property callback and dependency tests for #1455, #1366 and #1190.
On Linux x86-64 the translated test passed 500 recreations, totaling 1,503 JNI calls. Guest mappings
stayed at 337,842 bytes and idle RSS grew from 72 to 76 MiB. The guest proc filesystem check covers
only existence of the current thread and process directories.

```bash
python3 scripts/art-issues.py --engine apksim --rounds 3 --native
python3 scripts/art-issues.py --engine art --rounds 3 --native
python3 scripts/focus-check.py
python3 scripts/focus-check.py --engine art
python3 scripts/art-issues.py --case Guard --cycles 500
python3 scripts/art-issues.py --native --case NativeIds --cycles 500
```

The last two commands each completed 500 recreations of the activity in one process. After a
32-second cooldown, idle RSS went from 69 to 74 MiB for the guard and from 71 to 74 MiB for
the JNI check. Used heap ended at 3 MiB in both. The checks require at least one new frame per
recreation and allow up to 32 MiB of idle RSS growth.

The guard waits at most 400 ms when it would otherwise block forever. The native check loads the
parent library from a worker, compares the managed IDs with Bionic's `gettid`, `pthread_gettid_np`
and `syscall(SYS_gettid)`, and checks that each reported task directory exists. Direct kernel
instructions and host JNI libraries can still see the underlying JVM thread. The keyboard check
covers visibility and insets only. The Parcel checks omit Binder, descriptor ownership and
uninitialized gaps. The SDK probe stops before MapLibre initialization or rendering.

Two other cases still exceed the interpreter’s coverage. For [#1297](https://github.com/aglose/apksim/issues/1297),
the default engine passed all 52 Credential Manager checks. Both fixtures stopped in the interpreter at
`GetCredentialRequest.Builder`. For WebView reports such as [#1521](https://github.com/aglose/apksim/issues/1521),
the sample's `WebViewActivity` stopped at the WebView constructor. The default build on this host only
had a blank stand-in, so neither run could evaluate scrolling.
