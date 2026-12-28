package dev.apksim.art;

import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.nio.file.Path;
import static java.lang.foreign.ValueLayout.*;

/**
 * Windows native heap trimming and in-process Private Working Set measurement through JDK 22+ FFM.
 * Loaded only on Windows via {@link HostMemory}; never loaded on macOS or Linux.
 */
final class WindowsMemory {
  private static final Linker LINKER = Linker.nativeLinker();
  private static final SymbolLookup KERNEL = library("kernel32.dll");
  private static final SymbolLookup UCRT = library("ucrtbase.dll");
  private static final boolean X64 = ADDRESS.byteSize() == 8;
  private static final int PAGE_SIZE = pageSize();

  private static final MethodHandle
      CURRENT_PROCESS = find(KERNEL, "GetCurrentProcess", FunctionDescriptor.of(ADDRESS)),
      PROCESS_HEAP = find(KERNEL, "GetProcessHeap", FunctionDescriptor.of(ADDRESS)),
      HEAP_COMPACT = find(KERNEL, "HeapCompact", FunctionDescriptor.of(X64 ? JAVA_LONG : JAVA_INT, ADDRESS, JAVA_INT)),
      GET_MEMORY_INFO = find(KERNEL, "K32GetProcessMemoryInfo", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT)),
      QUERY_WORKING_SET = find(KERNEL, "K32QueryWorkingSet", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT)),
      HEAPMIN = find(UCRT, "_heapmin", FunctionDescriptor.of(JAVA_INT));

  private WindowsMemory() {}

  private static SymbolLookup library(String dll) {
    String root = System.getenv("SystemRoot");
    if (root == null || root.isBlank()) root = "C:\\Windows";
    Path path = Path.of(root, "System32", dll);
    try { return SymbolLookup.libraryLookup(path, Arena.global()); }
    catch (IllegalArgumentException | UnsatisfiedLinkError ignored) { return null; }
  }

  private static MethodHandle find(SymbolLookup lib, String name, FunctionDescriptor desc) {
    if (lib == null) return null;
    return lib.find(name).map(sym -> LINKER.downcallHandle(sym, desc)).orElse(null);
  }

  private static int pageSize() {
    MethodHandle info = find(KERNEL, "GetSystemInfo", FunctionDescriptor.ofVoid(ADDRESS));
    if (info == null) return 4096;
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment sys = arena.allocate(64);
      info.invokeExact(sys);
      int size = sys.get(JAVA_INT, 4);
      return size >= 4096 && (size & (size - 1)) == 0 ? size : 4096;
    } catch (Throwable ignored) {
      return 4096;
    }
  }

  /** Return freed C-heap blocks (JIT compilation arenas, native scratch buffers) back to Windows. */
  static void trim() {
    try {
      if (HEAPMIN != null) {
        int ignored = (int) HEAPMIN.invokeExact();
      }
    } catch (Throwable ignored) {}
    try {
      if (PROCESS_HEAP != null && HEAP_COMPACT != null) {
        MemorySegment heap = (MemorySegment) PROCESS_HEAP.invokeExact();
        if (!heap.equals(MemorySegment.NULL)) {
          if (X64) {
            long ignored = (long) HEAP_COMPACT.invokeExact(heap, 0);
          } else {
            int ignored = (int) HEAP_COMPACT.invokeExact(heap, 0);
          }
        }
      }
    } catch (Throwable ignored) {}
  }

  /**
   * Current process Private Working Set in MiB (resident private pages only, excluding shared DLLs,
   * lib/modules, mapped CDS archives and clean read-only file mappings — matching macOS phys_footprint).
   */
  static long privateWorkingSetMb() {
    if (CURRENT_PROCESS == null) return -1;
    try {
      MemorySegment proc = (MemorySegment) CURRENT_PROCESS.invokeExact();
      long ex2 = privateFromEx2(proc);
      if (ex2 > 0) return ex2;
      return privateFromWorkingSet(proc);
    } catch (Throwable ignored) {
      return -1;
    }
  }

  /** Total Working Set in MiB (private + shared resident pages). */
  static long workingSetMb() {
    if (CURRENT_PROCESS == null || GET_MEMORY_INFO == null) return -1;
    int cb = X64 ? 72 : 40;
    int offset = X64 ? 16 : 12;
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment proc = (MemorySegment) CURRENT_PROCESS.invokeExact();
      MemorySegment counters = arena.allocate(cb);
      counters.set(JAVA_INT, 0, cb);
      if ((int) GET_MEMORY_INFO.invokeExact(proc, counters, cb) == 0) return -1;
      long bytes = X64 ? counters.get(JAVA_LONG, offset) : Integer.toUnsignedLong(counters.get(JAVA_INT, offset));
      long mb = bytes >> 20;
      return mb > 0 ? mb : -1;
    } catch (Throwable ignored) {
      return -1;
    }
  }

  // PROCESS_MEMORY_COUNTERS_EX2 (Windows 10 1903+ / Windows 11):
  // 64-bit: cb(4) PageFaultCount(4) + 10*SIZE_T(80) + SharedCommitUsage(8) = 96 bytes; PrivateWorkingSetSize at 80.
  // 32-bit: cb(4) PageFaultCount(4) + 10*SIZE_T(40) + SharedCommitUsage(8) = 56 bytes; PrivateWorkingSetSize at 44.
  private static long privateFromEx2(MemorySegment proc) throws Throwable {
    if (GET_MEMORY_INFO == null) return -1;
    int cb = X64 ? 96 : 56;
    int offset = X64 ? 80 : 44;
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment counters = arena.allocate(cb);
      counters.set(JAVA_INT, 0, cb);
      if ((int) GET_MEMORY_INFO.invokeExact(proc, counters, cb) == 0) return -1;
      long bytes = X64 ? counters.get(JAVA_LONG, offset) : Integer.toUnsignedLong(counters.get(JAVA_INT, offset));
      long mb = bytes >> 20;
      return mb > 0 ? mb : -1;
    }
  }

  // K32QueryWorkingSet works on every Windows 7/10/11 build: returns PSAPI_WORKING_SET_INFORMATION
  // where each PSAPI_WORKING_SET_BLOCK has bit 8 (0x100) = Shared.
  private static long privateFromWorkingSet(MemorySegment proc) throws Throwable {
    if (QUERY_WORKING_SET == null) return -1;
    int word = X64 ? 8 : 4;
    int capacity = 65_536;
    for (int attempt = 0; attempt < 3; attempt++) {
      long byteLen = (long) word * (capacity + 1L);
      if (byteLen > (64L << 20)) return -1;
      try (Arena arena = Arena.ofConfined()) {
        MemorySegment buf = arena.allocate(byteLen);
        int ok = (int) QUERY_WORKING_SET.invokeExact(proc, buf, (int) byteLen);
        long entries = X64 ? buf.get(JAVA_LONG, 0) : Integer.toUnsignedLong(buf.get(JAVA_INT, 0));
        if (ok == 0) {
          if (entries <= capacity || entries > 4_000_000L) return -1;
          capacity = (int) Math.min(entries + 8192L, 4_000_000L);
          continue;
        }
        int count = (int) Math.min(entries, capacity);
        long privatePages = 0;
        for (int i = 0; i < count; i++) {
          long block = X64 ? buf.get(JAVA_LONG, (long) word * (i + 1)) : Integer.toUnsignedLong(buf.get(JAVA_INT, (long) word * (i + 1)));
          if ((block & HostMemory.WS_SHARED_BIT) == 0) privatePages++;
        }
        long mb = (privatePages * PAGE_SIZE) >> 20;
        return mb > 0 ? mb : -1;
      }
    }
    return -1;
  }
}
