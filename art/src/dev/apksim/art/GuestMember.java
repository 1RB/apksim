package dev.apksim.art;

import dev.apksim.art.Vm.Obj;
import dev.apksim.art.Vm.Type;
import dev.apksim.dex.DexFile;
import dev.apksim.dex.DexFile.FieldRef;
import dev.apksim.dex.DexFile.MethodRef;
import java.lang.reflect.Modifier;
import java.util.*;

/** Reflection is limited to the guest member table. Calls stay in Vm dispatch. */
final class GuestMember implements Dynamic.Target {
  private record Signature(String owner, String name, String[] params, String ret) {
    String descriptor() { return DexFile.descriptor(params, ret); }
    @Override public String toString() { return owner + "." + name + descriptor(); }
  }

  private final Signature method;
  private final FieldRef field;
  private final int flags;
  private volatile boolean accessible;

  GuestMember(MethodRef method, FieldRef field, int flags) {
    this.method = method == null ? null : new Signature(method.owner(), method.name(), method.params(), method.ret());
    this.field = field;
    this.flags = flags;
  }

  private GuestMember(int flags, String owner, String name, String ret, String... params) {
    this.flags = flags;
    method = new Signature(owner, name, params, ret);
    field = null;
  }

  private static final String CLASS = "Ljava/lang/Class;", LOADER = "Ljava/lang/ClassLoader;", STRING = "Ljava/lang/String;";
  // Reflectable boot signatures are explicit. Never turn the DEX query into a host method lookup.
  private static final List<GuestMember> BOOT = List.of(
      new GuestMember(Modifier.PUBLIC | Modifier.STATIC, Loopers.HANDLER, "createAsync", Loopers.HANDLER, Loopers.LOOPER),
      new GuestMember(Modifier.PUBLIC | Modifier.STATIC, CLASS, "forName", CLASS, STRING),
      new GuestMember(Modifier.PUBLIC | Modifier.STATIC, CLASS, "forName", CLASS, STRING, "Z", LOADER),
      new GuestMember(Modifier.PUBLIC, LOADER, "loadClass", CLASS, STRING),
      new GuestMember(Modifier.PROTECTED, LOADER, "loadClass", CLASS, STRING, "Z"));

  private static final String METHOD = "Ljava/lang/reflect/Method;";
  private static final String CONSTRUCTOR = "Ljava/lang/reflect/Constructor;";
  private static final String FIELD = "Ljava/lang/reflect/Field;";

  FieldUpdater referenceUpdater() {
    if (field == null || Modifier.isStatic(flags) || !Vm.reference(field.type()))
      throw new Vm.Thrown(new IllegalArgumentException("expected a guest instance reference field"));
    return new FieldUpdater(field.owner(), field.name(), field.type());
  }

  private String owner() { return field == null ? method.owner() : field.owner(); }
  private String name() { return field == null ? method.name() : field.name(); }
  private String descriptor() {
    return field != null ? FIELD : method.name().equals("<init>") ? CONSTRUCTOR : METHOD;
  }

  Obj peer() {
    Obj peer = new Obj(descriptor());
    peer.data = this;
    return peer;
  }

