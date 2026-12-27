package dev.apksim.art;

import static dev.apksim.art.ArmCpu.mask;
import static dev.apksim.art.ArmCpu.signed;

/** Scalar floating point and Advanced SIMD. Each Q register uses two low-first longs. */
final class ArmSimd {
  private ArmSimd() {}

  private static double fp(long bits, boolean wide) {
    return wide ? Double.longBitsToDouble(bits) : Float.intBitsToFloat((int)bits);
  }

  private static long raw(double value, boolean wide) {
    return wide ? Double.doubleToRawLongBits(value) : Integer.toUnsignedLong(Float.floatToRawIntBits((float)value));
  }

  private static long fma(double a, double b, double acc, boolean wide) {
    return raw(wide ? Math.fma(a, b, acc) : Math.fma((float)a, (float)b, (float)acc), wide);
  }

  private static double immediate(int byteValue) {
    int exp = ((byteValue >>> 4) & 7) ^ 4;
    double fraction = (16 + (byteValue & 15)) / 16.0;
    return Math.scalb((byteValue & 128) == 0 ? fraction : -fraction, exp - 3);
  }

  private static void set(ArmCpu c, int d, long value) {
    c.v[d] = value;
    c.hi[d] = 0;
  }

  private static long toInteger(double value, int bits, boolean unsigned) {
    if (!unsigned) return bits == 64 ? (long)value : (int)value;
    if (bits == 32) return (long)Math.min(Math.max(0, value), 0xffffffffL);
    if (value >= 0x1p64) return -1L;
    return value >= 0x1p63 ? (long)(value - 0x1p63) | Long.MIN_VALUE : (long)Math.max(0, value);
  }

  private static long fromInteger(long value, int bits, boolean unsigned, boolean wide) {
    if (!unsigned) value = signed(value, bits);
    if (unsigned && value < 0) {
      long half = (value >>> 1) | (value & 1);
      return raw(wide ? 2.0 * half : 2.0f * half, wide);
    }
    return raw(wide ? (double)value : (float)value, wide);
  }

  private static int compare(double a, double b) {
    if (a == b) return 6;
    if (a < b) return 8;
    return a > b ? 2 : 3;  // unordered
  }

