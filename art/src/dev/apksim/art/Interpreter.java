package dev.apksim.art;

import dev.apksim.dex.DexFile;
import java.lang.reflect.Array;
import java.util.IdentityHashMap;
import java.util.Objects;

/** Executes DEX code_items directly. Offsets within a method are in 16-bit code units. */
final class Interpreter {
  // Registers hold raw Integer or Long bits, or a reference. The upper word of a wide pair is unused.
  // A const 0 can be read as either an int or a null reference, until an instruction gives it a type.
  static Object run(Vm vm, DexFile dex, int code, Object[] words) {
    return run(vm, dex, code, words, null);
  }

  static Object run(Vm vm, DexFile dex, int code, Object[] words, String caller) {
    int registers = dex.u16(code);
    if (dex.u16(code + 2) != words.length || registers < words.length)
      throw new IllegalArgumentException("bad DEX argument count");
    Object[] r = new Object[registers];
    System.arraycopy(words, 0, r, registers - words.length, words.length);
    int start = code + 16, size = dex.i32(code + 12);
    Object result = null;
    IdentityHashMap<Object, Integer> monitors = null;
    int pc = 0;
    try {
      while (pc >= 0 && pc < size) {
        vm.instructions.increment();
        if (vm.threads.closed) throw new IllegalStateException("guest VM has closed");
        int at = start + pc * 2;
        int insn = dex.u16(at), op = insn & 255, aa = insn >>> 8, a = aa & 15, b = aa >>> 4;
        if (op < 0x0a || op > 0x0d) result = null; // An unused return value must not pin a guest object.
        int next = pc + 1;
        try {
          switch (op) {
            case 0x00 -> {
              if (aa != 0) throw new IllegalArgumentException("execution reached a DEX payload");
            }
            case 0x01, 0x04, 0x07 -> store(r, a, r[b]);
            case 0x02, 0x05, 0x08 -> { store(r, aa, r[dex.u16(at + 2)]); next++; }
            case 0x03, 0x06, 0x09 -> { store(r, dex.u16(at + 2), r[dex.u16(at + 4)]); next += 2; }
            case 0x0a, 0x0b, 0x0c, 0x0d -> { store(r, aa, result); result = null; }
            case 0x0e -> { return null; }
            case 0x0f, 0x10 -> { return r[aa]; }
            case 0x11 -> { return Vm.ref(r[aa]); }
            case 0x12 -> r[a] = (byte) aa >> 4;
            case 0x13 -> { r[aa] = (int) (short) dex.u16(at + 2); next++; }
            case 0x14 -> { r[aa] = dex.i32(at + 2); next += 2; }
            case 0x15 -> { r[aa] = dex.u16(at + 2) << 16; next++; }
            case 0x16 -> { store(r, aa, (long) (short) dex.u16(at + 2)); next++; }
            case 0x17 -> { store(r, aa, (long) dex.i32(at + 2)); next += 2; }
            case 0x18 -> { store(r, aa, wide(dex, at + 2)); next += 4; }
            case 0x19 -> { store(r, aa, (long) dex.u16(at + 2) << 48); next++; }
            case 0x1a -> { r[aa] = dex.string(dex.u16(at + 2)).intern(); next++; }
            case 0x1b -> { r[aa] = dex.string(dex.i32(at + 2)).intern(); next += 2; }
            case 0x1c -> { r[aa] = vm.classObject(dex.type(dex.u16(at + 2))); next++; }
            case 0x1d, 0x1e -> {
              // Keep this invocation’s outstanding entries so a failing instruction cannot strand a lock.
              Object lock = Objects.requireNonNull(identity(r[aa]));
              if (monitors == null) monitors = new IdentityHashMap<>();
              int depth = monitors.getOrDefault(lock, 0);
              if (op == 0x1d) {
                vm.monitors.enter(lock);
                monitors.put(lock, depth + 1);
              } else {
                if (depth == 0) throw new IllegalMonitorStateException();
                vm.monitors.exit(lock);
                if (depth == 1) monitors.remove(lock);
                else monitors.put(lock, depth - 1);
              }
            }
            case 0x1f -> {
              Object obj = Vm.ref(r[aa]);
              String target = dex.type(dex.u16(at + 2));
              if (obj != null && !vm.isInstance(obj, target)) throw new ClassCastException(target);
              next++;
            }
            case 0x20 -> {
              Object obj = Vm.ref(r[b]);
              r[a] = obj != null && vm.isInstance(obj, dex.type(dex.u16(at + 2))) ? 1 : 0;
              next++;
            }
            case 0x21 -> r[a] = Array.getLength(Vm.ref(r[b]));
            case 0x22 -> { r[aa] = vm.allocate(dex.type(dex.u16(at + 2))); next++; }
            case 0x23 -> { r[a] = newArray(vm, dex.type(dex.u16(at + 2)), (int) r[b]); next++; }
            case 0x24, 0x25 -> {
              Object[] values = arguments(r, op == 0x25, aa, dex.u16(at + 4));
              result = newArray(vm, dex.type(dex.u16(at + 2)), values.length);
              for (int i = 0; i < values.length; i++) arrayPut(vm, result, i, values[i]);
              next += 2;
            }
            case 0x26 -> { fillArray(dex, at + dex.i32(at + 2) * 2, Vm.ref(r[aa])); next += 2; }
            case 0x27 -> throw new Vm.Thrown(Objects.requireNonNull(Vm.ref(r[aa])));
            case 0x28 -> next = pc + (byte) aa;
            case 0x29 -> next = pc + (short) dex.u16(at + 2);
            case 0x2a -> next = pc + dex.i32(at + 2);
            case 0x2b, 0x2c -> next = pc + switchOffset(dex, at + dex.i32(at + 2) * 2, op, (int) r[aa]);
            case 0x6e, 0x6f, 0x70, 0x71, 0x72, 0x74, 0x75, 0x76, 0x77, 0x78 -> {
              boolean range = op >= 0x74;
              Object[] args = arguments(r, range, aa, dex.u16(at + 4));
              result = vm.invoke(range ? op - 6 : op, dex.method(dex.u16(at + 2)), args, caller);
              next += 2;
            }
            case 0xfa, 0xfb -> {
              Object[] args = arguments(r, op == 0xfb, aa, dex.u16(at + 4));
              result = Dynamic.polymorphic(vm, dex, dex.method(dex.u16(at + 2)), dex.u16(at + 6), args);
              next += 3;
            }
            case 0xfc, 0xfd -> {
              Object[] args = arguments(r, op == 0xfd, aa, dex.u16(at + 4));
              result = vm.dynamic.custom(vm, dex, dex.u16(at + 2), args);
              next += 2;
            }
            case 0xfe, 0xff -> { r[aa] = vm.dynamic.constant(dex, dex.u16(at + 2), op); next++; }
            default -> {
              if (op >= 0x2d && op <= 0x31) {
                int pair = dex.u16(at + 2);
                r[aa] = Arithmetic.compare(op, r[pair & 255], r[pair >>> 8]);
                next++;
              } else if (op >= 0x32 && op <= 0x3d) {
                boolean zero = op >= 0x38;
                boolean taken = zero ? branch(op - 6, r[aa], 0) : branch(op, r[a], r[b]);
                next = pc + (taken ? (short) dex.u16(at + 2) : 2);
              } else if (op >= 0x44 && op <= 0x51) {
                int pair = dex.u16(at + 2);
                Object array = Vm.ref(r[pair & 255]);
                int index = (int) r[pair >>> 8];
                if (op < 0x4b) store(r, aa, arrayGet(array, index));
                else arrayPut(vm, array, index, r[aa]);
                next++;
              } else if (op >= 0x52 && op <= 0x6d) {
                boolean isStatic = op >= 0x60;
                Object receiver = isStatic ? null : Objects.requireNonNull(Vm.ref(r[b]));
                int reg = isStatic ? aa : a;
                DexFile.FieldRef field = dex.field(dex.u16(at + 2));
                if (op < (isStatic ? 0x67 : 0x59)) store(r, reg, vm.get(field, receiver));
                else vm.put(field, receiver, r[reg]);
                next++;
              } else if (op >= 0x7b && op <= 0x8f) {
                store(r, a, Arithmetic.unary(op, r[b]));
              } else if (op >= 0x90 && op <= 0xaf) {
                int pair = dex.u16(at + 2);
                store(r, aa, Arithmetic.binary(op, r[pair & 255], r[pair >>> 8]));
                next++;
              } else if (op >= 0xb0 && op <= 0xcf) {
                store(r, a, Arithmetic.binary(op - 0x20, r[a], r[b]));
              } else if (op >= 0xd0 && op <= 0xe2) {
                int arg = dex.u16(at + 2);
                boolean small = op >= 0xd8;
                int literal = small ? (byte) (arg >>> 8) : (short) arg;
                int source = (int) r[small ? arg & 255 : b];
                int kind = op - (small ? 0x48 : 0x40);
                r[small ? aa : a] = kind == 0x91 ? literal - source : Arithmetic.binary(kind, source, literal);
                next++;
              } else {
                throw new UnsupportedOperationException("DEX opcode 0x" + Integer.toHexString(op) + " at pc " + pc);
              }
            }
          }
        } catch (Vm.Thrown | ArithmeticException | NullPointerException | ClassCastException | ArrayStoreException
            | ArrayIndexOutOfBoundsException | NegativeArraySizeException | IllegalMonitorStateException ex) {
          Object exception = ex instanceof Vm.Thrown thrown ? thrown.value : ex;
          // monitor-exit throws as if the instruction pointer had already advanced (DEX specification).
          next = handler(vm, dex, code, op == 0x1e ? pc + 1 : pc, exception);
          if (next == -1) {
            if (ex instanceof Vm.Thrown thrown) throw thrown;
            throw new Vm.Thrown(ex);
          }
          result = exception;
        }
        pc = next;
      }
      throw new IllegalArgumentException("DEX pc outside method: " + pc);
    } finally {
      if (monitors != null && !monitors.isEmpty()) {
        for (var e : monitors.entrySet()) {
          for (int n = e.getValue(); n > 0; n--) vm.monitors.exit(e.getKey());
        }
      }
    }
  }

