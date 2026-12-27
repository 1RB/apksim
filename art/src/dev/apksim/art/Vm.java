package dev.apksim.art;

import dev.apksim.dex.DexFile;
import dev.apksim.dex.DexFile.FieldRef;
import dev.apksim.dex.DexFile.MethodRef;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/** One APK's class space. Guests share the host collector, but never get a JVM class loader. */
final class Vm {
  private static final boolean TRACE = Boolean.getBoolean("apksim.art.trace");
  static class Obj {
    final String type;
    volatile Object data; // optional platform peer
    volatile Map<String, Object> fields;
    Obj(String type) { this.type = type; }
    @Override public String toString() {
      if (data instanceof Throwable || type.equals("Ljava/io/File;") && data != null) return data.toString();
      return data instanceof CharSequence s ? s.toString() : type + "@" + Integer.toHexString(System.identityHashCode(this));
    }
  }

  // Host collections call Java equals/hashCode directly, including for DEX data
  // classes used as keys. Keep the VM reference off lightweight framework peers.
  private final class AppObject extends Obj {
    AppObject(String type) { super(type); }
    @Override public boolean equals(Object other) {
      return this == other || (int) call(this, "equals", "(Ljava/lang/Object;)Z", Interpreter.boxed(other)) != 0;
    }
    @Override public int hashCode() { return (int) call(this, "hashCode", "()I"); }
  }

  record Type(String descriptor) {}

  /** An exception from the guest, distinct from a bug in the interpreter or an unsupported API. */
  static final class Thrown extends RuntimeException {
    final Object value;
    Thrown(Object value) {
      super(String.valueOf(value), value instanceof Throwable t ? t : null);
      this.value = value;
    }
  }

  private final List<DexFile> files;
  private final Map<String, Definition> classes = new ConcurrentHashMap<>();
  private final Map<String, Type> literals = new ConcurrentHashMap<>();
  private final Map<Object, String> arrayTypes = Collections.synchronizedMap(new WeakHashMap<>());
  final Framework framework;
  final GuestFiles storage;
  final Resources resources = new Resources(this);
  final Dynamic dynamic = new Dynamic();
  final GuestAtomics atomics = new GuestAtomics();
  final GuestNatives natives;
  final GuestReflection reflection = new GuestReflection(this);
  final GuestThreads threads = new GuestThreads(this);
  final Monitors monitors = new Monitors();
  final LongAdder instructions = new LongAdder();
  final Obj stdout = new Obj("Ljava/io/PrintStream;"), stderr = new Obj("Ljava/io/PrintStream;");
  final Obj runtime = new Obj("Ljava/lang/Runtime;");
  volatile Runnable wakeup = () -> {};

  void wakeMain() {
    if (!threads.isMain()) wakeup.run();
  }

  Vm(List<DexFile> files, String packageName) {
    this.files = files;
    natives = new GuestNatives(this);
    storage = new GuestFiles(this, packageName);
    framework = new Framework(this, packageName);
  }

  void trim() { files.forEach(DexFile::clearCaches); }
  int loaded() { return classes.size(); }
  static Object ref(Object value) { return value instanceof Integer i && i == 0 ? null : value; }
  static boolean reference(String t) { return t.startsWith("L") || t.startsWith("["); }
  static boolean wide(String t) { return t.equals("J") || t.equals("D"); }

  Object classObject(String descriptor) { return literals.computeIfAbsent(descriptor, Type::new); }
  void registerArray(Object array, String descriptor) {
    if (array instanceof Object[]) arrayTypes.put(array, descriptor);
  }
  String arrayType(Object array) {
    String type = arrayTypes.get(array);
    return type == null ? array.getClass().descriptorString() : type;
  }
  String type(Object value) {
    if (value instanceof Obj o) return o.type;
    if (value instanceof Type) return "Ljava/lang/Class;";
    if (value.getClass().isArray()) return arrayType(value);
    return value.getClass().descriptorString();
  }

  boolean isInstance(Object value, String target) {
    return ref(value) != null && (Compose.isInstance(value, target) || assignable(type(value), target) || Core.isInstance(value, target));
  }

