package dev.apksim.art;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Timerfd callbacks run on the existing Java main queue or a polling guest pthread.
 * Descriptor numbers and callback addresses are guest-side. No native fd or extra timer thread. */
final class ArmLooper {
  private final ArmRuntime rt;
  private final Loopers loops;
  private final Map<Integer, Timer> timers = new HashMap<>();
  private final Map<Integer, Pipe> pipes = new HashMap<>();
  private final Map<Integer, Map<Integer, Watch>> polls = new HashMap<>();
  private record Watch(int events, long data) {}
  private static final class Pipe {
    final byte[] queue = new byte[4096];
    final int input;
    int count;
    boolean nonblocking;
    Pipe(int fd, boolean nonblocking) { input = fd; this.nonblocking = nonblocking; }
  }
  private final Map<Long, Long> workers = new HashMap<>();
  private final java.util.Set<Long> wakes = new java.util.HashSet<>();
  private long main;
  private int nextFd = 0x40000000;

  ArmLooper(ArmRuntime rt) {
    this.rt = rt;
    loops = rt.vm.framework.loopers;
  }

  static long clock(int id) {
    return switch (id) {
      case 0 -> System.currentTimeMillis() * 1_000_000L;
      case 1, 4, 7 -> System.nanoTime();
      default -> throw new UnsupportedOperationException("ARM64 clock " + id);
    };
  }

  private long timespec(long ptr) {
    long sec = rt.mem.read(ptr, 8), ns = rt.mem.read(ptr + 8, 8);
    if (sec < 0 || ns < 0 || ns >= 1_000_000_000) return -1;
    long whole = TimeUnit.SECONDS.toNanos(sec);
    return Math.min(whole, Long.MAX_VALUE - ns) + ns;
  }

  private void putTime(long ptr, long ns) {
    rt.mem.write(ptr, 8, Math.floorDiv(ns, 1_000_000_000));
    rt.mem.write(ptr + 8, 8, Math.floorMod(ns, 1_000_000_000));
  }

  private final class Timer implements Dynamic.Target {
    final int fd, clock;
    final Vm.Obj task = new Vm.Obj("Ljava/lang/Runnable;");
    long owner, callback, data, due, period;

    Timer(int fd, int clock) {
      this.fd = fd;
      this.clock = clock;
      task.data = this;
    }

    void update() {
      loops.remove(loops.mainLooper(), task);
      if (owner != main || owner == 0) {
        ArmLooper.this.notifyAll();
        return;
      }
      if (callback != 0 && due != 0) {
        long ns = Math.max(0, due - clock(clock));
        loops.post(loops.mainLooper(), task, ns / 1_000_000 + (ns % 1_000_000 == 0 ? 0 : 1));
      }
    }

    public boolean matches(String key) { return key.equals("run()V"); }

    public Object call(Vm vm, String key, Object[] words) {
      long target, arg;
      synchronized (ArmLooper.this) {
        if (timers.get(fd) != this || callback == 0 || due == 0) return null;
        if (clock(clock) < due) { update(); return null; }
        target = callback;
        arg = data;
      }
      // The guest callback usually consumes its timer and calls timerfd_settime again.
      long keep = rt.function(target, fd, 1, arg);
      synchronized (ArmLooper.this) {
        if (timers.get(fd) == this && callback == target) {
          if ((int) keep == 0) callback = 0;
          update();
        }
      }
      return null;
    }
  }

  private long error(long tls, int code) {
    rt.mem.write(tls + 96, 4, code);
    return -1;
  }

