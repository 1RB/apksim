package dev.apksim.art;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.TreeMap;

/**
 * One VM's sparse AArch64 address space. There are no host pointers. Keep exact segment
 * bounds, including the gap between two PT_LOADs, without allocating their unused pages.
 * All accesses take this monitor so an exclusive store can check its reservation and write
 * indivisibly. The execution and data caches only retain regions until their next unmap.
 */
final class ArmMemory {
  static final int LIMIT = 128 << 20;
  static final int EXEC = 1, WRITE = 2, READ = 4;
  static final long IMAGE_START = 0x3000_0000L;
  private static final int HEAP = 8;
  private final TreeMap<Long, Region> regions = new TreeMap<>();
  private final TreeMap<Long, Long> holes = new TreeMap<>();
  private Region data, code;
  private int used;
  long writes;

  ArmMemory() { holes.put(0x10000L, IMAGE_START); }

  private static final class Region {
    final long start, end;
    final byte[] bytes;
    int flags;
    long roStart, roEnd;

    Region(long start, byte[] bytes, int flags) {
      this.start = start;
      this.end = start + bytes.length;
      this.bytes = bytes;
      this.flags = flags;
    }

    boolean contains(long address, int size) {
      return address >= start && address <= end - size;
    }
  }

  private static IllegalArgumentException fault(String operation, long address) {
    return new IllegalArgumentException("ARM64 " + operation + " at 0x" + Long.toHexString(address));
  }

  private void checkSize(int size) {
    if (size < 1 || size > LIMIT - used || regions.size() >= 65536)
      throw new IllegalArgumentException("ARM64 guest memory limit exceeded");
  }

  synchronized int used() { return used; }

  synchronized long allocate(int size) {
    return allocateAligned(size, 16);
  }

  synchronized long allocateAligned(int size, long alignment) {
    if (alignment <= 0 || alignment > (1L << 32) || (alignment & (alignment - 1)) != 0)
      throw new IllegalArgumentException("invalid ARM64 alignment");
    if (size == 0) size = 1;
    checkSize(size);
    return allocateShared(new byte[size], Math.max(alignment, 16));
  }

  synchronized long allocateShared(byte[] bytes) {
    return allocateShared(bytes, 16);
  }

  private long allocateShared(byte[] bytes, long alignment) {
    int size = bytes.length;
    checkSize(size);
    int aligned = (size + 15) & ~15;
    for (var gap : holes.entrySet()) {
      long start = gap.getKey(), end = gap.getValue();
      long base = (start + alignment - 1) & -alignment;
      if (end - base < aligned) continue;
      map(base, bytes, HEAP | READ | WRITE);
      holes.remove(start);
      if (base > start) holes.put(start, base);
      if (base + aligned != end) holes.put(base + aligned, end);
      return base;
    }
    throw new IllegalArgumentException("ARM64 guest heap fragmented");
  }

  synchronized void free(long address) {
    if (address == 0) return;
    Region r = regions.get(address);
    if (r == null || (r.flags & HEAP) == 0) throw fault("invalid free", address);
    unmap(address);
    long end = (r.end + 15) & ~15L;
    Long next = holes.remove(end);
    var prev = holes.lowerEntry(address);
    if (prev != null && prev.getValue() == address) address = prev.getKey();
    holes.put(address, next == null ? end : next);
  }

  synchronized void map(long address, byte[] bytes, int flags) {
    checkSize(bytes.length);
    boolean anonymous = address >= 1L << 32 && address <= (1L << 44) - bytes.length && (flags & (EXEC | HEAP)) == 0;
    if (address < 0x10000 || !anonymous && address > 0x7000_0000L - bytes.length || (flags & (EXEC | WRITE)) == (EXEC | WRITE))
      throw fault("invalid mapping", address);
    var entry = regions.floorEntry(address + bytes.length - 1);
    if (entry != null && entry.getValue().end > address) throw fault("overlapping mapping", address);
    regions.put(address, new Region(address, bytes, flags));
    used += bytes.length;
    writes++;
  }

