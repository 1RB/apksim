package dev.apksim.art;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

/** The Bionic imports exercised by Flutter must work without a native C library on the host. */
final class ArmLibcTest {
  private final ArmRuntime rt;
  private final ArmRuntime.State state;
  private final ArmCpu cpu;
  private final ArmMemory mem;

  static void run(Path apk) throws Exception {
    Vm vm = new Vm(List.of(), "test.libc");
    try (var threads = vm.threads) {
      vm.natives.enable(apk, true);
      new ArmLibcTest(vm.natives.armRuntime()).run();
      threads.checkFailure();
    }
  }

  private ArmLibcTest(ArmRuntime runtime) {
    rt = runtime;
    mem = rt.mem;
    state = rt.new State();
    rt.attach(state);
    cpu = new ArmCpu(mem);
    cpu.tls = state.tls;
  }

  private long call(String name, long... args) {
    System.arraycopy(args, 0, cpu.x, 0, args.length);
    return rt.libc.call(name, cpu, state);
  }

  private static void check(long expected, long value) {
    if (expected != value) throw new AssertionError("expected " + expected + ", got " + value);
  }

  private long text(String value) {
    byte[] bytes = (value + "\0").getBytes(StandardCharsets.UTF_8);
    long ptr = mem.allocate(bytes.length);
    mem.put(ptr, bytes);
    return ptr;
  }

  private void assets() {
    rt.vm.resources.configure(Path.of("testapks/credentials-fixture/credentials-fixture-plain.apk"), "en-US");
    Object context = rt.vm.allocate("Landroid/content/Context;");
    Object manager = rt.vm.call(context, "getAssets", "()Landroid/content/res/AssetManager;");
    long peer = call("AAssetManager_fromJava", state.env, state.refs.local(manager));
    check(0, call("AAssetManager_open", peer, text("../AndroidManifest.xml"), 0));
    long path = text("dexopt/baseline.prof");
    int before = mem.used();
    long asset = call("AAssetManager_open", peer, path, 3);
    if (call("AAsset_getLength", asset) < 4) throw new AssertionError("empty asset");
    check(0x006f7270, mem.read(call("AAsset_getBuffer", asset), 4)); // pro\0
    call("AAsset_close", asset);
    check(before, mem.used());
  }

  private void window(long out) {
    GuestSurface surface = new GuestSurface(rt.vm);
    View v = new View(rt.vm.allocate(GuestSurface.VIEW), GuestSurface.VIEW, null);
    v.attached = true;
    v.width = 2;
    v.height = 1;
    surface.size(v);
    int before = mem.used();
    long window = call("ANativeWindow_fromSurface", state.env, state.refs.local(surface.surface));
    check(1, call("ANativeWindow_getFormat", window));
    check(0, call("ANativeWindow_lock", window, out, 0));
    check(2, mem.read(out + 8, 4));
    long bits = mem.read(out + 16, 8);
    mem.write(bits, 4, 0xff0000ffL);
    mem.write(bits + 4, 4, 0xffff0000L);
    check(0, call("ANativeWindow_unlockAndPost", window));
    var image = new java.awt.image.BufferedImage(2, 1, java.awt.image.BufferedImage.TYPE_INT_ARGB);
    var g = image.createGraphics();
    try { surface.draw(g, v); }
    finally { g.dispose(); }
    check(0xffff0000, image.getRGB(0, 0));
    check(0xff0000ff, image.getRGB(1, 0));
    call("ANativeWindow_release", window);
    check(before, mem.used());
  }

  private void aligned() {
    long out = mem.allocate(8);
    int before = mem.used();
    check(22, call("posix_memalign", out, 24, 16));
    check(0, mem.read(out, 8));
    for (int i = 0; i < 50; i++) {
      check(0, call("posix_memalign", out, 4096, 77));
      long p = mem.read(out, 8);
      check(0, p & 4095);
      mem.write(p + 76, 1, 42);
      call("free", p);
    }
    check(before, mem.used());
    mem.free(out);
  }

