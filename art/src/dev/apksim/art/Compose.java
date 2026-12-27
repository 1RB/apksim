package dev.apksim.art;

import dev.apksim.art.Vm.Obj;
import dev.apksim.dex.DexFile.FieldRef;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Small Compose ABI for compiler-generated guest code. A snapshot change runs a complete composition
 * pass. Group-local slots survive that pass, but the ephemeral layout tree and old listeners do not.
 * Content, initializers, filters and event handlers are always guest functions.
 */
final class Compose {
  static final String PREFIX = "Landroidx/compose/";
  private static final String ACTIVITY = "Landroidx/activity/compose/";
  private static final String WINDOW = "Landroidx/window/core/layout/WindowSizeClass;";
  private static final String OBJECT = "Ljava/lang/Object;";
  private static final String FUNCTION = "Lkotlin/jvm/functions/Function";
  private static final Object EMPTY = new Obj(OBJECT);
  private final Map<String, Obj> constants = new ConcurrentHashMap<>();
  final Vm vm;

  private static final class Session {
    final Obj activity;
    final Object content;
    Group root;
    final Map<Integer, Launcher> results = new HashMap<>();
    final Map<Address, Saved> saveable = new HashMap<>();
    Map<Address, Object> restored = Map.of();
    int request = 65536;
    Object back;
    View modal;
    boolean reportPending, reported;
    long version;
    Session(Obj activity, Object content) {
      this.activity = activity;
      this.content = content;
    }
  }

  // Each group has its own sequence of remembered values, independent of sibling subtrees.
  private static final class Group {
    final int key;
    final List<Object> slots = new ArrayList<>();
    final List<Group> children = new ArrayList<>();
    int cursor, child;
    Group(int key) { this.key = key; }
    private record Remembered(Object value) {}
    Object read() {
      if (cursor == slots.size()) slots.add(EMPTY);
      Object entry = slots.get(cursor++);
      return entry instanceof Remembered r ? r.value : entry;
    }
    void update(Object value) {
      Object previous = slots.set(cursor - 1, value);
      if (previous instanceof Remembered r && (!(value instanceof Remembered next) || r.value != next.value))
        ComposeEffects.forget(r.value);
    }
    Group enter(int key) {
      if (child == children.size()) children.add(new Group(key));
      if (children.get(child).key != key) children.set(child, new Group(key)).dispose();
      return children.get(child++);
    }
    private record Disposal(Runnable callback) {}
    void dispose() {
      child = cursor = 0;
      close();
    }
    void close() {
      for (int i = cursor; i < slots.size(); i++) {
        if (slots.get(i) instanceof Remembered r) ComposeEffects.forget(r.value);
        if (slots.get(i) instanceof Disposal job) job.callback.run();
      }
      for (int i = child; i < children.size(); i++) children.get(i).dispose();
      slots.subList(cursor, slots.size()).clear();
      children.subList(child, children.size()).clear();
      cursor = child = 0;
    }
  }

  // Host collection calls run through the same checked List ABI as other guest calls.
  private final class StateList extends AbstractList<Object> {
    final List<Object> values = new ArrayList<>();
    final Obj peer = obj("Ljava/util/List;", Collections.synchronizedList(this));
    public Object get(int index) { return values.get(index); }
    public int size() { return values.size(); }
    public Object set(int index, Object value) {
      Object old = values.set(index, value);
      if (!Objects.equals(old, value)) invalidate();
      return old;
    }
    public void add(int index, Object value) {
      values.add(index, value);
      modCount++;
      invalidate();
    }
    public Object remove(int index) {
      Object old = values.remove(index);
      modCount++;
      invalidate();
      return old;
    }
  }

  private static final class State {
    volatile Object value;
    State(Object value) { this.value = value; }
  }

  private final Map<Obj, Session> sessions = new IdentityHashMap<>();
  private final ArrayDeque<Group> groups = new ArrayDeque<>();
  private final Obj composer = new Obj(PREFIX + "runtime/Composer;");
  private final java.util.concurrent.atomic.AtomicLong version = new java.util.concurrent.atomic.AtomicLong(1);
  private Session session;
  View parent;
  Object scheme;
  final ComposeLayout layout;
  final ComposeEffects effects;

  Compose(Vm vm) {
    this.vm = vm;
    layout = new ComposeLayout(this);
    effects = new ComposeEffects(vm);
  }

  static boolean custom(String type) { return type.startsWith(PREFIX); }

