package dev.apksim.art;

import java.util.IdentityHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/** One identity table per VM. A contender takes a reference before blocking. Waiters keep theirs
 * while the condition releases the lock, so all participants always find the same monitor. */
final class Monitors {
  private static final class Monitor {
    final ReentrantLock lock = new ReentrantLock();
    final Condition changed = lock.newCondition();
    int references;
  }

  private final IdentityHashMap<Object, Monitor> locks = new IdentityHashMap<>();

  void enter(Object object) {
    Monitor m;
    synchronized (locks) {
      m = locks.computeIfAbsent(object, k -> new Monitor());
      m.references++;
    }
    m.lock.lock();
  }

  private Monitor owned(Object object) {
    Monitor m;
    synchronized (locks) { m = locks.get(object); }
    if (m == null || !m.lock.isHeldByCurrentThread()) throw new IllegalMonitorStateException();
    return m;
  }

  void exit(Object object) {
    Monitor m = owned(object);
    m.lock.unlock();
    synchronized (locks) {
      if (--m.references == 0) locks.remove(object);
    }
  }

  boolean holds(Object object) {
    synchronized (locks) {
      Monitor m = locks.get(object);
      return m != null && m.lock.isHeldByCurrentThread();
    }
  }

  static boolean handles(String key) {
    return switch (key) {
      case "notify()V", "notifyAll()V", "wait()V", "wait(J)V", "wait(JI)V" -> true;
      default -> false;
    };
  }

  Object invoke(Object receiver, String key, Object[] words) {
    try {
      Monitor m = owned(Interpreter.identity(receiver));
      switch (key) {
        case "notify()V" -> m.changed.signal();
        case "notifyAll()V" -> m.changed.signalAll();
        default -> {
          long ms = words.length > 1 ? (long) words[1] : 0;
          int ns = words.length > 3 ? (int) words[3] : 0;
          if (ms < 0 || ns < 0 || ns > 999999) throw new IllegalArgumentException("invalid wait timeout");
          if (ms == 0 && ns == 0) m.changed.await();
          else m.changed.awaitNanos(Math.min(Long.MAX_VALUE - ns, TimeUnit.MILLISECONDS.toNanos(ms)) + ns);
        }
      }
      return null;
    } catch (InterruptedException | IllegalArgumentException | IllegalMonitorStateException e) {
      throw new Vm.Thrown(e);
    }
  }
}
