package dev.apksim.art;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.*;
import java.util.function.LongConsumer;
import java.util.function.ToLongFunction;
import java.util.zip.ZipFile;
import java.util.zip.ZipEntry;

/**
 * ELF64/AArch64 dynamic linker for the interpreter. All addresses, including those in
 * relocated data, belong to ArmMemory. The APK is read directly on either host.
 */
final class ArmElf {
  private static final String PREFIX = "lib/arm64-v8a/";
  private static final Set<String> SYSTEM = Set.of("libc.so", "libdl.so", "libm.so", "liblog.so",
      "libandroid.so", "libz.so", "libjnigraphics.so", "libEGL.so", "libGLESv1_CM.so", "libGLESv2.so",
      "libGLESv3.so", "libmediandk.so", "libOpenSLES.so", "libaaudio.so", "libvulkan.so", "libstdc++.so",
      "libnativewindow.so", "libcamera2ndk.so", "libOpenMAXAL.so");
  private final ArmMemory mem;
  private final Path apk;
  private final ToLongFunction<String> imports;
  private final LongConsumer constructor;
  private volatile List<Image> loaded = List.of();
  private long next = ArmMemory.IMAGE_START;
  private int tlsEnd = 512;
  private long serial;

  ArmElf(ArmMemory mem, Path apk, ToLongFunction<String> imports, LongConsumer constructor) {
    this.mem = mem;
    this.apk = apk;
    this.imports = imports;
    this.constructor = constructor;
  }

  private static void check(boolean ok, String reason) {
    if (!ok) throw new IllegalArgumentException(reason);
  }

  private static int bounded(long n, long max) {
    if (n < 0 || n > max) throw new IllegalArgumentException("ELF size or offset out of bounds: " + n);
    return (int) n;
  }

  private static long align(long n, long alignment) {
    return (n + alignment - 1) & -alignment;
  }

  private static Image find(List<Image> images, String file) {
    for (Image im : images) if (file.equals(im.file) || file.equals(im.soname)) return im;
    return null;
  }

  /** TLS+504 records the last image initialized on this thread. A rejected constructor
   * can leave this marker behind, so serials are never reused, even on load rollback. */
  void initTls(long tls) {
    List<Image> images = loaded;
    if (images.isEmpty()) return;
    long latest = images.get(images.size() - 1).generation;
    long previous = mem.read(tls + 504, 8);
    if (previous >= latest) return;
    for (int i = images.size() - 1; i >= 0; i--) {
      Image im = images.get(i);
      if (im.generation <= previous) break;
      if (im.tlsTemplate != null) mem.put(tls + im.tlsOffset, im.tlsTemplate);
    }
    mem.write(tls + 504, 8, latest);
  }

  long symbol(long handle, String name) {
    List<Image> images = loaded;
    if (handle == 0) return lookup(images, name);
    for (Image im : images) if (im.base == handle) return lookup(im.group, name);
    return 0;
  }

  private static long lookup(List<Image> scope, String name) {
    for (Image im : scope) {
      Long value = im.exports.get(name);
      if (value != null) return value;
    }
    return 0;
  }

  /** Map a whole group before binding it so cyclic dependency references can resolve. */
  synchronized long load(String name) {
    String file = name.startsWith("lib") && name.contains(".so") ? name : "lib" + name + ".so";
    Image old = find(loaded, file);
    if (old != null) return old.base;
    long mark = next;
    int tlsMark = tlsEnd;
    List<Image> before = loaded;
    List<Image> fresh = new ArrayList<>(), order = new ArrayList<>();
    boolean success = false;
    try {
      Image root;
      try (ZipFile zip = new ZipFile(apk.toFile())) {
        root = discover(zip, file, fresh, order);
      }
      for (Image im : fresh) im.group = im.scope();
      for (Image im : order) im.link(root.group);
      List<Image> images = new ArrayList<>(before);
      images.addAll(fresh);
      loaded = List.copyOf(images);
      for (Image im : order) im.initialize();
      success = true;
      return root.base;
    } catch (IOException | IllegalArgumentException | IndexOutOfBoundsException e) {
      UnsatisfiedLinkError error = new UnsatisfiedLinkError("ARM64 " + file + ": " + e.getMessage());
      error.initCause(e);
      throw error;
    } finally {
      if (!success) {
        // Include images loaded recursively from constructors.
        List<Image> current = loaded;
        loaded = before;
        if (current == before) for (Image im : fresh) im.unmap();
        else for (int i = before.size(); i < current.size(); i++) current.get(i).unmap();
        next = mark;
        tlsEnd = tlsMark;
      }
    }
  }

