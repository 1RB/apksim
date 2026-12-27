package dev.apksim.art;

import java.io.*;
import java.nio.file.*;
import java.util.concurrent.TimeUnit;

/** Entry point of the optional standalone interpreter. Native APK libraries require explicit consent. */
public final class Main {
  private Path apk, token, shot;
  private final java.util.Map<String, Boolean> launchFlags = new java.util.HashMap<>();
  private String activity, device = "phone", locale = "en-US";
  private int port = -1, timeout;
  private boolean once, headless, quit, allowNative, translateArm, noNetwork;

  private static int number(String text, int max) {
    int n = Integer.parseInt(text);
    if (n < 1 || n > max) throw new IllegalArgumentException("expected 1-" + max + ", got " + text);
    return n;
  }

  private void parse(String[] args) {
    String engine = "art";
    for (int i = 0; i < args.length; i++) {
      String arg = args[i];
      if (arg.equals("--headless")) headless = true;
      else if (arg.equals("--exit-after-first-frame")) once = true;
      else if (arg.equals("--translate-arm64")) translateArm = true;
      else if (arg.equals("--allow-native")) allowNative = true;
      else if (arg.equals("--no-network")) noNetwork = true;
      else if (arg.equals("--fresh") || arg.equals("--no-autofill")) {
        // No app network APIs, autofill, or persistent data in this engine.
      } else if (!arg.startsWith("-")) {
        if (i != args.length - 1) throw new IllegalArgumentException("put options before the single APK");
        apk = Path.of(arg);
      } else {
        if (++i == args.length) throw new IllegalArgumentException("missing value for " + arg);
        String value = args[i];
        switch (arg) {
          case "--engine" -> engine = value;
          case "--ez" -> {
            if (value.isEmpty() || ++i == args.length ||
                !(args[i].equalsIgnoreCase("true") || args[i].equalsIgnoreCase("false")))
              throw new IllegalArgumentException("expected --ez KEY true|false");
            launchFlags.put(value, Boolean.valueOf(args[i]));
          }
          case "--activity" -> activity = value;
          case "--locale" -> locale = value;
          case "--device" -> device = value;
          case "--control" -> port = value.equals("auto") ? 0 : number(value, 65535);
          case "--control-token-file" -> token = Path.of(value);
          case "--timeout" -> timeout = number(value, 2592000);
          case "--shot" -> shot = Path.of(value);
          default -> throw new IllegalArgumentException(arg + ": not supported by the art engine");
        }
      }
    }
    if (!engine.equals("art")) throw new IllegalArgumentException("expected --engine art");
    if (translateArm && !allowNative) throw new IllegalArgumentException("--translate-arm64 requires --allow-native");
    if (allowNative && noNetwork)
      throw new IllegalArgumentException("--allow-native grants host access and cannot enforce --no-network");
    if (apk == null || !Files.isRegularFile(apk)) throw new IllegalArgumentException("expected a local APK, got " + apk);
    if (token != null && port < 0) throw new IllegalArgumentException("--control-token-file needs --control");
  }

  public static void main(String[] args) {
    Main main = new Main();
    try {
      main.parse(args);
      if (main.headless) System.setProperty("java.awt.headless", "true");
      main.run();
    } catch (Vm.Thrown e) {
      System.err.println("[apksim] art: app exception: " + e.getMessage());
      System.exit(10);
    } catch (IOException | IllegalArgumentException | UnsupportedOperationException | IndexOutOfBoundsException e) {
      System.err.println("[apksim] art: " + e.getMessage());
      for (Throwable frame : e.getSuppressed()) System.err.println("  " + frame.getMessage());
      System.exit(2);
    } catch (Exception e) {
      e.printStackTrace();
      System.exit(1);
    }
  }