  boolean assignable(String actual, String target) {
    if (actual.equals(target)) return true;
    if (!reference(actual)) return false;
    if (target.equals("Ljava/lang/Object;")) return true;
    if (actual.startsWith("[")) {
      return target.equals("Ljava/lang/Cloneable;") || target.equals("Ljava/io/Serializable;")
          || target.startsWith("[") && assignable(actual.substring(1), target.substring(1));
    }
    Definition def = definition(actual);
    if (def != null) {
      for (String iface : def.interfaces) if (assignable(iface, target)) return true;
      return def.parent != null && assignable(def.parent, target);
    }
    if (GuestThreads.assignable(actual, target)) return true;
    if (GuestFiles.handles(actual)) return GuestFiles.assignable(this, actual, target);
    if (actual.startsWith("Ljava/")) return Core.assignable(actual, target);
    String parent = Framework.parent(actual);
    return parent != null && assignable(parent, target);
  }

  Obj allocate(String descriptor) {
    if (Compose.custom(descriptor)) return new Obj(descriptor);
    Definition def = definition(descriptor);
    if (def != null) {
      initialize(def);
      return def.overridesEquality ? new AppObject(descriptor) : new Obj(descriptor);
    }
    if (!descriptor.startsWith("Landroid/") && !descriptor.startsWith("Ljava/")
        && !descriptor.equals(AndroidJson.OBJECT) && !descriptor.equals(AndroidJson.ARRAY))
      throw new UnsupportedOperationException("missing class " + descriptor);
    return new Obj(descriptor);
  }

  Obj construct(String descriptor) {
    Obj obj = allocate(descriptor);
    call(obj, "<init>", "()V");
    return obj;
  }

  private record Method(Definition owner, int access, int code) {}

  /** Decode members only for classes the app touches. Each list uses its own running DEX index. */
  private final class Definition {
    final String type, parent;
    final boolean isInterface;
    final String[] interfaces;
    final DexFile file;
    final Map<String, Method> methods = new HashMap<>();
    final Map<String, Object> statics = Collections.synchronizedMap(new HashMap<>());
    final Set<String> fields = new HashSet<>();
    boolean started, overridesEquality;
    volatile boolean ready;
    Throwable failure;

    Definition(DexFile file, int index) {
      this.file = file;
      type = file.className(index);
      isInterface = (file.classAccess(index) & 0x200) != 0;
      int offset = file.classDefOffset(index);
      int superType = file.i32(offset + 8);
      parent = superType == -1 ? null : file.type(superType);
      int list = file.i32(offset + 12);
      interfaces = list == 0 ? new String[0] : file.typeList(list);
      int data = file.i32(offset + 24);
      if (data == 0) return;
      DexFile.Cursor cur = file.new Cursor(data);
      int sf = cur.uleb(), inf = cur.uleb(), dm = cur.uleb(), vm = cur.uleb();
      int values = file.i32(offset + 28);
      DexFile.Cursor encoded = file.new Cursor(values);
      int count = values == 0 ? 0 : encoded.uleb();
      for (int n : new int[]{sf, inf}) {
        int field = 0;
        for (int i = 0; i < n; i++) {
          field += cur.uleb();
          int access = cur.uleb();
          FieldRef f = file.field(field);
          String key = f.name() + ":" + f.type();
          if ((access & 8) == 0) fields.add(key);
          else statics.put(key, i < count ? constant(encoded) : zero(f.type()));
        }
      }
      for (int n : new int[]{dm, vm}) {
        int method = 0;
        for (int i = 0; i < n; i++) {
          method += cur.uleb();
          MethodRef m = file.method(method);
          methods.put(m.name() + m.descriptor(), new Method(this, cur.uleb(), cur.uleb()));
        }
      }
    }

    private Object constant(DexFile.Cursor cur) {
      int tag = cur.u1(), kind = tag & 31, width = (tag >> 5) + 1;
      if (kind == 30) return null;
      if (kind == 31) return tag >> 5;
      long bits = 0;
      for (int i = 0; i < width; i++) bits |= (long) cur.u1() << (8 * i);
      int shift = 64 - 8 * width;
      return switch (kind) {
        case 0, 2, 4 -> (int) (bits << shift >> shift);
        case 3 -> (int) bits;
        case 6 -> bits << shift >> shift;
        case 16 -> (int) (bits << (32 - 8 * width));
        case 17 -> bits << shift;
        case 21, 22 -> dynamic.constant(file, (int) bits, kind == 21 ? 0xff : 0xfe);
        case 23 -> file.string((int) bits).intern();
        case 24 -> classObject(file.type((int) bits));
        default -> throw new UnsupportedOperationException("DEX static value tag " + tag);
      };
    }
  }