  /** Decode only the matching handler list, only on an actual guest exception. */
  private static int handler(Vm vm, DexFile dex, int code, int pc, Object exception) {
    int count = dex.u16(code + 6);
    int tries = (code + 16 + dex.i32(code + 12) * 2 + 3) & ~3;
    for (int i = 0; i < count; i++) {
      int at = tries + i * 8;
      int start = dex.i32(at);
      if (pc < start || pc - start >= dex.u16(at + 4)) continue;
      DexFile.Cursor cursor = dex.new Cursor(tries + count * 8 + dex.u16(at + 6));
      int n = cursor.sleb();
      for (int j = 0; j < Math.abs(n); j++) {
        String type = dex.type(cursor.uleb());
        int target = cursor.uleb();
        if (vm.isInstance(exception, type)) return target;
      }
      if (n <= 0) return cursor.uleb();
    }
    return -1;
  }

  // A new wide pair overwrites *both* words. Discard any previous reference in the upper one.
  private static void store(Object[] registers, int index, Object value) {
    registers[index] = value;
    if (value instanceof Long) registers[index + 1] = null;
  }

  private static long wide(DexFile dex, int at) {
    return Integer.toUnsignedLong(dex.i32(at)) | (long) dex.i32(at + 4) << 32;
  }

  private static Object[] arguments(Object[] r, boolean range, int aa, int arg) {
    if (range) {
      Object[] out = new Object[aa];
      System.arraycopy(r, arg, out, 0, aa);
      return out;
    }
    int count = aa >>> 4;
    if (count > 5) throw new IllegalArgumentException("too many DEX call arguments");
    Object[] out = new Object[count];
    int regs = arg | (aa & 15) << 16;
    for (int i = 0; i < count; i++) out[i] = r[(regs >>> (4 * i)) & 15];
    return out;
  }

