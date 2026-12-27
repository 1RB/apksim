package dev.apksim.art;

import dev.apksim.art.Vm.Obj;
import java.util.Comparator;
import java.util.Objects;
import java.util.PriorityQueue;

/** Each HandlerThread has its own timer queue. The framework drains the main queue in its frame loop.
 * Posting and taking are synchronized, but callbacks run outside the queue lock. */
final class Loopers {
  static final String MESSAGE = "Landroid/os/Message;";
  static final String THREAD = "Landroid/os/HandlerThread;";
  static final String HANDLER = "Landroid/os/Handler;";
  static final String LOOPER = "Landroid/os/Looper;";

  private record Post(long due, long sequence, Obj owner, Object task, boolean delayed) {}

  private static final class Loop {
    final Obj thread;
    final Obj looper = new Obj(LOOPER);
    final PriorityQueue<Post> posts = new PriorityQueue<>(Comparator.comparingLong(Post::due).thenComparingLong(Post::sequence));
    long sequence;
    volatile boolean started, quit;

    Loop(Obj thread) {
      this.thread = thread;
      looper.data = this;
      ((GuestThreads.State) thread.data).looper = this;
    }

    synchronized long delay(long now) {
      return posts.isEmpty() ? 60_000 : Math.max(0, Math.min(60_000, posts.peek().due - now));
    }
  }

  private final Loop main;
  private final Vm vm;
  private final Obj executor = new Obj("Ljava/util/concurrent/Executor;");

  Loopers(Vm vm) {
    this.vm = vm;
    main = new Loop(vm.threads.main());
    main.started = true;
    executor.data = new Dynamic.Target() {
      public boolean matches(String key) { return key.equals("execute(Ljava/lang/Runnable;)V"); }
      public Object call(Vm vm, String key, Object[] words) {
        post(executor, Vm.ref(words[1]), 0);
        return null;
      }
    };
  }

  private Loop current() { return (Loop) ((GuestThreads.State) vm.threads.current().data).looper; }
  Obj mainLooper() { return main.looper; }
  Obj mainExecutor() { return executor; }

  void runOnUiThread(Object task) {
    if (current() == main) vm.call(Objects.requireNonNull(task), "run", "()V");
    else post(executor, task, 0);
  }
  long delay(long now) { return main.delay(now); }

  boolean dispatch(long now) { return dispatch(now, false); }

  boolean dispatch(long now, boolean firstLayout) {
    Post post;
    synchronized (main) {
      if (main.delay(now) > 0) return false;
      // A slow cold composition can outlast a timer posted in onCreate.
      // Let the pending first layout run before starting a later timed turn.
      if (firstLayout && main.posts.element().delayed) return false;
      post = main.posts.remove();
    }
    deliver(post);
    return true;
  }

  private void run(Loop loop) {
    try {
      if (vm.hasMethod(loop.thread, "onLooperPrepared", "()V")) vm.call(loop.thread, "onLooperPrepared", "()V");
      while (!vm.threads.closed) {
        Post post;
        synchronized (loop) {
          long delay = loop.delay(vm.framework.now());
          if (delay > 0) {
            if (loop.quit) break;
            try { loop.wait(delay); }
            catch (InterruptedException ignored) { /* VM shutdown or thread interruption. */ }
            continue;
          }
          post = loop.posts.remove();
        }
        deliver(post);
      }
    } finally {
      synchronized (loop) {
        loop.quit = true;
        loop.posts.clear();
      }
    }
  }

  private void deliver(Post post) {
    if (post.task instanceof Obj obj && obj.type.equals(MESSAGE)) {
      try { vm.call(post.owner, "dispatchMessage", "(" + MESSAGE + ")V", obj); }
      finally { recycle(obj, true); }
    } else vm.call(post.task, "run", "()V");
  }

  private static final class Message {
    Obj target;
    boolean used;
    Message(Obj target) { this.target = target; }
  }