  private static boolean platform(String type) {
    return type.startsWith("Landroid/") && !type.startsWith("Landroid/support/")
        || type.equals(AndroidJson.OBJECT) || type.equals(AndroidJson.ARRAY);
  }

  private Definition definition(String type) {
    if (!type.startsWith("L") || type.startsWith("Ljava/") || platform(type)) return null;
    Definition known = classes.get(type);
    if (known != null) return known;
    String internal = type.substring(1, type.length() - 1);
    for (DexFile file : files) {
      int index = file.classDefIndex(internal);
      if (index < 0) continue;
      Definition d = new Definition(file, index);
      Definition raced = classes.putIfAbsent(type, d);
      return raced == null ? d : raced;
    }
    return null;
  }

  DexFile declaringDex(String type) {
    Definition d = definition(type);
    return d == null ? null : d.file;
  }

  Map<String, Integer> nativeMethods(String type) { return methods(type, false); }
  Map<String, Integer> bridgeMethods(String type) { return methods(type, true); }

  private Map<String, Integer> methods(String type, boolean includeCode) {
    Definition d = definition(type);
    if (d == null) return null;
    Map<String, Integer> out = new LinkedHashMap<>();
    d.methods.forEach((key, m) -> {
      if ((m.access & 0x100) != 0 || includeCode && m.code != 0) out.put(key, m.access);
    });
    return out;
  }

  String superType(String type) {
    if (type.startsWith("[")) return "Ljava/lang/Object;";
    if (platform(type)) return Framework.parent(type);
    Definition d = definition(type);
    if (d == null) return Core.superType(type);
    return d.isInterface ? null : d.parent;
  }

  Object findClass(String name, boolean init) {
    String type = name.startsWith("[") ? name.replace('.', '/') : "L" + name.replace('.', '/') + ";";
    Definition def = definition(type);
    if (def != null && init) initialize(def);
    // System.out and System.err use a guest-only PrintStream. Never open host file constructors.
    if (def == null && !type.equals(GuestAtomics.TYPE) && !type.equals("Ljava/io/PrintStream;") && !Core.known(type) && !GuestFiles.handles(type)
        && !GuestThreads.handles(type, null) && !type.startsWith("["))
      throw new Thrown(new ClassNotFoundException(name));
    return classObject(type);
  }

  private void initialize(Definition d) {
    // The class lock is independent of the guest monitor for Foo.class. Only the thread
    // already running this initializer can re-enter before it has published the static fields.
    if (d.ready) return;
    synchronized (d) {
      if (d.failure != null) throw new Thrown(new NoClassDefFoundError(d.type).initCause(d.failure));
      if (d.started) return;
      d.started = true;
      try {
        Definition parent = d.parent == null ? null : definition(d.parent);
        if (parent != null) initialize(parent);
        d.overridesEquality = parent != null && parent.overridesEquality ||
            d.methods.containsKey("equals(Ljava/lang/Object;)Z") || d.methods.containsKey("hashCode()I");
        Method init = d.methods.get("<clinit>()V");
        if (init != null) execute(init, new Object[0], "<clinit>()V");
        d.ready = true;
      } catch (Thrown t) {
        d.failure = t;
        if (isInstance(t.value, "Ljava/lang/Error;")) throw t;
        throw new Thrown(new ExceptionInInitializerError(t));
      } catch (RuntimeException | Error failure) {
        d.failure = failure;
        throw failure;
      }
    }
  }

  static Object zero(String type) {
    if (reference(type)) return null;
    if (wide(type)) return 0L;
    return 0;
  }

  record Slot(Map<String, Object> storage, String key) {}

  Slot slot(String owner, String name, String type, Object receiver) {
    String key = name + ":" + type;
    Definition d = definition(owner);
    while (d != null) {
      if (receiver == null && d.statics.containsKey(key)) {
        initialize(d);
        return new Slot(d.statics, key);
      }
      if (receiver instanceof Obj obj && d.fields.contains(key)) {
        if (obj.fields == null) synchronized (obj) {
          if (obj.fields == null) obj.fields = Collections.synchronizedMap(new HashMap<>());
        }
        return new Slot(obj.fields, d.type + key);
      }
      d = d.parent == null ? null : definition(d.parent);
    }
    // D8 may qualify the inherited protected field with the guest subclass (e.g. Kotlin ListBuilder).
    if (receiver instanceof Obj obj && key.equals("modCount:I") && assignable(owner, "Ljava/util/AbstractList;")) {
      synchronized (obj) {
        if (obj.fields == null) obj.fields = Collections.synchronizedMap(new HashMap<>());
      }
      return new Slot(obj.fields, "Ljava/util/AbstractList;" + key);
    }
    throw new UnsupportedOperationException("unknown field " + owner + "." + key);
  }

