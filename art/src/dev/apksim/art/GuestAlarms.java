package dev.apksim.art;

import dev.apksim.art.Vm.Obj;
import java.util.*;

/** Explicit PendingIntents and one-shot alarms. Delivery uses the guest main looper, never the host OS. */
final class GuestAlarms {
  static final String MANAGER = "Landroid/app/AlarmManager;";
  static final String INFO = "Landroid/app/AlarmManager$AlarmClockInfo;";
  static final String PENDING = "Landroid/app/PendingIntent;";
  private static final String CANCELED = "Landroid/app/PendingIntent$CanceledException;";
  private static final String FACTORY = "(Landroid/content/Context;ILandroid/content/Intent;I)" + PENDING;
  private static final int ONE_SHOT = 0x40000000, NO_CREATE = 0x20000000, CANCEL = 0x10000000, UPDATE = 0x08000000;
  private static final int IMMUTABLE = 0x04000000, MUTABLE = 0x02000000;

  private record Clock(long trigger, Obj show) {}
  private record Key(String kind, int code, int flags, Extras.Filter filter) {}
  private static final class Token {
    final Key key;
    Obj intent;
    Token(Key key, Obj intent) { this.key = key; this.intent = intent; }
  }
  private record Alarm(Obj task, Obj clock) {}

  private final Map<Key, Obj> tokens = new HashMap<>();
  private final Map<Obj, Alarm> scheduled = new LinkedHashMap<>();
  private final Vm vm;
  GuestAlarms(Vm vm) { this.vm = vm; }

  private synchronized Obj token(String kind, int code, Obj intent, int flags) {
    if ((flags & (MUTABLE | IMMUTABLE)) == (MUTABLE | IMMUTABLE))
      throw new Vm.Thrown(new IllegalArgumentException("conflicting PendingIntent mutability flags"));
    Key key = new Key(kind, code, flags & (ONE_SHOT | IMMUTABLE | MUTABLE), ((Extras) intent.data).filter());
    Obj current = tokens.get(key);
    if (current != null) {
      if ((flags & CANCEL) == 0) {
        if ((flags & UPDATE) != 0) ((Token) current.data).intent = Extras.copy(intent);
        return current;
      }
      cancel(current, true);
    }
    if ((flags & NO_CREATE) != 0) return null;
    if (tokens.size() >= 4096) throw new Vm.Thrown(new IllegalStateException("guest PendingIntent limit"));
    Obj obj = new Obj(PENDING);
    obj.data = new Token(key, Extras.copy(intent));
    tokens.put(key, obj);
    return obj;
  }

  private synchronized void cancel(Obj pending, boolean invalidate) {
    if (pending == null) throw new Vm.Thrown(new NullPointerException("pending intent"));
    Alarm previous = scheduled.remove(pending);
    if (previous != null) vm.framework.loopers.remove(pending, previous.task);
    if (invalidate) tokens.remove(((Token) pending.data).key, pending);
  }

  private boolean exact() {
    var manifest = vm.framework.manifest;
    return manifest != null && (manifest.requests("android.permission.USE_EXACT_ALARM")
        || manifest.requests("android.permission.SCHEDULE_EXACT_ALARM"));
  }

  private synchronized void schedule(Obj pending, int type, long trigger, Obj info) {
    if (!exact()) throw new Vm.Thrown(new SecurityException("exact alarm permission required"));
    if (type < 0 || type > 3) throw new Vm.Thrown(new IllegalArgumentException("invalid alarm type"));
    cancel(pending, false);
    if (tokens.get(((Token) pending.data).key) != pending) return;
    Obj task = new Obj("Ljava/lang/Runnable;");
    task.data = new Dynamic.Target() {
      public boolean matches(String key) { return key.equals("run()V"); }
      public Object call(Vm guest, String key, Object[] words) {
        send(pending, task);
        return null;
      }
    };
    scheduled.put(pending, new Alarm(task, info));
    long now = type < 2 ? System.currentTimeMillis() : vm.framework.now();
    vm.framework.loopers.post(pending, task, trigger > now ? trigger - now : 0);
  }

  private synchronized Obj nextClock() {
    Obj earliest = null;
    for (Alarm alarm : scheduled.values()) {
      if (alarm.clock != null && (earliest == null ||
          ((Clock) alarm.clock.data).trigger < ((Clock) earliest.data).trigger)) earliest = alarm.clock;
    }
    return earliest;
  }

  private void send(Obj pending, Obj task) {
    Token token = (Token) pending.data;
    Obj intent;
    synchronized (this) {
      if (task != null) {
        Alarm alarm = scheduled.get(pending);
        if (alarm == null || alarm.task != task) return;
        scheduled.remove(pending);
      }
      if (tokens.get(token.key) != pending) throw new Vm.Thrown(vm.allocate(CANCELED));
      intent = Extras.copy(token.intent);
      if ((token.key.flags & ONE_SHOT) != 0) cancel(pending, true);
    }
    Runnable deliver = () -> {
      Extras.Filter target = ((Extras) intent.data).filter();
      if (target.target() == null) throw new UnsupportedOperationException("implicit pending intent");
      var manifest = vm.framework.manifest;
      if (manifest == null || target.pkg() != null && !manifest.packageName().equals(target.pkg())) return;
      Obj context = vm.allocate("Landroid/content/Context;");
      switch (token.key.kind) {
        case "getActivity" -> vm.call(context, "startActivity", "(Landroid/content/Intent;)V", intent);
        case "getBroadcast" -> {
          String type = target.target(), name = type.substring(1, type.length() - 1).replace('/', '.');
          if (!vm.framework.context.enabled(name, manifest.receiver(name))) return;
          Obj receiver = vm.construct(type);
          vm.call(receiver, "onReceive", "(Landroid/content/Context;Landroid/content/Intent;)V", context, intent);
        }
        default -> throw new UnsupportedOperationException("pending service delivery");
      }
    };
    if (task == null) vm.framework.loopers.postMain(deliver);
    else deliver.run();
  }

  Object invoke(String method, Obj self, Object[] a) {
    switch (method) {
      case "getActivity" + FACTORY, "getBroadcast" + FACTORY, "getService" + FACTORY -> {
        return token(method.substring(0, method.indexOf('(')), (int) a[1], (Obj) a[2], (int) a[3]);
      }
      case "send()V" -> send(self, null);
      case "cancel()V" -> cancel(self, true);
      case "isImmutable()Z" -> { return (((Token) self.data).key.flags & IMMUTABLE) == 0 ? 0 : 1; }
      case "<init>(J" + PENDING + ")V" -> self.data = new Clock((long) a[0], (Obj) a[1]);
      case "getTriggerTime()J" -> { return ((Clock) self.data).trigger; }
      case "getShowIntent()" + PENDING -> { return ((Clock) self.data).show; }
      case "canScheduleExactAlarms()Z" -> { return exact() ? 1 : 0; }
      case "getNextAlarmClock()" + INFO -> { return nextClock(); }
      case "cancel(" + PENDING + ")V" -> cancel((Obj) a[0], false);
      case "setAlarmClock(" + INFO + PENDING + ")V" -> {
        Obj info = (Obj) a[0];
        schedule((Obj) a[1], 0, ((Clock) info.data).trigger, info);
      }
      case "setExactAndAllowWhileIdle(IJ" + PENDING + ")V", "setExact(IJ" + PENDING + ")V" ->
          schedule((Obj) a[2], (int) a[0], (long) a[1], null);
      default -> throw new UnsupportedOperationException("alarm: " + method);
    }
    return null;
  }
}
