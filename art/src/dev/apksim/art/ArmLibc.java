package dev.apksim.art;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/** Small, guest-only C runtime. No guest syscall, path, library or pointer reaches host OS services. */
final class ArmLibc {
  private final Map<Long, ReentrantLock> mutexes = new ConcurrentHashMap<>();
  private final Map<Long, Object> conditions = new ConcurrentHashMap<>();
  private final ArmRuntime rt;
  private final ArmMemory mem;
  final ArmLooper looper;
  private final ArmThreads threads;
  private final ArmMaps maps;
  private final Map<Long, Integer> heap = new HashMap<>();
  private final Map<Long, Integer> mappings = new ConcurrentHashMap<>();
  private final ArmFiles files;
  private final ArmAssets assets;
  private final ArmWindow windows;
  private final Map<String, Long> strings = new HashMap<>();
  private final Set<Long> locales = ConcurrentHashMap.newKeySet();
  private final Map<Long, Object> once = new ConcurrentHashMap<>();
  private final AtomicInteger keys = new AtomicInteger();

  ArmLibc(ArmRuntime rt) {
    this.rt = rt;
    mem = rt.mem;
    looper = new ArmLooper(rt);
    threads = new ArmThreads(rt);
    maps = new ArmMaps(mem);
    files = new ArmFiles(rt);
    assets = new ArmAssets(rt);
    windows = new ArmWindow(mem);
  }

  // These imports are pointers, not calls. Keep C streams and the empty environment guest-local.
  long dataSymbol(String name) {
    long fd = switch (name) {
      case "stdin" -> 0;
      case "stdout" -> 1;
      case "stderr" -> 2;
      case "environ" -> -1;
      default -> -2;
    };
    if (fd == -2) return 0;
    long cell = mem.allocate(16);
    mem.write(cell, 8, cell + 8);
    if (fd >= 0) mem.write(cell + 8, 4, fd);
    return cell;
  }

  private static final class RandomSource {
    static final java.security.SecureRandom source = new java.security.SecureRandom();
  }

  long syscall(long number, long a, long b, long c) {
    return switch ((int) number) {
      case 172 -> ProcessHandle.current().pid();
      case 174, 175, 176, 177 -> 10000;
      case 178 -> rt.vm.threads.tid();
      case 278 -> { // getrandom can return a short read
        if (b < 0 || (c & ~3L) != 0) yield -22;
        byte[] bytes = new byte[(int) Math.min(b, 65536)];
        RandomSource.source.nextBytes(bytes);
        mem.put(a, bytes);
        yield bytes.length;
      }
      default -> -38; // ENOSYS
    };
  }

  static int size(long value) {
    if (value < 0 || value > ArmMemory.LIMIT) throw new IllegalArgumentException("ARM64 invalid allocation or transfer length");
    return (int) value;
  }

  private synchronized long alloc(long old, int size) {
    Integer prior = heap.get(old);
    if (old != 0 && prior == null) throw new IllegalArgumentException("invalid ARM64 realloc");
    long addr = mem.allocate(size);
    if (old != 0) {
      mem.put(addr, mem.get(old, Math.min(prior, size)));
      release(old);
    }
    heap.put(addr, size);
    return addr;
  }

  private synchronized void release(long address) {
    if (address == 0) return;
    if (heap.remove(address) == null) throw new IllegalArgumentException("invalid ARM64 free");
    mem.free(address);
  }

  private synchronized long literal(String text) {
    return strings.computeIfAbsent(text, key -> {
      byte[] bytes = key.getBytes(StandardCharsets.UTF_8);
      long addr = mem.allocate(bytes.length + 1);
      mem.put(addr, bytes);
      return addr;
    });
  }

  private int compare(long a, long b, int max, boolean string) {
    for (int i = 0; i < max; i++) {
      int x = (int) mem.read(a+i, 1), y = (int) mem.read(b+i, 1);
      if (x != y || string && x == 0) return x - y;
    }
    return 0;
  }

