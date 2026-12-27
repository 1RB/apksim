package dev.apksim.art;

/** Field updaters in the guest class space. Read-modify-write holds the same lock as ordinary field accesses. */
record FieldUpdater(String owner, String name, String type) {
  private static final String PREFIX = "Ljava/util/concurrent/atomic/Atomic";

  static boolean handles(String owner) {
    return owner.equals(PREFIX + "ReferenceFieldUpdater;") || owner.equals(PREFIX + "IntegerFieldUpdater;")
        || owner.equals(PREFIX + "LongFieldUpdater;");
  }

  static Object invoke(Vm vm, String owner, String method, Object receiver, Object[] args) {
    if (method.equals("newUpdater")) {
      String type = args.length == 3 ? ((Vm.Type) args[1]).descriptor() : owner.contains("Long") ? "J" : "I";
      Vm.Obj updater = new Vm.Obj(owner);
      updater.data = new FieldUpdater(((Vm.Type) args[0]).descriptor(), (String) args[args.length - 1], type);
      return updater;
    }
    FieldUpdater updater = (FieldUpdater) ((Vm.Obj) receiver).data;
    return updater.apply(vm, method, args);
  }

  Object apply(Vm vm, String method, Object[] args) {
    if (!vm.isInstance(args[0], owner)) throw new ClassCastException(owner);
    Vm.Slot slot = vm.slot(owner, name, type, (Vm.Obj) args[0]);
    synchronized (slot.storage()) {
      return update(vm, slot, method, args);
    }
  }

  private Object update(Vm vm, Vm.Slot slot, String method, Object[] args) {
    Object prev = slot.storage().getOrDefault(slot.key(), Vm.zero(type));
    Object value;
    switch (method) {
      case "get" -> { return prev; }
      case "compareAndSet", "weakCompareAndSet" -> {
        if (Vm.reference(type) ? Interpreter.identity(prev) != Interpreter.identity(args[1]) : !prev.equals(args[1])) return 0;
        value = args[2];
      }
      case "set", "lazySet", "getAndSet" -> value = args[1];
      case "getAndIncrement", "getAndDecrement", "incrementAndGet", "decrementAndGet", "addAndGet", "getAndAdd" -> {
        long delta = args.length == 2 ? ((Number) args[1]).longValue() : method.toLowerCase(java.util.Locale.ROOT).contains("decrement") ? -1 : 1;
        if (type.equals("I")) value = (int) prev + (int) delta;
        else value = (long) prev + delta;
      }
      default -> throw new UnsupportedOperationException("field updater " + method);
    }
    if (Vm.reference(type) && value != null && !vm.isInstance(value, type)) throw new ClassCastException(type);
    slot.storage().put(slot.key(), value);
    return switch (method) {
      case "compareAndSet", "weakCompareAndSet" -> 1;
      case "set", "lazySet" -> null;
      default -> method.startsWith("get") ? prev : value;
    };
  }
}