  private void run() throws Exception {
    long start = ProcessHandle.current().info().startInstant().orElseGet(java.time.Instant::now).toEpochMilli();
    if (System.getenv("APKSIM_T0") != null) start = Long.parseLong(System.getenv("APKSIM_T0"));
    if (timeout > 0) {
      Thread watchdog = new Thread(() -> {
        try { TimeUnit.SECONDS.sleep(timeout); }
        catch (InterruptedException e) { return; }
        System.err.println("[apksim] art: --timeout " + timeout);
        System.exit(124);
      }, "apksim-art-timeout");
      watchdog.setDaemon(true);
      watchdog.start();
    }
    System.err.println("[apksim] experimental art engine: local DEX interpreter, trusted APKs only");
    Apk archive = Apk.read(apk);
    var manifest = archive.manifest();
    String target = manifest.activity(activity);
    Vm vm = new Vm(archive.files(), manifest.packageName());
    vm.resources.configure(apk, locale);
    Framework app = vm.framework;
    app.manifest = manifest;
    app.device(device);
    try (Database databases = app.database; GuestThreads threads = vm.threads; Control control = new Control(port, token)) {
      // Share the control wait with guest loopers. A full queue already guarantees a wakeup.
      Control.Request wake = new Control.Request(null);
      vm.wakeup = () -> { if (!control.requests.contains(wake)) control.requests.offer(wake); };
      if (allowNative) {
        System.err.println("[apksim] --allow-native: APK native code has unrestricted access to this host");
        vm.natives.enable(apk, translateArm);
      }
      app.application(manifest.application());
      app.launch(target, launchFlags);
      threads.checkFailure();
      if (app.finished()) return;
      control.listen(apk, device);
      try (Display window = headless || java.awt.GraphicsEnvironment.isHeadless() ? null :
          new Display(manifest.packageName(), control.requests)) {
        if (window == null && shot == null) app.render().flush(); // time an actual rasterized first frame
        if (window != null) {
          window.show(app.render());
          System.err.println("[apksim] window-open " + (System.currentTimeMillis() - start) + " ms");
        }
        if (shot != null) {
          String answer = app.command("shot " + shot.toAbsolutePath());
          if (answer.startsWith("error:")) throw new IOException(answer);
        }
        System.err.println("[apksim] first-frame " + (System.currentTimeMillis() - start) + " ms");
        if (once) return;
        int shown = app.frames(), trimmed = shown;
        long quiet = TimeUnit.SECONDS.toNanos(2);
        long trimAt = System.nanoTime() + quiet;
        long nextTrim = trimAt, lowWater = -1;
        Runtime heap = Runtime.getRuntime();
        while (!quit && !app.finished()) {
          threads.checkFailure();
          app.tick();
          if (app.finished()) break;
          if (shown != app.frames()) {
            if (window != null) window.show(app.render());
            trimAt = Math.max(nextTrim, System.nanoTime() + quiet);
            shown = app.frames();
          }
          long wait = app.nextDelay();
          if (trimAt != 0) {
            long left = TimeUnit.NANOSECONDS.toMillis(trimAt - System.nanoTime());
            if (left <= 0 && wait > 100) {
              if (lowWater < 0 || shown - trimmed >= 120 || heap.totalMemory() - heap.freeMemory() - lowWater >= (32L << 20)) {
                trimmed = shown;
                vm.trim();
                System.gc();
                lowWater = heap.totalMemory() - heap.freeMemory();
                nextTrim = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
              }
              trimAt = 0;
            } else if (left > 0) wait = Math.min(wait, left);
          }
          Control.Request r = control.requests.poll(wait, TimeUnit.MILLISECONDS);
          if (r == null || r == wake) continue;
          String line = r.line();
          boolean checked = line.startsWith("checked ");
          if (checked) line = line.substring(8);
          String result;
          try { result = answer(vm, line); }
          catch (IOException | InvalidPathException e) { result = "error: " + e.getMessage(); }
          r.answer().complete((checked ? (result.startsWith("error:") ? "failed " : "ok ") : "") + result);
          if (quit || app.finished()) r.sent().await(1, TimeUnit.SECONDS);
        }
      }
    } finally {
      if (Boolean.getBoolean("apksim.art.exitStats"))
        System.err.println("[apksim] exit-stats " + answer(vm, "stats"));
    }
  }

  private String answer(Vm vm, String line) throws IOException {
    if (line.equals("ping")) return "pong";
    if (line.equals("quit") || line.startsWith("quit ")) {
      quit = true;
      return "ok";
    }
    if (line.equals("stats")) return Stats.read(vm.framework.frames(), vm.loaded(), vm.instructions.sum()) + vm.natives.stats();
    return vm.framework.command(line);
  }
}