  static void execute(ArmCpu c, int i) {
    if ((i & 0x5e000000) != 0x1e000000) {
      vector(c, i);
      return;
    }
    if ((i & 0x20800000) != 0) throw c.unsupported(i);
    boolean wide = (i & 0x400000) != 0;
    int d = i & 31, n = i >>> 5 & 31, m = i >>> 16 & 31;
    double a = fp(c.v[n], wide), b = fp(c.v[m], wide);
    if ((i & 0x1000000) != 0) {
      double acc = fp(c.v[i >>> 10 & 31], wide);
      if ((i & 0x8000) != 0) a = -a;
      if ((i & 0x200000) != 0) { a = -a; acc = -acc; }
      set(c, d, fma(a, b, acc, wide));
    } else if ((i & 0x200000) == 0) {
      // Fixed-point SCVTF/UCVTF and FCVTZS/FCVTZU encode 64 minus the fractional width.
      int bits = i < 0 ? 64 : 32;
      int fraction = 64 - (i >>> 10 & 63);
      if (fraction > bits) throw c.unsupported(i);
      boolean unsigned = (m & 1) != 0;
      if (m == 2 || m == 3) {
        long value = fromInteger(c.reg(n) & mask(bits), bits, unsigned, wide);
        set(c, d, raw(Math.scalb(fp(value, wide), -fraction), wide));
      } else if (m == 24 || m == 25) {
        c.put(d, toInteger(Math.scalb(a, fraction), bits, unsigned) & mask(bits));
      } else throw c.unsupported(i);
    } else if ((i & 0x201fe0) == 0x201000) {
      set(c, d, raw(immediate(i >>> 13 & 255), wide));
    } else if ((i & 0x20fc07) == 0x202000) {
      c.flags = compare(a, (i & 8) == 0 ? b : 0);
    } else if ((i & 0x200c00) == 0x200400) {
      c.flags = c.cond(i >>> 12 & 15) ? compare(a, b) : i & 15;
    } else if ((i & 0x200c00) == 0x200c00) {
      set(c, d, c.v[c.cond(i >>> 12 & 15) ? n : m] & mask(wide ? 64 : 32));
    } else if ((i & 0x200c00) == 0x200800) {
      double result = switch (i >>> 12 & 15) {
        case 0 -> a * b;
        case 1 -> a / b;
        case 2 -> a + b;
        case 3 -> a - b;
        case 4 -> Math.max(a, b);
        case 5 -> Math.min(a, b);
        case 6 -> Double.isNaN(a) ? b : Double.isNaN(b) ? a : Math.max(a, b);
        case 7 -> Double.isNaN(a) ? b : Double.isNaN(b) ? a : Math.min(a, b);
        case 8 -> -(a * b);
        default -> throw c.unsupported(i);
      };
      set(c, d, raw(result, wide));
    } else if ((i & 0x207c00) == 0x204000) {
      int op = i >>> 15 & 63;
      if (op == 0 || op == 1 || op == 2) {
        long sign = wide ? Long.MIN_VALUE : 1L << 31;
        long bits = c.v[n] & mask(wide ? 64 : 32);
        set(c, d, op == 0 ? bits : op == 1 ? bits & ~sign : bits ^ sign);
        return;
      }
      double result = switch (op) {
        case 3 -> Math.sqrt(a);
        case 4, 5 -> a; // FCVT
        case 8, 14, 15 -> Math.rint(a);
        case 9 -> Math.ceil(a);
        case 10 -> Math.floor(a);
        case 11 -> a < 0 ? Math.ceil(a) : Math.floor(a);
        case 12 -> Math.copySign(Math.floor(Math.abs(a) + 0.5), a);
        default -> throw c.unsupported(i);
      };
      set(c, d, raw(result, op == 5 || op != 4 && wide));
    } else if ((i & 0x20fc00) == 0x200000) {
      int bits = i < 0 ? 64 : 32;
      boolean unsigned = (m & 1) != 0;
      switch (m) {
        case 2, 3 -> {
          long value = c.reg(n) & mask(bits);
          set(c, d, fromInteger(value, bits, unsigned, wide));
        }
        case 6 -> c.put(d, c.v[n] & mask(bits));
        case 7 -> set(c, d, c.reg(n) & mask(bits));
        case 0, 1, 4, 5, 8, 9, 16, 17, 24, 25 -> {
          double value = switch (m >>> 1) {
            case 0 -> Math.rint(a);
            case 2 -> Math.copySign(Math.floor(Math.abs(a) + 0.5), a);
            case 4 -> Math.ceil(a);
            case 8 -> Math.floor(a);
            default -> a;
          };
          c.put(d, toInteger(value, bits, unsigned) & mask(bits));
        }
        default -> throw c.unsupported(i);
      }
    } else throw c.unsupported(i);
  }

  private static long lane(ArmCpu c, int r, int index, int bits) {
    int pos = index * bits;
    return ((pos < 64 ? c.v[r] : c.hi[r]) >>> (pos & 63)) & mask(bits);
  }

  private static long replicate(long lane, int bits) {
    lane &= mask(bits);
    for (int n = bits; n < 64; n *= 2) lane |= lane << n;
    return lane;
  }