  private Image discover(ZipFile zip, String file, List<Image> fresh, List<Image> order) throws IOException {
    Image known = find(loaded, file);
    if (known == null) known = find(fresh, file);
    if (known != null) return known;
    check(loaded.size() + fresh.size() < 128, "too many ARM64 libraries");
    check(file.matches("[a-zA-Z0-9_+.-]{1,240}\\.so(?:\\.[0-9.]+)?"), "invalid library name");
    var entry = zip.getEntry(PREFIX + file);
    // Android packaging can strip a version suffix from a dependency's SONAME.
    if (entry == null && file.contains(".so.")) {
      entry = zip.getEntry(PREFIX + file.substring(0, file.indexOf(".so.") + 3));
    }
    if (entry == null) throw new IllegalArgumentException("missing " + PREFIX + file);
    String actual = entry.getName().substring(PREFIX.length());
    Image im = new Image(actual, next);
    fresh.add(im);
    try (Source source = new Source(zip, entry)) {
      im.map(source);
    }
    check(actual.equals(file) || file.equals(im.soname), "wrong SONAME for " + file);
    for (String dependency : im.needed) {
      if (!SYSTEM.contains(dependency)) im.deps.add(discover(zip, dependency, fresh, order));
    }
    order.add(im);
    return im;
  }

  // Stream file-backed segments into their final storage. A multi-megabyte .so need
  // never coexist on the heap with a second, complete copy of its uncompressed file.
  private static final class Source implements AutoCloseable {
    final ZipFile zip;
    final ZipEntry entry;
    final int size;
    InputStream in;
    int position;

    Source(ZipFile zip, ZipEntry entry) throws IOException {
      this.zip = zip;
      this.entry = entry;
      size = bounded(entry.getSize(), 64 << 20);
      in = zip.getInputStream(entry);
    }

    byte[] read(int offset, int length, int capacity) throws IOException {
      check(offset >= 0 && offset <= size - length, "invalid ELF file range");
      byte[] data = new byte[capacity];
      if (length == 0) return data;
      if (offset < position) {
        in.close();
        in = zip.getInputStream(entry);
        position = 0;
      }
      in.skipNBytes(offset - position);
      check(in.readNBytes(data, 0, length) == length, "truncated ELF file");
      position = offset + length;
      return data;
    }

    @Override public void close() throws IOException { in.close(); }
  }

  private final class Image {
    final long base;
    final long generation = ++serial;
    final String file;
    final List<Long> mapped = new ArrayList<>();
    final List<String> needed = new ArrayList<>();
    final List<Image> deps = new ArrayList<>();
    final Map<String, Long> exports = new HashMap<>();
    final Map<Integer, Long> tags = new HashMap<>();
    List<Image> group;
    String soname;
    long span, roStart, roEnd, strings, stringSize, symbols;
    int symbolCount, tlsOffset;
    byte[] tlsTemplate;

    Image(String file, long base) { this.file = file; this.base = base; }

    void unmap() { for (long start : mapped) mem.unmap(start); }

    List<Image> scope() {
      Set<Image> seen = new LinkedHashSet<>();
      ArrayDeque<Image> queue = new ArrayDeque<>();
      queue.add(this);
      while (!queue.isEmpty()) {
        Image im = queue.remove();
        if (seen.add(im)) queue.addAll(im.deps);
      }
      return List.copyOf(seen);
    }

    // Virtual offsets must also stay within this module. ArmMemory checks segment holes.
    long addr(long offset, long size) {
      if (size < 0 || offset < 0 || offset > span - size)
        throw new IllegalArgumentException(file + " outside image at 0x" + Long.toHexString(offset));
      return base + offset;
    }

    long tag(int key) { return tags.getOrDefault(key, 0L); }

    String text(long index) {
      check(index >= 0 && index < stringSize, "bad dynamic string index");
      return mem.string(strings + index, (int) Math.min(65536, stringSize - index));
    }

