package dev.apksim.art;

import dev.apksim.art.Vm.Obj;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** One-shot content jobs, scoped to the current package and driven by guest notifyChange events. */
final class GuestJobs {
  static final String PREFIX = "Landroid/app/job/";
  static final String SCHEDULER = PREFIX + "JobScheduler;";
  static final String SERVICE = PREFIX + "JobService;";
  private static final String INFO = PREFIX + "JobInfo;";
  private static final String TRIGGER = PREFIX + "JobInfo$TriggerContentUri;";
  private static final String BUILDER = PREFIX + "JobInfo$Builder;";
  private static final String PARAMS = PREFIX + "JobParameters;";
  private final Map<Integer, Obj> pending = new HashMap<>();
  private record Job(int id, Obj component, List<Obj> triggers) {}
  private record Run(Obj info, Obj uri) {}

  private static String name(Vm vm, Job job) {
    return (String) vm.call(job.component, "getClassName", "()Ljava/lang/String;");
  }

  private synchronized int schedule(Vm vm, Obj info) {
    Job job = (Job) info.data;
    var manifest = vm.framework.manifest;
    if (manifest != null) {
      String pkg = (String) vm.call(job.component, "getPackageName", "()Ljava/lang/String;");
      var service = manifest.component(true, name(vm, job));
      if (!manifest.packageName().equals(pkg) || service == null || !service.enabled())
        throw new Vm.Thrown(new IllegalArgumentException("invalid job service"));
    }
    if (job.triggers.isEmpty()) throw new UnsupportedOperationException("JobScheduler requires a content trigger");
    pending.put(job.id, info);
    return 1;
  }

  synchronized void changed(Vm vm, Obj uri) {
    for (Obj info : pending.values()) {
      Job job = (Job) info.data;
      if (job.triggers.stream().noneMatch(t -> ((GuestContent.Registration) t.data).matches((URI) uri.data))) continue;
      Obj task = new Obj("Ljava/lang/Runnable;");
      task.data = new Dynamic.Target() {
        public boolean matches(String key) { return key.equals("run()V"); }
        public Object call(Vm vm, String key, Object[] words) {
          synchronized (GuestJobs.this) {
            if (!pending.remove(job.id, info)) return null; // cancelled, fired, or replaced
          }
          Obj service = vm.construct("L" + name(vm, job).replace('.', '/') + ";");
          if (vm.hasMethod(service, "onCreate", "()V")) vm.call(service, "onCreate", "()V");
          Obj params = new Obj(PARAMS);
          params.data = new Run(info, uri);
          if ((int) vm.call(service, "onStartJob", "(" + PARAMS + ")Z", params) == 0) destroy(vm, service);
          return null;
        }
      };
      vm.framework.loopers.post(task, task, 0);
    }
  }

  private static void destroy(Vm vm, Obj service) {
    if (vm.hasMethod(service, "onDestroy", "()V")) vm.call(service, "onDestroy", "()V");
  }

  Object invoke(Vm vm, String owner, String method, Obj self, Object[] a) {
    switch (owner + "." + method) {
      case SERVICE + ".<init>()V" -> { return null; }
      case TRIGGER + ".<init>(Landroid/net/Uri;I)V" ->
          self.data = new GuestContent.Registration((URI) ((Obj) a[0]).data, ((int) a[1] & 1) != 0, null);
      case BUILDER + ".<init>(ILandroid/content/ComponentName;)V" -> self.data = new Job((int) a[0], (Obj) a[1], new ArrayList<>());
      case BUILDER + ".addTriggerContentUri(" + TRIGGER + ")" + BUILDER -> {
        ((Job) self.data).triggers.add((Obj) a[0]);
        return self;
      }
      case BUILDER + ".build()" + INFO -> {
        Job job = (Job) self.data;
        Obj info = new Obj(INFO);
        info.data = new Job(job.id, job.component, List.copyOf(job.triggers));
        return info;
      }
      case INFO + ".getId()I" -> { return ((Job) self.data).id; }
      case INFO + ".getService()Landroid/content/ComponentName;" -> { return ((Job) self.data).component; }
      case SCHEDULER + ".schedule(" + INFO + ")I" -> { return schedule(vm, (Obj) a[0]); }
      case SCHEDULER + ".getAllPendingJobs()Ljava/util/List;" -> { synchronized (this) { return new ArrayList<>(pending.values()); } }
      case SCHEDULER + ".getPendingJob(I)" + INFO -> { synchronized (this) { return pending.get(a[0]); } }
      case SCHEDULER + ".cancel(I)V" -> { synchronized (this) { pending.remove(a[0]); } }
      case SCHEDULER + ".cancelAll()V" -> { synchronized (this) { pending.clear(); } }
      case PARAMS + ".getTriggeredContentAuthorities()[Ljava/lang/String;" -> {
        return new String[]{((URI) ((Run) self.data).uri.data).getAuthority()};
      }
      case PARAMS + ".getTriggeredContentUris()[Landroid/net/Uri;" -> {
        Object result = Interpreter.newArray(vm, "[" + Extras.URI_TYPE, 1);
        Interpreter.arrayPut(vm, result, 0, ((Run) self.data).uri);
        return result;
      }
      case SERVICE + ".jobFinished(" + PARAMS + "Z)V" -> {
        if ((int) a[1] != 0) schedule(vm, ((Run) ((Obj) a[0]).data).info);
        destroy(vm, self);
      }
      default -> throw new UnsupportedOperationException(owner + "." + method);
    }
    return null;
  }
}
