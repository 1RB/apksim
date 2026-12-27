package dev.apksim.art;

import java.util.TreeMap;
import java.util.Objects;

/** Large PROT_NONE anonymous reservations are address ranges only. Committed regions
 * count against the ordinary guest limit and can never be executable. */
final class ArmMaps {
  private static final long LOW = 1L << 32, HIGH = 1L << 44;
  private final ArmMemory mem;
  private final TreeMap<Long, Long> reserved = new TreeMap<>(), committed = new TreeMap<>();

  ArmMaps(ArmMemory mem) { this.mem = mem; }

  private static boolean contains(TreeMap<Long, Long> ranges, long base, long end) {
    var r = ranges.floorEntry(base);
    return r != null && end <= r.getValue();
  }

  private boolean available(long base, long end) {
    var r = committed.lowerEntry(end);
    return r == null || r.getValue() <= base;
  }

  private boolean commit(long base, long end, int prot) {
    long length = end - base;
    if (length > ArmMemory.LIMIT - mem.used() || !available(base, end)) return false;
    int flags = (prot & 1) * ArmMemory.READ | prot & ArmMemory.WRITE;
    mem.map(base, new byte[(int) length], flags);
    committed.put(base, end);
    return true;
  }

  synchronized long map(long hint, long size, int prot, int flags) {
    if ((flags & 0x22) != 0x22 || (flags & ~0x4032) != 0 || size <= 0 || size > HIGH - LOW
        || prot != 0 && prot != 1 && prot != 3) return -1;
    long length = (size + 4095) & -4096L;
    if ((flags & 16) != 0) { // MAP_FIXED inside an existing reservation only
      if ((hint & 4095) != 0 || hint < LOW || hint > HIGH - length || !contains(reserved, hint, hint + length))
        return -1;
      if (prot == 0) return uncommit(hint, hint + length) ? hint : -1;
      return commit(hint, hint + length, prot) ? hint : -1;
    }
    if (reserved.size() >= 65536) return -1;
    long base = LOW;
    for (var r : reserved.entrySet()) {
      if (r.getKey() - base >= length) break;
      base = r.getValue();
    }
    if (base > HIGH - length || prot != 0 && !commit(base, base + length, prot)) return -1;
    reserved.put(base, base + length);
    return base;
  }

  private boolean uncommit(long base, long end) {
    var before = committed.lowerEntry(base);
    var last = committed.lowerEntry(end);
    if (before != null && before.getValue() > base || last != null && last.getValue() > end) return false;
    var items = committed.subMap(base, true, end, false);
    for (long start : items.keySet()) mem.unmap(start);
    items.clear();
    return true;
  }

  synchronized boolean protect(long base, long length, int prot) {
    if (length <= 0 || length > HIGH - LOW || base < LOW || base > HIGH - length || (base & 4095) != 0
        || (prot & ~3) != 0) return false;
    long end = base + ((length + 4095) & -4096L);
    if (!contains(reserved, base, end)) return false;
    if (available(base, end)) return prot == 0 || commit(base, end, prot);
    if (!Objects.equals(committed.get(base), end)) return false;
    mem.protectAnonymous(base, (prot & 1) * ArmMemory.READ | prot & ArmMemory.WRITE);
    return true;
  }

  synchronized boolean release(long base, long length) {
    if (length <= 0 || length > HIGH - LOW || (base & 4095) != 0 || base < LOW || base > HIGH - length) return false;
    long end = base + ((length + 4095) & -4096L);
    if (!contains(reserved, base, end) || !uncommit(base, end)) return false;
    var original = reserved.floorEntry(base);
    reserved.remove(original.getKey());
    if (original.getKey() < base) reserved.put(original.getKey(), base);
    if (original.getValue() > end) reserved.put(end, original.getValue());
    return true;
  }
}