  private static String property(String key) {
    return switch (key) {
      case "ro.build.version.sdk" -> "37";
      case "ro.product.cpu.abi" -> "arm64-v8a";
      default -> "";
    };
  }

  private long integer(long start, long end, int base, boolean unsigned, long tls) {
    if (end != 0) mem.write(end, 8, start);
    if (base != 0 && (base < 2 || base > 36)) {
      mem.write(tls + 96, 4, 22); // EINVAL
      return 0;
    }
    long ptr = start;
    int c;
    while ((c = (int) mem.read(ptr, 1)) == ' ' || c >= 9 && c <= 13) ptr++;
    boolean negative = c == '-';
    if (negative || c == '+') c = (int) mem.read(++ptr, 1);
    if (c == '0' && (base == 0 || base == 16) && (mem.read(ptr + 1, 1) | 32) == 'x'
        && Character.digit((int) mem.read(ptr + 2, 1), 16) >= 0) {
      ptr += 2;
      base = 16;
    } else if (base == 0) base = c == '0' ? 8 : 10;
    long digits = ptr, value = 0, limit = unsigned ? -1 : negative ? Long.MIN_VALUE : Long.MAX_VALUE;
    long cutoff = Long.divideUnsigned(limit, base), last = Long.remainderUnsigned(limit, base);
    boolean overflow = false;
    for (;; ptr++) {
      int digit = Character.digit((int) mem.read(ptr, 1), base);
      if (digit < 0) break;
      if (Long.compareUnsigned(value, cutoff) > 0 || value == cutoff && digit > last) overflow = true;
      value = value * base + digit;
    }
    if (end != 0 && ptr != digits) mem.write(end, 8, ptr);
    if (overflow) {
      mem.write(tls + 96, 4, 34); // ERANGE
      return limit;
    }
    return negative ? -value : value;
  }

  // wchar_t is a Unicode scalar on Android. Read at most one UTF-8 sequence.
  private int mbtowc(long dst, long src, long size, long tls) {
    if (src == 0) return 0;
    int first = size == 0 ? 0xff : (int) mem.read(src, 1);
    int n = first < 128 ? 1 : first < 0xc2 ? 0 : first < 0xe0 ? 2 : first < 0xf0 ? 3 : first < 0xf5 ? 4 : 0;
    if (n > 0 && size >= n) {
      int cp = n == 1 ? first : first & (0x7f >> n);
      for (int i = 1; i < n; i++) {
        int next = (int) mem.read(src + i, 1);
        if ((next & 0xc0) != 0x80) { cp = -1; break; }
        cp = (cp << 6) | (next & 63);
      }
      int min = n <= 2 ? 0 : n == 3 ? 0x800 : 0x10000;
      if (cp >= min && cp <= 0x10ffff && (cp < 0xd800 || cp > 0xdfff)) {
        if (dst != 0) mem.write(dst, 4, cp);
        return cp == 0 ? 0 : n;
      }
    }
    mem.write(tls + 96, 4, 84); // EILSEQ
    return -1;
  }

