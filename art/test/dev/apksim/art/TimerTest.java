package dev.apksim.art;

import java.nio.file.Path;
import java.util.concurrent.*;
import java.util.regex.*;

/** Verify the app's own clocks and its worker-to-main handoff while the UI thread also sleeps. */
public final class TimerTest {
  public static void main(String[] args) throws Exception {
    Apk apk = Apk.read(Path.of(args[0]));
    // This activity calls finish() 300 ms after onCreate. Even if composing
    // the first frame runs long, the following turn must still finish cleanly.
    Vm exit = new Vm(apk.files(), apk.manifest().packageName());
    try (var workers = exit.threads) {
      var screen = exit.framework;
      screen.manifest = apk.manifest();
      screen.application(screen.manifest.application());
      long[] clock = {0};
      screen.clock = () -> clock[0] += 500;
      screen.launch(screen.manifest.activity("ExitActivity"));
      if (screen.finished() || screen.frames() == 0) throw new AssertionError("timer ran before first layout");
      screen.tick();
      if (!screen.finished()) throw new AssertionError("missed finish callback");
    }
    var manifest = apk.manifest();
    Vm vm = new Vm(apk.files(), manifest.packageName());
    Framework app = vm.framework;
    CountDownLatch wake = new CountDownLatch(1);
    vm.wakeup = wake::countDown;
    try (var workers = vm.threads) {
      app.manifest = manifest;
      app.application(manifest.application());
      app.launch(manifest.activity("TimerActivity"));
      for (String label : new String[]{"Sleep worker", "Sleep on main"}) {
        String result = app.command("tap-text " + label);
        if (!result.startsWith("tapped")) throw new AssertionError(label + " " + result);
      }
      if (!wake.await(10, TimeUnit.SECONDS)) throw new AssertionError("worker did not wake the UI");
      workers.checkFailure();
      app.tick();
      String nodes = app.nodes();
      Matcher m = Pattern.compile("20 x 100 ms took (\\d+) ms of wall time, clock moved (\\d+) ms").matcher(nodes);
      if (!m.find() || Long.parseLong(m.group(1)) < 1950
          || Math.abs(Long.parseLong(m.group(1)) - Long.parseLong(m.group(2))) > 100
          || !nodes.contains("500 ms deadline after")) throw new AssertionError(nodes);
      long later = app.now() + 61_000;
      app.clock = () -> later;
      app.tick();
      if (!app.nodes().contains("timer: finished after")) throw new AssertionError(app.nodes());
      System.out.println("Compose timer and UI wakeup passed, " + m.group());
    }
  }
}