    void map(Source source) throws IOException {
      ByteBuffer b = ByteBuffer.wrap(source.read(0, 64, 64)).order(ByteOrder.LITTLE_ENDIAN);
      check(b.getInt(0) == 0x464c457f && b.get(4) == 2 && b.get(5) == 1
          && b.get(6) == 1 && b.getShort(16) == 3 && b.getShort(18) == 183 && b.getInt(20) == 1,
          "expected little-endian AArch64 shared object");
      int count = bounded(Short.toUnsignedInt(b.getShort(56)), 512);
      check(b.getShort(54) == 56, "bad program header size");
      int offsetTable = bounded(b.getLong(32), source.size - count * 56L);
      b = ByteBuffer.wrap(source.read(offsetTable, count * 56, count * 56)).order(ByteOrder.LITTLE_ENDIAN);
      long dynamic = 0, dynamicSize = 0;
      for (int ph = 0; ph < b.limit(); ph += 56) {
        int type = b.getInt(ph), flags = b.getInt(ph + 4);
        if (type != 1 && type != 2 && type != 7 && type != 0x6474e552) continue;
        long va = b.getLong(ph + 16);
        int size = bounded(b.getLong(ph + 40), ArmMemory.LIMIT);
        if (size == 0) continue;
        check(va >= 0 && va <= 0x7000_0000L - base - size, "invalid segment address");
        int length = bounded(b.getLong(ph + 32), size);
        int offset = bounded(b.getLong(ph + 8), source.size - length);
        switch (type) {
          case 1 -> { // PT_LOAD, with the tail zeroed by the Java allocation.
            bounded(size, ArmMemory.LIMIT - mem.used());
            mem.map(base + va, source.read(offset, length, size), flags & 7);
            mapped.add(base + va);
            span = Math.max(span, va + size);
          }
          case 2 -> { dynamic = va; dynamicSize = length; }
          case 7 -> {
            long alignment = Math.max(1, b.getLong(ph + 48));
            check(alignment <= 65536 && Long.bitCount(alignment) == 1, "invalid TLS alignment");
            tlsOffset = (int) align(tlsEnd, alignment);
            tlsEnd = bounded((long) tlsOffset + size, 65536);
            tlsTemplate = source.read(offset, length, size);
          }
          case 0x6474e552 -> { roStart = va; roEnd = va + size; }
        }
      }
      next = align(base + span, 65536);
      check(dynamicSize >= 16 && dynamicSize <= 65536, "missing or oversized PT_DYNAMIC");
      long start = addr(dynamic, dynamicSize);
      List<Long> names = new ArrayList<>();
      for (long p = start; ; p += 16) {
        check(p <= start + dynamicSize - 16, "unterminated dynamic table");
        long key = mem.read(p, 8), value = mem.read(p + 8, 8);
        if (key == 0) break;
        if (key == 1) names.add(value);
        else tags.put(bounded(key, Integer.MAX_VALUE), value);
      }
      check(tag(11) == 24 && (tag(9) == 0 || tag(9) == 24), "invalid symbol or relocation size");
      stringSize = tag(10);
      strings = addr(tag(5), stringSize);
      for (long index : names) needed.add(text(index));
      if (tag(14) != 0) soname = text(tag(14));
      symbolCount = countSymbols();
      symbols = addr(tag(6), symbolCount * 24L);
      for (int i = 1; i < symbolCount; i++) {
        long sym = symbols + i * 24L;
        int info = (int) mem.read(sym + 4, 1), visibility = (int) mem.read(sym + 5, 1) & 3;
        if (info < 16 || visibility == 1 || visibility == 2 || mem.read(sym + 6, 2) == 0) continue;
        long value = defined(sym);
        exports.putIfAbsent(text(mem.read(sym, 4)), value);
      }
    }

    long defined(long sym) {
      long value = mem.read(sym + 8, 8);
      if (mem.read(sym + 6, 2) == 0xfff1) return value; // SHN_ABS
      if ((mem.read(sym + 4, 1) & 15) == 6) return tlsOffset + value;
      return addr(value, 0);
    }

    // Neither section headers nor an unstripped .symtab are needed. GNU hash chains
    // start at symoffset and are contiguous, with bit zero terminating each chain.
    int countSymbols() {
      int max = (int) Math.min(500000, span / 24);
      if (tag(4) != 0) return bounded(mem.read(addr(tag(4), 8) + 4, 4), max);
      long hash = tag(0x6ffffef5);
      check(hash != 0, "missing ELF symbol hash");
      long header = addr(hash, 16);
      int buckets = bounded(mem.read(header, 4), 1 << 20);
      int first = bounded(mem.read(header + 4, 4), max);
      long start = hash + 16 + 8 * mem.read(header + 8, 4);
      long table = addr(start, buckets * 4L);
      long last = 0;
      for (int i = 0; i < buckets; i++) last = Math.max(last, mem.read(table + 4L * i, 4));
      if (last == 0) return first;
      check(last >= first, "bad GNU hash bucket");
      for (long i = last; i < max; i++) {
        long chain = start + buckets * 4L + (i - first) * 4;
        if ((mem.read(addr(chain, 4), 4) & 1) != 0) return (int) (i + 1);
      }
      throw new IllegalArgumentException("unterminated GNU symbol hash");
    }

    long resolve(long index, List<Image> scope) {
      if (index == 0) return 0;
      check(index < symbolCount, "bad relocation symbol");
      long sym = symbols + index * 24;
      if (mem.read(sym + 6, 2) != 0) return defined(sym);
      String name = text(mem.read(sym, 4));
      long found = lookup(scope, name);
      if (found != 0 || mem.read(sym + 4, 1) >>> 4 == 2) return found; // undefined weak
      long shim = imports.applyAsLong(name);
      if (shim == 0) throw new IllegalArgumentException(file + ": unresolved import " + name);
      return shim;
    }

