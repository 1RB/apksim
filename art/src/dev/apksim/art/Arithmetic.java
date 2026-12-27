package dev.apksim.art;

/** DEX 32- and 64-bit register operations. Floating point values travel as raw bits through moves and constants. */
final class Arithmetic {
  private static float f(int bits) { return Float.intBitsToFloat(bits); }
  private static double d(long bits) { return Double.longBitsToDouble(bits); }
  private static int bits(float value) { return Float.floatToRawIntBits(value); }
  private static long bits(double value) { return Double.doubleToRawLongBits(value); }

  static Object unary(int op, Object value) {
    return switch (op) {
      case 0x7b -> -(int) value;
      case 0x7c -> ~(int) value;
      case 0x7d -> -(long) value;
      case 0x7e -> ~(long) value;
      case 0x7f -> (int) value ^ Integer.MIN_VALUE;
      case 0x80 -> (long) value ^ Long.MIN_VALUE;
      case 0x81 -> (long) (int) value;
      case 0x82 -> bits((float) (int) value);
      case 0x83 -> bits((double) (int) value);
      case 0x84 -> (int) (long) value;
      case 0x85 -> bits((float) (long) value);
      case 0x86 -> bits((double) (long) value);
      case 0x87 -> (int) f((int) value);
      case 0x88 -> (long) f((int) value);
      case 0x89 -> bits((double) f((int) value));
      case 0x8a -> (int) d((long) value);
      case 0x8b -> (long) d((long) value);
      case 0x8c -> bits((float) d((long) value));
      case 0x8d -> (int) (byte) (int) value;
      case 0x8e -> (int) (char) (int) value;
      case 0x8f -> (int) (short) (int) value;
      default -> throw new AssertionError(op);
    };
  }

  static int compare(int op, Object a, Object b) {
    if (op == 0x31) return Long.compare((long) a, (long) b);
    double x = op < 0x2f ? f((int) a) : d((long) a);
    double y = op < 0x2f ? f((int) b) : d((long) b);
    if (x == y) return 0; // +0 equals -0.
    if (x < y) return -1;
    if (x > y) return 1;
    return (op & 1) != 0 ? -1 : 1; // NaN, cmpl or cmpg.
  }

  /** 23x, 12x, 22s and 22b list the same operations in order except for rsub in literal forms. */
  static Object binary(int op, Object a, Object b) {
    return switch (op) {
      case 0x90 -> (int) a + (int) b;
      case 0x91 -> (int) a - (int) b;
      case 0x92 -> (int) a * (int) b;
      case 0x93 -> (int) a / (int) b;
      case 0x94 -> (int) a % (int) b;
      case 0x95 -> (int) a & (int) b;
      case 0x96 -> (int) a | (int) b;
      case 0x97 -> (int) a ^ (int) b;
      case 0x98 -> (int) a << (int) b;
      case 0x99 -> (int) a >> (int) b;
      case 0x9a -> (int) a >>> (int) b;
      case 0x9b -> (long) a + (long) b;
      case 0x9c -> (long) a - (long) b;
      case 0x9d -> (long) a * (long) b;
      case 0x9e -> (long) a / (long) b;
      case 0x9f -> (long) a % (long) b;
      case 0xa0 -> (long) a & (long) b;
      case 0xa1 -> (long) a | (long) b;
      case 0xa2 -> (long) a ^ (long) b;
      case 0xa3 -> (long) a << (int) b;
      case 0xa4 -> (long) a >> (int) b;
      case 0xa5 -> (long) a >>> (int) b;
      case 0xa6 -> bits(f((int) a) + f((int) b));
      case 0xa7 -> bits(f((int) a) - f((int) b));
      case 0xa8 -> bits(f((int) a) * f((int) b));
      case 0xa9 -> bits(f((int) a) / f((int) b));
      case 0xaa -> bits(f((int) a) % f((int) b));
      case 0xab -> bits(d((long) a) + d((long) b));
      case 0xac -> bits(d((long) a) - d((long) b));
      case 0xad -> bits(d((long) a) * d((long) b));
      case 0xae -> bits(d((long) a) / d((long) b));
      case 0xaf -> bits(d((long) a) % d((long) b));
      default -> throw new AssertionError(op);
    };
  }
}