  Object get(FieldRef f, Object receiver) {
    if (f.owner().equals(AndroidJson.OBJECT) && f.name().equals("NULL")) return AndroidJson.NULL;
    if (receiver instanceof Obj object && object.data instanceof Core.ByteStream stream
        && f.owner().equals("Ljava/io/ByteArrayOutputStream;")) {
      if (f.name().equals("buf") && f.type().equals("[B")) return stream.buffer();
      if (f.name().equals("count") && f.type().equals("I")) return stream.size();
    }
    if (Compose.handlesField(f)) return framework.compose.field(f, receiver);
    if (platform(f.owner())) return AndroidContext.field(this, f, receiver);
    if (receiver == null && f.owner().startsWith("Ljava/")) return Core.field(this, f);
    Slot s = slot(f.owner(), f.name(), f.type(), receiver);
    return s.storage.getOrDefault(s.key, zero(f.type()));
  }

  void put(FieldRef f, Object receiver, Object value) {
    if (platform(f.owner())) { AndroidContext.put(f, receiver, value); return; }
    Slot s = slot(f.owner(), f.name(), f.type(), receiver);
    s.storage.put(s.key, reference(f.type()) ? ref(value) : value);
  }

  /** Whether a guest supplied its own implementation of an optional platform callback. */
  boolean hasMethod(Object receiver, String name, String descriptor) {
    String key = name + descriptor;
    for (Definition d = definition(type(receiver)); d != null; d = d.parent == null ? null : definition(d.parent)) {
      if (d.methods.containsKey(key) || defaultMethod(d, key) != null) return true;
    }
    return false;
  }

  Object call(Object receiver, String name, String descriptor, Object... args) {
    return callback(type(receiver), receiver, name, descriptor, args);
  }

  Object callStatic(String owner, String name, String descriptor, Object... args) {
    return callback(owner, null, name, descriptor, args);
  }

  Object callback(String owner, Object receiver, String name, String descriptor, Object[] args) {
    List<String> params = new ArrayList<>();
    int slots = receiver == null ? 0 : 1;
    for (int i = 1; descriptor.charAt(i) != ')';) {
      int start = i;
      while (descriptor.charAt(i) == '[') i++;
      i = descriptor.charAt(i) == 'L' ? descriptor.indexOf(';', i) + 1 : i + 1;
      String t = descriptor.substring(start, i);
      slots += wide(t) ? 2 : 1;
      params.add(t);
    }
    if (args.length != params.size()) throw new IllegalArgumentException(name + descriptor);
    Object[] words = new Object[slots];
    int p = 0;
    if (receiver != null) words[p++] = receiver;
    for (int i = 0; i < args.length; i++) {
      words[p++] = args[i];
      if (wide(params.get(i))) p++;
    }
    return dispatch(owner, name, descriptor, params.toArray(String[]::new), receiver, words);
  }

  Object invoke(int opcode, MethodRef m, Object[] words) {
    return invoke(opcode, m, words, null);
  }

  Object invoke(int opcode, MethodRef m, Object[] words, String caller) {
    Object receiver = opcode == 0x71 ? null : Objects.requireNonNull(ref(words[0]));
    if (receiver instanceof Obj obj && obj.data instanceof GuestMember member && m.owner().startsWith("Ljava/lang/reflect/"))
      return member.call(this, m.name() + m.descriptor(), words, caller);
    String owner = (opcode == 0x6e || opcode == 0x72) ? type(receiver) : m.owner();
    // A host interface can be the public contract of a nonpublic JDK implementation.
    if (owner.startsWith("Ljava/") && m.owner().startsWith("Ljava/")) owner = m.owner();
    return dispatch(owner, m.name(), m.descriptor(), m.params(), receiver, words);
  }

