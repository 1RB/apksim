package dev.apksim.art;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/** Exercises real activity code, callbacks and UI state from the repository's APKs, without an SDK or display. */
public final class FrameworkTest {
  private static volatile long millis;

  private static Framework launch(String name, String device) throws Exception {
    return launchVm(name, device).framework;
  }

  private static Vm launchVm(String name, String device) throws Exception {
    return launchVm(name, device, null);
  }

  private static Vm launchVm(String name, String device, String activity) throws Exception {
    String fixture = name + "-fixture";
    Path path = Path.of("testapks", fixture, fixture + ".apk");
    Apk apk = Apk.read(path);
    var manifest = apk.manifest();
    Vm vm = new Vm(apk.files(), manifest.packageName());
    vm.resources.configure(path, "en-US");
    Framework f = vm.framework;
    f.manifest = manifest;
    f.clock = () -> millis;
    f.device(device);
    f.application(manifest.application());
    f.launch(manifest.activity(activity));
    return vm;
  }

  private static void expect(String answer, String part) {
    if (!answer.contains(part)) throw new AssertionError("expected " + part + " in " + answer);
  }

  private static void color(Framework f, int x, int y, int expected) {
    var image = f.render();
    int rgb = image.getRGB(x, y);
    image.flush();
    if (expected != rgb) throw new AssertionError("pixel at " + x + "," + y + " was " + Integer.toHexString(rgb));
  }

