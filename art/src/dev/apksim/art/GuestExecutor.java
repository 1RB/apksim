package dev.apksim.art;

import dev.apksim.art.Vm.Obj;
import java.util.*;
import java.util.concurrent.*;

/** Executor workers use the same guest Thread bridge as new Thread. Only the pool and queue are
 * implemented on the host. The tasks, including a custom ThreadFactory's code, run in the guest. */
final class GuestExecutor {
  private static final String PREFIX = "Ljava/util/concurrent/";
  private static final String POOL = PREFIX + "ThreadPoolExecutor;", SCHEDULED = PREFIX + "ScheduledThreadPoolExecutor;";
  private static final String EXECUTOR = PREFIX + "Executor;", SERVICE = PREFIX + "ExecutorService;";
  private static final String TIMER = PREFIX + "ScheduledExecutorService;", FACTORIES = PREFIX + "Executors;";
  private static final String FACTORY = PREFIX + "ThreadFactory;", FUTURE = PREFIX + "Future;";
  private static final int QUEUE_LIMIT = 1024;
  private final ThreadPoolExecutor pool;
  private volatile int maximum;

  private GuestExecutor(Vm vm, ThreadPoolExecutor pool) {
    this.pool = pool;
    maximum = pool.getMaximumPoolSize();
    vm.threads.track(pool);
  }

  static boolean handles(String type) {
    return type.equals(POOL) || type.equals(SCHEDULED) || type.equals(FACTORIES);
  }

  static boolean assignable(String actual, String target) {
    if (actual.equals(SCHEDULED) && (target.equals(POOL) || target.equals(TIMER))) return true;
    if (actual.equals(POOL) || actual.equals(SCHEDULED) || actual.equals(TIMER))
      return target.equals(SERVICE) || target.equals(EXECUTOR);
    return actual.equals(SERVICE) && target.equals(EXECUTOR);
  }

  private record Task(Runnable worker) implements Dynamic.Target {
    public boolean matches(String key) { return key.equals("run()V"); }
    public Object call(Vm vm, String key, Object[] words) {
      worker.run();
      return null;
    }
  }

  private static ThreadFactory factory(Vm vm, Object factory) {
    return worker -> {
      if (factory == null) {
        Obj thread = new Obj(GuestThreads.THREAD);
        vm.threads.init(thread, null, null);
        return vm.threads.worker(thread, worker);
      }
      Obj task = new Obj("Ljava/lang/Runnable;");
      task.data = new Task(worker);
      Obj thread = (Obj) vm.call(factory, "newThread", "(Ljava/lang/Runnable;)Ljava/lang/Thread;", task);
      if (thread == null) throw new RejectedExecutionException("guest factory refused thread");
      return vm.threads.worker(thread, () -> vm.call(thread, "run", "()V"));
    };
  }

  private static Obj factory(Vm vm, String key, Object[] args) {
    String name = key.substring(0, key.indexOf('('));
    if (name.equals("defaultThreadFactory")) {
      Obj f = new Obj(FACTORY);
      f.data = new Dynamic.Target() {
        public boolean matches(String m) { return m.equals("newThread(Ljava/lang/Runnable;)Ljava/lang/Thread;"); }
        public Object call(Vm vm, String m, Object[] w) {
          Obj thread = new Obj(GuestThreads.THREAD);
          vm.threads.init(thread, null, w[1]);
          return thread;
        }
      };
      return f;
    }
    boolean sized = name.equals("newFixedThreadPool") || name.equals("newScheduledThreadPool");
    int size = sized ? (int) args[0] : 1;
    ThreadFactory threads = factory(vm, args.length > (sized ? 1 : 0) ? Objects.requireNonNull(args[args.length - 1]) : null);
    ThreadPoolExecutor p = switch (name) {
      case "newFixedThreadPool", "newSingleThreadExecutor" ->
          new ThreadPoolExecutor(size, size, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(QUEUE_LIMIT), threads);
      case "newCachedThreadPool" ->
          new ThreadPoolExecutor(0, GuestThreads.MAX_WORKERS, 60, TimeUnit.SECONDS, new SynchronousQueue<>(), threads);
      case "newScheduledThreadPool", "newSingleThreadScheduledExecutor" -> new ScheduledThreadPoolExecutor(size, threads);
      default -> throw new UnsupportedOperationException(FACTORIES + "." + key);
    };
    Obj obj = new Obj(p instanceof ScheduledThreadPoolExecutor ? SCHEDULED : POOL);
    obj.data = new GuestExecutor(vm, p);
    return obj;
  }

