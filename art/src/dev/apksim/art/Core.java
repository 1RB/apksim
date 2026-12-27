package dev.apksim.art;

import dev.apksim.dex.DexFile.FieldRef;
import java.lang.reflect.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

/** Small boot library. Only these public library types cross into the JDK, never arbitrary guest class names. */
final class Core {
  private static final Map<String, String> ENV = Map.of("ANDROID_ROOT", "/system", "ANDROID_DATA", "/data",
      "EXTERNAL_STORAGE", "/storage/emulated/0");
  private static final Map<String, Class<?>> TYPES = new HashMap<>();
  static {
    for (Class<?> c : new Class<?>[]{
        void.class, int.class, long.class, boolean.class, short.class, char.class, byte.class, float.class, double.class,
        Object.class, String.class, StringBuilder.class, StringBuffer.class, CharSequence.class, Appendable.class,
        Void.class, Integer.class, Long.class, Boolean.class, Short.class, Character.class, Byte.class, Float.class, Double.class,
        Number.class, Comparable.class, Math.class, StrictMath.class, Objects.class, Iterable.class, Iterator.class, Enumeration.class,
        AbstractList.class, AbstractCollection.class, AbstractSet.class, AbstractMap.class, RandomAccess.class,
        List.class, ArrayList.class, LinkedList.class, Collection.class, Set.class, HashSet.class, LinkedHashSet.class,
        Runnable.class, Callable.class, Thread.State.class, InterruptedException.class, IllegalThreadStateException.class,
        Thread.UncaughtExceptionHandler.class, StackTraceElement.class, UnsatisfiedLinkError.class,
        Future.class, ScheduledFuture.class, Delayed.class, BlockingQueue.class, ArrayBlockingQueue.class, LinkedBlockingQueue.class, PriorityBlockingQueue.class, SynchronousQueue.class,
        ConcurrentLinkedQueue.class, ConcurrentLinkedDeque.class, CountDownLatch.class, Semaphore.class,
        CyclicBarrier.class, BrokenBarrierException.class, ExecutionException.class, CancellationException.class,
        RejectedExecutionException.class, TimeoutException.class, java.util.concurrent.locks.Lock.class,
        java.util.concurrent.locks.ReentrantLock.class, java.util.concurrent.locks.Condition.class,
        java.util.concurrent.locks.ReentrantReadWriteLock.class, java.util.concurrent.locks.ReadWriteLock.class,
        java.util.concurrent.locks.ReentrantReadWriteLock.ReadLock.class, java.util.concurrent.locks.ReentrantReadWriteLock.WriteLock.class,
        java.util.concurrent.atomic.AtomicIntegerArray.class, java.util.concurrent.atomic.AtomicLongArray.class,
        java.util.concurrent.atomic.AtomicReferenceArray.class, java.util.concurrent.atomic.LongAdder.class,
        java.util.concurrent.ConcurrentHashMap.class, java.util.concurrent.ConcurrentMap.class,
        java.util.concurrent.atomic.AtomicReference.class, java.util.concurrent.atomic.AtomicInteger.class,
        java.util.concurrent.atomic.AtomicLong.class, java.util.concurrent.atomic.AtomicBoolean.class,
        java.util.regex.Pattern.class, java.util.regex.Matcher.class, java.util.regex.MatchResult.class, SecurityException.class,
        java.nio.Buffer.class, java.nio.ByteOrder.class, java.nio.ByteBuffer.class,
        java.nio.CharBuffer.class, java.nio.ShortBuffer.class, java.nio.IntBuffer.class,
        java.nio.LongBuffer.class, java.nio.FloatBuffer.class, java.nio.DoubleBuffer.class,
        java.nio.charset.Charset.class, java.nio.charset.StandardCharsets.class,
        InputStream.class, FilterInputStream.class, OutputStream.class, Closeable.class, Flushable.class, Reader.class, Writer.class,
        InputStreamReader.class, OutputStreamWriter.class, BufferedReader.class, BufferedWriter.class,
        BufferedInputStream.class, BufferedOutputStream.class, ByteArrayOutputStream.class, ByteArrayInputStream.class,
        IOException.class, FileNotFoundException.class, EOFException.class, UnsupportedEncodingException.class,
        AutoCloseable.class, DataInput.class, DataOutput.class, StringWriter.class, StringReader.class,
        DataInputStream.class, DataOutputStream.class,
        java.lang.ref.Reference.class, java.lang.ref.WeakReference.class, java.lang.ref.SoftReference.class,
        java.lang.ref.ReferenceQueue.class, java.util.concurrent.CopyOnWriteArrayList.class,
        java.util.concurrent.CopyOnWriteArraySet.class, java.util.concurrent.TimeUnit.class,
        WeakHashMap.class, IdentityHashMap.class, TreeMap.class, SortedMap.class, NavigableMap.class, Queue.class,
        Deque.class, ArrayDeque.class, PriorityQueue.class, StringJoiner.class, UUID.class, BitSet.class, ListIterator.class,
        TreeSet.class, Comparator.class, NavigableSet.class, SortedSet.class, Enum.class,
        Map.class, EnumMap.class, EnumSet.class, HashMap.class, LinkedHashMap.class, Map.Entry.class, Arrays.class, Collections.class,
        Random.class, ThreadLocalRandom.class, Date.class, Locale.class, TimeZone.class, Calendar.class, GregorianCalendar.class,
        java.text.Format.class, java.text.DateFormat.class, java.text.SimpleDateFormat.class,
        java.text.DateFormatSymbols.class, java.text.NumberFormat.class, java.text.DecimalFormat.class,
        java.text.DecimalFormatSymbols.class, java.text.ParseException.class, java.text.ParsePosition.class,
        java.time.ZoneId.class, java.time.ZoneOffset.class, java.time.ZonedDateTime.class,
        java.time.LocalDateTime.class, java.time.LocalDate.class, java.time.LocalTime.class, java.time.Instant.class,
        java.time.DayOfWeek.class, java.time.Month.class, java.time.YearMonth.class, java.time.Duration.class,
        java.time.temporal.WeekFields.class, java.time.temporal.ChronoField.class, java.time.temporal.ChronoUnit.class,
        java.time.temporal.TemporalField.class, java.time.temporal.Temporal.class, java.time.temporal.TemporalUnit.class,
        java.time.temporal.TemporalAccessor.class, java.time.format.FormatStyle.class, java.time.format.DateTimeFormatter.class,
        java.lang.reflect.Type.class, java.lang.reflect.ParameterizedType.class, java.lang.reflect.WildcardType.class,
        java.io.Serializable.class, Cloneable.class, Throwable.class, Exception.class,
        RuntimeException.class, IllegalArgumentException.class, IllegalStateException.class, NullPointerException.class,
        Modifier.class, InvocationTargetException.class, NoSuchMethodException.class, NoSuchFieldException.class,
        ReflectiveOperationException.class, ClassNotFoundException.class, IllegalAccessException.class,
        ClassCastException.class, ArithmeticException.class, NumberFormatException.class, UnsupportedOperationException.class,
        IndexOutOfBoundsException.class, ArrayIndexOutOfBoundsException.class, ArrayStoreException.class,
        IllegalMonitorStateException.class, NegativeArraySizeException.class, AssertionError.class,
        java.lang.invoke.WrongMethodTypeException.class, ExceptionInInitializerError.class, LinkageError.class, Error.class, NoClassDefFoundError.class}) {
      TYPES.put(c.descriptorString(), c);
    }
  }

