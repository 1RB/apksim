package dev.apksim.art;

import dev.apksim.art.Vm.Obj;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Guest Thread identities never expose a host Thread. Workers are real, daemon host threads and the
 * limit is shared by application threads, loopers and pool workers belonging to this VM. */
final class GuestThreads implements AutoCloseable {
  static final String THREAD = "Ljava/lang/Thread;";
  static final int MAX_WORKERS = 64;
  private final Vm vm;
  private final Obj main = new Obj(THREAD);
  private final Thread primary = Thread.currentThread();
  private final ThreadLocal<Obj> current = new ThreadLocal<>();
  private final Map<Thread, Obj> attached = new IdentityHashMap<>();
  private final Set<Thread> live = new HashSet<>();
  private final Set<ExecutorService> pools = Collections.newSetFromMap(new WeakHashMap<>());
  private final AtomicReference<Throwable> failure = new AtomicReference<>();
  private final AtomicInteger sequence = new AtomicInteger();
  private final AtomicLong ids = new AtomicLong();
  private volatile Object handler;
  volatile boolean closed;

  static final class State {
    // A guest context loader is metadata only. Never install it on a host thread.
    volatile Object loader;
    final long id;
    int tid; // Only read and written by the thread itself.
    volatile String name;
    volatile int priority = Thread.NORM_PRIORITY;
    int nice; // android.os.Process priority is independent of Java's 1..10 scale. Never renice the host.
    volatile Thread host;
    volatile Object handler;
    volatile boolean daemon;
    Object target, looper;
    Map<Local, Object> locals;
    State(long id, String name) { this.id = id; this.name = name; }
  }

  GuestThreads(Vm vm) {
    this.vm = vm;
    State initial = new State(ids.incrementAndGet(), "main");
    initial.host = primary;
    main.data = initial;
  }

  Obj main() { return main; }
  boolean isMain() { return Thread.currentThread() == primary; }
  // Android starts the app looper on the process leader. HotSpot starts Java main on a
  // separate thread. Keep the kernel TID of each Linux worker for native interoperability.
  static int kernelTid() {
    if (System.getProperty("os.name").equals("Linux")) {
      try {
        return Integer.parseInt(java.nio.file.Files.readSymbolicLink(java.nio.file.Path.of("/proc/thread-self"))
            .getFileName().toString());
      } catch (java.io.IOException | NumberFormatException ignored) {}
    }
    return 0;
  }

  int tid() {
    int pid = (int) ProcessHandle.current().pid();
    if (isMain()) return pid;
    State state = (State) current().data;
    if (state.tid == 0) {
      state.tid = kernelTid();
      if (state.tid == 0) {
        // Portable guest IDs outside Linux's kernel PID range. Skip the process ID.
        int id = Integer.MAX_VALUE - Math.toIntExact(state.id);
        state.tid = id <= pid ? id - 1 : id;
      }
    }
    return state.tid;
  }

  Obj current() {
    if (isMain()) return main;
    Obj self = current.get();
    if (self != null) return self;
    // A callback on an external thread (for example, a JNI attachment). Keep
    // its guest state in this VM, never in a long-lived host thread's locals.
    synchronized (attached) {
      Thread thread = Thread.currentThread();
      self = attached.get(thread);
      if (self != null) return self;
      attached.keySet().removeIf(t -> !t.isAlive());
      State state = new State(ids.incrementAndGet(), "attached-" + sequence.incrementAndGet());
      state.host = thread;
      self = new Obj(THREAD);
      self.data = state;
      attached.put(thread, self);
      return self;
    }
  }

  boolean active() { synchronized (live) { return !live.isEmpty(); } }
  void checkFailure() {
    Throwable t = failure.get();
    if (t instanceof RuntimeException r) throw r;
    if (t instanceof Error e) throw e;
    if (t != null) throw new Vm.Thrown(t);
  }

  void track(ExecutorService pool) {
    synchronized (pools) {
      if (closed) throw new RejectedExecutionException("guest VM has closed");
      pools.add(pool);
    }
  }

  @Override public void close() {
    closed = true;
    List<ExecutorService> snapshot;
    synchronized (pools) { snapshot = List.copyOf(pools); }
    for (var pool : snapshot) pool.shutdownNow();
    List<Thread> threads;
    synchronized (live) { threads = List.copyOf(live); }
    for (Thread thread : threads) thread.interrupt();
    // Let interrupted calls unwind before closing per-VM resources. A blocked native
    // call or a guest lock cycle must not prevent the host from shutting down.
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
    for (Thread thread : threads) {
      if (thread == Thread.currentThread()) continue;
      long left = deadline - System.nanoTime();
      if (left <= 0) break;
      try { TimeUnit.NANOSECONDS.timedJoin(thread, left); }
      catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
    }
    vm.natives.detach();
    ((State) main.data).locals = null;
    synchronized (attached) { attached.clear(); }
  }

