package dev.apksim.art;

import dev.apksim.art.Vm.Obj;
import java.util.*;

/**
 * Main-loop dispatcher for composition-owned Kotlin suspend functions. DEX executes
 * invokeSuspend and the continuation chain. The dispatcher supplies their completion,
 * suspends delay() without sleeping the UI thread, and cancels timers on disposal.
 */
final class ComposeEffects {
  private static final String INFINITE = Compose.PREFIX + "animation/core/InfiniteAnimationPolicyKt;";
  private static final String FRAME_CLOCK = Compose.PREFIX + "runtime/MonotonicFrameClockKt;";
  private static final String EFFECTS = Compose.PREFIX + "runtime/EffectsKt;";
  private static final String BUILDERS = "Lkotlinx/coroutines/BuildersKt;";
  private static final String DELAY = "Lkotlinx/coroutines/DelayKt;";
  private static final String SCOPE = "Lkotlinx/coroutines/CoroutineScope;";
  private static final String JOB = "Lkotlinx/coroutines/Job;";
  private static final String CONTINUATION = "Lkotlin/coroutines/Continuation;";
  private final Vm vm;
  private final PriorityQueue<Event> queue = new PriorityQueue<>(Comparator.comparingLong(Event::due)
      .thenComparingLong(Event::sequence));
  private long sequence;
  private Job running;

  ComposeEffects(Vm vm) { this.vm = vm; }

  static boolean handles(String owner, String name, String desc, Object receiver) {
    return owner.equals(INFINITE) && (name.equals("withInfiniteAnimationFrameNanos") || name.equals("withInfiniteAnimationFrameMillis"))
        || owner.equals(FRAME_CLOCK) && (name.equals("withFrameNanos") || name.equals("withFrameMillis"))
        || owner.equals(EFFECTS) || owner.equals(BUILDERS) && (name.equals("launch") || name.equals("launch$default"))
        || owner.equals(DELAY) && name.equals("delay") && desc.equals("(J" + CONTINUATION + ")Ljava/lang/Object;")
        || receiver instanceof Obj obj && (obj.data instanceof Scope || obj.data instanceof Job);
  }

  // Other uses of kotlinx.coroutines in the APK must keep using their own implementations.
  boolean accepts(String owner, Object[] words) {
    if (owner.equals(BUILDERS)) return words.length > 0 && Compose.data(words[0]) instanceof Scope;
    if (owner.equals(DELAY)) return vm.threads.current() == vm.threads.main() && running != null;
    return true;
  }

  private Object singleton(String type) {
    Vm.Slot slot = vm.slot(type, "INSTANCE", type, null);
    return slot.storage().get(slot.key());
  }

  private Object suspended() {
    return vm.callStatic("Lkotlin/coroutines/intrinsics/IntrinsicsKt;", "getCOROUTINE_SUSPENDED", "()Ljava/lang/Object;");
  }

  private record Event(long due, long sequence, Job job, Runnable action) {}

  private final class Scope {
    final Obj peer = Compose.obj(SCOPE, this);
    boolean cancelled;
    void cancel() {
      synchronized (queue) {
        cancelled = true;
        queue.removeIf(e -> e.job.scope == this);
      }
    }
    Obj launch(Object block) {
      Job job = new Job(this);
      job.schedule(0, () -> {
        Obj completion = Compose.obj(CONTINUATION, job);
        Object result = vm.framework.compose.call(block, peer, completion);
        if (result != suspended()) job.done = true;
      });
      return Compose.obj(JOB, job);
    }
  }

  private final class Job {
    final Scope scope;
    volatile boolean done, cancelled;
    Job(Scope scope) { this.scope = scope; }

    void schedule(long ms, Runnable action) {
      synchronized (queue) {
        if (cancelled || scope.cancelled) return;
        long now = vm.framework.now();
        long due = now + ms;
        if (queue.size() >= 1024) throw new Vm.Thrown(new IllegalStateException("Compose effect queue full"));
        queue.add(new Event(due < now ? Long.MAX_VALUE : due, sequence++, this, action));
      }
      vm.wakeMain();
    }
    void cancel() {
      synchronized (queue) {
        cancelled = true;
        queue.removeIf(e -> e.job == this);
      }
    }
  }