  static boolean handles(String owner, String name, String descriptor, Object receiver) {
    return custom(owner) || ComposeEffects.handles(owner, name, descriptor, receiver)
        || owner.equals(ACTIVITY + "ComponentActivityKt;")
        || owner.startsWith(ACTIVITY) && name.equals("ReportDrawnWhen")
        || owner.equals(ACTIVITY + "BackHandlerKt;") || owner.equals(ACTIVITY + "ActivityResultRegistryKt;")
        || owner.equals(ACTIVITY + "ManagedActivityResultLauncher;")
        || owner.equals(WINDOW) && receiver instanceof Obj o && o.data instanceof Compose;
  }

  static boolean handlesField(FieldRef f) { return custom(f.owner()); }

  static boolean isInstance(Object value, String target) {
    return value instanceof Obj o && o.data instanceof Block && target.startsWith(FUNCTION);
  }

  static Obj obj(String type, Object value) {
    Obj result = new Obj(type);
    result.data = value;
    return result;
  }

  static Object data(Object value) { return value instanceof Obj o ? o.data : value; }
  static int color(Object value) { return data(value) instanceof Long l ? (int) (l >>> 32) : 0; }

  Object field(FieldRef f, Object receiver) {
    return switch (f.name()) {
      case "$stable" -> 0;
      case "INSTANCE", "Companion", "Min", "Max" ->
          constants.computeIfAbsent(f.toString(), k -> obj(f.type(), f.name()));
      default -> throw new UnsupportedOperationException(f.toString());
    };
  }

  void invalidate() {
    version.incrementAndGet();
    vm.wakeMain();
  }

  void afterLayout(Obj activity) {
    Session s = sessions.get(activity);
    if (s != null && s.reportPending && !s.reported) {
      s.reported = true;
      vm.call(activity, "reportFullyDrawn", "()V");
    }
  }

  void dispose(Obj activity) {
    Session s = sessions.remove(activity);
    if (s != null && s.root != null) s.root.dispose();
  }

  void onDispose(Runnable callback) {
    Group group = groups.element();
    if (group.read() == EMPTY) group.update(new Group.Disposal(callback));
  }
  boolean pending() {
    for (Session s : sessions.values()) if (s.version != version.get()) return true;
    return false;
  }

  boolean recompose() {
    for (Session s : sessions.values()) {
      if (s.version == version.get()) continue;
      session = s;
      s.version = version.get();
      s.saveable.clear();
      s.back = null;
      s.modal = null;
      if (s.root == null) s.root = new Group(0);
      groups.push(s.root);
      try {
        View root = parent = view("Box");
        content(s.content);
        end();
        if (!groups.isEmpty() || root != parent) throw new IllegalStateException("Unbalanced composition");
        s.restored = Map.of();
        vm.framework.content(s.activity, root);
        return true;
      } finally {
        groups.clear();
        session = null;
        parent = null;
      }
    }
    return false;
  }

  boolean back(Obj activity) {
    Session s = sessions.get(activity);
    if (s == null || s.back == null) return false;
    call(s.back);
    return true;
  }

  private void begin(int key) { groups.push(groups.element().enter(key)); }
  private void end() { groups.pop().close(); }
  Object remember(Supplier<Object> initializer) {
    Group group = groups.element();
    Object value = group.read();
    if (value == EMPTY) group.update(value = initializer.get());
    return value;
  }

  // Activity recreation keeps saveable slots only. The compiler can skip whole groups, so each
  // position is relative to its containing group, not a flat counter spanning the whole screen.
  private record Address(List<Integer> path, int slot) {}
  private record Saved(Object[] inputs, Object value, Object[] saver) {}

  Map<Address, Object> snapshot(Obj activity) {
    Session s = sessions.get(activity);
    if (s == null) return Map.of();
    Map<Address, Object> values = new HashMap<>();
    s.saveable.forEach((key, slot) -> {
      Object value = slot.value;
      if (slot.saver != null) {
        value = call(slot.saver[0], new Obj(PREFIX + "runtime/saveable/SaverScope;"), value);
      } else if (data(value) instanceof State state) {
        value = obj(vm.type(value), new State(state.value));
      }
      if (value != null) values.put(key, value);
    });
    return values;
  }

  void restore(Obj activity, Map<Address, Object> values) {
    Session s = sessions.get(activity);
    if (s != null) s.restored = values;
  }