  synchronized void unmap(long address) {
    Region r = regions.remove(address);
    if (r == null) throw fault("invalid unmap", address);
    if (code == r) code = null;
    if (data == r) data = null;
    used -= r.bytes.length;
    writes++;
  }

  synchronized void protectAnonymous(long base, int flags) {
    Region r = regions.get(base);
    if (base < (1L << 32) || r == null || (flags & ~(READ | WRITE)) != 0)
      throw fault("invalid anonymous protection", base);
    r.flags = flags;
    writes++;
  }

  synchronized void relro(long start, long end) {
    for (Region r : regions.values()) {
      if (r.start < end && r.end > start) {
        r.roStart = start;
        r.roEnd = end;
      }
    }
  }

  // For CPU microtests. Only the ELF loader maps executable code in a running app.
  synchronized long executable(byte[] instructions) {
    long base = Math.max(IMAGE_START, (regions.isEmpty() ? 0 : regions.lastEntry().getValue().end + 15) & ~15L);
    map(base, instructions.clone(), READ | EXEC);
    return base;
  }

  private Region find(long address, int size) {
    var entry = regions.floorEntry(address);
    if (entry != null && entry.getValue().contains(address, size)) return entry.getValue();
    throw fault("unmapped access", address);
  }

  private Region access(long address, int size, int permission) {
    if (size < 0) throw fault("invalid size", address);
    if (data == null || !data.contains(address, size)) data = find(address, size);
    if ((data.flags & permission) == 0 ||
        permission == WRITE && address < data.roEnd && address + size > data.roStart)
      throw fault(permission == WRITE ? "write protected" : "read protected", address);
    return data;
  }

  synchronized int fetch(long address) {
    if ((address & 3) != 0) throw fault("unaligned fetch", address);
    if (code == null || !code.contains(address, 4)) code = find(address, 4);
    if ((code.flags & EXEC) == 0) throw fault("non-executable address", address);
    int i = (int) (address - code.start);
    byte[] b = code.bytes;
    return (b[i] & 255) | (b[i + 1] & 255) << 8 | (b[i + 2] & 255) << 16 | b[i + 3] << 24;
  }

  synchronized long read(long address, int size) {
    if (size < 1 || size > 8) throw fault("invalid read width", address);
    Region r = access(address, size, READ);
    int i = (int) (address - r.start);
    long value = 0;
    for (int n = size - 1; n >= 0; n--) value = value << 8 | (r.bytes[i + n] & 255);
    return value;
  }

  synchronized void write(long address, int size, long value) {
    if (size < 1 || size > 8) throw fault("invalid write width", address);
    Region r = access(address, size, WRITE);
    int i = (int) (address - r.start);
    for (int n = 0; n < size; n++, value >>>= 8) r.bytes[i + n] = (byte) value;
    writes++;
  }

  synchronized void put(long address, byte[] bytes) {
    if (bytes.length == 0) return;
    Region r = access(address, bytes.length, WRITE);
    System.arraycopy(bytes, 0, r.bytes, (int) (address - r.start), bytes.length);
    writes++;
  }

  synchronized byte[] get(long address, int size) {
    if (size == 0) return new byte[0];
    Region r = access(address, size, READ);
    int i = (int) (address - r.start);
    return Arrays.copyOfRange(r.bytes, i, i + size);
  }

  synchronized String string(long address) { return string(address, 8 << 20); }

  synchronized String string(long address, int limit) {
    Region r = access(address, 1, READ);
    int i = (int) (address - r.start), end = i + Math.min(limit, r.bytes.length - i);
    for (int j = i; j < end; j++) {
      if (r.bytes[j] == 0) return new String(r.bytes, i, j - i, StandardCharsets.UTF_8);
    }
    throw fault("unterminated string", address);
  }
}