  private void run() {
    aligned();
    long out = mem.allocate(128);
    long exe = text("/proc/self/exe");
    check(0, call("lstat64", exe, out));
    check(0120000, mem.read(out + 16, 4) & 0170000);
    long size = mem.read(out + 48, 8);
    mem.write(out + size, 1, 99);
    check(size, call("__readlink_chk", exe, out, 128, -1));
    check(99, mem.read(out + size, 1));
    String exePath = new String(mem.get(out, (int) size), StandardCharsets.UTF_8);
    if (!exePath.equals("/system/bin/app_process64")) throw new AssertionError(exePath);
    check(3, call("readlink", exe, out, 3));
    try {
      call("__readlink_chk", exe, out, 4, 3);
      throw new AssertionError("readlink ignored destination limit");
    } catch (IllegalArgumentException expected) {
      if (!expected.getMessage().contains("exceeds buffer")) throw expected;
    }
    mem.free(exe);
    assets();
    cpu.v[0] = Double.doubleToRawLongBits(-7.5);
    cpu.v[1] = Double.doubleToRawLongBits(3.0);
    call("fmod");
    check(Double.doubleToRawLongBits(-1.5), cpu.v[0]);
    cpu.v[0] = Float.floatToIntBits(-0.5f);
    call("roundf");
    check(Integer.toUnsignedLong(Float.floatToIntBits(-1)), cpu.v[0]);
    mem.write(out + 64, 8, 0);
    check(out, call("gmtime_r", out + 64, out));
    check(70, mem.read(out + 20, 4));
    check(4, mem.read(out + 24, 4));
    check(0, mem.read(out + 40, 8));
    check(0, call("gettimeofday", out, 0));
    long micros = mem.read(out + 8, 8);
    if (mem.read(out, 8) <= 0 || micros < 0 || micros >= 1_000_000) throw new AssertionError("bad timeval");
    long cwd = call("getcwd", 0, 0);
    check(47, mem.read(cwd, 2));
    check(0, call("getcwd", cwd, 1));
    check(34, mem.read(cpu.tls + 96, 4));
    call("free", cwd);
    window(out);
    long word = text("  -0x1afz");
    check(-431, call("strtol", word, out, 0));
    check(word + 8, mem.read(out, 8));
    check(Long.MAX_VALUE, call("strtol", text("9223372036854775808"), 0, 10));
    check(34, mem.read(call("__errno"), 4));
    check(-1, call("strtoull", text("18446744073709551615"), 0, 10));
    check(word + 3, call("memchr", word, '0', 4));
    check(0, call("memchr", word, '0', 3));
    long wide = text("\ud83d\ude80");
    check(4, call("mbtowc", out, wide, 4));
    check(0x1f680, mem.read(out, 4));
    check(-1, call("mbtowc", out, wide, 3));
    long locale = call("newlocale", 1, text("C"), 0);
    check(-1, call("uselocale", locale));
    check(1, call("__ctype_get_mb_cur_max"));
    check(locale, call("uselocale", -1));
    call("freelocale", locale);
    check(0, call("dlopen", text("missing.so"), 2));
    if (call("dlerror") == 0) throw new AssertionError("missing dlerror");
    check(0, call("dlerror"));

    long read = text("re");
    check(0, call("fopen", text("/etc/passwd"), read));
    check(2, mem.read(call("__errno"), 4));
    String path = rt.vm.storage.tempDir() + "/test.txt";
    Object stream = rt.vm.allocate("Ljava/io/FileOutputStream;");
    rt.vm.call(stream, "<init>", "(Ljava/lang/String;)V", path);
    rt.vm.call(stream, "write", "(I)V", 67);
    rt.vm.call(stream, "close", "()V");
    long file = call("fopen", text(path), read);
    check(1, call("fread", out, 1, 8, file));
    check(67, mem.read(out, 1));
    check(0, call("fread", out, 1, 8, file));
    check(0, call("fclose", file));

    long fd = call("timerfd_create", 1, 0x800);
    long main = call("ALooper_forThread");
    long time = mem.allocate(32);
    mem.write(time + 24, 8, 1);
    long callback = mem.executable(new byte[]{0, 0, (byte) 0x80, 0x52, (byte) 0xc0, 3, 0x5f, (byte) 0xd6}); // return 0
    check(1, call("ALooper_addFd", main, fd, -1, 1, callback, 0));
    check(0, call("timerfd_settime", fd, 1, time, 0));
    if (!rt.vm.framework.loopers.dispatch(rt.vm.framework.now())) throw new AssertionError("timer not dispatched");
    check(0, call("ALooper_removeFd", main, fd)); // zero return removed callback
    check(8, call("read", fd, out, 8));
    check(1, mem.read(out, 8));
    check(-1, call("read", fd, out, 8));
    check(0, call("close", fd));

    check(0, call("pipe2", out, 0x800));
    long reader = mem.read(out, 4), writer = mem.read(out + 4, 4), poll = call("epoll_create1", 0);
    mem.write(out, 4, 1);
    mem.write(out + 8, 8, 42);
    check(0, call("epoll_ctl", poll, 1, reader, out));
    check(0, call("epoll_wait", poll, out + 16, 1, 0));
    check(4, call("write", writer, word, 4));
    check(1, call("epoll_wait", poll, out + 16, 1, 0));
    check(42, mem.read(out + 24, 8));
    check(4, call("read", reader, out + 32, 8));
    check(mem.read(word, 4), mem.read(out + 32, 4));
    check(0, call("close", reader));
    check(0, call("close", writer));
    check(0, call("close", poll));

    // Dart reserves nearly 8 GiB to find a 4 GiB aligned region for compressed pointers.
    int idle = mem.used();
    long region = call("mmap", 0, 0x1fffff000L, 0, 0x4022, -1, 0);
    check(1L << 32, region);
    check(idle, mem.used());
    check(0, call("munmap", region + (1L << 32), 0xfffff000L));
    check(region, call("mmap", region, 4096, 3, 0x32, -1, 0));
    check(idle + 4096, mem.used());
    mem.write(region, 8, 123);
    check(123, mem.read(region, 8));
    check(0, call("mprotect", region, 4096, 1));
    try {
      mem.write(region, 8, 1);
      throw new AssertionError("read-only mapping accepted write");
    } catch (IllegalArgumentException expected) {}
    check(-1, call("mmap", region + 4096, 4096, 7, 0x32, -1, 0));
    check(0, call("munmap", region, 1L << 32));
    check(idle, mem.used());

    cpu.x[8] = 19;
    ArmSimd.execute(cpu, 0x9e03fd00); // ucvtf s0, x8, #1
    check(Float.floatToRawIntBits(9.5f), cpu.v[0]);
    cpu.v[1] = Double.doubleToRawLongBits(8.0);
    cpu.v[5] = Double.doubleToRawLongBits(7.0);
    cpu.hi[5] = Double.doubleToRawLongBits(3.0);
    ArmSimd.execute(cpu, 0x4e65f424); // fmax v4.2d, v1.2d, v5.2d
    check(cpu.v[1], cpu.v[4]);
    check(cpu.hi[5], cpu.hi[4]);

    long inc = mem.executable(new byte[]{0, 4, 0, (byte) 0x91, (byte) 0xc0, 3, 0x5f, (byte) 0xd6}); // x0++; ret
    int before = mem.used();
    for (int i = 0; i < 32; i++) {
      check(0, call("pthread_create", out, 0, inc, i));
      check(0, call("pthread_join", mem.read(out, 8), out + 8));
      check(i + 1, mem.read(out + 8, 8));
    }
    check(before, mem.used());
  }
}