  // Obfuscated kotlin-reflect reads the app's own @Metadata, method table,
  // and .kotlin_builtins resources. Its internal class names vary across builds.
  private static void kotlinReflection() throws Exception {
    PrintStream previous = System.err;
    ByteArrayOutputStream lines = new ByteArrayOutputStream();
    try (PrintStream log = new PrintStream(lines, true, StandardCharsets.UTF_8)) {
      System.setErr(log);
      Vm vm = launchVm("kotlin-reflect", "phone");
      try (var workers = vm.threads) {
        vm.framework.tick();
        workers.checkFailure();
        Object loader = vm.callStatic("Ljava/lang/ClassLoader;", "getSystemClassLoader", "()Ljava/lang/ClassLoader;");
        if (vm.call(loader, "getResource", "(Ljava/lang/String;)Ljava/net/URL;", "dev/apksim/art/Vm.class") != null)
          throw new AssertionError("host classpath accessible");
        try {
          vm.call(loader, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;", "dev.apksim.art.Vm");
          throw new AssertionError("host class accessible");
        } catch (Vm.Thrown t) {
          if (!(t.value instanceof ClassNotFoundException)) throw t;
        }
      }
    } finally {
      System.setErr(previous);
    }
    String trace = lines.toString(StandardCharsets.UTF_8);
    expect(trace, "primary constructor's parameters: value: kotlin.String");
    expect(trace, "annotation: true");
  }

  private static void results() throws Exception {
    // The app changes the result after finish, including a nested Bundle and a byte array. The
    // caller should see the original values, even when it finishes itself during onActivityResult.
    PrintStream previous = System.err;
    ByteArrayOutputStream lines = new ByteArrayOutputStream();
    try (PrintStream log = new PrintStream(lines, true, StandardCharsets.UTF_8)) {
      System.setErr(log);
      Vm vm = launchVm("result", "phone");
      Framework f = vm.framework;
      try (var workers = vm.threads) {
        for (int i = 0; i < 32 && !f.finished(); i++) {
          // The late dialog belongs to a real HandlerThread. Allow it to attach
          // before fast-forwarding the main thread to the cover activity's timer.
          long delay = f.nextDelay();
          if (delay > 0 && workers.active()) {
            long deadline = System.nanoTime() + Math.min(5000, delay) * 1_000_000L;
            while (f.nextDelay() > 0 && System.nanoTime() < deadline) {
              workers.checkFailure();
              Thread.sleep(5);
            }
          }
          millis += f.nextDelay();
          f.tick();
          workers.checkFailure();
        }
        if (!f.finished()) throw new AssertionError("result app did not finish");
      }
    } finally {
      System.setErr(previous);
    }
    String trace = lines.toString(StandardCharsets.UTF_8);
    for (int page : new int[]{1, 2, 3, 4, 5, 7}) {
      String state = page == 3 || page == 4 ? "paused" : "started";
      expect(trace, "result " + page + " " + state + " data=true");
    }
    expect(trace, "nested 106 true");
    expect(trace, "dialogFocus true");
    String sequence = trace.lines().map(line -> line.replace("I/ResultCheck: ", ""))
        .collect(java.util.stream.Collectors.joining("|"));
    expect(sequence, "cover focus true|cover focus false|cover focus true|cover check true|resume 8|done");
  }

  // ComposeTest calls this with a running Home screen. The app polls preferences
  // in a LaunchedEffect. Its real Kotlin continuation must survive recomposition.
  static void effects(Vm vm) throws Exception {
    Framework f = vm.framework;
    var clock = f.clock;
    millis = f.now();
    f.clock = () -> millis;
    try {
      f.command("tap-text Settings");
      expect(f.command("nodes"), "background: job -, alarm -, service -");
      Object ctx = vm.allocate("Landroid/content/Context;");
      Object prefs = vm.call(ctx, "getSharedPreferences", "(Ljava/lang/String;I)Landroid/content/SharedPreferences;",
          "background", 0);
      Object edit = vm.call(prefs, "edit", "()Landroid/content/SharedPreferences$Editor;");
      vm.call(edit, "putBoolean", "(Ljava/lang/String;Z)Landroid/content/SharedPreferences$Editor;", "service", 1);
      vm.call(edit, "apply", "()V");
      millis += 299;
      expect(f.command("nodes"), "background: job -, alarm -, service -");
      millis++;
      expect(f.command("nodes"), "background: job -, alarm -, service ran");
      vm.call(edit, "remove", "(Ljava/lang/String;)Landroid/content/SharedPreferences$Editor;", "service");
      vm.call(edit, "apply", "()V");
      f.command("tap-text Home");
      f.tick();
      if (f.compose.effects.delay() != 60_000) throw new AssertionError("effect leaked after disposal");
      f.command("tap-text Shader");
      f.tick();
      if (f.compose.effects.delay() != 16) throw new AssertionError("frame clock did not schedule");
      millis += 16;
      f.tick();  // First frame records the animation's start time.
      int frames = f.frames();
      millis += 16;
      f.tick();
      if (f.frames() == frames) throw new AssertionError("animated time did not advance");
      f.command("tap-text Home");
      f.tick();
      if (f.compose.effects.delay() != 60_000) throw new AssertionError("frame clock leaked after disposal");
    } finally {
      f.clock = clock;
    }
  }

  private static void loopers() throws InterruptedException {
    var done = new java.util.concurrent.CountDownLatch(1);
    Vm vm = new Vm(java.util.List.of(), "fixture");
    Vm.Obj thread = vm.allocate(Loopers.THREAD);
    vm.call(thread, "<init>", "(Ljava/lang/String;)V", "worker");
    vm.call(thread, "start", "()V");
    Object looper = vm.call(thread, "getLooper", "()Landroid/os/Looper;");
    Object main = vm.callStatic(Loopers.LOOPER, "getMainLooper", "()Landroid/os/Looper;");
    Vm.Obj handler = vm.allocate(Loopers.HANDLER);
    vm.call(handler, "<init>", "(Landroid/os/Looper;)V", looper);
    Vm.Obj task = vm.allocate("Ljava/lang/Runnable;");
    task.data = new Dynamic.Target() {
      public boolean matches(String key) { return key.equals("run()V"); }
      public Object call(Vm guest, String key, Object[] words) {
        if (guest.callStatic(Loopers.LOOPER, "myLooper", "()Landroid/os/Looper;") != looper ||
            guest.callStatic("Ljava/lang/Thread;", "currentThread", "()Ljava/lang/Thread;") != thread ||
            guest.call(looper, "getThread", "()Ljava/lang/Thread;") != thread ||
            !guest.call(thread, "getName", "()Ljava/lang/String;").equals("worker"))
          throw new AssertionError("incorrect worker identity");
        done.countDown();
        return null;
      }
    };
    vm.call(handler, "post", "(Ljava/lang/Runnable;)Z", task);
    boolean ran = done.await(5, java.util.concurrent.TimeUnit.SECONDS);
    vm.threads.checkFailure();
    if (!ran) throw new AssertionError("task was not dispatched");
    if (vm.callStatic(Loopers.LOOPER, "myLooper", "()Landroid/os/Looper;") != main)
      throw new AssertionError("did not restore the main thread");
    vm.call(thread, "quit", "()Z");
    vm.call(thread, "join", "(J)V", 5000L);
    if ((int) vm.call(thread, "isAlive", "()Z") != 0) throw new AssertionError("worker still running");
    if ((int) vm.call(handler, "post", "(Ljava/lang/Runnable;)Z", task) != 0)
      throw new AssertionError("quit looper accepted work");
  }

  private static void parcels() throws Exception {
    Vm vm = launchVm("issues", "phone", ".Cursor");
    expect(vm.framework.nodes(), "cursor end seek short append");
    String type = "Landroid/os/Parcel;";
    Object p = vm.callStatic(type, "obtain", "()" + type);
    for (long n = 0; n < 32; n++) vm.call(p, "writeLong", "(J)V", n << 32 | n + 1);
    vm.call(p, "setDataPosition", "(I)V", 0);
    if (!vm.call(p, "dataAvail", "()I").equals(256) || !vm.call(p, "readInt", "()I").equals(1)
        || !vm.call(p, "readInt", "()I").equals(0) || !vm.call(p, "readLong", "()J").equals(0x100000002L))
      throw new AssertionError("Parcel growth or byte order");
    try {
      vm.call(p, "appendFrom", "(" + type + "II)V", p, 1, Integer.MAX_VALUE);
      throw new AssertionError("accepted overflowing source range");
    } catch (Vm.Thrown e) {
      if (!(e.value instanceof IllegalArgumentException)) throw e;
    }
    vm.call(p, "setDataPosition", "(I)V", Integer.MAX_VALUE);
    if (!vm.call(p, "readLong", "()J").equals(0L)) throw new AssertionError("short read");
    try {
      vm.call(p, "writeInt", "(I)V", 1);
      throw new AssertionError("accepted overflowing position");
    } catch (Vm.Thrown e) {
      if (!(e.value instanceof IllegalArgumentException)) throw e;
    }
    vm.call(p, "recycle", "()V");
  }

  private static void guestMedia() throws Exception {
    Vm vm = launchVm("back", "phone");
    Framework f = vm.framework;
    String images = "android.permission.READ_MEDIA_IMAGES", videos = "android.permission.READ_MEDIA_VIDEO";
    f.manifest.startTag("uses-permission", java.util.Map.of("android:name", images));
    Object activity = f.activeRoot().context;
    String request = "([Ljava/lang/String;I)V";
    String[] names = {images, videos};
    vm.call(activity, "requestPermissions", request, names, 1);
    expect(f.command("nodes"), "Allow access to media?");
    f.command("back");
    if (f.context.permission(images) == 0) throw new AssertionError("back granted media access");
    vm.call(activity, "requestPermissions", request, names, 2);
    expect(f.command("tap-text Allow"), "tapped");
    if (f.context.permission(images) != 0 || f.context.permission(videos) == 0)
      throw new AssertionError("media permission declaration not enforced");

    vm.storage.directory("/sdcard/Pictures");
    vm.storage.directory("/sdcard/Android/data/test/files");
    for (String path : new String[]{"Pictures/a.jpg", "Pictures/b.png", "Pictures/c.mp4", "Android/data/test/files/private.jpg"})
      vm.call(vm.storage.file("/sdcard/" + path), "createNewFile", "()Z");
    Object resolver = vm.call(activity, "getContentResolver", "()Landroid/content/ContentResolver;");
    Object uri = vm.callStatic("Landroid/provider/MediaStore$Files;", "getContentUri",
        "(Ljava/lang/String;)Landroid/net/Uri;", "external");
    Object options = vm.construct(Extras.BUNDLE);
    vm.call(options, "putStringArray", "(Ljava/lang/String;[Ljava/lang/String;)V", "android:query-arg-sort-columns", new String[]{"_id"});
    vm.call(options, "putInt", "(Ljava/lang/String;I)V", "android:query-arg-sort-direction", 1);
    Object cursor = vm.call(resolver, "query",
        "(Landroid/net/Uri;[Ljava/lang/String;Landroid/os/Bundle;Landroid/os/CancellationSignal;)Landroid/database/Cursor;",
        uri, new String[]{"_display_name"}, options, null);
    if ((int) vm.call(cursor, "getCount", "()I") != 2 || (int) vm.call(cursor, "moveToNext", "()Z") != 1
        || !"b.png".equals(vm.call(cursor, "getString", "(I)Ljava/lang/String;", 0)))
      throw new AssertionError("wrong guest media rows");
    vm.call(cursor, "close", "()V");

    f.manifest.startTag("uses-permission", java.util.Map.of("android:name", AndroidContext.MANAGE_MEDIA));
    Object intent = vm.construct(Extras.INTENT);
    vm.call(intent, "setAction", "(Ljava/lang/String;)" + Extras.INTENT, "android.settings.REQUEST_MANAGE_MEDIA");
    vm.call(intent, "setData", "(" + Extras.URI_TYPE + ")" + Extras.INTENT,
        Extras.uri(java.net.URI.create("package:" + f.context.pkg)));
    vm.call(activity, "startActivityForResult", "(" + Extras.INTENT + "I)V", intent, 3);
    expect(f.command("nodes"), "Allow media management?");
    expect(f.command("tap-text Allow"), "tapped");
    if ((int) vm.callStatic("Landroid/provider/MediaStore;", "canManageMedia", "(Landroid/content/Context;)Z", activity) != 1
        || f.context.permission(AndroidContext.MANAGE_FILES) == 0)
      throw new AssertionError("special media access scope");
    vm.threads.close();
  }

  public static void main(String[] args) throws Exception {
    // Exercise the same DEX as scripts/art-issues.py, including the Windows standalone build.
    expect(launch("issues", "phone").nodes(), "guard passed");
    expect(launchVm("issues", "phone", ".Pool").framework.nodes(), "pool passed");
    parcels();
    guestMedia();
    Framework tags = launchVm("issues", "phone", ".Ids").framework;
    for (int tag : new int[]{1, 158, 1460}) expect(tags.nodes(), "tag " + tag + "\"");

    // Phone's first key goes to the first view. A TV has initial focus. cell12 consumes UP in a DEX listener.
    for (String device : new String[]{"phone", "tv"}) {
      Framework f = launch("focus", device);
      if (device.equals("phone")) f.command("key DPAD_RIGHT");
      f.command("key DPAD_RIGHT");
      f.command("key DPAD_RIGHT");
      f.command("key DPAD_DOWN");
      f.command("key DPAD_UP");
      f.tick();
      int lastColumn = device.equals("phone") ? 550 : 1282;
      color(f, lastColumn, 204, 0xffffcc00);
      color(f, lastColumn, 4, 0xffffffff);
      f.command("key DPAD_LEFT");
      f.tick();
      color(f, lastColumn, 204, 0xffffffff);
    }

    Framework keyboard = launch("keyboard", "phone");
    keyboard.command("type quote \" and slash \\");
    expect(keyboard.nodes(), "quote \\\" and slash \\\\");
    keyboard.command("keyboard soft on");
    keyboard.command("keyboard show");
    keyboard.command("tap-text Check keyboard");
    expect(keyboard.nodes(), "ime: visible=true");
    keyboard.command("tap-text Hide keyboard");
    millis += 699;
    expect(keyboard.command("nodes"), "ime: visible=true");
    millis++;
    expect(keyboard.command("nodes"), "ime: visible=false");

    Framework back = launch("back", "phone");
    millis += 300;
    back.command("back");
    expect(back.command("activity"), ".Main");
    back.command("tap-text Open second");
    expect(back.command("stack"), ".Second=resumed; dev.apksim.backfixture.Main=stopped");
    back.command("key BACK");
    expect(back.command("stack"), ".Main=resumed");

    loopers();
    results();
    kotlinReflection();
    expect(launch("gaps", "phone").nodes(), "gaps fixture");
    expect(launch("push", "phone").nodes(), "Push fixture");
    color(launch("navbar", "phone"), 500, 500, 0xff2060a0);
    expect(launch("reader", "phone").command("nodes"), "desc=\"Movement, 0 of 2\"");
    // Optional large multidex APK. Use its actual custom Application, then launch Kotlin View activities.
    if (args.length == 1) {
      Apk apk = Apk.read(Path.of(args[0]));
      Vm vm = new Vm(apk.files(), apk.manifest().packageName());
      vm.resources.configure(Path.of(args[0]), "en-US");
      Framework f = vm.framework;
      f.manifest = apk.manifest();
      f.application(f.manifest.application());
      // The APK's MainScope loads its coroutine dispatcher from META-INF/services,
      // invokes Handler.createAsync reflectively and collects a Flow on the main queue.
      f.launch(f.manifest.activity("FoldActivity"));
      String fold = f.command("nodes");
      expect(fold, "fold: none");
      expect(fold, "layouts: 1");
      expect(fold, "hinge: no sensor");
      f.command("back");
      f.tick();
      vm.threads.checkFailure();
      if (!vm.assignable("Landroid/window/OnBackAnimationCallback;", "Landroid/window/OnBackInvokedCallback;"))
        throw new AssertionError("predictive back callback is not a back callback");
      Object page = vm.findClass(f.manifest.packageName() + ".ViewAnimationsActivity$Page", false);
      int flags = (int) vm.call(page, "getModifiers", "()I");
      if (!java.lang.reflect.Modifier.isStatic(flags) || !java.lang.reflect.Modifier.isPublic(flags))
        throw new AssertionError("missing DEX inner class modifiers: " + flags);
      f.launch(f.manifest.activity("TouchesActivity"));
      f.command("tap 220 330");
      expect(f.command("nodes"), "DOWN 0 0/1; UP 0 0/1");
      f.command("pinch 400 500 100 200");
      expect(f.command("nodes"), "POINTER_DOWN 1 0/1 1/1; MOVE 0 0/1 1/1; POINTER_UP 1 0/1 1/1; UP 0 0/1");
      f.command("back");
      f.tick();
      f.launch(f.manifest.activity("SecondActivity"));
      f.command("tap-text Tap 1");
      expect(f.nodes(), "Stack 1: 1 taps");
      f.command("recreate");
      expect(f.command("nodes"), "Stack 1: 1 taps");
      f.command("tap-text Deeper");
      expect(f.command("nodes"), "Stack 2: 0 taps");
      f.command("back");
      expect(f.command("nodes"), "Stack 1: 1 taps");
      f.command("back");
      f.tick();
      f.launch(f.manifest.activity("LoginActivity"));
      f.command("tap-text Username");
      f.command("type tester");
      f.command("tap-text Password");
      f.command("type apksim-test");
      if (f.nodes().contains("apksim-test")) throw new AssertionError("unmasked password");
      f.command("tap-text Sign in");
      expect(f.command("nodes"), "Signed in as tester");
      f.command("tap-text Account");
      expect(f.command("nodes"), "Account: tester");
      f.command("back");
      f.command("back");
      f.tick();
      f.launch(f.manifest.activity("RecreateActivity"));
      f.command("tap-text Recreate twice");
      expect(f.command("nodes"), "recreate: instances 2, live 1");
      f.command("tap-text Recreate from onCreate");
      expect(f.command("nodes"), "recreate: instances 4, live 1");
      vm.threads.checkFailure();
      vm.threads.close();
    }
    System.out.println("ART framework checks passed");
  }
}