  Object saveable(Object[] inputs, Object[] saver, Supplier<Object> initializer) {
    Group group = groups.element();
    List<Integer> path = new ArrayList<>();
    for (Group ancestor : groups) {
      path.add(ancestor.key);
      if (ancestor != group) path.add(ancestor.child);
    }
    Address key = new Address(path, group.cursor);
    Object previous = group.read();
    Object value;
    if (previous instanceof Saved old && Arrays.deepEquals(inputs, old.inputs)) value = old.value;
    else {
      value = session.restored.get(key);
      if (value != null && saver != null) value = call(saver[1], value);
      if (value == null) value = initializer.get();
    }
    Saved slot = new Saved(inputs, value, saver);
    session.saveable.put(key, slot);
    group.update(slot);
    return value;
  }

  private static boolean equalValue(Object a, Object b) {
    if (a instanceof Obj x && b instanceof Obj y && x.type.startsWith("Ljava/lang/") && x.type.equals(y.type)
        && (x.data instanceof Boolean || x.data instanceof Number || x.data instanceof Character)) {
      return x.data.equals(y.data);
    }
    return Objects.equals(a, b);
  }

  private boolean changed(Object value, boolean identity) {
    Group group = groups.element();
    Object old = group.read();
    group.update(value);
    return identity ? value != old : !equalValue(value, old);
  }

  private record Block(int key, Object function) {}

  Object call(Object fn, Object... args) {
    if (data(fn) instanceof Block block) {
      begin(block.key);
      try { return call(block.function, args); }
      finally { end(); }
    }
    return vm.call(fn, "invoke", "(" + OBJECT.repeat(args.length) + ")" + OBJECT, args);
  }

  void content(Object fn, Object... prefix) {
    if (fn == null) return;
    Object[] args = Arrays.copyOf(prefix, prefix.length + 2);
    args[prefix.length] = composer;
    args[prefix.length + 1] = Interpreter.boxed(1);
    call(fn, args);
  }

  void in(View view, Runnable children) {
    View old = parent;
    parent = view;
    try { children.run(); }
    finally { parent = old; }
  }

  void item(int index, View container, Runnable content) {
    begin(index);
    try { in(container, content); }
    finally { end(); }
  }

  // AndroidView's factory belongs to the remembered slot. Replacement layout containers must
  // reparent its existing peer, preserving guest listeners and widget-local state across updates.
  void androidView(Object factory, Object modifier, Object update) {
    View container = add("Box", modifier);
    View child = (View) remember(() -> {
      Object result = call(factory, session.activity);
      if (!(data(result) instanceof View v) || v.parent != null)
        throw new Vm.Thrown(new IllegalArgumentException("AndroidView requires a detached View"));
      return v;
    });
    if (child.parent != null) {
      child.parent.children.remove(child);
      child.parent = null;
    }
    container.add(child, new View.Params(child.sizeW, child.sizeH, child.weight));
    if (update != null) call(update, child.peer);
  }

  private View view(String role) {
    String type = "Landroid/widget/" + role + ";";
    View v = new View(new Obj(type), type, session.activity);
    v.compose = true;
    v.tagsAsIds = parent != null && parent.tagsAsIds;
    v.textColor = parent == null ? 0xff202124 : parent.textColor;
    return v;
  }

  View add(String role, Object modifier) {
    View child = view(role);
    parent.add(child, new View.Params(-2, -2, 0));
    layout.apply(child, modifier);
    return child;
  }

  View root(Obj activity, View decor) {
    Session s = sessions.get(activity);
    return s == null || s.modal == null ? decor : s.modal;
  }

  View overlay(String role, Object modifier, Object onDismiss) {
    View root = parent;
    while (root.parent != null) root = root.parent;
    View old = parent;
    parent = root;
    try {
      View overlay = add("Box", null);
      overlay.sizeW = overlay.sizeH = -1;
      session.back = onDismiss;
      session.modal = overlay;
      click(overlay, onDismiss);
      parent = overlay;
      return add(role, modifier);
    } finally { parent = old; }
  }

  Obj scope(String name) { return new Obj(PREFIX + "foundation/layout/" + name + "Scope;"); }
  Obj padding(int l, int t, int r, int b) {
    return obj(PREFIX + "foundation/layout/PaddingValues;", new int[]{l, t, r, b});
  }

  void click(View view, Object fn) {
    if (fn != null) view.click = (Runnable) () -> call(fn);
  }

  void toggle(View view, Object fn, boolean value) {
    if (fn != null) view.click = (Runnable) () -> call(fn, Interpreter.boxed(value));
  }

  void input(View view, Object fn) {
    view.focusKey = remember(Object::new);
    view.onInput = value -> call(fn, value);
  }