    void relocate(long offset, long info, long addend, List<Image> scope) {
      int type = (int) info;
      if (type == 0) return;
      long at = addr(offset, type == 1031 ? 16 : 8);
      long index = info >>> 32;
      switch (type) {
        case 1027 -> mem.write(at, 8, base + addend); // RELATIVE
        case 257, 1025, 1026 -> mem.write(at, 8, resolve(index, scope) + addend); // ABS64, GLOB_DAT, JUMP_SLOT
        case 1030, 1031 -> { // TLS_TPREL64 or TLSDESC
          long relative = (index == 0 ? tlsOffset : resolve(index, scope)) + addend;
          check(relative >= 512 && relative < 65536, "TLS outside static block");
          if (type == 1031) {
            long stub = imports.applyAsLong("__apksim_tlsdesc");
            check(stub != 0, "missing TLSDESC resolver");
            mem.write(at, 8, stub);
            at += 8;
          }
          mem.write(at, 8, relative);
        }
        default -> throw new IllegalArgumentException(file + ": unsupported AArch64 relocation " + type);
      }
    }

    void rela(long offset, long size, List<Image> scope) {
      long start = addr(offset, size);
      check(size % 24 == 0, "truncated RELA table");
      for (long p = start; p < start + size; p += 24)
        relocate(mem.read(p, 8), mem.read(p + 8, 8), mem.read(p + 16, 8), scope);
    }

    void relative(long offset) {
      long p = addr(offset, 8);
      mem.write(p, 8, base + mem.read(p, 8));
    }

    // Direct entries relocate one pointer. A following odd word selects up to 63 more.
    void relr(long offset, long size) {
      long start = addr(offset, size), cursor = 0;
      check(size % 8 == 0, "truncated RELR table");
      for (long p = start; p < start + size; p += 8) {
        long word = mem.read(p, 8);
        if ((word & 1) == 0) {
          relative(word);
          cursor = word + 8;
        } else {
          check(cursor != 0, "RELR bitmap without base");
          for (long mask = word >>> 1; mask != 0; mask &= mask - 1)
            relative(cursor + Long.numberOfTrailingZeros(mask) * 8L);
          cursor += 63 * 8;
        }
      }
    }

    // Android's APS2 groups delta-encoded entries. Each field may be common to a group.
    void packed(long offset, long size, List<Image> scope) {
      long p = addr(offset, size);
      check(size >= 4 && mem.read(p, 4) == 0x32535041, "missing APS2 header");
      class Reader {
        long cursor = p + 4;
        long next() {
          long value = 0;
          for (int shift = 0; shift < 64 && cursor < p + size; shift += 7) {
            long b = mem.read(cursor++, 1);
            if (shift == 63) check(b == 0 || b == 127, "overflowing APS2 integer");
            value |= (b & 127) << shift;
            if (b < 128) return shift < 63 && b >= 64 ? value | (-1L << (shift + 7)) : value;
          }
          throw new IllegalArgumentException("bad APS2 integer");
        }
      }
      Reader r = new Reader();
      int left = bounded(r.next(), span / 8);
      long at = r.next(), addend = 0;
      while (left > 0) {
        int count = bounded(r.next(), left), flags = bounded(r.next(), 15);
        check(count > 0 && (flags & 12) != 4, "bad APS2 group");
        long stride = (flags & 2) != 0 ? r.next() : 0;
        long common = (flags & 1) != 0 ? r.next() : 0;
        if ((flags & 8) == 0) addend = 0;
        else if ((flags & 4) != 0) addend += r.next();
        for (int i = 0; i < count; i++) {
          at += (flags & 2) != 0 ? stride : r.next();
          long info = (flags & 1) != 0 ? common : r.next();
          if ((flags & 12) == 8) addend += r.next();
          relocate(at, info, addend, scope);
        }
        left -= count;
      }
    }

    void link(List<Image> scope) {
      check(tag(17) == 0 && tag(0x6000000f) == 0 && (tag(20) == 0 || tag(20) == 7), "REL format unsupported");
      if (tag(36) != 0) relr(tag(36), tag(35));
      if (tag(0x6fffe000) != 0) relr(tag(0x6fffe000), tag(0x6fffe001));
      if (tag(0x60000011) != 0) packed(tag(0x60000011), tag(0x60000012), scope);
      rela(tag(7), tag(8), scope);
      rela(tag(23), tag(2), scope);
      if (roEnd > roStart) mem.relro(base + roStart, base + Math.min(span, roEnd));
    }

    void initialize() {
      if (tag(12) != 0) constructor.accept(addr(tag(12), 4));
      long length = tag(27), array = addr(tag(25), length);
      check(length % 8 == 0 && length <= 65536, "bad init array");
      for (long p = array; p < array + length; p += 8) {
        long fn = mem.read(p, 8);
        if (fn != 0 && fn != -1) constructor.accept(fn);
      }
    }
  }
}