  private static void vector(ArmCpu c, int i) {
    int d = i & 31, n = i >>> 5 & 31, m = i >>> 16 & 31;
    boolean full = (i & 0x40000000) != 0;
    if ((i & 0x9ff80400) == 0x0f000400) {
      int mode = i >>> 12 & 15;
      boolean inv = (i & 0x20000000) != 0;
      int imm = n | (m & 7) << 5;
      long value;
      if (mode == 15) value = replicate(raw(immediate(imm), inv), inv ? 64 : 32);
      else if (mode == 14 && inv) {
        value = 0;
        for (int k = 0; k < 8; k++) if ((imm & (1 << k)) != 0) value |= 255L << (k * 8);
      } else if (mode == 14) value = replicate(imm, 8);
      else {
        int bits = mode >= 8 && mode <= 11 ? 16 : 32;
        int shift = mode >= 12 ? 8 << (mode & 1) : (mode >>> 1 & 3) * 8;
        value = replicate((long)imm << shift | (mode >= 12 ? mask(shift) : 0), bits);
        if (inv) value = ~value;
      }
      if (mode < 12 && (mode & 1) != 0) {
        c.v[d] = inv ? c.v[d] & value : c.v[d] | value;
        c.hi[d] = !full ? 0 : inv ? c.hi[d] & value : c.hi[d] | value;
      } else {
        c.v[d] = value;
        c.hi[d] = full ? value : 0;
      }
    } else if ((i & 0xbfe08400) == 0x2e000000) { // EXT
      int offset = (i >>> 11 & 15) * 8;
      if (!full && offset >= 64) throw c.unsupported(i);
      long lo = c.v[n], high = full ? c.hi[n] : c.v[m], next = c.v[m];
      if (offset >= 64) { lo = high; high = next; next = c.hi[m]; offset -= 64; }
      c.v[d] = offset == 0 ? lo : lo >>> offset | high << (64 - offset);
      c.hi[d] = !full ? 0 : offset == 0 ? high : high >>> offset | next << (64 - offset);
    } else lanes(c, i);
  }

  private static void insert(ArmCpu c, int r, int index, int bits, long value) {
    int offset = index * bits;
    long[] dest = offset >= 64 ? c.hi : c.v;
    dest[r] = (dest[r] & ~(mask(bits) << offset)) | ((value & mask(bits)) << offset);
  }

  private static void copy(ArmCpu c, int i) {
    int n = i >>> 5 & 31, d = i & 31, imm = i >>> 16 & 31;
    int shift = Integer.numberOfTrailingZeros(imm);
    if (shift > 3) throw c.unsupported(i);
    int bits = 8 << shift, index = imm >>> (shift + 1);
    boolean full = (i & (1 << 30)) != 0;
    int op = i >>> 11 & 15;
    if ((i & (1 << 29)) != 0) {
      insert(c, d, index, bits, lane(c, n, op >>> shift, bits));
    } else if ((i & (1 << 28)) != 0) {
      if (op != 0) throw c.unsupported(i);
      set(c, d, lane(c, n, index, bits));
    } else switch (op) {
      case 0, 1 -> {
        c.v[d] = replicate(op == 0 ? lane(c, n, index, bits) : c.reg(n), bits);
        c.hi[d] = full ? c.v[d] : 0;
      }
      case 3 -> insert(c, d, index, bits, c.reg(n));
      case 5, 7 -> {
        long result = lane(c, n, index, bits);
        if (op == 5) result = signed(result, bits);
        c.put(d, result & mask(full ? 64 : 32));
      }
      default -> throw c.unsupported(i);
    }
  }

  private static void shiftImmediate(ArmCpu c, int i) {
    int amount = i >>> 16 & 127, bits = Integer.highestOneBit(amount), op = i >>> 11 & 31;
    boolean full = (i & (1 << 30)) != 0, unsigned = (i & (1 << 29)) != 0;
    if (bits < 8 || bits == 64 && (op == 20 || op == 18)) throw c.unsupported(i);
    int n = i >>> 5 & 31, d = i & 31;
    int count = (op == 18 || op == 20 ? 64 : full ? 128 : 64) / bits;
    int width = op == 20 ? bits * 2 : bits;
    long low = 0, high = 0;
    for (int k = 0; k < count; k++) {
      long a = lane(c, n, (op == 20 && full ? count : 0) + k, op == 18 ? bits * 2 : bits);
      int right = 2 * bits - amount;
      long result = switch (op) {
        case 0 -> unsigned ? right == 64 ? 0 : a >>> right : signed(a, bits) >> Math.min(right, 63);
        case 10 -> {
          if (unsigned) throw c.unsupported(i);
          yield a << (amount - bits);
        }
        case 18 -> unsigned ? Math.min(mask(bits), a >>> right)
            : Math.max(-(1L << (bits - 1)), Math.min(mask(bits - 1), signed(a, bits * 2) >> right));
        case 20 -> (unsigned ? a : signed(a, bits)) << (amount - bits);
        default -> throw c.unsupported(i);
      } & mask(width);
      if (k * width < 64) low |= result << (k * width);
      else high |= result << (k * width);
    }
    if (op == 18 && full) c.hi[d] = low;
    else { c.v[d] = low; c.hi[d] = high; }
  }