  static Object lookup(Vm vm, String owner, String key, Object[] args) {
    boolean single = args.length != 0;
    boolean declared = key.startsWith("getDeclared");
    String target = key.contains("Constructor") ? CONSTRUCTOR : key.contains("Field") ? FIELD : METHOD;
    List<Object> found = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    for (String d = owner; d != null; d = vm.superType(d)) {
      DexFile file = vm.declaringDex(d);
      if (file == null) {
        if (target.equals(FIELD) && declared && d.equals(GuestAtomics.TYPE)
            && (!single || "theUnsafe".equals(args[0]))) {
          Obj field = vm.atomics.singletonField();
          if (single) return field;
          found.add(field);
        }
        if (target.equals(METHOD)) for (GuestMember boot : BOOT) {
          Signature s = boot.method;
          if (!s.owner.equals(d) || !declared && !Modifier.isPublic(boot.flags)) continue;
          if (single && (!s.name.equals(args[0]) || !boot.matchesParams((Object[]) args[1]))) continue;
          Obj method = new GuestMember(boot.flags, s.owner, s.name, s.ret, s.params).peer();
          if (single) return method;
          found.add(method);
        }
        break;
      }
      int def = file.classDefIndex(d.substring(1, d.length() - 1));
      int data = file.i32(file.classDefOffset(def) + 24);
      if (data != 0) {
        DexFile.Cursor cur = file.new Cursor(data);
        int[] counts = {cur.uleb(), cur.uleb(), cur.uleb(), cur.uleb()};
        for (int list = 0; list < 4; list++) {
          int index = 0;
          for (int i = 0; i < counts[list]; i++) {
            index += cur.uleb();
            int flags = cur.uleb();
            if (list >= 2) cur.uleb();
            if (!declared && !Modifier.isPublic(flags) || (list < 2) != target.equals(FIELD)) continue;
            GuestMember m = list < 2 ? new GuestMember(null, file.field(index), flags)
                : new GuestMember(file.method(index), null, flags);
            if (!m.descriptor().equals(target) || m.name().equals("<clinit>")) continue;
            if (single) {
              if (!target.equals(CONSTRUCTOR) && !m.name().equals(args[0])) continue;
              if (!target.equals(FIELD)) {
                Object[] params = (Object[]) args[args.length - 1];
                if (!m.matchesParams(params == null ? new Object[0] : params)) continue;
              }
              return m.peer();
            }
            if (seen.add(m.name() + (m.method == null ? m.field.type() : m.method.descriptor()))) found.add(m.peer());
          }
        }
      }
      if (declared || target.equals(CONSTRUCTOR)) break;
    }
    if (single) {
      if (target.equals(FIELD)) throw new Vm.Thrown(new NoSuchFieldException(owner + "." + args[0]));
      throw new Vm.Thrown(new NoSuchMethodException(owner + "." + (target.equals(CONSTRUCTOR) ? "<init>" : args[0])));
    }
    Object[] array = found.toArray();
    vm.registerArray(array, "[" + target);
    return array;
  }

  private boolean matchesParams(Object[] types) {
    if (types == null) return method.params().length == 0;
    if (types.length != method.params().length) return false;
    for (int i = 0; i < types.length; i++)
      if (!(types[i] instanceof Type t) || !t.descriptor().equals(method.params()[i])) return false;
    return true;
  }

  public boolean matches(String key) {
    return !key.startsWith("getClass(") && !Monitors.handles(key);
  }

  private static Object box(Object value, String type) {
    return Vm.reference(type) || value == null ? value : Interpreter.boxed(Core.host(value, type));
  }

  private static Object unpack(Vm vm, Object value, String type) {
    if (Vm.reference(type)) {
      Object arg = Interpreter.boxed(value);
      if (arg == null || vm.isInstance(arg, type)) return arg;
    } else {
      Object raw = value instanceof Integer || value instanceof Long ? value : Interpreter.identity(value);
      if (raw instanceof Boolean && type.equals("Z") || raw instanceof Character && type.equals("C"))
        return Core.guest(vm, raw, type);
      if (raw instanceof Character c && "IJFD".contains(type)) raw = (int) c;
      if (raw instanceof Number n) {
        int source = "BSIJFD".indexOf(raw instanceof Byte ? 'B' : raw instanceof Short ? 'S' : raw instanceof Integer ? 'I'
            : raw instanceof Long ? 'J' : raw instanceof Float ? 'F' : 'D');
        if (source <= "BSIJFD".indexOf(type)) {
          if (type.equals("J")) return n.longValue();
          if (type.equals("D")) return Double.doubleToRawLongBits(n.doubleValue());
          if (type.equals("F")) return Float.floatToRawIntBits(n.floatValue());
          return n.intValue();
        }
      }
    }
    throw new Vm.Thrown(new IllegalArgumentException("expected " + type));
  }

  private static String packageOf(String type) {
    return type.substring(0, type.lastIndexOf('/') + 1);
  }

  // ART checks the member's visibility, including when the declaring class is
  // package-private. Recheck each caller even when the same Method is reused.
  private void checkAccess(Vm vm, String caller, Object receiver, boolean write) {
    if (accessible) return;
    if (!write || !Modifier.isFinal(flags)) {
      if (Modifier.isPublic(flags) || owner().equals(caller)) return;
      if (caller != null && !Modifier.isPrivate(flags)) {
        if (packageOf(caller).equals(packageOf(owner()))) return;
        if (Modifier.isProtected(flags) && vm.assignable(caller, owner())
            && (Modifier.isStatic(flags) || vm.isInstance(receiver, caller))) return;
      }
    }
    throw new Vm.Thrown(new IllegalAccessException(owner() + "." + name()));
  }

  public Object call(Vm vm, String key, Object[] words) { return call(vm, key, words, null); }