  private static void recycle(Obj message, boolean delivered) {
    Message state = (Message) message.data;
    synchronized (state) {
      if (state.used && !delivered) throw new Vm.Thrown(new IllegalStateException("message already in use"));
      state.used = true;
      state.target = null;
      message.fields.clear();
    }
  }

  private int send(Obj owner, Obj message, long delay) {
    Message state = (Message) message.data;
    synchronized (state) {
      if (state.used) throw new Vm.Thrown(new IllegalStateException("message already in use"));
      state.used = true;
      state.target = owner;
    }
    int posted = post(owner, message, delay);
    if (posted == 0) recycle(message, true);
    return posted;
  }

  private static Obj message(Obj target, Object[] args) {
    Obj msg = new Obj(MESSAGE);
    msg.data = new Message(target);
    msg.fields = new java.util.HashMap<>();
    if (args.length > 0) msg.fields.put("what", args[0]);
    if (args.length >= 3) {
      msg.fields.put("arg1", args[1]);
      msg.fields.put("arg2", args[2]);
    }
    if (args.length == 2 || args.length == 4) msg.fields.put("obj", args[args.length - 1]);
    return msg;
  }

  void postMain(Runnable callback) {
    Obj task = new Obj("Ljava/lang/Runnable;");
    task.data = new Dynamic.Target() {
      public boolean matches(String key) { return key.equals("run()V"); }
      public Object call(Vm vm, String key, Object[] words) { callback.run(); return null; }
    };
    post(executor, task, 0);
  }

  int post(Obj owner, Object task, long delay) {
    Loop loop = owner.data instanceof Loop l ? l : main;
    synchronized (loop) {
      if (loop.quit) return 0;
      long now = vm.framework.now();
      long due = now + Math.max(0, delay);
      loop.posts.add(new Post(due < now ? Long.MAX_VALUE : due, loop.sequence++, owner, Objects.requireNonNull(task), delay > 0));
      loop.notifyAll();
    }
    if (loop == main) vm.wakeMain();
    return 1;
  }

  void remove(Obj owner, Object task) {
    Loop loop = owner.data instanceof Loop l ? l : main;
    synchronized (loop) { loop.posts.removeIf(post -> post.owner == owner && post.task == task); }
  }