  static String superType(String type) {
    Class<?> c = TYPES.get(type);
    return c == null || c.getSuperclass() == null ? null : c.getSuperclass().descriptorString();
  }

  static String[] interfaces(String type) {
    if (type.startsWith("[")) return new String[]{"Ljava/lang/Cloneable;", "Ljava/io/Serializable;"};
    Class<?> c = TYPES.get(type);
    return c == null ? new String[0] : Arrays.stream(c.getInterfaces()).map(Class::descriptorString).toArray(String[]::new);
  }

  static int modifiers(String type) {
    Class<?> c = TYPES.get(type);
    return c == null ? Modifier.PUBLIC : c.getModifiers();
  }

  static boolean known(String type) { return TYPES.containsKey(type); }

  static boolean isInstance(Object value, String target) {
    Class<?> t = TYPES.get(target);
    return t != null && t.isInstance(value);
  }

  static boolean assignable(String actual, String target) {
    if (actual.equals("Ljava/lang/Class;") && target.equals("Ljava/lang/reflect/Type;")) return true;
    Class<?> a = TYPES.get(actual), t = TYPES.get(target);
    return t != null && a != null && t.isAssignableFrom(a);
  }

  // A guest may supply its own subtype of an interface or open class, but final boot types
  // (notably String) can use real typed arrays for library methods such as String.join.
  static Class<?> arrayComponent(String descriptor) {
    int dimensions = 0;
    while (descriptor.charAt(dimensions) == '[') dimensions++;
    Class<?> c = TYPES.get(descriptor.substring(dimensions));
    if (c == null || c == void.class || c != Object.class && !Modifier.isFinal(c.getModifiers())) return null;
    for (int i = 0; i < dimensions; i++) c = c.arrayType();
    return c;
  }