  static boolean managed(Object data) {
    return data instanceof State || data instanceof GuestExecutor || data instanceof Local;
  }

  static boolean handles(String type, Object receiver) {
    return type.equals(THREAD) || type.equals("Ljava/lang/ThreadLocal;") || type.equals("Ljava/lang/InheritableThreadLocal;")
        || GuestExecutor.handles(type) || receiver instanceof Obj obj && obj.data instanceof GuestExecutor;
  }

  static boolean assignable(String actual, String target) {
    return actual.equals(THREAD) && target.equals("Ljava/lang/Runnable;")
        || actual.equals("Ljava/lang/InheritableThreadLocal;") && target.equals("Ljava/lang/ThreadLocal;")
        || GuestExecutor.assignable(actual, target);
  }

  State init(Obj self, String name, Object target) {
    State state = new State(ids.incrementAndGet(), name == null ? "Thread-" + sequence.incrementAndGet() : name);
    state.target = target;
    State parent = (State) current().data;
    state.priority = parent.priority;
    state.nice = parent.nice;
    state.daemon = parent.daemon;
    // InheritableThreadLocal captures values at construction, even when a different
    // thread later calls start(). Never install guest callbacks in host thread locals.
    if (parent.locals != null) {
      for (var item : new IdentityHashMap<>(parent.locals).entrySet()) {
        Local key = item.getKey();
        if (key.inherit) {
          Object child = vm.call(key.peer, "childValue", "(Ljava/lang/Object;)Ljava/lang/Object;", item.getValue());
          if (state.locals == null) state.locals = new WeakHashMap<>();
          state.locals.put(key, child);
        }
      }
    }
    self.data = state;
    return state;
  }

  private void report(Obj self, Throwable t) {
    if (closed) return;
    Object callback = ((State) self.data).handler;
    if (callback == null) callback = handler;
    if (callback != null && t instanceof Vm.Thrown thrown) {
      try {
        vm.call(callback, "uncaughtException", "(Ljava/lang/Thread;Ljava/lang/Throwable;)V", self, thrown.value);
        return;
      } catch (Throwable e) {
        t = e;
      }
    }
    if (failure.compareAndSet(null, t)) vm.wakeMain();
  }

  /** Executor workers go through the same reservation at start, including guest ThreadFactory results. */
  Thread worker(Obj self, Runnable task) {
    State state = (State) self.data;
    synchronized (state) {
      if (state.host != null) throw new IllegalThreadStateException();
      Thread host = new Thread(() -> {
        current.set(self);
        try { task.run(); }
        catch (Throwable t) { report(self, t); }
        finally {
          state.target = null;
          state.locals = null;
          vm.natives.detach();
          current.remove();
          synchronized (live) { live.remove(Thread.currentThread()); }
        }
      }, "apksim-art-worker-" + sequence.incrementAndGet()) {
        @Override public synchronized void start() {
          synchronized (live) {
            if (closed || live.size() >= MAX_WORKERS) throw new RejectedExecutionException("guest worker limit " + MAX_WORKERS);
            if (getState() != Thread.State.NEW) throw new IllegalThreadStateException();
            live.add(this);
            try { super.start(); }
            catch (Throwable t) { live.remove(this); throw t; }
          }
        }
      };
      host.setDaemon(true);
      state.host = host;
      return host;
    }
  }

  // Keep the guest key weak, using this identity-only peer. A subclass of
  // ThreadLocal may override equals and hashCode. Storage must never call either.
  private static final class Local {
    final Obj peer;
    final boolean inherit;
    Local(Obj peer, boolean inherit) { this.peer = peer; this.inherit = inherit; }
  }

  Object invoke(String owner, Object receiver, String key, Object[] args) {
    if (owner.equals(THREAD)) return invokeThread((Obj) receiver, key, args);
    if (owner.equals("Ljava/lang/ThreadLocal;") || owner.equals("Ljava/lang/InheritableThreadLocal;")) {
      Obj obj = (Obj) receiver;
      State self = (State) current().data;
      Local local = (Local) obj.data;
      switch (key) {
        case "<init>()V": obj.data = new Local(obj, owner.contains("Inheritable")); return null;
        case "initialValue()Ljava/lang/Object;": return null;
        case "childValue(Ljava/lang/Object;)Ljava/lang/Object;": return args[0];
        case "get()Ljava/lang/Object;":
          if (self.locals == null) self.locals = new WeakHashMap<>();
          if (!self.locals.containsKey(local)) self.locals.put(local, vm.call(obj, "initialValue", "()Ljava/lang/Object;"));
          return self.locals.get(local);
        case "remove()V":
          if (self.locals != null) self.locals.remove(local);
          return null;
        case "set(Ljava/lang/Object;)V":
          if (self.locals == null) self.locals = new WeakHashMap<>();
          self.locals.put(local, args[0]);
          return null;
        default: throw new UnsupportedOperationException(owner + "." + key);
      }
    }
    return GuestExecutor.invoke(vm, owner, receiver, key, args);
  }

