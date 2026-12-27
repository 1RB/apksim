package dev.apksim.art;

import dev.apksim.art.Vm.Obj;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Lifecycle observers and headless, tagged framework fragments. AndroidX installs both at activity creation. */
final class Lifecycle {
  private static final String TRANSACTION = "Landroid/app/FragmentTransaction;";
  private final List<Object> applicationCallbacks;
  final List<Object> callbacks = new ArrayList<>();
  private final Map<String, Obj> fragments = new LinkedHashMap<>();
  private final ArrayDeque<Transaction> committed = new ArrayDeque<>();
  private final Obj activity;
  private Obj manager;
  private final Vm vm;
  private int transactionId;

  Lifecycle(Vm vm, Obj activity, List<Object> applicationCallbacks) {
    this.vm = vm;
    this.activity = activity;
    this.applicationCallbacks = applicationCallbacks;
  }

  private static final class Transaction {
    final Map<String, Obj> add = new LinkedHashMap<>();
  }

  private void dispatch(List<Object> list, String name, String signature, Object[] args, boolean reverse) {
    if (list.isEmpty()) return;
    Object[] copy = list.toArray();
    for (int i = 0; i < copy.length; i++) {
      Object observer = copy[reverse ? copy.length - 1 - i : i];
      // The extra pre/post methods are interface defaults since API 29.
      if (vm.hasMethod(observer, name, signature)) vm.call(observer, name, signature, args);
    }
  }

  private void notify(String suffix, Obj state, boolean reverse) {
    if (applicationCallbacks.isEmpty() && callbacks.isEmpty()) return;
    boolean bundle = suffix.endsWith("Created") || suffix.endsWith("SaveInstanceState");
    Object[] args = bundle ? new Object[]{activity, state} : new Object[]{activity};
    String signature = bundle ? "(Landroid/app/Activity;Landroid/os/Bundle;)V" : "(Landroid/app/Activity;)V";
    String name = "onActivity" + suffix;
    if (!reverse) dispatch(applicationCallbacks, name, signature, args, false);
    dispatch(callbacks, name, signature, args, reverse);
    if (reverse) dispatch(applicationCallbacks, name, signature, args, false);
  }

  void run(String event, Obj state) {
    String suffix = switch (event) {
      case "Create" -> "Created";
      case "Start" -> "Started";
      case "Resume" -> "Resumed";
      case "Pause" -> "Paused";
      case "Stop" -> "Stopped";
      case "Destroy" -> "Destroyed";
      case "SaveInstanceState" -> event;
      default -> throw new IllegalArgumentException(event);
    };
    boolean leaving = event.equals("Pause") || event.equals("Stop") || event.equals("Destroy");
    notify("Pre" + suffix, state, leaving);
    if (leaving) for (Obj fragment : fragments.values()) vm.call(fragment, "on" + event, "()V");
    if (event.equals("Create") || event.equals("SaveInstanceState"))
      vm.call(activity, "on" + event, "(Landroid/os/Bundle;)V", state);
    else vm.call(activity, "on" + event, "()V");
    notify(suffix, state, leaving);
    if (event.equals("Start") || event.equals("Resume")) {
      execute();
      for (Obj fragment : fragments.values()) vm.call(fragment, "on" + event, "()V");
    }
    notify("Post" + suffix, state, leaving);
  }

  private boolean execute() {
    boolean changed = !committed.isEmpty();
    while (!committed.isEmpty()) {
      for (var entry : committed.remove().add.entrySet()) {
        Obj f = entry.getValue();
        fragments.put(entry.getKey(), f);
        f.data = this;
        vm.call(f, "onCreate", "(Landroid/os/Bundle;)V", (Object) null);
        vm.call(f, "onActivityCreated", "(Landroid/os/Bundle;)V", (Object) null);
      }
    }
    return changed;
  }

  Obj manager() {
    if (manager == null) {
      manager = vm.allocate("Landroid/app/FragmentManager;");
      manager.data = this;
    }
    return manager;
  }

  Object invoke(Obj self, String method, Object[] a) {
    switch (method) {
      case "getActivity()Landroid/app/Activity;" -> { return activity; }
      case "getContext()Landroid/content/Context;" -> { return activity; }
      case "getFragmentManager()Landroid/app/FragmentManager;" -> { return manager; }
      case "findFragmentByTag(Ljava/lang/String;)Landroid/app/Fragment;" -> { return fragments.get(a[0]); }
      case "beginTransaction()Landroid/app/FragmentTransaction;" -> {
        Obj tx = vm.allocate(TRANSACTION);
        tx.data = this;
        transactions.put(tx, new Transaction());
        return tx;
      }
      case "add(Landroid/app/Fragment;Ljava/lang/String;)Landroid/app/FragmentTransaction;" -> {
        Transaction t = transaction(self);
        if (a[1] == null) throw new UnsupportedOperationException("untagged fragment");
        t.add.put((String) a[1], (Obj) a[0]);
        return self;
      }
      case "commit()I" -> {
        Transaction t = transaction(self);
        committed.add(t);
        transactions.remove(self);
        return transactionId++;
      }
      case "executePendingTransactions()Z" -> { return execute() ? 1 : 0; }
      case "onCreate(Landroid/os/Bundle;)V", "onActivityCreated(Landroid/os/Bundle;)V",
           "onStart()V", "onResume()V", "onPause()V", "onStop()V", "onDestroy()V" -> { return null; }
      default -> throw new UnsupportedOperationException(self.type + "." + method);
    }
  }

  private final Map<Obj, Transaction> transactions = new java.util.WeakHashMap<>();

  private Transaction transaction(Obj self) {
    Transaction t = transactions.get(self);
    if (t == null) throw new Vm.Thrown(new IllegalStateException("already committed"));
    return t;
  }
}