  Object call(Vm vm, String key, Object[] w, String caller) {
    switch (key) {
      case "setAccessible(Z)V": accessible = (int) w[1] != 0; return null;
      case "isAccessible()Z": return accessible ? 1 : 0;
      case "getName()Ljava/lang/String;": return descriptor().equals(CONSTRUCTOR) ?
          vm.call(vm.classObject(owner()), "getName", "()Ljava/lang/String;") : name();
      case "getDeclaringClass()Ljava/lang/Class;": return vm.classObject(owner());
      case "getModifiers()I": return flags & 0xffff;
      case "isAnnotationPresent(Ljava/lang/Class;)Z":
      case "getDeclaredAnnotation(Ljava/lang/Class;)Ljava/lang/annotation/Annotation;":
      case "getAnnotation(Ljava/lang/Class;)Ljava/lang/annotation/Annotation;":
        if (Vm.ref(w[1]) == null) throw new Vm.Thrown(new NullPointerException("annotationClass"));
        Obj annotation = vm.reflection.memberAnnotation(owner(), field != null, name(),
            field == null ? method.descriptor() : field.type(), (Type) w[1]);
        if (key.startsWith("isAnnotationPresent")) return annotation == null ? 0 : 1;
        return annotation;
      case "getType()Ljava/lang/Class;": return vm.classObject(field.type());
      case "getReturnType()Ljava/lang/Class;": return vm.classObject(method.ret());
      case "getParameterCount()I": return method.params().length;
      case "getParameterTypes()[Ljava/lang/Class;":
        Object[] params = Arrays.stream(method.params()).map(vm::classObject).toArray();
        vm.registerArray(params, "[Ljava/lang/Class;");
        return params;
      case "isVarArgs()Z": return (flags & 0x80) != 0 ? 1 : 0;
      case "isSynthetic()Z": return (flags & 0x1000) != 0 ? 1 : 0;
      case "isEnumConstant()Z": return (flags & 0x4000) != 0 ? 1 : 0;
      case "equals(Ljava/lang/Object;)Z":
        if (!(w[1] instanceof Obj obj && obj.data instanceof GuestMember m)) return 0;
        return owner().equals(m.owner()) && name().equals(m.name()) && descriptor().equals(m.descriptor())
            && (field == null ? method.descriptor().equals(m.method.descriptor()) : field.type().equals(m.field.type())) ? 1 : 0;
      case "hashCode()I": return owner().hashCode() ^ name().hashCode();
      case "toString()Ljava/lang/String;": return String.valueOf(field == null ? method : field);
      case "getInt(Ljava/lang/Object;)I":
        checkAccess(vm, caller, w[1], false);
        return vm.get(field, receiver(vm, w[1]));
      case "get(Ljava/lang/Object;)Ljava/lang/Object;":
        checkAccess(vm, caller, w[1], false);
        return box(vm.get(field, receiver(vm, w[1])), field.type());
      case "set(Ljava/lang/Object;Ljava/lang/Object;)V":
        checkAccess(vm, caller, w[1], true);
        vm.put(field, receiver(vm, w[1]), unpack(vm, Vm.ref(w[2]), field.type()));
        return null;
      case "invoke(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;":
      case "newInstance([Ljava/lang/Object;)Ljava/lang/Object;":
        boolean constructor = descriptor().equals(CONSTRUCTOR);
        checkAccess(vm, caller, constructor ? null : w[1], false);
        Object[] inputs = (Object[]) Vm.ref(w[constructor ? 1 : 2]);
        Object[] args = new Object[inputs == null ? 0 : inputs.length];
        if (args.length != method.params().length) throw new Vm.Thrown(new IllegalArgumentException("argument count"));
        for (int i = 0; i < args.length; i++) args[i] = unpack(vm, inputs[i], method.params()[i]);
        Object target = constructor ? vm.allocate(owner()) : receiver(vm, w[1]);
        try {
          Object result = target == null ? vm.callStatic(owner(), name(), method.descriptor(), args)
              : vm.call(target, name(), method.descriptor(), args);
          return constructor ? target : box(result, method.ret());
        } catch (Vm.Thrown e) {
          throw new Vm.Thrown(new java.lang.reflect.InvocationTargetException(e.value instanceof Throwable t ? t : e));
        }
      default: throw new UnsupportedOperationException(descriptor() + "." + key);
    }
  }

  private Object receiver(Vm vm, Object arg) {
    if (Modifier.isStatic(flags)) return null;
    Object target = Objects.requireNonNull(Vm.ref(arg));
    if (!vm.isInstance(target, owner())) throw new Vm.Thrown(new IllegalArgumentException(owner()));
    return target;
  }
}