  /** A library can return the same object through different guest wrappers, e.g. Integer.valueOf. */
  static Object identity(Object value) {
    if (value instanceof Vm.Obj o && o.data != null && Core.isInstance(o.data, o.type)) return o.data;
    return Vm.ref(value);
  }

  /** A boxed zero in a library result or object array is a reference. A boxed Long occupies one word. */
  static Object boxed(Object value) {
    if (value instanceof Number || value instanceof Boolean || value instanceof Character) {
      Vm.Obj box = new Vm.Obj(value.getClass().descriptorString());
      box.data = value;
      return box;
    }
    return value;
  }

  private static boolean branch(int op, Object x, Object y) {
    return switch (op) {
      case 0x32, 0x33 -> {
        boolean equal = x instanceof Integer && y instanceof Integer ? x.equals(y) : identity(x) == identity(y);
        yield op == 0x32 ? equal : !equal;
      }
      case 0x34 -> (int) x < (int) y;
      case 0x35 -> (int) x >= (int) y;
      case 0x36 -> (int) x > (int) y;
      case 0x37 -> (int) x <= (int) y;
      default -> throw new AssertionError(op);
    };
  }

  private static int switchOffset(DexFile dex, int at, int op, int key) {
    int count = dex.u16(at + 2);
    if (op == 0x2b) {
      int index = key - dex.i32(at + 4);
      if (index >= 0 && index < count) return dex.i32(at + 8 + index * 4);
    } else {
      int low = 0, high = count;
      while (low < high) {
        int mid = (low + high) >>> 1;
        int value = dex.i32(at + 4 + mid * 4);
        if (value == key) return dex.i32(at + 4 + (count + mid) * 4);
        if (value < key) low = mid + 1;
        else high = mid;
      }
    }
    return 3;
  }

