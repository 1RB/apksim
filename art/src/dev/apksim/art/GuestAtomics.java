package dev.apksim.art;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/**
 * Android libraries compiled with D8 may lower a reference-field update to sun.misc.Unsafe.
 * Only model the field operations. An offset is an index into this VM's table of DEX fields.
 * No native memory, raw addresses or host fields participate.
 */
final class GuestAtomics {
  static final String TYPE = "Lsun/misc/Unsafe;";
  private final Vm.Obj singleton = new Vm.Obj(TYPE);
  private final List<FieldUpdater> fields = new ArrayList<>();

  Vm.Obj singletonField() {
    Vm.Obj field = new Vm.Obj("Ljava/lang/reflect/Field;");
    field.data = new Dynamic.Target() {
      boolean accessible;
      public boolean matches(String key) { return !key.startsWith("getClass(") && !Monitors.handles(key); }
      public Object call(Vm vm, String key, Object[] words) {
        return switch (key) {
          case "getName()Ljava/lang/String;" -> "theUnsafe";
          case "getModifiers()I" -> Modifier.PRIVATE | Modifier.STATIC | Modifier.FINAL;
          case "getType()Ljava/lang/Class;", "getDeclaringClass()Ljava/lang/Class;" -> vm.classObject(TYPE);
          case "setAccessible(Z)V" -> { accessible = (int) words[1] != 0; yield null; }
          case "isAccessible()Z" -> accessible ? 1 : 0;
          case "get(Ljava/lang/Object;)Ljava/lang/Object;" -> {
            if (!accessible) throw new Vm.Thrown(new IllegalAccessException("theUnsafe"));
            yield singleton;
          }
          default -> throw new UnsupportedOperationException(TYPE + " field " + key);
        };
      }
    };
    return field;
  }

  private synchronized long offset(Object field) {
    if (!(field instanceof Vm.Obj obj && obj.data instanceof GuestMember member))
      throw new Vm.Thrown(new IllegalArgumentException("expected a guest field"));
    FieldUpdater update = member.referenceUpdater();
    int index = fields.indexOf(update);
    if (index >= 0) return index + 1L;
    fields.add(update);
    return fields.size();
  }

  private synchronized FieldUpdater updater(long offset) {
    if (offset < 1 || offset > fields.size()) throw new Vm.Thrown(new IllegalArgumentException("unknown field offset"));
    return fields.get((int)offset - 1);
  }

  Object invoke(Vm vm, String key, Object receiver, Object[] args) {
    if (receiver != singleton) throw new Vm.Thrown(new SecurityException(TYPE));
    return switch (key) {
      case "objectFieldOffset(Ljava/lang/reflect/Field;)J" -> offset(args[0]);
      case "getObjectVolatile(Ljava/lang/Object;J)Ljava/lang/Object;" ->
          updater((long)args[1]).apply(vm, "get", new Object[]{args[0]});
      case "putObjectVolatile(Ljava/lang/Object;JLjava/lang/Object;)V" ->
          updater((long)args[1]).apply(vm, "set", new Object[]{args[0], args[2]});
      case "getAndSetObject(Ljava/lang/Object;JLjava/lang/Object;)Ljava/lang/Object;" ->
          updater((long)args[1]).apply(vm, "getAndSet", new Object[]{args[0], args[2]});
      case "compareAndSwapObject(Ljava/lang/Object;JLjava/lang/Object;Ljava/lang/Object;)Z" ->
          updater((long)args[1]).apply(vm, "compareAndSet", new Object[]{args[0], args[2], args[3]});
      default -> throw new UnsupportedOperationException(TYPE + "." + key);
    };
  }
}
