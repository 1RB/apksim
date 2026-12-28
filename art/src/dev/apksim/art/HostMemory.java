package dev.apksim.art;

import java.lang.reflect.Method;

/**
 * Optional host-OS memory helpers (Windows C-heap trim and in-process Private Working Set via JDK 22+ FFM).
 * Safe no-op / -1 on JDK 17-21 or non-Windows hosts so the core interpreter stays JDK 17 compatible.
 */
final class HostMemory {
  /** Bit 8 of Windows PSAPI_WORKING_SET_BLOCK: 1 if the page is shareable, 0 if private. */
  static final long WS_SHARED_BIT = 0x100L;

  private static final boolean WINDOWS = System.getProperty("os.name", "").startsWith("Windows");
  private static volatile boolean loaded;
  private static Method trimFn, privateWsFn, workingSetFn;

  private HostMemory() {}

  private static void init() {
    if (loaded || !WINDOWS) return;
    synchronized (HostMemory.class) {
      if (loaded) return;
      try {
        Class<?> win = Class.forName("dev.apksim.art.WindowsMemory");
        trimFn = win.getDeclaredMethod("trim");
        privateWsFn = win.getDeclaredMethod("privateWorkingSetMb");
        workingSetFn = win.getDeclaredMethod("workingSetMb");
      } catch (ReflectiveOperationException | LinkageError ignored) {
        // JDK 17-21 build without art/ffm classes: Stats falls back to host queries and trim is a no-op.
      } finally {
        loaded = true;
      }
    }
  }

  /** Ask the host C allocator to return freed blocks back to the OS (Windows equivalent of MallocSpaceEfficient=1). */
  static void trim() {
    if (!WINDOWS) return;
    init();
    if (trimFn != null) try { trimFn.invoke(null); } catch (Throwable ignored) {}
  }

  /** Current process Private Working Set in MiB on Windows, or -1 if unavailable. */
  static long privateWorkingSetMb() {
    if (!WINDOWS) return -1;
    init();
    if (privateWsFn == null) return -1;
    try { return (long) privateWsFn.invoke(null); }
    catch (Throwable ignored) { return -1; }
  }

  /** Current process total Working Set in MiB on Windows, or -1 if unavailable. */
  static long workingSetMb() {
    if (!WINDOWS) return -1;
    init();
    if (workingSetFn == null) return -1;
    try { return (long) workingSetFn.invoke(null); }
    catch (Throwable ignored) { return -1; }
  }

  /** Compute Private Working Set in MiB from raw PSAPI_WORKING_SET_BLOCK entries. */
  static long privatePagesMb(long[] blocks, int count, int pageSize) {
    if (blocks == null || count <= 0 || pageSize <= 0) return -1;
    int limit = Math.min(count, blocks.length);
    long privatePages = 0;
    for (int i = 0; i < limit; i++) {
      if ((blocks[i] & WS_SHARED_BIT) == 0) privatePages++;
    }
    long mb = (privatePages * pageSize) >> 20;
    return mb > 0 ? mb : -1;
  }
}