  // The integer and string register forms common in short Bionic diagnostics.
  private long snprintf(long[] args, boolean variadic) {
    String format = mem.string(args[2], 4096);
    StringBuilder out = new StringBuilder();
    int next = 3;
    long list = args[3], stack = variadic ? mem.read(list, 8) : args[31];
    int offset = variadic ? (int) mem.read(list + 24, 4) : 0;
    for (int i = 0; i < format.length(); i++) {
      char c = format.charAt(i);
      if (c != '%') { out.append(c); continue; }
      if (++i == format.length()) throw new IllegalArgumentException("unfinished ARM64 snprintf");
      c = format.charAt(i);
      if (c == '%') { out.append('%'); continue; }
      boolean zero = c == '0', wide = false;
      int width = 0;
      while (c >= '0' && c <= '9') {
        width = width * 10 + c - '0';
        if (width > 4096 || ++i == format.length()) throw new IllegalArgumentException("invalid ARM64 snprintf width");
        c = format.charAt(i);
      }
      while (c == 'l' || c == 'z' || c == 'j' || c == 't') {
        wide = true;
        if (++i == format.length()) throw new IllegalArgumentException("unfinished ARM64 snprintf");
        c = format.charAt(i);
      }
      long value;
      if (variadic && offset < 0) {
        value = mem.read(mem.read(list + 8, 8) + offset, 8);
        offset += 8;
      } else if (!variadic && next < 8) value = args[next++];
      else { value = mem.read(stack, 8); stack += 8; }
      String text = switch (c) {
        case 'd', 'i' -> Long.toString(wide ? value : (int) value);
        case 'u' -> wide ? Long.toUnsignedString(value) : Integer.toUnsignedString((int) value);
        case 'x' -> wide ? Long.toHexString(value) : Integer.toHexString((int) value);
        case 'p' -> "0x" + Long.toHexString(value);
        case 'c' -> Character.toString((char) (value & 255));
        case 's' -> value == 0 ? "(null)" : mem.string(value, 65536);
        default -> throw new UnsupportedOperationException("ARM64 snprintf format %" + c);
      };
      if (width > text.length()) {
        int pad = width - text.length();
        if (zero && text.startsWith("-")) { out.append('-'); text = text.substring(1); }
        out.append((zero ? "0" : " ").repeat(pad));
      }
      out.append(text);
      if (out.length() > 1 << 20) throw new IllegalArgumentException("ARM64 snprintf limit");
    }
    byte[] bytes = out.toString().getBytes(StandardCharsets.UTF_8);
    if (args[1] != 0) {
      int n = Math.min(bytes.length, size(args[1]) - 1);
      mem.put(args[0], Arrays.copyOf(bytes, n));
      mem.write(args[0] + n, 1, 0);
    }
    return bytes.length;
  }