  private static long bitwise(int op, long a, long b, long d) {
    return switch (op) {
      case 0 -> a & b;
      case 1 -> a & ~b;
      case 2 -> a | b;
      case 3 -> a | ~b;
      case 4 -> a ^ b;
      case 5 -> (a & d) | (b & ~d);
      case 6 -> (a & b) | (d & ~b);
      default -> (a & ~b) | (d & b);
    };
  }

  private static void lanes(ArmCpu c, int i) {
    if ((i & 0x8fe08400) == 0x0e000400) { copy(c, i); return; }
    if ((i & 0x9f800400) == 0x0f000400) { shiftImmediate(c, i); return; }
    int d = i & 31, n = i >>> 5 & 31, m = i >>> 16 & 31;
    boolean full = (i & 0x40000000) != 0, scalar = (i & 0x10000000) != 0;
    if ((i & 0xfffffc00) == 0x5ef1b800) { // ADDP Dd, Vn.2D
      set(c, d, c.v[n] + c.hi[n]);
      return;
    }
    int size = i >>> 22 & 3;
    int bits = 8 << size;
    int op = i & 0xaf20fc00;
    if (op == 0x0e201c00 || op == 0x2e201c00) {
      int kind = size + (i >>> 27 & 4);
      c.v[d] = bitwise(kind, c.v[n], c.v[m], c.v[d]);
      c.hi[d] = full ? bitwise(kind, c.hi[n], c.hi[m], c.hi[d]) : 0;
      return;
    }
    if ((i & 0xbffffc00) == 0x0e617800) { // FCVTL, FCVTL2
      long source = full ? c.hi[n] : c.v[n];
      c.v[d] = raw(fp(source, false), true);
      c.hi[d] = raw(fp(source >>> 32, false), true);
      return;
    }
    if ((i & 0xbffffc00) == 0x0e616800) { // FCVTN, FCVTN2
      long result = raw(fp(c.v[n], true), false) | raw(fp(c.hi[n], true), false) << 32;
      if (full) c.hi[d] = result;
      else set(c, d, result);
      return;
    }
    if ((i & 0xbf3ffc00) == 0x0e212800 && size < 3) { // XTN, XTN2
      long result = 0;
      for (int k = 0; k < 64 / bits; k++) result |= (lane(c, n, k, bits * 2) & mask(bits)) << (k * bits);
      if (full) c.hi[d] = result;
      else set(c, d, result);
      return;
    }
    // Indexed-element FMLA/FMLS/FMUL put their lane number in the L and H bits.
    int indexed = op & 0xaf00f400;
    if (indexed == 0x0f001000 || indexed == 0x0f005000 || indexed == 0x0f009000) op = indexed;
    boolean floating = switch (op) {
      case 0x0e20e400, 0x0e20d800, 0x0e20cc00, 0x0e20d400, 0x2e20dc00, 0x2e20fc00, 0x0e20f400, 0x0e20c400,
           0x2e20d800, 0x2e20e400, 0x0e20e800, 0x2e20f800, 0x2e20b800, 0x0e20b800 -> true;
      default -> false;
    };
    boolean reduce = (i & 0xbf3ffc00) == 0x0e31b800 || (i & 0xbf3ffc00) == 0x2e30a800;
    if (floating && !reduce) bits = (size & 1) == 0 ? 32 : 64;
    boolean wide = bits == 64;
    int count = scalar ? 1 : (full ? 128 : 64) / bits;
    long low = 0, high = 0;
    if (reduce) {
      for (int k = 0; k < count; k++) {
        long a = lane(c, n, k, bits);
        low = op == 0x0e20b800 ? low + a : Math.max(low, a);
      }
      set(c, d, low & mask(bits));
      return;
    }
    for (int k = 0; k < count; k++) {
      long a = lane(c, n, k, bits), b = lane(c, m, k, bits);
      long result = switch (op) {
        case 0x0e206400 -> Math.max(signed(a, bits), signed(b, bits));
        case 0x0e206c00 -> Math.min(signed(a, bits), signed(b, bits));
        case 0x2e206400 -> Long.compareUnsigned(a,b) > 0 ? a : b;
        case 0x2e206c00 -> Long.compareUnsigned(a,b) < 0 ? a : b;
        case 0x0e208400 -> a + b;
        case 0x2e208400 -> a - b;
        case 0x0e209c00 -> a * b;
        case 0x0e208c00 -> (a & b) != 0 ? -1 : 0;
        case 0x2e208c00 -> a == b ? -1 : 0;
        case 0x0e203400 -> signed(a, bits) > signed(b, bits) ? -1 : 0;
        case 0x2e203400 -> Long.compareUnsigned(a, b) > 0 ? -1 : 0;
        case 0x0e20a800 -> {
          if (m != 0) throw c.unsupported(i);
          yield signed(a, bits) < 0 ? -1 : 0;
        }
        case 0x2e205800 -> {
          if (m != 0 || size != 0) throw c.unsupported(i);
          yield ~a;
        }
        case 0x0e205800 -> {
          if (m != 0 || size != 0) throw c.unsupported(i);
          yield Long.bitCount(a);
        }
        case 0x2e204400 -> {
          int amount = (byte)b;
          yield Math.abs(amount) >= bits ? 0 : amount < 0 ? a >>> -amount : a << amount;
        }
        case 0x0e000000 -> { // TBL for one Q register
          if (size != 0) throw c.unsupported(i);
          yield b >= 16 ? 0 : lane(c, n, (int)b, 8);
        }
        case 0x0e001800, 0x0e005800 -> lane(c, k < count / 2 ? n : m, k * 2 % count + (i >>> 14 & 1), bits);
        case 0x0e002800, 0x0e006800 -> lane(c, k % 2 == 0 ? n : m, (k & ~1) + (i >>> 14 & 1), bits);
        case 0x0e003800, 0x0e007800 -> lane(c, k % 2 == 0 ? n : m, k / 2 + (i >>> 14 & 1) * (count / 2), bits);
        case 0x0e20e400 -> fp(a, wide) == fp(b, wide) ? -1 : 0;
        case 0x2e20e400 -> (size >= 2 ? fp(a, wide) > fp(b, wide) : fp(a, wide) >= fp(b, wide)) ? -1 : 0;
        case 0x0e20e800 -> {
          if (m != 0 || size < 2) throw c.unsupported(i);
          yield fp(a, wide) < 0 ? -1 : 0;
        }
        case 0x2e20f800 -> {
          if (m != 0 || size < 2) throw c.unsupported(i);
          yield a ^ (1L << (bits - 1));
        }
        case 0x0e20d800, 0x2e20d800 -> {
          if (m == 1 && size <= 1) yield fromInteger(a, bits, op == 0x2e20d800, wide);
          if (m != 0 || size < 2) throw c.unsupported(i);
          yield (op == 0x0e20d800 ? fp(a, wide) == 0 : fp(a, wide) <= 0) ? -1 : 0;
        }
        case 0x0e20b800, 0x2e20b800 -> {
          if (m != 1 || size < 2) throw c.unsupported(i);
          yield toInteger(fp(a, wide), bits, op == 0x2e20b800);
        }
        case 0x0e20cc00 -> fma(size >= 2 ? -fp(a, wide) : fp(a, wide), fp(b, wide),
            fp(lane(c, d, k, bits), wide), wide);
        case 0x0e20d400 -> raw(size >= 2 ? fp(a, wide) - fp(b, wide) : fp(a, wide) + fp(b, wide), wide);
        case 0x0e20f400, 0x0e20c400 -> { // FMAX/FMIN, FMAXNM/FMINNM
          double lhs = fp(a, wide), rhs = fp(b, wide);
          if (op == 0x0e20c400) {
            if (Double.isNaN(lhs)) yield b;
            if (Double.isNaN(rhs)) yield a;
          }
          yield raw(size >= 2 ? Math.min(lhs, rhs) : Math.max(lhs, rhs), wide);
        }
        case 0x2e20dc00 -> raw(fp(a, wide) * fp(b, wide), wide);
        case 0x2e20fc00 -> raw(fp(a, wide) / fp(b, wide), wide);
        case 0x0f001000, 0x0f005000, 0x0f009000 -> {
          if (bits < 32 || wide && (i & (1 << 21)) != 0) throw c.unsupported(i);
          int index = (i >>> 11 & 1) * (wide ? 1 : 2) + (i >>> 21 & 1);
          double factor = fp(lane(c, m, index, bits), wide);
          if (op == 0x0f009000) yield raw(fp(a, wide) * factor, wide);
          yield fma(fp(a, wide), op == 0x0f005000 ? -factor : factor, fp(lane(c, d, k, bits), wide), wide);
        }
        default -> throw c.unsupported(i);
      } & mask(bits);
      if (k * bits < 64) low |= result << (k * bits);
      else high |= result << (k * bits);
    }
    c.v[d] = low;
    c.hi[d] = high;
  }