  Object invoke(String owner, Obj self, String method, Object[] args) {
    if (owner.equals(MESSAGE)) {
      return switch (method) {
        case "obtain()" + MESSAGE -> message(null, args);
        case "obtain(" + MESSAGE + ")" + MESSAGE -> {
          Obj src = (Obj) Objects.requireNonNull(args[0]);
          Obj copy = message(((Message) src.data).target, new Object[0]);
          copy.fields.putAll(src.fields);
          yield copy;
        }
        case "getTarget()" + HANDLER -> ((Message) self.data).target;
        case "recycle()V" -> { recycle(self, false); yield null; }
        case "sendToTarget()V" -> { send(Objects.requireNonNull(((Message) self.data).target), self, 0); yield null; }
        default -> throw new UnsupportedOperationException(owner + "." + method);
      };
    }
    if (owner.equals(HANDLER)) {
      switch (method) {
        case "obtainMessage()" + MESSAGE, "obtainMessage(I)" + MESSAGE,
             "obtainMessage(ILjava/lang/Object;)" + MESSAGE, "obtainMessage(III)" + MESSAGE,
             "obtainMessage(IIILjava/lang/Object;)" + MESSAGE -> { return message(self, args); }
        case "sendMessage(" + MESSAGE + ")Z", "sendMessageDelayed(" + MESSAGE + "J)Z" -> {
          Obj msg = (Obj) Objects.requireNonNull(args[0]);
          return send(self, msg, args.length > 1 ? (long) args[1] : 0);
        }
        case "sendEmptyMessage(I)Z", "sendEmptyMessageDelayed(IJ)Z" -> {
          return send(self, message(self, new Object[]{args[0]}), args.length > 1 ? (long) args[1] : 0);
        }
        case "removeCallbacksAndMessages(Ljava/lang/Object;)V" -> {
          Loop loop = (Loop) self.data;
          synchronized (loop) {
            loop.posts.removeIf(p -> {
              if (p.owner != self) return false;
              if (!(p.task instanceof Obj msg) || !msg.type.equals(MESSAGE)) return args[0] == null;
              if (args[0] != null && args[0] != msg.fields.get("obj")) return false;
              recycle(msg, true);
              return true;
            });
          }
          return null;
        }
        case "removeMessages(I)V", "hasMessages(I)Z" -> {
          Loop loop = (Loop) self.data;
          synchronized (loop) {
            var iter = loop.posts.iterator();
            while (iter.hasNext()) {
              Post post = iter.next();
              if (post.owner != self || !(post.task instanceof Obj msg) || !msg.type.equals(MESSAGE)
                  || !args[0].equals(msg.fields.getOrDefault("what", 0))) continue;
              if (method.startsWith("has")) return 1;
              iter.remove();
              recycle(msg, true);
            }
          }
          return method.startsWith("has") ? 0 : null;
        }
        case "dispatchMessage(" + MESSAGE + ")V" -> { return vm.call(self, "handleMessage", "(" + MESSAGE + ")V", args); }
        case "handleMessage(" + MESSAGE + ")V" -> { return null; }
        case "createAsync(Landroid/os/Looper;)Landroid/os/Handler;" -> {
          Obj handler = new Obj(HANDLER);
          handler.data = ((Obj) Objects.requireNonNull(args[0])).data;
          return handler;
        }
        case "<init>()V" -> {
          Loop current = current();
          if (current == null) throw new Vm.Thrown(new RuntimeException("No Looper for this thread"));
          self.data = current;
        }
        case "<init>(Landroid/os/Looper;)V" -> self.data = ((Obj) args[0]).data;
        case "getLooper()Landroid/os/Looper;" -> { return ((Loop) self.data).looper; }
        default -> throw new UnsupportedOperationException(owner + "." + method);
      }
      return null;
    }
    if (method.equals("getMainLooper()" + LOOPER)) return main.looper;
    if (method.equals("myLooper()" + LOOPER)) return current() == null ? null : current().looper;
    if ((method.equals("<init>(Ljava/lang/String;)V") || method.equals("<init>(Ljava/lang/String;I)V")) && owner.equals(THREAD)) {
      vm.threads.init(self, (String) Objects.requireNonNull(args[0]), null);
      if (args.length == 2) ((GuestThreads.State) self.data).nice = (int) args[1];
      new Loop(self);
      return null;
    }
    if (self == null) throw new UnsupportedOperationException(owner + "." + method);
    Loop loop = (Loop) (self.data instanceof GuestThreads.State state ? state.looper : self.data);
    switch (method) {
      case "isCurrentThread()Z": return current() == loop ? 1 : 0;
      case "getThread()Ljava/lang/Thread;": return loop.thread;
      case "getLooper()" + LOOPER: return loop.started && !loop.quit ? loop.looper : null;
      case "start()V":
        synchronized (loop) {
          vm.threads.invokeThread(self, method, args);
          loop.started = true;
        }
        return null;
      case "run()V": run(loop); return null;
      case "onLooperPrepared()V": return null;
      case "quit()Z", "quitSafely()Z", "quit()V", "quitSafely()V":
        if (loop == main) throw new Vm.Thrown(new IllegalStateException("main looper cannot quit"));
        synchronized (loop) {
          if (!loop.started || loop.quit) return 0;
          loop.quit = true;
          long now = vm.framework.now();
          loop.posts.removeIf(p -> !method.startsWith("quitSafely") || p.due > now);
          loop.notifyAll();
          return 1;
        }
      default:
        if (owner.equals(THREAD)) return vm.threads.invokeThread(self, method, args);
        throw new UnsupportedOperationException(owner + "." + method);
    }
  }
}