  static Object invoke(Vm vm, String owner, Object receiver, String key, Object[] args) {
    try {
      if (owner.equals(FACTORIES)) return factory(vm, key, args);
      Obj self = (Obj) receiver;
      if (key.startsWith("<init>")) {
        ThreadPoolExecutor pool;
        if (owner.equals(SCHEDULED) && args.length <= 2) {
          pool = new ScheduledThreadPoolExecutor((int) args[0], factory(vm, args.length == 2 ? args[1] : null));
        } else if (owner.equals(POOL) && (args.length == 5 || args.length == 6 && key.contains(FACTORY))) {
          Object q = args[4] instanceof Obj obj ? obj.data : args[4];
          if (!(q instanceof BlockingQueue<?> queue)) throw new UnsupportedOperationException("guest work queue");
          @SuppressWarnings("unchecked") BlockingQueue<Runnable> tasks = (BlockingQueue<Runnable>) queue;
          pool = new ThreadPoolExecutor((int) args[0], (int) args[1], (long) args[2], (TimeUnit) args[3],
              tasks, factory(vm, args.length == 6 ? args[5] : null));
        } else throw new UnsupportedOperationException(owner + "." + key);
        self.data = new GuestExecutor(vm, pool);
        return null;
      }
      return ((GuestExecutor) self.data).call(vm, key, args);
    } catch (InterruptedException | RejectedExecutionException | IllegalArgumentException e) {
      throw new Vm.Thrown(e);
    }
  }

  // Android permits setCorePoolSize before the corresponding setMaximumPoolSize.
  private synchronized void resize(boolean core, int size) {
    if (core) {
      if (size > pool.getMaximumPoolSize()) pool.setMaximumPoolSize(size);
      pool.setCorePoolSize(size);
      if (size <= maximum) pool.setMaximumPoolSize(maximum);
    } else {
      pool.setMaximumPoolSize(size);
      maximum = size;
    }
  }

  private Object call(Vm vm, String key, Object[] a) throws InterruptedException {
    switch (key) {
      case "getCorePoolSize()I": return pool.getCorePoolSize();
      case "getMaximumPoolSize()I": return maximum;
      case "getActiveCount()I": return pool.getActiveCount();
      case "getPoolSize()I": return pool.getPoolSize();
      case "setCorePoolSize(I)V": resize(true, (int) a[0]); return null;
      case "setMaximumPoolSize(I)V": resize(false, (int) a[0]); return null;
      case "allowCoreThreadTimeOut(Z)V": pool.allowCoreThreadTimeOut((int) a[0] != 0); return null;
      case "setKeepAliveTime(JLjava/util/concurrent/TimeUnit;)V": pool.setKeepAliveTime((long) a[0], (TimeUnit) a[1]); return null;
      case "setRemoveOnCancelPolicy(Z)V": ((ScheduledThreadPoolExecutor) pool).setRemoveOnCancelPolicy((int) a[0] != 0); return null;
      case "shutdown()V": pool.shutdown(); return null;
      case "shutdownNow()Ljava/util/List;": return pool.shutdownNow();
      case "isShutdown()Z": return pool.isShutdown() ? 1 : 0;
      case "isTerminated()Z": return pool.isTerminated() ? 1 : 0;
      case "awaitTermination(JLjava/util/concurrent/TimeUnit;)Z": return pool.awaitTermination((long) a[0], (TimeUnit) a[1]) ? 1 : 0;
    }
    if (pool.getQueue().size() >= QUEUE_LIMIT) throw new RejectedExecutionException("guest task queue full");
    if (a.length == 0) throw new UnsupportedOperationException(POOL + "." + key);
    Object task = Objects.requireNonNull(a[0]);
    Runnable run = () -> vm.call(task, "run", "()V");
    Callable<Object> call = () -> vm.call(task, "call", "()Ljava/lang/Object;");
    Future<?> result;
    switch (key) {
      case "execute(Ljava/lang/Runnable;)V": pool.execute(run); return null;
      case "submit(Ljava/lang/Runnable;)Ljava/util/concurrent/Future;": result = pool.submit(run); break;
      case "submit(Ljava/lang/Runnable;Ljava/lang/Object;)Ljava/util/concurrent/Future;": result = pool.submit(run, a[1]); break;
      case "submit(Ljava/util/concurrent/Callable;)Ljava/util/concurrent/Future;": result = pool.submit(call); break;
      default:
        if (!(pool instanceof ScheduledThreadPoolExecutor timer)) throw new UnsupportedOperationException(POOL + "." + key);
        result = switch (key.substring(0, key.indexOf('('))) {
          case "schedule" -> key.contains("Callable;") ? timer.schedule(call, (long) a[1], (TimeUnit) a[2])
              : timer.schedule(run, (long) a[1], (TimeUnit) a[2]);
          case "scheduleWithFixedDelay" -> timer.scheduleWithFixedDelay(run, (long) a[1], (long) a[2], (TimeUnit) a[3]);
          case "scheduleAtFixedRate" -> timer.scheduleAtFixedRate(run, (long) a[1], (long) a[2], (TimeUnit) a[3]);
          default -> throw new UnsupportedOperationException(SCHEDULED + "." + key);
        };
    }
    Obj future = new Obj(result instanceof ScheduledFuture ? PREFIX + "ScheduledFuture;" : FUTURE);
    future.data = result;
    return future;
  }
}
