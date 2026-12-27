package dev.apksim.art;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** pthread entry points share the VM's worker limit, exception reporting and shutdown. */
final class ArmThreads {
  private final ArmRuntime rt;
  private final ConcurrentHashMap<Long, Worker> workers = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Long, Semaphore> semaphores = new ConcurrentHashMap<>();

  private static final class Worker {
    final Vm.Obj peer = new Vm.Obj(GuestThreads.THREAD);
    Thread thread;
    long result;
    volatile int tid;
    boolean detached, done;
  }

  ArmThreads(ArmRuntime rt) { this.rt = rt; }

  private long create(long out, long attr, long function, long arg) {
    if (workers.size() >= 1024) return 11;
    Worker w = new Worker();
    w.detached = attr != 0 && (rt.mem.read(attr, 4) & 1) != 0;
    GuestThreads threads = rt.vm.threads;
    threads.init(w.peer, null, null);
    ArmRuntime.State state = rt.new State();
    long id = state.threadId;
    boolean started = false;
    try {
      rt.mem.write(out, 8, id);
      w.thread = threads.worker(w.peer, () -> {
        rt.attach(state);
        w.tid = threads.tid();
        try { w.result = rt.function(function, arg); }
        finally {
          synchronized (w) {
            w.done = true;
            if (w.detached) workers.remove(id, w);
          }
        }
      });
      workers.put(id, w);
      w.thread.start();
      started = true;
      return 0;
    } catch (RejectedExecutionException e) { return 11; }
    finally {
      if (!started) {
        workers.remove(id, w);
        rt.mem.free(state.tls);
      }
    }
  }

  private long fail(long tls, int error) {
    rt.mem.write(tls + 96, 4, error);
    return -1;
  }

  long call(String name, long[] x, ArmRuntime.State state) {
    long tls = state.tls;
    long a = x[0], b = x[1], c = x[2];
    switch (name) {
      case "pthread_attr_init": rt.mem.put(a, new byte[56]); return 0;
      case "pthread_getattr_np":
        if (a != state.threadId) return 3;
        rt.mem.put(b, new byte[56]);
        rt.mem.write(b + 8, 8, tls + ArmRuntime.TLS);
        rt.mem.write(b + 16, 8, ArmRuntime.STACK);
        return 0;
      case "pthread_attr_getstack":
        rt.mem.write(b, 8, rt.mem.read(a + 8, 8));
        rt.mem.write(c, 8, rt.mem.read(a + 16, 8));
        return 0;
      case "pthread_attr_destroy": rt.mem.read(a, 4); return 0;
      case "pthread_attr_setdetachstate":
        if (b != 0 && b != 1) return 22;
        rt.mem.write(a, 4, rt.mem.read(a, 4) & ~1L | b);
        return 0;
      case "pthread_attr_setstacksize":
        if (b < 16384) return 22;
        rt.mem.write(a + 16, 8, b); // interpreter stacks have their own hard ceiling
        return 0;
      case "pthread_create": return create(a, b, c, x[3]);
      case "pthread_setname_np": {
        Worker w = workers.get(a);
        Vm.Obj peer = a == state.threadId ? rt.vm.threads.current() : w == null ? null : w.peer;
        if (peer == null) return 3;
        String text = rt.mem.string(b, 1024);
        if (text.length() >= 16) return 34;
        ((GuestThreads.State) peer.data).name = text;
        return 0;
      }
      case "pthread_gettid_np": {
        Worker w = workers.get(a);
        return a == state.threadId ? rt.vm.threads.tid() : w == null ? -1 : w.tid;
      }
      case "pthread_detach": case "pthread_join": {
        Worker w = workers.get(a);
        if (w == null) return 3;
        synchronized (w) {
          if (w.detached) return 22;
          if (name.equals("pthread_detach")) {
            w.detached = true;
            if (w.done) workers.remove(a, w);
            return 0;
          }
        }
        if (a == state.threadId) return 35;
        try { w.thread.join(); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return 4; }
        if (!workers.remove(a, w)) return 3;
        if (b != 0) rt.mem.write(b, 8, w.result);
        return 0;
      }
      case "sem_init":
        rt.mem.read(a, 4);
        if (b != 0 || (int) c < 0) return fail(tls, 22);
        semaphores.put(a, new Semaphore((int) c));
        return 0;
      case "sem_wait": case "sem_trywait": case "sem_post": case "sem_destroy": {
        Semaphore s = semaphores.get(a);
        if (s == null) return fail(tls, 22);
        if (name.equals("sem_destroy")) semaphores.remove(a);
        else if (name.equals("sem_post")) s.release();
        else if (name.equals("sem_trywait")) return s.tryAcquire() ? 0 : fail(tls, 11);
        else try {
          while (!s.tryAcquire(100, TimeUnit.MILLISECONDS)) rt.vm.threads.checkFailure();
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); return fail(tls, 4); }
        return 0;
      }
      default: throw new UnsupportedOperationException("ARM64 thread " + name);
    }
  }
}