  private boolean pause(long ns) {
    rt.vm.threads.checkFailure();
    if (rt.vm.threads.closed) throw new java.util.concurrent.CancellationException();
    try {
      TimeUnit.NANOSECONDS.timedWait(this, Math.min(ns, 100_000_000));
      return true;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  private long transfer(int fd, long ptr, long length, boolean read, long tls) {
    Pipe p = pipes.get(fd);
    if (p == null || read != (p.input == fd)) return error(tls, 9);
    if (length == 0) return 0;
    if (length < 0) return error(tls, 22);
    while (read ? p.count == 0 : p.count == p.queue.length) {
      if (!pipes.containsKey(p.input)) return error(tls, 32);
      if (!pipes.containsKey(p.input + 1)) return 0;
      if (p.nonblocking) return error(tls, 11);
      if (!pause(Long.MAX_VALUE)) return error(tls, 4);
    }
    int n = (int) Math.min(length, read ? p.count : p.queue.length - p.count);
    if (read) {
      rt.mem.put(ptr, java.util.Arrays.copyOf(p.queue, n));
      p.count -= n;
      System.arraycopy(p.queue, n, p.queue, 0, p.count);
    } else {
      if (!pipes.containsKey(p.input)) return error(tls, 32);
      System.arraycopy(rt.mem.get(ptr, n), 0, p.queue, p.count, n);
      p.count += n;
    }
    notifyAll();
    return n;
  }

  // Android AArch64 struct epoll_event places the opaque data word at offset eight.
  private long await(int poll, long ptr, int limit, int timeout, long tls) {
    if (limit <= 0) return error(tls, 22);
    long start = System.nanoTime();
    while (true) {
      Map<Integer, Watch> watches = polls.get(poll);
      if (watches == null) return error(tls, 9);
      long wait = timeout < 0 ? Long.MAX_VALUE : TimeUnit.MILLISECONDS.toNanos(timeout) - (System.nanoTime() - start);
      int n = 0;
      for (var item : watches.entrySet()) {
        int fd = item.getKey();
        Pipe p = pipes.get(fd);
        Timer t = timers.get(fd);
        int events = 0;
        if (p != null && p.input == fd) {
          if (p.count != 0) events |= 1;
          if (!pipes.containsKey(fd + 1)) events |= 16;
        } else if (p != null && p.count < p.queue.length) events = 4;
        else if (t != null && t.due != 0) {
          long left = t.due - clock(t.clock);
          if (left <= 0) events = 1;
          else wait = Math.min(wait, left);
        }
        events &= item.getValue().events | 24;
        if (events == 0) continue;
        rt.mem.write(ptr + 16L * n, 4, events);
        rt.mem.write(ptr + 16L * n + 8, 8, item.getValue().data);
        if (++n == limit) break;
      }
      if (n != 0 || wait <= 0) return n;
      if (!pause(wait)) return error(tls, 4);
    }
  }

  synchronized void detach(long tls) {
    Long id = workers.remove(tls);
    if (id != null) {
      wakes.remove(id);
      for (Timer t : timers.values()) if (t.owner == id) t.callback = 0;
      rt.mem.free(id);
    }
  }

  long poll(int timeout, long tls) {
    long start = System.nanoTime();
    Timer ready;
    synchronized (this) {
      Long id = workers.get(tls);
      if (id == null) throw new UnsupportedOperationException("ARM64 poll outside a prepared worker");
      while (true) {
        rt.vm.threads.checkFailure();
        if (wakes.remove(id)) return -1;
        long wait = timeout < 0 ? Long.MAX_VALUE : TimeUnit.MILLISECONDS.toNanos(timeout) - (System.nanoTime() - start);
        ready = null;
        for (Timer t : timers.values()) {
          if (t.owner != id || t.callback == 0 || t.due == 0) continue;
          long left = t.due - clock(t.clock);
          if (left <= 0) { ready = t; break; }
          wait = Math.min(wait, left);
        }
        if (ready != null) break;
        if (wait <= 0) return -3;
        try { TimeUnit.NANOSECONDS.timedWait(this, Math.min(wait, 100_000_000)); }
        catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          if (rt.vm.threads.closed) throw new java.util.concurrent.CancellationException();
          return -1;
        }
      }
    }
    ready.call(rt.vm, "run()V", null);
    return -2;
  }

  synchronized long call(String name, long[] x, long tls) {
    long a = x[0], b = x[1], c = x[2];
    switch (name) {
      case "clock_gettime":
        putTime(b, clock((int) a));
        return 0;
      case "ALooper_forThread": case "ALooper_prepare":
        if (!rt.vm.threads.isMain()) {
          if (name.equals("ALooper_forThread")) return workers.getOrDefault(tls, 0L);
          return workers.computeIfAbsent(tls, ignored -> rt.mem.allocate(8));
        }
        if (main == 0) main = rt.mem.allocate(8);
        return main;
      case "ALooper_acquire": case "ALooper_release":
        if (a == 0 || a != main && !workers.containsValue(a)) throw new IllegalArgumentException("ARM64 invalid ALooper");
        return 0;
      case "ALooper_wake":
        if (a != 0 && a == main) rt.vm.wakeMain();
        else if (workers.containsValue(a)) { wakes.add(a); notifyAll(); }
        else throw new IllegalArgumentException("ARM64 invalid ALooper");
        return 0;
      case "timerfd_create": {
        if (a != 0 && a != 1 && a != 7) return error(tls, 22);
        if (timers.size() >= 1024) return error(tls, 24);
        int fd = nextFd++;
        timers.put(fd, new Timer(fd, (int) a));
        return fd;
      }
      case "pipe": case "pipe2": {
        if (pipes.size() >= 1024) return error(tls, 24);
        int fd = nextFd;
        nextFd += 2;
        Pipe pipe = new Pipe(fd, name.equals("pipe2") && (b & 0x800) != 0);
        rt.mem.write(a, 4, fd);
        rt.mem.write(a + 4, 4, fd + 1);
        pipes.put(fd, pipe);
        pipes.put(fd + 1, pipe);
        return 0;
      }
      case "fcntl": {
        Pipe p = pipes.get((int) a);
        if (p == null) return error(tls, 9);
        if (b == 3) return (p.nonblocking ? 0x800 : 0) | ((int) a == p.input ? 0 : 1);
        if (b == 4) { p.nonblocking = (c & 0x800) != 0; return 0; }
        return error(tls, 22);
      }
      case "epoll_create1": {
        if (polls.size() >= 128) return error(tls, 24);
        int fd = nextFd++;
        polls.put(fd, new HashMap<>());
        return fd;
      }
      case "epoll_ctl": {
        int fd = (int) c;
        Map<Integer, Watch> watches = polls.get((int) a);
        if (watches == null || !pipes.containsKey(fd) && !timers.containsKey(fd)) return error(tls, 9);
        if (b == 1 && watches.containsKey(fd)) return error(tls, 17);
        if (b != 1 && !watches.containsKey(fd)) return error(tls, 2);
        if (b == 2) watches.remove(fd);
        else if (b == 1 || b == 3)
          watches.put(fd, new Watch((int) rt.mem.read(x[3], 4), rt.mem.read(x[3] + 8, 8)));
        else return error(tls, 22);
        notifyAll();
        return 0;
      }
      case "epoll_wait": return await((int) a, b, (int) c, (int) x[3], tls);
      case "write": case "__write_chk": return transfer((int) a, b, c, false, tls);
      case "timerfd_settime": {
        Timer t = timers.get((int) a);
        if (t == null) return error(tls, 9);
        long period = timespec(c), time = timespec(c + 16), now = clock(t.clock);
        if (period < 0 || time < 0 || (b & ~1L) != 0) return error(tls, 22);
        if (x[3] != 0) {
          putTime(x[3], t.period);
          putTime(x[3] + 16, Math.max(0, t.due - now));
        }
        t.period = period;
        t.due = time == 0 || b == 1 ? time : Math.min(time, Long.MAX_VALUE - now) + now;
        t.update();
        return 0;
      }
      case "ALooper_addFd": case "ALooper_removeFd": {
        if (a == 0 || a != main && !workers.containsValue(a)) return -1;
        Timer t = timers.get((int) b);
        if (name.equals("ALooper_removeFd")) {
          if (t == null || t.owner != a || t.callback == 0) return 0;
          t.callback = 0;
        } else {
          if (t == null || (x[3] & 1) == 0 || x[4] == 0) return -1;
          t.owner = a;
          t.callback = x[4];
          t.data = x[5];
        }
        t.update();
        return 1;
      }
      case "read": case "__read_chk": {
        if (pipes.containsKey((int) a)) return transfer((int) a, b, c, true, tls);
        Timer t = timers.get((int) a);
        if (t == null) return error(tls, 9);
        if (c < 8) return error(tls, 22);
        long now = clock(t.clock);
        if (t.due == 0 || now < t.due) return error(tls, 11);
        long n = 1 + (t.period == 0 ? 0 : (now - t.due) / t.period);
        rt.mem.write(b, 8, n);
        t.due = t.period == 0 ? 0 : t.due + t.period * n;
        t.update();
        return 8;
      }
      case "close": {
        for (var watches : polls.values()) watches.remove((int) a);
        notifyAll();
        if (polls.remove((int) a) != null || pipes.remove((int) a) != null) return 0;
        Timer t = timers.remove((int) a);
        if (t == null) return error(tls, 9);
        t.callback = 0;
        t.update();
        return 0;
      }
      default: throw new UnsupportedOperationException("ARM64 event " + name);
    }
  }
}