  private static Class<?> javaType(String type) {
    if (type.startsWith("[")) return javaType(type.substring(1)).arrayType();
    Class<?> c = TYPES.get(type);
    if (c == null) throw new UnsupportedOperationException("boot type " + type);
    return c;
  }

  static Object field(Vm vm, FieldRef f) {
    if (f.owner().equals("Ljava/lang/System;") && f.type().equals("Ljava/io/PrintStream;")) {
      if (f.name().equals("out")) return vm.stdout;
      if (f.name().equals("err")) return vm.stderr;
    }
    if (f.owner().equals("Ljava/io/File;")) return GuestFiles.field(f);
    try {
      Field field = javaType(f.owner()).getField(f.name());
      if (Modifier.isStatic(field.getModifiers()) && field.getType().descriptorString().equals(f.type()))
        return guest(vm, field.get(null), f.type());
    } catch (ReflectiveOperationException ignored) {}
    throw new UnsupportedOperationException("boot field " + f);
  }

  // ByteArrayOutputStream subclasses can expose the protected bytes without cloning.
  static final class ByteStream extends ByteArrayOutputStream {
    ByteStream(int size) { super(size); }
    synchronized byte[] buffer() { return buf; }
  }

  // Preserve a DEX or framework exception as a cause across the host Throwable constructor.
  private static final class GuestCause extends RuntimeException {
    final Vm.Obj guest;
    GuestCause(Vm.Obj guest) {
      super(guest.toString(), guest.data instanceof Throwable t ? t : null, false, false);
      this.guest = guest;
    }
    @Override public String toString() { return guest.toString(); }
  }

  private static Object peer(Object o) {
    if (o instanceof Vm.Obj obj && obj.type.startsWith("Ljava/") && obj.data != null
        && !GuestThreads.managed(obj.data) && !obj.type.equals("Ljava/io/File;") && !(obj.data instanceof Dynamic.Target)) return obj.data;
    return o;
  }

  static Object host(Object arg, String type) {
    return switch (type) {
      case "F" -> Float.intBitsToFloat((int) arg);
      case "D" -> Double.longBitsToDouble((long) arg);
      case "Z" -> (int) arg != 0;
      case "B" -> (byte) (int) arg;
      case "S" -> (short) (int) arg;
      case "C" -> (char) (int) arg;
      default -> peer(arg);
    };
  }

  static Object guest(Vm vm, Object value, String ret) {
    if (value == null) return null;
    return switch (ret) {
      case "F" -> Float.floatToRawIntBits((float) value);
      case "D" -> Double.doubleToRawLongBits((double) value);
      case "Z" -> (boolean) value ? 1 : 0;
      case "C" -> (int) (char) value;
      case "B", "S" -> ((Number) value).intValue();
      case "I", "J" -> value;
      default -> {
        if (value instanceof Class<?> c) yield vm.classObject(c.descriptorString());
        yield Interpreter.boxed(value);
      }
    };
  }