  private record Launcher(Session owner, Object contract, Object callback) {}

  private void launch(Launcher l, Object input) {
    Obj activity = l.owner.activity;
    if (vm.type(l.contract).endsWith("$RequestPermission;")) {
      // This offline device grants manifest normal permissions only.
      int result = (int) vm.call(activity, "checkSelfPermission", "(Ljava/lang/String;)I", input);
      call(l.callback, Interpreter.boxed(result == 0));
    } else {
      Object intent = vm.call(l.contract, "createIntent",
          "(Landroid/content/Context;Ljava/lang/Object;)Landroid/content/Intent;", activity, input);
      int code = l.owner.request++;
      l.owner.results.put(code, l);
      vm.framework.invoke("Landroid/app/Activity;", "startActivityForResult",
          "(Landroid/content/Intent;I)V", activity, new Object[]{intent, code});
    }
  }

  boolean result(Obj activity, int request, int code, Obj intent) {
    Session s = sessions.get(activity);
    Launcher l = s == null ? null : s.results.remove(request);
    if (l == null) return false;
    call(l.callback, vm.call(l.contract, "parseResult", "(ILandroid/content/Intent;)Ljava/lang/Object;", code, intent));
    return true;
  }

  private Object local(String name) {
    return switch (name) {
      case "getLocalContext" -> session.activity;
      case "getLocalConfiguration" -> vm.allocate("Landroid/content/res/Configuration;");
      case "getLocalDensity" -> new Obj(PREFIX + "ui/unit/Density;");
      case "getLocalWindowInfo" -> new Obj(PREFIX + "ui/platform/WindowInfo;");
      default -> throw new UnsupportedOperationException(name);
    };
  }