  private Method defaultMethod(Definition d, String key) {
    for (String iface : d.interfaces) {
      Definition it = definition(iface);
      if (it == null) continue;
      Method m = it.methods.get(key);
      if (m == null) m = defaultMethod(it, key);
      if (m != null && m.code != 0) return m;
    }
    return null;
  }

  private Object dispatch(String owner, String name, String descriptor, String[] params,
                          Object receiver, Object[] words) {
    String key = name + descriptor;
    if (receiver instanceof Obj o && o.data instanceof Dynamic.Target t && t.matches(key)) return t.call(this, key, words);
    if (key.equals("getClass()Ljava/lang/Class;")) return classObject(type(receiver));
    if (Compose.handles(owner, name, descriptor, receiver) && framework.compose.effects.accepts(owner, words))
      return framework.compose.invoke(owner, name, descriptor, params, receiver, words);
    if (receiver != null && Monitors.handles(key)) return monitors.invoke(receiver, key, words);
    Definition root = definition(owner);
    // A referenced optional library can be absent from every dex. Android code
    // commonly catches this LinkageError to fall back to the base platform.
    if (root == null && receiver == null && !platform(owner) && !owner.startsWith("Ljava/")
        && !owner.startsWith("Ljavax/") && !owner.startsWith("Ldalvik/"))
      throw new Thrown(new NoClassDefFoundError(owner));
    for (Definition d = root; d != null; d = definition(owner)) {
      Method m = d.methods.get(key);
      if (m != null) {
        if (((m.access & 8) != 0) != (receiver == null)) throw new Thrown(new IncompatibleClassChangeError(key));
        if (receiver == null) initialize(d);
        return execute(m, words, key);
      }
      if (d.parent == null) break;
      owner = d.parent;
    }
    if (receiver != null && !name.equals("<init>")) {
      for (Definition d = root; d != null; d = d.parent == null ? null : definition(d.parent)) {
        Method m = defaultMethod(d, key);
        if (m != null) return execute(m, words, key);
      }
    }
    Object[] args = new Object[params.length];
    int p = receiver == null ? 0 : 1;
    for (int i = 0; i < args.length; i++) {
      args[i] = reference(params[i]) ? ref(words[p]) : words[p];
      p += wide(params[i]) ? 2 : 1;
    }
    if (receiver instanceof Obj obj && (!obj.type.startsWith("Ljava/") || obj.data instanceof Dynamic.Target
        || GuestThreads.managed(obj.data))) {
      if (key.equals("equals(Ljava/lang/Object;)Z")) return obj == args[0] ? 1 : 0;
      if (key.equals("hashCode()I")) return System.identityHashCode(obj);
      if (key.equals("toString()Ljava/lang/String;") && GuestThreads.managed(obj.data)) {
        if (obj.data instanceof GuestThreads.State s) return "Thread[" + s.name + "," + s.priority + ",main]";
        return obj.toString();
      }
    }
    if (owner.equals(AndroidJson.OBJECT) || owner.equals(AndroidJson.ARRAY))
      return AndroidJson.invoke(owner, (Obj) receiver, key, args);
    if (owner.startsWith("Landroid/")) return framework.invoke(owner, name, descriptor, receiver, args);
    return Core.invoke(this, owner, name, descriptor, params, receiver, args);
  }

  private Object execute(Method m, Object[] words, String key) {
    // DEX uses ACC_SYNCHRONIZED for implicit locking. D8's ACC_DECLARED_SYNCHRONIZED
    // is metadata only. Such methods already contain explicit monitor-enter and monitor-exit.
    Object lock = (m.access & 0x20) == 0 ? null
        : (m.access & 8) != 0 ? classObject(m.owner.type) : Interpreter.identity(words[0]);
    if (lock != null) monitors.enter(lock);
    try {
      if ((m.access & 0x100) != 0) return natives.invoke(m.owner.type, key, m.access, words);
      if (m.code == 0) throw new UnsupportedOperationException("no DEX body for " + m.owner.type + "." + key);
      return Interpreter.run(this, m.owner.file, m.code, words, m.owner.type);
    } catch (Thrown e) {
      if (TRACE) System.err.println("[art] " + e.getMessage() + " in " + m.owner.type + "." + key);
      throw e;
    } catch (UnsupportedOperationException e) {
      e.addSuppressed(new IllegalStateException("in " + m.owner.type + "." + key));
      throw e;
    } finally {
      if (lock != null) monitors.exit(lock);
    }
  }
}