  Object invokeThread(Obj self, String key, Object[] a) {
    try {
      switch (key) {
        case "currentThread()Ljava/lang/Thread;": return current();
        case "holdsLock(Ljava/lang/Object;)Z": return vm.monitors.holds(Objects.requireNonNull(Interpreter.identity(a[0]))) ? 1 : 0;
        case "interrupted()Z": return Thread.interrupted() ? 1 : 0;
        case "sleep(J)V": Thread.sleep((long) a[0]); return null;
        case "sleep(JI)V": Thread.sleep((long) a[0], (int) a[1]); return null;
        case "yield()V": Thread.yield(); return null;
        case "getDefaultUncaughtExceptionHandler()Ljava/lang/Thread$UncaughtExceptionHandler;": return handler;
        case "setDefaultUncaughtExceptionHandler(Ljava/lang/Thread$UncaughtExceptionHandler;)V": handler = a[0]; return null;
        case "<init>()V": init(self, null, null); return null;
        case "<init>(Ljava/lang/String;)V": init(self, (String) Objects.requireNonNull(a[0]), null); return null;
        case "<init>(Ljava/lang/Runnable;)V": init(self, null, a[0]); return null;
        case "<init>(Ljava/lang/Runnable;Ljava/lang/String;)V": init(self, (String) Objects.requireNonNull(a[1]), a[0]); return null;
        case "<init>(Ljava/lang/ThreadGroup;Ljava/lang/Runnable;Ljava/lang/String;J)V":
        case "<init>(Ljava/lang/ThreadGroup;Ljava/lang/Runnable;Ljava/lang/String;)V":
          if (a[0] != null) throw new UnsupportedOperationException("guest ThreadGroup");
          init(self, (String) Objects.requireNonNull(a[2]), a[1]);
          return null;
      }
      if (self == null || !(self.data instanceof State state)) throw new UnsupportedOperationException(THREAD + "." + key);
      Thread thread = state.host;
      switch (key) {
        case "setContextClassLoader(Ljava/lang/ClassLoader;)V": state.loader = a[0]; return null;
        case "getContextClassLoader()Ljava/lang/ClassLoader;": return state.loader;
        case "getName()Ljava/lang/String;": return state.name;
        case "setName(Ljava/lang/String;)V": state.name = (String) Objects.requireNonNull(a[0]); return null;
        case "getId()J": return state.id;
        case "getState()Ljava/lang/Thread$State;": return thread == null ? Thread.State.NEW : thread.getState();
        case "isAlive()Z": return thread != null && thread.isAlive() ? 1 : 0;
        case "isDaemon()Z": return state.daemon ? 1 : 0;
        case "setDaemon(Z)V":
          if (thread != null && thread.isAlive()) throw new IllegalThreadStateException();
          state.daemon = (int) a[0] != 0;
          return null;
        case "isInterrupted()Z": return thread != null && thread.isInterrupted() ? 1 : 0;
        case "interrupt()V": if (thread != null) thread.interrupt(); return null;
        case "getPriority()I": return state.priority;
        case "setPriority(I)V":
          if ((int) a[0] < 1 || (int) a[0] > 10) throw new IllegalArgumentException();
          state.priority = (int) a[0];
          return null;
        case "setUncaughtExceptionHandler(Ljava/lang/Thread$UncaughtExceptionHandler;)V": state.handler = a[0]; return null;
        case "getUncaughtExceptionHandler()Ljava/lang/Thread$UncaughtExceptionHandler;": return state.handler;
        case "join()V": if (thread != null) thread.join(); return null;
        case "join(J)V": if (thread != null) thread.join((long) a[0]); return null;
        case "join(JI)V": if (thread != null) thread.join((long) a[0], (int) a[1]); return null;
        case "start()V": worker(self, () -> vm.call(self, "run", "()V")).start(); return null;
        case "run()V": if (state.target != null) vm.call(state.target, "run", "()V"); return null;
        default: throw new UnsupportedOperationException(THREAD + "." + key);
      }
    } catch (InterruptedException | IllegalArgumentException | RejectedExecutionException e) {
      throw new Vm.Thrown(e);
    }
  }
}
