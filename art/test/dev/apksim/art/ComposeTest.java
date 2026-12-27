package dev.apksim.art;

import java.io.IOException;
import java.nio.file.Path;

/** End-to-end compiler ABI check against a normal, unmodified debug APK and the SQLite backend. */
public final class ComposeTest {
  private static void check(Framework f, String... snippets) throws IOException {
    String nodes = f.command("nodes");
    for (String snippet : snippets) {
      if (!nodes.contains(snippet)) throw new AssertionError("Missing " + snippet + " in " + nodes);
    }
  }

  private static void input(Framework f, String... commands) throws IOException {
    for (String command : commands) {
      String answer = f.command(command);
      if (answer.startsWith("error:")) throw new AssertionError(command + " -> " + answer);
    }
  }

  private static void list(Vm vm) {
    String type = "Landroidx/compose/runtime/snapshots/SnapshotStateList;";
    Object list = vm.callStatic("Landroidx/compose/runtime/SnapshotStateKt;", "mutableStateListOf", "()" + type);
    vm.call(list, "add", "(Ljava/lang/Object;)Z", "entry");
    if (!vm.framework.compose.pending()) throw new AssertionError("List mutation did not invalidate the UI");
    if (!"entry".equals(vm.call(list, "get", "(I)Ljava/lang/Object;", 0))) throw new AssertionError("List lookup");
    vm.call(list, "clear", "()V");
    if ((int) vm.call(list, "size", "()I") != 0) throw new AssertionError("List clear");
  }

  private static void pixels() {
    Shader program = new Shader("""
        uniform float gain;
        float green(float x) {
          float value = 0;
          for (int i = 0; i < 3; i++) { value += x; }
          return value;
        }
        half4 main(float2 p) { return half4(p.x / 256, green(gain), fract(p.y), 1); }
        """);
    // Exercise full batches, their boundary and a partial final batch.
    var image = new java.awt.image.BufferedImage(257, 2, java.awt.image.BufferedImage.TYPE_INT_RGB);
    var g = image.createGraphics();
    try {
      program.uniform("gain", .125f);
      program.paint(g, 0, 0, 257, 2);
      if (image.getRGB(0, 0) != 0xff006080 || image.getRGB(128, 1) != 0xff806080 ||
          image.getRGB(256, 0) != 0xffff6080) throw new AssertionError("Incorrect shader output");
      program.uniform("gain", .25f);
      program.paint(g, 0, 0, 257, 2);
      if (image.getRGB(128, 1) != 0xff80bf80) throw new AssertionError("Stale shader uniform");
    } finally {
      g.dispose();
      image.flush();
    }
  }

  public static void main(String[] args) throws Exception {
    pixels();
    Apk apk = Apk.read(Path.of(args[0]));
    var manifest = apk.manifest();
    Vm vm = new Vm(apk.files(), manifest.packageName());
    Framework f = vm.framework;
    try (var database = f.database; var workers = vm.threads) {
      boolean arm = args.length > 1 && args[1].equals("--translate-arm64");
      if (arm) vm.natives.enable(Path.of(args[0]), true);
      f.manifest = manifest;
      f.application(manifest.application());
      f.launch(manifest.activity("MainActivity"));
      check(f, "compact 411×891", "FAB clicks: 0", "100 places", "Save Item 1", "id=\"fab\"");
      if (arm) {
        ArmApkTest.compose(vm);
        NativeTest.callbacks(vm, false);
      }
      list(vm);
      input(f, "tap-text Add", "tap-text Add", "tap-text Save Item 1", "tap-text Saved 1");
      check(f, "FAB clicks: 2", "1 place", "Lisbon");
      input(f, "tap-text All", "tap-text Search places", "type lisbon");
      check(f, "10 places");
      input(f, "recreate");
      check(f, "10 places", "Saved 1", "FAB clicks: 2", "lisbon");
      input(f, "tap-text lisbon", "type x");
      check(f, "text=\"0 places\"");
      input(f, "key DEL");
      check(f, "10 places");
      input(f, "tap-text Clear search", "drag 410 1450 410 250");
      check(f, "Item 12");
      input(f, "drag 410 250 410 1450", "tap-text More options", "tap-text Reset counter");
      check(f, "FAB clicks: 0", "Saved 1");

      input(f, "tap-text Trips");
      check(f, "Italian vacation", "Tokyo weekend", "Alps ski trip");
      input(f, "tap-text Rename", "tap-text Trip note", "type carry-on");
      check(f, "Roman vacation", "carry-on");
      input(f, "recreate");
      check(f, "Roman vacation", "Trip note");
      if (f.nodes().contains("carry-on")) throw new AssertionError("remember survived recreation");
      input(f, "tap-text Home", "tap-text Trips");
      check(f, "Roman vacation");
      input(f, "tap-text Home", "tap-text Open Item 1", "tap-text Pick a date", "tap-text Next month",
          "tap-text 17", "tap-text Set date");
      check(f, "Leaving ");
      input(f, "tap-text More", "tap-text Book");
      check(f, "Book Item 1?", "3 by");
      input(f, "tap-text Book");
      check(f, "Booked Item 1 for 3");
      input(f, "back");
      check(f, "Saved 1", "FAB clicks: 0");

      FrameworkTest.effects(vm);
      input(f, "tap-text Settings", "tap-text Camera", "tap-text Locate");
      check(f, "camera: denied", "location: denied");
      input(f, "tap-text Home");
      check(f, "Saved 1");
      var frame = f.render();
      if (frame.getWidth() != f.width || frame.getHeight() != f.height) throw new AssertionError("Frame size");
      frame.flush();
      f.launch(manifest.activity("FaultsActivity"));
      check(f, "Panel label", "Loading trips", "count: 0", "saved: 0");
      input(f, "tap-text Add to count", "tap-text Add to saved");
      check(f, "count: 1", "saved: 1");
      input(f, "recreate");
      check(f, "count: 0", "saved: 1");
      f.launch(manifest.activity("InteropActivity"));
      check(f, "tapped: none", "Row 0", "Row 2");
      input(f, "tap-text Row 2");
      check(f, "tapped: Row 2");
      input(f, "drag 120 1250 120 250", "tap-text Row 15", "drag 120 250 120 1250");
      check(f, "tapped: Row 15");
      if (arm) {
        Object value = vm.callStatic("Ldev/apksim/composeapp/DepJavaFixture;", "grandValue", "()I");
        if (!value.equals(30)) throw new AssertionError("JNI after recreation");
        System.out.println("ComposeApp translated JNI" + vm.natives.stats());
      }
      workers.checkFailure();
    }
    System.out.println("Compose guest UI, input, effects, SQLite and recomposition passed");
  }
}