  Object invoke(String owner, String rawName, String descriptor, String[] params, Object receiver, Object[] words) {
    Object[] a = new Object[params.length];
    int p = receiver == null ? 0 : 1;
    for (int i = 0; i < a.length; i++) {
      a[i] = Vm.reference(params[i]) ? Vm.ref(words[p]) : words[p];
      p += Vm.wide(params[i]) ? 2 : 1;
    }
    if (ComposeEffects.handles(owner, rawName, descriptor, receiver))
      return effects.invoke(owner, rawName, descriptor, receiver, a);
    String ret = descriptor.substring(descriptor.indexOf(')') + 1);
    int cut = rawName.indexOf('-');
    String name = (cut < 0 ? rawName : rawName.substring(0, cut)).replace("$default", "");
    Object value = data(receiver);
    if (value instanceof StateList list) {
      if (name.equals("getSize")) return list.size();
      if (name.equals("toList")) return new ArrayList<>(list.values);
      return Core.invoke(vm, list.peer.type, name, descriptor, params, list.peer, a);
    }
    if (receiver != null && value instanceof State state) {
      switch (name) {
        case "getValue", "getIntValue", "getFloatValue", "getLongValue", "getDoubleValue": return state.value;
        case "setValue", "setIntValue", "setFloatValue", "setLongValue", "setDoubleValue":
          if (!equalValue(state.value, a[0])) {
            state.value = a[0];
            invalidate();
          }
          return null;
      }
    }
    if (owner.equals(PREFIX + "ui/text/AnnotatedString;") && name.equals("<init>") && a[0] instanceof String) {
      ((Obj) receiver).data = a[0];
      return null;
    }
    if (rawName.equals("constructor-impl")) return a[0];
    if (rawName.equals("box-impl")) return obj(ret, a[0]);
    if (rawName.equals("unbox-impl")) return value;

    switch (name) {
      case "rememberLauncherForActivityResult" -> { return obj(ret, new Launcher(session, a[0], a[1])); }
      case "launch" -> launch((Launcher) value, a[0]);
      case "ReportDrawnWhen" -> {
        if (!session.reported) session.reportPending = Boolean.TRUE.equals(Interpreter.identity(call(a[0])));
      }
      case "setContent" -> {
        Obj activity = (Obj) a[0];
        dispose(activity);
        sessions.put(activity, new Session(activity, a[2]));
      }
      case "BackHandler" -> { if ((int) a[0] != 0 || ((int) a[a.length-1] & 1) != 0) session.back = a[1]; }
      case "composableLambdaInstance", "rememberComposableLambda" -> { return obj(ret, new Block((int) a[0], a[2])); }
      case "composableLambda" -> { return obj(ret, new Block((int) a[1], a[3])); }
      case "invoke" -> { if (value instanceof Block) return call(receiver, a); else throw unsupported(owner, rawName, descriptor); }
      case "startRestartGroup", "startReplaceGroup", "startReplaceableGroup", "startMovableGroup" -> {
        begin((int) a[0]);
        return composer;
      }
      case "endRestartGroup", "endReplaceGroup", "endReplaceableGroup", "endMovableGroup", "endDefaults" -> end();
      case "startDefaults" -> begin(-1);
      case "getEmpty" -> { return EMPTY; }
      case "rememberedValue" -> { return groups.element().read(); }
      case "updateRememberedValue" -> groups.element().update(new Group.Remembered(a[0]));
      case "changed", "changedInstance" -> { return changed(a[0], name.equals("changedInstance")) ? 1 : 0; }
      case "isSystemInDarkTheme" -> { return vm.framework.context.nightMode == 2 ? 1 : 0; }
      case "getSkipping", "isTraceInProgress" -> { return 0; }
      case "getDefaultsInvalid", "getInserting", "shouldExecute" -> { return 1; }
      case "sourceInformation", "sourceInformationMarkerStart", "sourceInformationMarkerEnd" -> { return null; }
      case "getCurrentCompositeKeyHashCode" -> { return (long) groups.element().key; }
      case "getCurrentCompositionLocalMap" -> { return obj(ret, session.activity); }
      case "getApplier" -> { return new Obj(PREFIX + "ui/node/UiApplier;"); }
      case "getLocalContext", "getLocalConfiguration", "getLocalDensity", "getLocalWindowInfo" -> { return obj(ret, name); }
      case "consume" -> { return local((String) data(a[0])); }
      case "rememberUpdatedState" -> {
        Obj state = (Obj) remember(() -> obj(ret, new State(a[0])));
        ((State) state.data).value = a[0];
        return state;
      }
      case "mutableStateListOf" -> {
        StateList list = new StateList();
        if (a.length > 0) {
          for (Object item : (Object[]) a[0]) list.values.add(Core.host(item, OBJECT));
        }
        return obj(ret, list);
      }
      case "mutableStateOf", "mutableIntStateOf", "mutableLongStateOf", "mutableFloatStateOf", "mutableDoubleStateOf" -> {
        return obj(ret, new State(a[0]));
      }
      case "animateDpAsState" -> { return obj(ret, new State(obj(PREFIX + "ui/unit/Dp;", a[0]))); }
      case "animateFloatAsState" -> { return obj(ret, new State(obj("Ljava/lang/Float;", Float.intBitsToFloat((int) a[0])))); }
      case "listSaver" -> { return obj(ret, a); }
      case "rememberSaveable" -> {
        int i = Arrays.asList(params).indexOf(FUNCTION + "0;");
        if (i < 0) throw unsupported(owner, rawName, descriptor);
        int saver = Arrays.asList(params).indexOf(PREFIX + "runtime/saveable/Saver;");
        Object[] functions = saver < 0 ? null : (Object[]) data(a[saver]);
        return saveable((Object[]) a[0], functions, () -> call(a[i]));
      }
      case "currentWindowAdaptiveInfo" -> { return obj(ret, this); }
      case "getWindowSizeClass" -> { return obj(WINDOW, this); }
      case "isWidthAtLeastBreakpoint" -> { return vm.framework.width / 2 >= (int) a[0] ? 1 : 0; }
      case "getContainerSize" -> { return ((long) vm.framework.width << 32) | vm.framework.height; }
      case "toDp" -> { return Float.floatToIntBits((int) a[0] / 2f); }
      case "compareTo" -> { return Float.compare(Float.intBitsToFloat((int) a[0]), Float.intBitsToFloat((int) a[1])); }
      case "equals" -> { return Objects.equals(receiver, a[0]) ? 1 : 0; }
      case "hashCode" -> { return Objects.hashCode(receiver); }
      default -> {
        if (owner.startsWith(PREFIX + "material3/") && ret.equals("V") && !name.equals("<init>")
            && !name.equals("MaterialTheme") && !name.equals("MaterialExpressiveTheme")) {
          ComposeMaterial.emit(this, name, a, params);
        } else if (ComposeStyle.handles(owner)) {
          return ComposeStyle.invoke(this, owner, name, ret, receiver, a);
        } else {
          return layout.invoke(owner, name, params, ret, receiver, a);
        }
      }
    }
    return null;
  }

  private static UnsupportedOperationException unsupported(String owner, String name, String desc) {
    return new UnsupportedOperationException(owner + "." + name + desc);
  }
}