  private static Object multiArray(Vm vm, String type, int[] dims, int index) {
    Object result = Interpreter.newArray(vm, type, dims[index]);
    if (++index < dims.length) {
      Object[] a = (Object[]) result;
      for (int i = 0; i < a.length; i++) a[i] = multiArray(vm, type.substring(1), dims, index);
    }
    return result;
  }

  private static Comparator<Object> enumOrder(Vm vm, String type) {
    return Comparator.comparingInt(value -> {
      Objects.requireNonNull(value);
      if (!vm.isInstance(value, type)) throw new ClassCastException(type);
      return (int) vm.call(value, "ordinal", "()I");
    });
  }

  private record EnumValue(String name, int ordinal) {
    @Override public String toString() { return name; }
  }

  static Object invoke(Vm vm, String owner, String name, String desc, String[] params, Object receiver, Object[] args) {
    String key = name + desc;
    if (owner.equals("Ljava/util/Calendar;") && key.equals("getInstance()Ljava/util/Calendar;"))
      return Calendar.getInstance(vm.resources.locale());
    if (owner.equals("Ljava/util/Locale;") && key.equals("getDefault()Ljava/util/Locale;")) return vm.resources.locale();
    if (receiver == vm.stdout || receiver == vm.stderr) {
      // Never hand out a host stream. Guests can print but cannot close or replace it.
      PrintStream out = receiver == vm.stdout ? System.out : System.err;
      if (key.equals("flush()V")) { out.flush(); return null; }
      if (name.equals("print") || name.equals("println")) {
        String text = "";
        if (params.length == 1) {
          Object value = host(args[0], params[0]);
          if (value instanceof char[] chars && params[0].equals("[C")) text = String.valueOf(chars);
          else if (value instanceof Vm.Obj obj && vm.hasMethod(obj, "toString", "()Ljava/lang/String;"))
            text = (String) vm.call(obj, "toString", "()Ljava/lang/String;");
          else text = String.valueOf(value);
        }
        if (name.equals("println")) out.println(text); else out.print(text);
        return null;
      }
      throw new UnsupportedOperationException(owner + "." + key);
    }
    if (GuestFiles.handles(owner)) return vm.storage.invoke(owner, name, desc, params, receiver, args);
    if (GuestThreads.handles(owner, receiver)) return vm.threads.invoke(owner, receiver, key, args);
    // A host StringBuilder would otherwise print the wrapper's identity instead of calling
    // the guest's toString override (also applies to Kotlin string templates).
    if ((key.equals("append(Ljava/lang/Object;)Ljava/lang/StringBuilder;") && owner.equals("Ljava/lang/StringBuilder;")
        || key.equals("valueOf(Ljava/lang/Object;)Ljava/lang/String;") && owner.equals("Ljava/lang/String;"))
        && args[0] instanceof Vm.Obj obj && vm.hasMethod(obj, "toString", "()Ljava/lang/String;"))
      args[0] = vm.call(obj, "toString", "()Ljava/lang/String;");
    if (owner.equals(GuestAtomics.TYPE)) return vm.atomics.invoke(vm, key, receiver, args);
    if (FieldUpdater.handles(owner)) return FieldUpdater.invoke(vm, owner, name, receiver, args);
    if (owner.startsWith("Ljava/util/Abstract") && key.equals("<init>()V") && receiver instanceof Vm.Obj obj
        && !obj.type.startsWith("Ljava/")) return null;
    if (owner.equals("Ljava/lang/Object;") && key.equals("<init>()V")) return null;
    if ((owner.equals("Ljava/io/OutputStream;") || owner.equals("Ljava/io/InputStream;"))
        && receiver instanceof Vm.Obj stream && !stream.type.startsWith("Ljava/") && stream.data == null) {
      switch (key) {
        case "<init>()V", "flush()V", "close()V": return null;
        case "write([B)V": return vm.call(stream, "write", "([BII)V", args[0], 0, ((byte[]) args[0]).length);
        case "read([B)I": return vm.call(stream, "read", "([BII)I", args[0], 0, ((byte[]) args[0]).length);
        case "write([BII)V":
          byte[] bytes = (byte[]) args[0];
          int from = (int) args[1], count = (int) args[2];
          Objects.checkFromIndexSize(from, count, bytes.length);
          for (int i = 0; i < count; i++) vm.call(stream, "write", "(I)V", (int) bytes[from + i]);
          return null;
      }
    }
    if (owner.equals("Ljava/io/ByteArrayOutputStream;") && (key.equals("<init>()V") || key.equals("<init>(I)V"))
        && receiver instanceof Vm.Obj obj && !obj.type.equals(owner)) {
      obj.data = new ByteStream(args.length == 0 ? 32 : (int) args[0]);
      return null;
    }
    if (owner.equals("Ljava/io/FilterInputStream;") && key.equals("<init>(Ljava/io/InputStream;)V")) {
      ((Vm.Obj) receiver).data = new FilterInputStream((InputStream) peer(args[0])) {};
      return null;
    }
    // Guest reference arrays often share Object[] on the host. Java's generic array
    // factories must use the original guest component, including erased Kotlin varargs.
    if (owner.equals("Ljava/util/Arrays;")) {
      switch (key) {
        case "copyOf([Ljava/lang/Object;I)[Ljava/lang/Object;":
        case "copyOf([Ljava/lang/Object;ILjava/lang/Class;)[Ljava/lang/Object;":
        case "copyOfRange([Ljava/lang/Object;II)[Ljava/lang/Object;":
        case "copyOfRange([Ljava/lang/Object;IILjava/lang/Class;)[Ljava/lang/Object;":
          Object[] source = (Object[]) Objects.requireNonNull(args[0]);
          boolean range = name.equals("copyOfRange");
          int from = range ? (int) args[1] : 0;
          int size = (int) args[range ? 2 : 1] - from;
          if (range && size < 0) throw new Vm.Thrown(new IllegalArgumentException());
          String type = args.length == (range ? 3 : 2)
              ? vm.arrayType(source) : ((Vm.Type) args[args.length - 1]).descriptor();
          if (!type.startsWith("[")) throw new NullPointerException();
          Object[] copy = (Object[]) Interpreter.newArray(vm, type, size);
          Interpreter.arrayCopy(vm, source, from, copy, 0, Math.min(size, source.length - from));
          return copy;
      }
    }
    if (key.equals("toArray([Ljava/lang/Object;)[Ljava/lang/Object;") && peer(receiver) instanceof Collection<?> collection) {
      Object[] dest = (Object[]) Objects.requireNonNull(args[0]);
      Object[] items = collection.toArray();
      if (dest.length < items.length) dest = (Object[]) Interpreter.newArray(vm, vm.arrayType(dest), items.length);
      Interpreter.arrayCopy(vm, items, 0, dest, 0, items.length);
      if (dest.length > items.length) dest[items.length] = null;
      return dest;
    }
    if (owner.equals("Ljava/lang/reflect/Array;") && name.equals("newInstance")) {
      int[] dims = args[1] instanceof int[] a ? a : new int[]{(int) args[1]};
      String component = ((Vm.Type) args[0]).descriptor();
      if (dims.length == 0 || dims.length > 255 || component.equals("V")) throw new Vm.Thrown(new IllegalArgumentException());
      for (int dim : dims) if (dim < 0) throw new NegativeArraySizeException();
      return multiArray(vm, "[".repeat(dims.length) + component, dims, 0);
    }
    // Guest enum classes have no java.lang.Class suitable for the host EnumMap.
    // Preserve declaration order with the guest ordinal.
    if (owner.equals("Ljava/util/EnumMap;")) {
      if (name.equals("<init>")) {
        if (args[0] instanceof Vm.Type type) {
          ((Vm.Obj) receiver).data = new TreeMap<>(enumOrder(vm, type.descriptor()));
        } else if (peer(args[0]) instanceof TreeMap<?, ?> map) {
          ((Vm.Obj) receiver).data = new TreeMap<>(map);
        } else throw new UnsupportedOperationException(owner + "." + key);
        return null;
      }
      owner = "Ljava/util/Map;";
    }
    if (owner.equals("Ljava/util/EnumSet;")) {
      if (receiver == null && (name.equals("noneOf") || name.equals("of") || name.equals("allOf"))) {
        String type = args[0] instanceof Vm.Type t ? t.descriptor() : vm.type(Objects.requireNonNull(args[0]));
        Set<Object> values = new TreeSet<>(enumOrder(vm, type));
        if (name.equals("of")) for (Object arg : args) {
          if (arg instanceof Object[] rest) Collections.addAll(values, rest);
          else values.add(Objects.requireNonNull(arg));
        }
        if (name.equals("allOf")) Collections.addAll(values, (Object[]) vm.callStatic(type, "values", "()[" + type));
        Vm.Obj result = new Vm.Obj(owner);
        result.data = values;
        return result;
      }
      owner = "Ljava/util/Set;";
    }
    if (owner.equals("Ljava/lang/Enum;")) {
      if (key.equals("<init>(Ljava/lang/String;I)V")) {
        ((Vm.Obj) receiver).data = new EnumValue((String) args[0], (int) args[1]);
        return null;
      }
      if (key.equals("valueOf(Ljava/lang/Class;Ljava/lang/String;)Ljava/lang/Enum;")) {
        String type = ((Vm.Type) args[0]).descriptor();
        for (Object v : (Object[]) vm.callStatic(type, "values", "()[" + type)) {
          if (((EnumValue) ((Vm.Obj) v).data).name.equals(args[1])) return v;
        }
        throw new Vm.Thrown(new IllegalArgumentException("No enum constant " + type + "." + args[1]));
      }
      if (receiver instanceof Vm.Obj o && o.data instanceof EnumValue v) {
        if (key.equals("name()Ljava/lang/String;") || key.equals("toString()Ljava/lang/String;")) return v.name;
        if (key.equals("ordinal()I")) return v.ordinal;
        if (key.equals("compareTo(Ljava/lang/Enum;)I") || key.equals("compareTo(Ljava/lang/Object;)I")) {
          if (!vm.type(args[0]).equals(o.type)) throw new ClassCastException(o.type);
          return v.ordinal - ((EnumValue) ((Vm.Obj) args[0]).data).ordinal;
        }
        if (key.equals("getDeclaringClass()Ljava/lang/Class;")) return vm.classObject(o.type);
      }
    }
    // Android executes this callback directly. Keep it inside the interpreter,
    // including any APK ClassLoader calls that the callback makes.
    if (owner.equals("Ljava/security/AccessController;")
        && key.equals("doPrivileged(Ljava/security/PrivilegedAction;)Ljava/lang/Object;"))
      return vm.call(args[0], "run", "()Ljava/lang/Object;");
    if (owner.equals("Ljava/lang/Runtime;")) {
      // A guest gets counters only. Never expose a host Runtime or process methods.
      return switch (key) {
        case "getRuntime()Ljava/lang/Runtime;" -> vm.runtime;
        case "availableProcessors()I" -> Runtime.getRuntime().availableProcessors();
        case "freeMemory()J" -> Runtime.getRuntime().freeMemory();
        case "totalMemory()J" -> Runtime.getRuntime().totalMemory();
        case "maxMemory()J" -> Runtime.getRuntime().maxMemory();
        default -> throw new UnsupportedOperationException(owner + "." + key);
      };
    }
    if (owner.equals("Ljava/lang/System;")) {
      switch (key) {
        case "getenv(Ljava/lang/String;)Ljava/lang/String;": return ENV.get((String) args[0]);
        case "getenv()Ljava/util/Map;": return ENV;
        case "getProperty(Ljava/lang/String;)Ljava/lang/String;":
        case "getProperty(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;":
          return switch ((String) args[0]) {
            case "java.io.tmpdir" -> vm.storage.tempDir();
            case "file.separator" -> "/";
            case "path.separator" -> ":";
            case "line.separator" -> "\n";
            case "os.name" -> "Linux";
            case "os.arch" -> vm.natives.abi().equals("arm64-v8a") ? "aarch64" : "x86_64";
            case "user.timezone" -> TimeZone.getDefault().getID();
            default -> args.length > 1 ? args[1] : null;
          };
        case "loadLibrary(Ljava/lang/String;)V": vm.natives.load((String) args[0]); return null;
        case "mapLibraryName(Ljava/lang/String;)Ljava/lang/String;": return "lib" + Objects.requireNonNull((String) args[0]) + ".so";
        case "nanoTime()J": return System.nanoTime();
        case "currentTimeMillis()J": return System.currentTimeMillis();
        case "identityHashCode(Ljava/lang/Object;)I": return System.identityHashCode(Interpreter.identity(args[0]));
        case "arraycopy(Ljava/lang/Object;ILjava/lang/Object;II)V":
          Interpreter.arrayCopy(vm, args[0], (int) args[1], args[2], (int) args[3], (int) args[4]);
          return null;
      }
    }
    if (owner.equals("Ljava/lang/ClassLoader;") || owner.equals("Ljava/util/ServiceLoader;"))
      return vm.reflection.loader(owner, key, receiver, args);
    if (owner.equals("Ljava/lang/Class;") && key.equals("forName(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;"))
      return vm.findClass((String) args[0], (int) args[1] != 0);
    if (owner.equals("Ljava/lang/Class;") && key.equals("forName(Ljava/lang/String;)Ljava/lang/Class;"))
      return vm.findClass((String) args[0], true);
    if (receiver instanceof Vm.Type t) {
      String d = t.descriptor();
      String binary = (d.startsWith("L") ? d.substring(1, d.length() - 1) : d).replace('/', '.');
      switch (key) {
        case "getName()Ljava/lang/String;": return d.length() == 1 ? javaType(d).getName() : binary;
        case "newInstance()Ljava/lang/Object;": return vm.construct(d);
        case "isAssignableFrom(Ljava/lang/Class;)Z": return vm.assignable(((Vm.Type) args[0]).descriptor(), d) ? 1 : 0;
        case "isPrimitive()Z": return d.length() == 1 ? 1 : 0;
        case "getComponentType()Ljava/lang/Class;": return d.startsWith("[") ? vm.classObject(d.substring(1)) : null;
        case "isInstance(Ljava/lang/Object;)Z": return vm.isInstance(args[0], d) ? 1 : 0;
        case "isEnum()Z": return "Ljava/lang/Enum;".equals(vm.superType(d)) ? 1 : 0;
        case "getSuperclass()Ljava/lang/Class;":
          String parent = vm.superType(d);
          return parent == null ? null : vm.classObject(parent);
        case "getEnumConstants()[Ljava/lang/Object;":
          return "Ljava/lang/Enum;".equals(vm.superType(d)) ? vm.callStatic(d, "values", "()[" + d) : null;
        case "isArray()Z": return d.startsWith("[") ? 1 : 0;
        case "desiredAssertionStatus()Z": return 0;
        default: return vm.reflection.classMethod(t, key, args);
      }
    }
    if (owner.equals("Ljava/lang/Class;")) throw new UnsupportedOperationException(owner + "." + key);
    if (owner.startsWith("[") && name.equals("clone")) {
      int length = Array.getLength(receiver);
      Object copy = Interpreter.newArray(vm, vm.type(receiver), length);
      System.arraycopy(receiver, 0, copy, 0, length);
      return copy;
    }
    try {
      // Host libraries often return package-private implementations. Invoking the
      // public contract keeps them usable without reflecting on internal classes.
      Class<?> c;
      if (!TYPES.containsKey(owner) && receiver instanceof TimeZone) c = TimeZone.class;
      else if (!TYPES.containsKey(owner) && receiver instanceof ListIterator<?>) c = ListIterator.class;
      else if (!TYPES.containsKey(owner) && receiver instanceof Iterator<?>) c = Iterator.class;
      else if (!TYPES.containsKey(owner) && receiver instanceof Map.Entry<?, ?>) c = Map.Entry.class;
      else if (!TYPES.containsKey(owner) && receiver instanceof List<?>) c = List.class;
      else if (!TYPES.containsKey(owner) && receiver instanceof Set<?>) c = Set.class;
      else if (!TYPES.containsKey(owner) && receiver instanceof Map<?, ?>) c = Map.class;
      else c = javaType(owner);
      Class<?>[] signature = new Class<?>[params.length];
      for (int i = 0; i < args.length; i++) {
        signature[i] = javaType(params[i]);
        if (signature[i] == Throwable.class && args[i] instanceof Vm.Obj error && vm.isInstance(error, params[i]))
          args[i] = new GuestCause(error);
        else args[i] = host(args[i], params[i]);
        // Kotlin implements immutable collections in the APK. Bulk operations on
        // host collections need the guest elements, including for an empty set.
        if (signature[i] == Collection.class && args[i] instanceof Vm.Obj collection
            && vm.isInstance(collection, params[i]) && vm.hasMethod(collection, "toArray", "()[Ljava/lang/Object;"))
          args[i] = Arrays.asList((Object[]) vm.call(collection, "toArray", "()[Ljava/lang/Object;"));
      }
      if (name.equals("<init>")) {
        ((Vm.Obj) receiver).data = c.getConstructor(signature).newInstance(args);
        return null;
      }
      Method m = c.getMethod(name, signature);
      // Android DEX targeting older releases uses Buffer return types for the
      // position/limit/clear family. The JDK overrides them covariantly.
      if (java.nio.Buffer.class.isAssignableFrom(c) && desc.endsWith(")Ljava/nio/Buffer;"))
        m = java.nio.Buffer.class.getMethod(name, signature);
      String ret = desc.substring(desc.indexOf(')') + 1);
      if (Modifier.isStatic(m.getModifiers()) != (receiver == null) || !m.getReturnType().descriptorString().equals(ret)
          || name.equals("wait") || name.startsWith("notify") || name.equals("setDefault"))
        throw new UnsupportedOperationException(owner + "." + key);
      Object target = peer(receiver);
      // Guest subclasses keep their DEX identity when passed as arguments. Dispatch
      // inherited collection operations to the peer created by the super constructor.
      if (target instanceof Vm.Obj object && c.isInstance(object.data)
          && (Map.class.isAssignableFrom(c) || Collection.class.isAssignableFrom(c) || Throwable.class.isAssignableFrom(c)))
        target = object.data;
      if (target instanceof Vm.Obj error && Throwable.class.isAssignableFrom(c) && vm.isInstance(error, owner)) {
        if (key.equals("getMessage()Ljava/lang/String;")) return error.data instanceof String s ? s : null;
        if (key.equals("getCause()Ljava/lang/Throwable;")) return null;
      }
      if (c == AbstractList.class && target instanceof Vm.Obj guest && !guest.type.startsWith("Ljava/")
          && vm.hasMethod(guest, "size", "()I") && vm.hasMethod(guest, "get", "(I)Ljava/lang/Object;")) {
        target = new AbstractList<Object>() {
          public int size() { return (int) vm.call(guest, "size", "()I"); }
          public Object get(int i) { return vm.call(guest, "get", "(I)Ljava/lang/Object;", i); }
        };
      }
      if (receiver instanceof Vm.Obj o && o.data instanceof ByteStream output
          && OutputStream.class.isAssignableFrom(c)) target = output;
      if (receiver instanceof Vm.Obj o && o.data instanceof FilterInputStream input
          && InputStream.class.isAssignableFrom(c)) target = input;
      Object result = m.invoke(target, args);
      if (result instanceof GuestCause cause) return cause.guest;
      if (result == target && receiver != null && Vm.reference(ret)) return receiver;
      return guest(vm, result, ret);
    } catch (InvocationTargetException e) {
      throw new Vm.Thrown(e.getCause());
    } catch (ReflectiveOperationException | IllegalArgumentException e) {
      throw new UnsupportedOperationException(owner + "." + key, e);
    }
  }
}