  long call(String name, ArmCpu cpu, ArmRuntime.State state) {
    long[] x = cpu.x;
    long a = x[0], b = x[1], c = x[2];
    if (name.equals("close") && files.close((int) a)) return 0;
    switch (name) {
      case "__apksim_tlsdesc": return mem.read(a + 8, 8);
      case "ANativeWindow_fromSurface": case "ANativeWindow_acquire": case "ANativeWindow_release":
      case "ANativeWindow_getWidth": case "ANativeWindow_getHeight": case "ANativeWindow_getFormat":
      case "ANativeWindow_lock": case "ANativeWindow_unlockAndPost": return windows.call(name, x, state);
      case "AAssetManager_fromJava": case "AAssetManager_open": case "AAsset_getLength":
      case "AAsset_getLength64": case "AAsset_getBuffer": case "AAsset_isAllocated": case "AAsset_close":
        return assets.call(name, x, state);
      case "getenv": return 0; // The guest environment starts empty.
      case "ALooper_pollOnce": return looper.poll((int) a, cpu.tls);
      case "ALooper_forThread": case "ALooper_prepare": case "ALooper_acquire": case "ALooper_release":
      case "ALooper_wake": case "ALooper_addFd": case "ALooper_removeFd":
      case "epoll_create1": case "epoll_ctl": case "epoll_wait": case "pipe": case "pipe2": case "fcntl":
      case "__read_chk": case "write": case "__write_chk":
      case "clock_gettime": case "timerfd_create": case "timerfd_settime": case "read": case "close":
        return looper.call(name, x, cpu.tls);
      case "__cxa_atexit": case "__cxa_finalize": case "__register_atfork": case "atexit":
      case "__android_log_print": case "__android_log_vprint": case "__android_log_write": return 0;
      case "sysconf":
        return switch ((int) a) {
          case 0x27, 0x28 -> 4096;
          case 0x60, 0x61 -> Runtime.getRuntime().availableProcessors();
          case 0x62 -> 7600 * 256;
          case 0x06 -> 100;
          case 0x0b -> 1024;
          default -> { mem.write(cpu.tls + 96, 4, 22); yield -1; }
        };
      case "__errno": return cpu.tls + 96;
      case "getpid": return syscall(172, 0, 0, 0);
      case "prctl": {
        GuestThreads.State thread = (GuestThreads.State) rt.vm.threads.current().data;
        if (a == 16) { // PR_GET_NAME
          byte[] bytes = Arrays.copyOf(thread.name.getBytes(StandardCharsets.UTF_8), 16);
          bytes[15] = 0;
          mem.put(b, bytes);
          return 0;
        }
        if (a == 15) { // PR_SET_NAME
          byte[] bytes = new byte[15];
          int n = 0;
          while (n < 15 && (bytes[n] = (byte) mem.read(b + n, 1)) != 0) n++;
          thread.name = new String(bytes, 0, n, StandardCharsets.UTF_8);
          return 0;
        }
        mem.write(cpu.tls + 96, 4, 22);
        return -1;
      }
      case "sigfillset": case "sigemptyset":
        mem.write(a, 8, name.equals("sigfillset") ? -1L : 0L);
        return 0;
      case "sigaddset":
        if (b < 1 || b > 64) { mem.write(cpu.tls + 96, 4, 22); return -1; }
        mem.write(a, 8, mem.read(a, 8) | 1L << (b - 1));
        return 0;
      case "pthread_sigmask": {
        long mask = b == 0 ? 0 : mem.read(b, 8);
        if (c != 0) mem.write(c, 8, state.signalMask);
        if (b == 0) return 0;
        if (a == 0) state.signalMask |= mask;
        else if (a == 1) state.signalMask &= ~mask;
        else if (a == 2) state.signalMask = mask;
        else return 22;
        return 0;
      }
      case "setpriority": mem.write(cpu.tls + 96, 4, 1); return -1; // EPERM
      case "pthread_self": return state.threadId;
      case "pthread_attr_init": case "pthread_attr_destroy": case "pthread_attr_setstacksize": case "pthread_attr_setdetachstate":
      case "pthread_getattr_np": case "pthread_attr_getstack":
      case "pthread_create": case "pthread_join": case "pthread_detach": case "pthread_gettid_np":
      case "pthread_setname_np": case "sem_init": case "sem_wait": case "sem_trywait":
      case "sem_post": case "sem_destroy":
        return threads.call(name, x, state);
      case "snprintf": case "vsnprintf": return snprintf(x, name.equals("vsnprintf"));
      case "qsort": {
        int count = size(b), width = size(c);
        if (count <= 1 || width == 0) return 0;
        if (count > 65536) throw new UnsupportedOperationException("ARM64 qsort item limit");
        byte[] source = mem.get(a, size((long) count * width));
        Integer[] order = new Integer[count];
        for (int i = 0; i < count; i++) order[i] = i * width;
        Arrays.sort(order, (i, j) -> (int) rt.function(x[3], a + i, a + j));
        byte[] sorted = new byte[source.length];
        for (int i = 0; i < count; i++) System.arraycopy(source, order[i], sorted, i * width, width);
        mem.put(a, sorted);
        return 0;
      }
      case "getcwd": {
        // Relative paths resolve at / in GuestFiles, independent of the host.
        if (a != 0 && b == 0) { mem.write(cpu.tls + 96, 4, 22); return 0; }
        if (b == 1) { mem.write(cpu.tls + 96, 4, 34); return 0; }
        long result = a == 0 ? alloc(0, b == 0 ? 2 : size(b)) : a;
        mem.write(result, 2, 47);
        return result;
      }
      case "access": {
        // Only model existence of the guest process and the calling thread's proc entries.
        String path = mem.string(a, 4096);
        if (b == 0 && (path.equals("/proc/self") || path.equals("/proc/self/task")
            || path.equals("/proc/self/task/" + rt.vm.threads.tid()))) return 0;
        mem.write(cpu.tls + 96, 4, 2); // ENOENT
        return -1;
      }
      case "localtime_r": case "gmtime_r": {
        var zone = name.equals("gmtime_r") ? java.time.ZoneId.of("UTC") : java.time.ZoneId.systemDefault();
        java.time.ZonedDateTime time;
        try { time = java.time.Instant.ofEpochSecond(mem.read(a, 8)).atZone(zone); }
        catch (java.time.DateTimeException e) { mem.write(cpu.tls + 96, 4, 75); return 0; }
        boolean dst = zone.getRules().isDaylightSavings(time.toInstant());
        int[] fields = {time.getSecond(), time.getMinute(), time.getHour(), time.getDayOfMonth(),
            time.getMonthValue() - 1, time.getYear() - 1900, time.getDayOfWeek().getValue() % 7,
            time.getDayOfYear() - 1, dst ? 1 : 0};
        for (int i = 0; i < fields.length; i++) mem.write(b + 4L * i, 4, fields[i]);
        mem.write(b + 40, 8, time.getOffset().getTotalSeconds());
        String label = java.util.TimeZone.getTimeZone(zone).getDisplayName(dst, java.util.TimeZone.SHORT, java.util.Locale.US);
        mem.write(b + 48, 8, literal(label));
        return b;
      }
      case "gettimeofday": {
        long now = System.currentTimeMillis();
        if (a != 0) {
          mem.write(a, 8, Math.floorDiv(now, 1000));
          mem.write(a + 8, 8, Math.floorMod(now, 1000) * 1000L);
        }
        if (b != 0) mem.write(b, 8, 0); // obsolete timezone, UTC
        return 0;
      }
      case "gettid": return rt.vm.threads.tid();
      case "getuid": case "getgid": case "geteuid": case "getegid": return 10000;
      case "syscall": {
        long result = syscall(a, b, c, x[3]);
        if (result >= 0) return result;
        mem.write(cpu.tls + 96, 4, -result);
        return -1;
      }
      case "getpagesize": return 4096;
      case "mbtowc": return mbtowc(a, b, c, cpu.tls);
      case "__ctype_get_mb_cur_max": return state.locale == -1 ? 4 : mem.read(state.locale, 4);
      case "newlocale": {
        String locale = mem.string(b, 256);
        if (!Set.of("", "C", "POSIX", "C.UTF-8", "en_US.UTF-8").contains(locale)) {
          mem.write(cpu.tls + 96, 4, 2); // ENOENT
          return 0;
        }
        long handle = locales.contains(c) ? c : mem.allocate(8);
        mem.write(handle, 4, locale.equals("C") || locale.equals("POSIX") ? 1 : 4);
        locales.add(handle);
        return handle;
      }
      case "uselocale": {
        long old = state.locale;
        if (a != 0) {
          if (a != -1 && !locales.contains(a)) { mem.write(cpu.tls + 96, 4, 22); return 0; }
          state.locale = a;
        }
        return old;
      }
      case "freelocale":
        if (locales.remove(a)) mem.free(a);
        return 0;
      case "pthread_mutexattr_init": mem.write(a, 4, 0); return 0;
      case "pthread_mutexattr_settype":
        if (b < 0 || b > 2) return 22;
        mem.write(a, 4, b);
        return 0;
      case "pthread_mutexattr_destroy": mem.read(a, 4); return 0;
      case "pthread_mutex_init":
        mem.read(a, 4);
        mutexes.put(a, new ReentrantLock());
        return 0;
      case "pthread_mutex_lock": case "pthread_mutex_trylock": {
        mem.read(a, 4);
        ReentrantLock mutex = mutexes.computeIfAbsent(a, ignored -> new ReentrantLock());
        if (name.equals("pthread_mutex_trylock")) return mutex.tryLock() ? 0 : 16;
        try { mutex.lockInterruptibly(); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return 4; }
        return 0;
      }
      case "pthread_mutex_unlock": {
        ReentrantLock mutex = mutexes.get(a);
        if (mutex == null || !mutex.isHeldByCurrentThread()) return 1;
        mutex.unlock();
        return 0;
      }
      case "pthread_mutex_destroy": {
        ReentrantLock mutex = mutexes.get(a);
        if (mutex != null && mutex.isLocked()) return 16;
        mutexes.remove(a);
        return 0;
      }
      case "pthread_condattr_init": mem.write(a, 4, 0); return 0;
      case "pthread_condattr_setclock":
        if (b != 0 && b != 1) return 22;
        mem.write(a, 4, b);
        return 0;
      case "pthread_condattr_destroy": mem.read(a, 4); return 0;
      case "pthread_cond_init": case "pthread_cond_destroy":
        mem.write(a, 4, name.equals("pthread_cond_init") && b != 0 ? mem.read(b, 4) : 0);
        conditions.remove(a);
        return 0;
      case "pthread_cond_signal": case "pthread_cond_broadcast": {
        mem.read(a, 4);
        Object condition = conditions.get(a);
        if (condition != null) synchronized (condition) {
          if (name.equals("pthread_cond_signal")) condition.notify();
          else condition.notifyAll();
        }
        return 0;
      }
      case "pthread_cond_wait": {
        mem.read(a, 4);
        ReentrantLock mutex = mutexes.get(b);
        if (mutex == null || !mutex.isHeldByCurrentThread()) return 1;
        Object condition = conditions.computeIfAbsent(a, ignored -> new Object());
        try {
          // Release while holding the condition monitor so a signal cannot slip past wait().
          synchronized (condition) {
            mutex.unlock();
            condition.wait(100);
            rt.vm.threads.checkFailure();
          }
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); return 4; }
        finally { mutex.lock(); }
        return 0;
      }
      case "pthread_once": {
        if (mem.read(a, 4) == 2) return 0;
        Object lock = once.computeIfAbsent(a, ignored -> new Object());
        synchronized (lock) {
          if (mem.read(a, 4) != 2) {
            rt.function(b);
            mem.write(a, 4, 2);
          }
        }
        once.remove(a, lock);
        return 0;
      }
      case "pthread_key_create":
        mem.write(a, 4, keys.incrementAndGet());
        return 0;
      case "pthread_key_delete": state.specific.remove((int) a); return 0;
      case "pthread_setspecific": state.specific.put((int) a, b); return 0;
      case "pthread_getspecific": return state.specific.getOrDefault((int) a, 0L);
      case "getauxval": return a == 6 ? 4096 : a == 16 ? 3 : 0;
      case "android_get_device_api_level": return 37;
      case "__system_property_find": {
        String key = mem.string(a, 256);
        return property(key).isEmpty() ? 0 : literal(key);
      }
      case "__system_property_read_callback": {
        String key = mem.string(a, 256);
        String value = property(key);
        if (value.isEmpty() || a != literal(key)) throw new IllegalArgumentException("invalid ARM64 property");
        rt.function(b, c, a, literal(value), (long) value.length() << 24);
        return 0;
      }
      case "__system_property_get": {
        String value = property(mem.string(a, 256));
        mem.put(b, (value + "\0").getBytes(StandardCharsets.US_ASCII));
        return value.length();
      }
      case "atoi": return (int) integer(a, 0, 10, false, cpu.tls);
      case "strtol": case "strtoll": case "strtoll_l": return integer(a, b, (int) c, false, cpu.tls);
      case "strtoul": case "strtoull": case "strtoull_l": return integer(a, b, (int) c, true, cpu.tls);
      case "__gnu_strerror_r": case "strerror": return literal(switch ((int) a) {
        case 0 -> "Success";
        case 1 -> "Operation not permitted";
        case 2 -> "No such file or directory";
        case 9 -> "Bad file descriptor";
        case 11 -> "Resource temporarily unavailable";
        case 12 -> "Cannot allocate memory";
        case 22 -> "Invalid argument";
        default -> "Guest I/O error";
      });
      // Android LP64 has identical stat layouts.
      case "stat64": return files.call("stat", cpu);
      case "lstat": case "lstat64": case "readlink": case "__readlink_chk": case "readlinkat": return files.call(name, cpu);
      case "fstat64": return files.call("fstat", cpu);
      case "fstatat": case "fstatat64": case "__open_2": case "open":
      case "fstat": case "stat": case "__openat_2": case "openat": case "mkdirat": case "faccessat":
      case "dup": case "opendir": case "fdopendir": case "readdir": case "rewinddir": case "closedir":
      case "fopen": case "fread": case "fclose": return files.call(name, cpu);
      case "ftruncate": case "ftruncate64": {
        Vm.Obj file = rt.vm.framework.context.descriptor((int) a);
        if (file != null) {
          try {
            rt.vm.call(file, "setLength", "(J)V", b);
            return 0;
          } catch (Vm.Thrown ignored) {}
        }
        mem.write(cpu.tls + 96, 4, file == null ? 9 : 22);
        return -1;
      }
      case "mmap": case "mmap64": {
        if ((x[3] & 32) != 0) {
          long result = maps.map(a, b, (int) c, (int) x[3]);
          if (result == -1) mem.write(cpu.tls + 96, 4, 12);
          return result;
        }
        // Only writable shared mappings of a guest descriptor, from offset zero.
        if (a == 0 && b > 0 && b <= GuestFiles.LIMIT && c == 3 && (x[3] & ~0x8000L) == 1 && x[5] == 0) {
          Vm.Obj file = rt.vm.framework.context.descriptor((int) x[4]);
          byte[] bytes = rt.vm.storage.sharedBytes(file, (int) b);
          if (bytes != null) {
            long addr = mem.allocateShared(bytes);
            mappings.put(addr, (int) b);
            return addr;
          }
        }
        mem.write(cpu.tls + 96, 4, 22);
        return -1;
      }
      case "mprotect":
        if (maps.protect(a, b, (int) c)) return 0;
        mem.write(cpu.tls + 96, 4, 22);
        return -1;
      case "munmap":
        if (a >= 1L << 32) {
          if (maps.release(a, b)) return 0;
          mem.write(cpu.tls + 96, 4, 22);
          return -1;
        }
        if (!mappings.remove(a, size(b))) { mem.write(cpu.tls + 96, 4, 22); return -1; }
        mem.free(a);
        return 0;
      case "strdup": case "strnlen": case "strlen": case "__strlen_chk": {
        int n = 0;
        int max = name.equals("strnlen") ? size(b) : ArmMemory.LIMIT;
        while (n < max && mem.read(a+n, 1) != 0) n++;
        if (name.equals("strdup")) {
          long copy = alloc(0, n + 1);
          mem.put(copy, mem.get(a, n + 1));
          return copy;
        }
        return n;
      }
      case "strchr": case "strrchr": {
        long found = 0;
        for (long p = a; ; p++) {
          long ch = mem.read(p, 1);
          if (ch == (b & 255)) {
            found = p;
            if (name.equals("strchr")) return p;
          }
          if (ch == 0) return found;
        }
      }
      case "strstr": {
        if (mem.read(b, 1) == 0) return a;
        for (long start = a; mem.read(start, 1) != 0; start++) {
          for (int i = 0; ; i++) {
            long ch = mem.read(b + i, 1);
            if (ch == 0) return start;
            if (mem.read(start + i, 1) != ch) break;
          }
        }
        return 0;
      }
      case "strtok_r": {
        long p = a == 0 ? mem.read(c, 8) : a;
        if (p == 0) return 0;
        boolean[] delimiter = new boolean[256];
        for (int ch; (ch = (int) mem.read(b++, 1)) != 0;) delimiter[ch] = true;
        while (delimiter[(int) mem.read(p, 1)]) p++;
        long start = p;
        int ch;
        while ((ch = (int) mem.read(p, 1)) != 0 && !delimiter[ch]) p++;
        if (ch != 0) mem.write(p++, 1, 0);
        mem.write(c, 8, p);
        return start == p ? 0 : start;
      }
      case "strcmp": return compare(a,b,ArmMemory.LIMIT,true);
      case "strncmp": return compare(a,b,size(c),true);
      case "memcmp": return compare(a,b,size(c),false);
      case "strncpy": {
        byte[] bytes = new byte[size(c)];
        for (int i = 0; i < bytes.length; i++) if ((bytes[i] = (byte) mem.read(b + i, 1)) == 0) break;
        mem.put(a, bytes);
        return a;
      }
      case "memchr": {
        int length = size(c);
        for (int i = 0; i < length; i++) if (mem.read(a + i, 1) == (b & 255)) return a + i;
        return 0;
      }
      case "posix_memalign": {
        if (b < 8 || (b & (b - 1)) != 0) return 22;
        if (c < 0 || c > ArmMemory.LIMIT) return 12;
        long ptr;
        synchronized (this) {
          try { ptr = mem.allocateAligned((int) c, b); }
          catch (IllegalArgumentException unavailable) { return 12; }
          heap.put(ptr, (int) c);
          try { mem.write(a, 8, ptr); }
          catch (RuntimeException invalid) { release(ptr); throw invalid; }
        }
        return 0;
      }
      case "malloc": return alloc(0, size(a));
      case "calloc": return alloc(0, size((long) size(a) * size(b)));
      case "realloc": return alloc(a, size(b));
      case "free": release(a); return 0;
      case "memcpy": case "memmove": case "__memcpy_chk": case "__memmove_chk":
        mem.put(a, mem.get(b, size(c))); return a;
      case "memset": case "__memset_chk": {
        byte[] bytes = new byte[size(c)];
        Arrays.fill(bytes, (byte) b);
        mem.put(a, bytes);
        return a;
      }
      case "dlopen": {
        if (a == 0) return -2; // global lookup handle
        try { return rt.elf.load(mem.string(a, 256)); }
        catch (UnsatisfiedLinkError e) {
          state.dlerror = literal("dlopen failed: guest library unavailable");
          return 0;
        }
      }
      case "dlsym": {
        long symbol = rt.elf.symbol(a == -2 ? 0 : a, mem.string(b, 4096));
        if (symbol == 0) state.dlerror = literal("dlsym failed: unknown symbol");
        return symbol;
      }
      case "dlclose": return 0;
      case "dlerror": {
        long error = state.dlerror;
        state.dlerror = 0;
        return error;
      }
      case "sqrt": case "sqrtf": case "pow": case "powf": case "exp": case "expf":
      case "exp2": case "exp2f": case "log": case "logf": case "log2": case "log2f":
      case "fmod": case "fmodf": case "atan2": case "atan2f": case "cos": case "cosf":
      case "sin": case "sinf": case "tan": case "tanf": case "acos": case "acosf":
      case "asin": case "asinf": case "atan": case "atanf": case "round": case "roundf": {
        boolean single = name.endsWith("f");
        double left = single ? Float.intBitsToFloat((int) cpu.v[0]) : Double.longBitsToDouble(cpu.v[0]);
        double right = single ? Float.intBitsToFloat((int) cpu.v[1]) : Double.longBitsToDouble(cpu.v[1]);
        double value = switch (single ? name.substring(0, name.length() - 1) : name) {
          case "sqrt" -> Math.sqrt(left);
          case "pow" -> Math.pow(left, right);
          case "exp" -> Math.exp(left);
          case "exp2" -> Math.pow(2, left);
          case "log" -> Math.log(left);
          case "log2" -> Math.log(left) / Math.log(2);
          case "fmod" -> left % right;
          case "atan2" -> Math.atan2(left, right);
          case "cos" -> Math.cos(left);
          case "sin" -> Math.sin(left);
          case "tan" -> Math.tan(left);
          case "acos" -> Math.acos(left);
          case "asin" -> Math.asin(left);
          case "atan" -> Math.atan(left);
          case "round" -> Math.copySign(Math.floor(Math.abs(left) + 0.5), left);
          default -> throw new AssertionError(name);
        };
        cpu.v[0] = single ? Integer.toUnsignedLong(Float.floatToRawIntBits((float) value)) : Double.doubleToRawLongBits(value);
        cpu.hi[0] = 0;
        return 0;
      }
      default: throw new UnsupportedOperationException("ARM64 unsupported import " + name);
    }
  }
}