  static void structure(ArmCpu c, int i) {
    int d = i & 31, n = i >>> 5 & 31, m = i >>> 16 & 31;
    int size = 1 << (i >>> 10 & 3);
    int bytes = (i & 0x40000000) == 0 ? 8 : 16;
    boolean load = (i & 0x400000) != 0;
    long start = c.x[n], at = start;
    if ((i & (1 << 24)) != 0) {
      int scale = i >>> 14 & 3;
      int registers = 1 + (i >>> 12 & 2) + (i >>> 21 & 1);
      if (scale == 3) { // LD1R ... LD4R
        if (!load || (i & 4096) != 0) throw c.unsupported(i);
        for (int k = 0; k < registers; k++, at += size) {
          int r = (d + k) & 31;
          c.v[r] = replicate(c.mem.read(at, size), size * 8);
          c.hi[r] = bytes == 16 ? c.v[r] : 0;
        }
      } else { // Single-lane loads and stores preserve every other lane.
        int index = (bytes == 16 ? 8 : 0) | (i >>> 10 & 7);
        if (scale == 1 && (index & 1) != 0 || scale == 2 && (index & 2) != 0) throw c.unsupported(i);
        if (scale == 2 && (index & 1) != 0) {
          if ((index & 4) != 0) throw c.unsupported(i);
          scale = 3;
        }
        size = 1 << scale;
        index >>>= scale;
        for (int k = 0; k < registers; k++, at += size) {
          int r = (d + k) & 31;
          if (load) insert(c, r, index, size * 8, c.mem.read(at, size));
          else c.mem.write(at, size, lane(c, r, index, size * 8));
        }
      }
    } else {
      int op = i >>> 12 & 15;
      int registers = switch (op) {
        case 0, 2 -> 4;
        case 4, 6 -> 3;
        case 8, 10 -> 2;
        case 7 -> 1;
        default -> throw c.unsupported(i);
      };
      int group = (op & 2) == 0 ? registers : 1;
      for (int j = 0; j < registers; j += group) {
        for (int k = 0; k < bytes / size; k++) {
          for (int l = 0; l < group; l++, at += size) {
            int r = (d + j + l) & 31;
            if (load) {
              insert(c, r, k, size * 8, c.mem.read(at, size));
              if (bytes == 8) c.hi[r] = 0;
            } else c.mem.write(at, size, lane(c, r, k, size * 8));
          }
        }
      }
    }
    if ((i & (1 << 23)) != 0) c.x[n] += m == 31 ? at - start : c.x[m];
  }
}