  static void forget(Object value) {
    if (value instanceof Obj o && o.data instanceof Scope scope) scope.cancel();
  }

  private final class Effect {
    Object[] keys;
    Scope scope;
    Object disposal;
    void dispose() {
      if (scope != null) scope.cancel();
      if (disposal != null) vm.call(disposal, "dispose", "()V");
      disposal = null;
    }
  }

  private void effect(String name, String desc, Object[] args) {
    Compose c = vm.framework.compose;
    Effect slot = (Effect) c.remember(Effect::new);
    c.onDispose(slot::dispose);
    int fn = args.length - 3;
    Object[] keys = desc.startsWith("([") ? ((Object[]) args[0]).clone() : Arrays.copyOf(args, fn);
    for (int i = 0; i < keys.length; i++) keys[i] = Interpreter.identity(keys[i]);
    if (Arrays.equals(slot.keys, keys)) return;
    slot.dispose();
    slot.keys = keys;
    slot.scope = new Scope();
    Object block = args[fn];
    if (name.equals("LaunchedEffect")) slot.scope.launch(block);
    else new Job(slot.scope).schedule(0, () -> slot.disposal = c.call(block,
        new Obj(Compose.PREFIX + "runtime/DisposableEffectScope;")));
  }

  Object invoke(String owner, String name, String desc, Object receiver, Object[] a) {
    if (owner.equals(EFFECTS)) {
      switch (name) {
        case "createCompositionCoroutineScope": return new Scope().peer;
        case "LaunchedEffect", "DisposableEffect": effect(name, desc, a); return null;
        case "SideEffect":
          new Job(new Scope()).schedule(0, () -> vm.framework.compose.call(a[0]));
          return null;
      }
    }
    if (owner.equals(BUILDERS)) {
      if (a[1] != null || a[2] != null) throw new UnsupportedOperationException("custom coroutine dispatcher or start mode");
      return ((Scope) Compose.data(a[0])).launch(a[3]);
    }
    if (owner.equals(INFINITE) || owner.equals(FRAME_CLOCK)) {
      if (running == null || !vm.threads.isMain()) throw new UnsupportedOperationException("no composition frame clock");
      running.schedule(16, () -> {
        long millis = vm.framework.now();
        Object time = Interpreter.boxed(name.endsWith("Nanos") ? millis * 1_000_000L : millis);
        Object result = vm.framework.compose.call(a[0], time);
        vm.call(a[1], "resumeWith", "(Ljava/lang/Object;)V", result);
      });
      return suspended();
    }
    if (owner.equals(DELAY)) {
      long ms = (long) a[0];
      if (ms <= 0) return singleton("Lkotlin/Unit;");
      Object continuation = a[1];
      running.schedule(ms, () -> vm.call(continuation, "resumeWith", "(Ljava/lang/Object;)V", singleton("Lkotlin/Unit;")));
      return suspended();
    }
    Object value = Compose.data(receiver);
    if (name.equals("getContext") || name.equals("getCoroutineContext"))
      return singleton("Lkotlin/coroutines/EmptyCoroutineContext;");
    if (value instanceof Job job) {
      switch (name) {
        case "cancel": job.cancel(); return null;
        case "isCancelled": return job.cancelled || job.scope.cancelled ? 1 : 0;
        case "isCompleted": return job.cancelled || job.scope.cancelled || job.done ? 1 : 0;
        case "isActive": return job.cancelled || job.scope.cancelled || job.done ? 0 : 1;
        case "resumeWith":
          job.done = true;
          vm.callStatic("Lkotlin/ResultKt;", "throwOnFailure", "(Ljava/lang/Object;)V", a[0]);
          return null;
      }
    }
    throw new UnsupportedOperationException(owner + "." + name + desc);
  }

  boolean dispatch() {
    Event e;
    synchronized (queue) {
      if (delay() != 0) return false;
      e = queue.remove();
    }
    Job previous = running;
    running = e.job;
    try { e.action.run(); }
    finally { running = previous; }
    return true;
  }

  long delay() {
    synchronized (queue) {
      return queue.isEmpty() ? 60_000 : Math.max(0, Math.min(60_000, queue.peek().due - vm.framework.now()));
    }
  }
}