  static Object newArray(Vm vm, String descriptor, int count) {
    // Keep primitive arrays compact. A guest class has no corresponding host Class for Array.newInstance.
    return switch (descriptor.charAt(1)) {
      case 'Z' -> new boolean[count];
      case 'B' -> new byte[count];
      case 'C' -> new char[count];
      case 'S' -> new short[count];
      case 'I' -> new int[count];
      case 'F' -> new float[count];
      case 'J' -> new long[count];
      case 'D' -> new double[count];
      case '[', 'L' -> {
        Class<?> element = Core.arrayComponent(descriptor.substring(1));
        if (element != null) yield Array.newInstance(element, count);
        Object[] result = new Object[count];
        vm.registerArray(result, descriptor);
        yield result;
      }
      default -> throw new IllegalArgumentException("bad DEX array type " + descriptor);
    };
  }

  static Object arrayGet(Object array, int index) {
    if (array instanceof Object[] a) return boxed(a[index]);
    if (array instanceof int[] a) return a[index];
    if (array instanceof long[] a) return a[index];
    if (array instanceof float[] a) return Float.floatToRawIntBits(a[index]);
    if (array instanceof double[] a) return Double.doubleToRawLongBits(a[index]);
    if (array instanceof byte[] a) return (int) a[index];
    if (array instanceof short[] a) return (int) a[index];
    if (array instanceof char[] a) return (int) a[index];
    return ((boolean[]) array)[index] ? 1 : 0;
  }

  static void arrayPut(Vm vm, Object array, int index, Object value) {
    Objects.requireNonNull(array);
    if (array instanceof Object[] a) {
      if (index < 0 || index >= a.length) throw new ArrayIndexOutOfBoundsException(index);
      Object obj = Vm.ref(value);
      if (obj != null) {
        String component = vm.arrayType(array).substring(1);
        if (!vm.isInstance(obj, component)) throw new ArrayStoreException(component);
        // Varargs pass the array itself to library code (String.format, Arrays.asList, ...).
        // Keep boxed library references in their native representation until aget-object.
        Object peer = identity(obj);
        if (a.getClass().componentType().isInstance(peer)) obj = peer;
      }
      a[index] = obj;
    } else putPrimitive(array, index, value);
  }

  /** The host sees most guest reference arrays as Object[], so it cannot check their component types. */
  static void arrayCopy(Vm vm, Object src, int start, Object dest, int offset, int length) {
    if (src instanceof Object[] from && dest instanceof Object[] to
        && (!vm.isInstance(src, vm.arrayType(dest)) || !dest.getClass().isInstance(src))) {
      if (start < 0 || offset < 0 || length < 0 || length > from.length - start || length > to.length - offset)
        throw new ArrayIndexOutOfBoundsException();
      // Distinct arrays. Preserve the prefix before the first incompatible element, as System.arraycopy does.
      for (int i = 0; i < length; i++) arrayPut(vm, to, offset + i, arrayGet(from, start + i));
    } else {
      System.arraycopy(src, start, dest, offset, length);
    }
  }

  private static void putPrimitive(Object array, int index, Object value) {
    if (array instanceof int[] a) a[index] = (int) value;
    else if (array instanceof long[] a) a[index] = (long) value;
    else if (array instanceof float[] a) a[index] = Float.intBitsToFloat((int) value);
    else if (array instanceof double[] a) a[index] = Double.longBitsToDouble((long) value);
    else if (array instanceof byte[] a) a[index] = (byte) (int) value;
    else if (array instanceof short[] a) a[index] = (short) (int) value;
    else if (array instanceof char[] a) a[index] = (char) (int) value;
    else ((boolean[]) array)[index] = (int) value != 0;
  }

  private static void fillArray(DexFile dex, int at, Object array) {
    int width = dex.u16(at + 2), count = dex.i32(at + 4);
    if (count > Array.getLength(array)) throw new ArrayIndexOutOfBoundsException(count);
    if (array instanceof Object[] || count < 0 || dex.u16(at) != 0x0300)
      throw new IllegalArgumentException("bad DEX array payload");
    for (int i = 0, p = at + 8; i < count; i++, p += width) {
      Object value = switch (width) {
        case 1 -> dex.u8(p);
        case 2 -> dex.u16(p);
        case 4 -> dex.i32(p);
        case 8 -> wide(dex, p);
        default -> throw new IllegalArgumentException("bad DEX array element width");
      };
      putPrimitive(array, i, value);
    }
  }
}
