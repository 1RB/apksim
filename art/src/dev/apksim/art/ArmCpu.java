package dev.apksim.art;

import java.lang.invoke.VarHandle;

/**
 * One AArch64 call frame. The host never executes APK bytes. Instructions act on guest
 * registers and ArmMemory, with an explicit trap range for the loader and JNI bridge.
 * Decode in place to avoid a second copy of the APK's code or a growing translation cache.
 */
final class ArmCpu {
  interface Trap { void call(ArmCpu cpu, long address); }
  private static final long RETURN = 0x71fffffcL;
  // Very large native calls, e.g. deserializing a Dart isolate, can opt in to a larger budget.
  private static final long LIMIT = Math.max(1, Math.min(1_000_000_000L,
      Long.getLong("apksim.art.arm64.instructionLimit", 16_000_000L)));
  final ArmMemory mem;
  final long[] x = new long[32];  // x[31] holds SP. reg(31) reads ZR.
  final long[] v = new long[32], hi = new long[32];
  long tls, instructions;
  int flags;  // NZCV in bits 3:0
  private long pc, reservation;
  private int exclusiveBytes;
  private int fpcr, fpsr;

  ArmCpu(ArmMemory mem) { this.mem = mem; }

  void run(long address, Trap trap) {
    x[30] = RETURN;
    exclusiveBytes = 0;
    instructions = 0;
    for (pc = address; pc != RETURN;) {
      if (instructions >= LIMIT)
        throw new UnsupportedOperationException("ARM64 instruction limit at 0x" + Long.toHexString(pc));
      instructions++;
      if (pc >= 0x70000000L && pc < 0x71000000L && (pc & 3) == 0) {
        trap.call(this, pc);
        pc = x[30];
        continue;
      }
      int i = mem.fetch(pc);
      int group = (i >>> 25) & 15;
      switch (group) {
        case 8, 9 -> immediate(i);
        case 5, 13 -> register(i);
        case 10, 11 -> { pc = branch(i, trap); continue; }
        case 4, 6, 12, 14 -> memory(i);
        case 7, 15 -> ArmSimd.execute(this, i);
        default -> throw unsupported(i);
      }
      pc += 4;
    }
  }

  UnsupportedOperationException unsupported(int i) {
    return new UnsupportedOperationException("ARM64 instruction 0x%08x at 0x%x".formatted(i, pc));
  }

  long reg(int n) { return n == 31 ? 0 : x[n]; }
  void put(int n, long value) { if (n != 31) x[n] = value; }
  static long mask(int bits) { return -1L >>> (64 - bits); }
  static long signed(long a, int bits) { return a << (64 - bits) >> (64 - bits); }
  private static int width(int i) { return i < 0 ? 64 : 32; }
  private static int rn(int i) { return (i >>> 5) & 31; }
  private static int rm(int i) { return (i >>> 16) & 31; }
  private static int ra(int i) { return (i >>> 10) & 31; }

  boolean cond(int c) {
    boolean yes = switch (c >>> 1) {
      case 0 -> (flags & 4) != 0; // EQ
      case 1 -> (flags & 2) != 0; // CS
      case 2 -> (flags & 8) != 0; // MI
      case 3 -> (flags & 1) != 0; // VS
      case 4 -> (flags & 6) == 2; // HI
      case 5 -> ((flags ^ (flags >>> 3)) & 1) == 0; // GE
      case 6 -> (flags & 4) == 0 && ((flags ^ (flags >>> 3)) & 1) == 0; // GT
      default -> true;
    };
    return c == 15 || ((c & 1) == 0) == yes;
  }

  private long branch(int i, Trap trap) {
    long next = pc + 4;
    if ((i & 0x7c000000) == 0x14000000) { // B, BL
      if (i < 0) x[30] = next;
      return pc + (i << 6 >> 4);
    }
    if ((i & 0xff000010) == 0x54000000)
      return cond(i & 15) ? pc + (i << 8 >> 13 << 2) : next;
    if ((i & 0x7e000000) == 0x34000000) { // CBZ/CBNZ
      boolean set = (reg(i & 31) & mask(width(i))) != 0;
      return set == ((i & (1 << 24)) != 0) ? pc + (i << 8 >> 13 << 2) : next;
    }
    if ((i & 0x7e000000) == 0x36000000) { // TBZ/TBNZ
      int bit = (i >>> 26 & 32) | (i >>> 19 & 31);
      return ((reg(i & 31) >>> bit) & 1) == (i >>> 24 & 1) ? pc + (i << 13 >> 18 << 2) : next;
    }
    switch (i & 0xfffffc1f) {
      case 0xd61f0000, 0xd65f0000 -> { return reg(rn(i)); } // BR, RET
      case 0xd63f0000 -> {
        long target = reg(rn(i));
        x[30] = next;
        return target;
      }
    }
    // Architectural hints (including BTI and PAC hints) do not affect this virtual CPU.
    if ((i & 0xfffff01f) == 0xd503201f) return next;
    if ((i & 0xfffff0ff) == 0xd503305f) { exclusiveBytes = 0; return next; } // CLREX
    if ((i & 0xfffff09f) == 0xd503309f) { VarHandle.fullFence(); return next; }
    if ((i & 0xffe0001f) == 0xd4000001) { trap.call(this, 0x70fffff0L); return next; } // SVC
    int d = i & 31;
    switch (i & ~31) {
      case 0xd53bd040 -> put(d, tls);
      case 0xd53b0020 -> put(d, 0x8444c004L); // CTR_EL0, 64-byte cache lines
      case 0xd53be000 -> put(d, 1_000_000_000L);
      case 0xd53be040 -> put(d, System.nanoTime());
      case 0xd53b4200 -> put(d, (long)flags << 28);
      case 0xd51b4200 -> flags = (int)(reg(d) >>> 28) & 15;
      case 0xd53b4400 -> put(d, fpcr);
      case 0xd51b4400 -> fpcr = (int)reg(d);
      case 0xd53b4420 -> put(d, fpsr);
      case 0xd51b4420 -> fpsr = (int)reg(d);
      case 0xd50b7b20, 0xd50b7520 -> {} // DC CVAU, IC IVAU (no instruction cache)
      default -> throw unsupported(i);
    }
    return next;
  }

  private static int nz(long result, int bits) {
    return result == 0 ? 4 : (int)(result >>> (bits - 1)) << 3;
  }

  // ADD, SUB, ADC, SBC and conditional compares share the same AddWithCarry operation.
  private long add(int i, long a, long b, int carry) {
    int bits = width(i);
    long mask = mask(bits);
    a &= mask;
    b = (i & (1 << 30)) == 0 ? b & mask : ~b & mask;
    long result = (a + b + carry) & mask;
    if ((i & (1 << 29)) != 0) {
      boolean c = Long.compareUnsigned(result, a) < 0 || (carry != 0 && result == a);
      long overflow = (a ^ result) & (b ^ result);
      flags = nz(result, bits) | (c ? 2 : 0) | (int)((overflow >>> (bits - 1)) & 1);
    }
    return result;
  }

  private void addSp(int i, long b, boolean sp) {
    long a = sp ? x[rn(i)] : reg(rn(i));
    long result = add(i, a, b, i >>> 30 & 1);
    if (sp && (i & (1 << 29)) == 0) x[i & 31] = result;
    else put(i & 31, result);
  }

  private void logical(int i, long b, boolean sp) {
    long a = reg(rn(i));
    int op = i >>> 29 & 3;
    long result = switch (op) {
      case 1 -> a | b;
      case 2 -> a ^ b;
      default -> a & b;
    } & mask(width(i));
    if (op == 3) flags = nz(result, width(i));
    if (sp && op != 3) x[i & 31] = result;
    else put(i & 31, result);
  }

  private static long rotate(long value, int amount, int bits) {
    value &= mask(bits);
    return (value >>> amount | value << (bits - amount)) & mask(bits);
  }

  private static long extend(long value, int type) {
    int bits = 8 << (type & 3);
    return type < 4 ? value & mask(bits) : signed(value, bits);
  }

  private void immediate(int i) {
    int d = i & 31, bits = width(i), op = i >>> 29 & 3;
    int r = i >>> 16 & 63, s = i >>> 10 & 63, n = (i >>> 22 & 1);
    long a = reg(rn(i));
    switch (i >>> 23 & 7) {
      case 0, 1 -> { // ADR and ADRP split a signed 21-bit displacement around the opcode
        long delta = ((long)(i << 8 >> 13) << 2) | op;
        put(d, i < 0 ? (pc & ~4095L) + (delta << 12) : pc + delta);
      }
      case 2 -> addSp(i, (i >>> 10 & 4095) << (12 * n), true);
      case 4 -> {
        int len = 31 - Integer.numberOfLeadingZeros(n << 6 | (~s & 63));
        if (len < 1 || (1 << len) > bits) throw unsupported(i);
        int size = 1 << len;
        int ones = (s & (size - 1)) + 1;
        if (ones == size) throw unsupported(i);
        long value = rotate(mask(ones), r & (size - 1), size);
        for (int step = size; step < bits; step *= 2) value |= value << step;
        logical(i, value, true);
      }
      case 5 -> {
        int shift = (i >>> 21 & 3) * 16;
        if (shift >= bits || op == 1) throw unsupported(i);
        long value = (long)(i >>> 5 & 65535) << shift;
        if (op == 0) value = ~value;
        if (op == 3) value |= reg(d) & ~(65535L << shift);
        put(d, value & mask(bits));
      }
      case 6 -> { // SBFM, BFM, UBFM including shift, extend and insertion aliases
        if (op == 3 || n != (i >>> 31) || r >= bits || s >= bits) throw unsupported(i);
        int offset = s < r ? bits - r : 0;
        int count = s < r ? s + 1 : s - r + 1;
        long field = (s < r ? a : a >>> r) & mask(count);
        if (op == 0) field = signed(field, count);
        long result = field << offset;
        if (op == 1) result |= reg(d) & ~(mask(count) << offset);
        put(d, result & mask(bits));
      }
      case 7 -> {
        if (n != (i >>> 31) || s >= bits || op != 0 || (i & (1 << 21)) != 0) throw unsupported(i);
        long result = reg(rm(i)) >>> s;
        if (s != 0) result |= a << (bits - s);
        put(d, result & mask(bits));
      }
      default -> throw unsupported(i);
    }
  }

  private void register(int i) {
    int d = i & 31, bits = width(i), shift = i >>> 10 & 63;
    long a = reg(rn(i)) & mask(bits), b = reg(rm(i)) & mask(bits);
    boolean negate = (i & (1 << 30)) != 0;
    if ((i & 0x10000000) == 0) { // shifted logical/add, extended add
      boolean sum = (i & (1 << 24)) != 0;
      boolean extra = (i & (1 << 21)) != 0;
      int type = i >>> 22 & 3;
      if (sum && extra) {
        if (type != 0 || (shift & 7) > 4) throw unsupported(i);
        addSp(i, extend(reg(rm(i)), shift >>> 3) << (shift & 7), true);
        return;
      }
      if (shift >= bits || (sum && type == 3)) throw unsupported(i);
      long operand = switch (type) {
        case 0 -> b << shift;
        case 1 -> b >>> shift;
        case 2 -> signed(b, bits) >> shift;
        default -> rotate(b, shift, bits);
      };
      if (sum) addSp(i, operand, false);
      else logical(i, extra ? ~operand : operand, false);
      return;
    }
    long value;
    if ((i & 0x1fe0fc00) == 0x1a000000) {
      value = add(i, a, b, flags >>> 1 & 1);
    } else if ((i & 0x3fe00410) == 0x3a400000) { // CCMP, CCMN
      if (cond(i >>> 12 & 15)) add(i, a, (i & 2048) != 0 ? rm(i) : b, negate ? 1 : 0);
      else flags = i & 15;
      return;
    } else if ((i & 0x3fe00800) == 0x1a800000) {
      value = cond(i >>> 12 & 15) ? a : (negate ? ~b : b) + (shift & 1);
    } else if ((i & 0x7f000000) == 0x1b000000) {
      long acc = reg(ra(i));
      boolean sub = (i & 32768) != 0;
      value = switch (i >>> 21 & 7) {
        case 0 -> sub ? acc - a * b : acc + a * b;
        case 1, 5 -> {
          if (bits != 64) throw unsupported(i);
          long p = signedProduct(i) ? (long)(int)a * (int)b : (a & 0xffffffffL) * (b & 0xffffffffL);
          yield sub ? acc - p : acc + p;
        }
        case 2, 6 -> {
          if (bits != 64 || ra(i) != 31 || sub) throw unsupported(i);
          long product = Math.multiplyHigh(a, b);
          if (!signedProduct(i)) product += (a < 0 ? b : 0) + (b < 0 ? a : 0);
          yield product;
        }
        default -> throw unsupported(i);
      };
    } else if ((i & 0x7fe00000) == 0x1ac00000) {
      int amount = (int)b & (bits - 1);
      value = switch (shift) {
        case 2 -> b == 0 ? 0 : Long.divideUnsigned(a, b);
        case 3 -> b == 0 ? 0 : signed(a, bits) / signed(b, bits);
        case 8 -> a << amount;
        case 9 -> a >>> amount;
        case 10 -> signed(a, bits) >> amount;
        case 11 -> rotate(a, amount, bits);
        default -> throw unsupported(i);
      };
    } else if ((i & 0x7fff0000) == 0x5ac00000) {
      value = switch (shift) {
        case 0 -> Long.reverse(a) >>> (64 - bits);
        case 1 -> (a & 0x00ff00ff00ff00ffL) << 8 | (a >>> 8 & 0x00ff00ff00ff00ffL);
        case 2 -> Long.rotateLeft(Long.reverseBytes(a), 32);
        case 3 -> Long.reverseBytes(a);
        case 4 -> Long.numberOfLeadingZeros(a) - (64 - bits);
        case 5 -> {
          long extended = signed(a, bits);
          yield Long.numberOfLeadingZeros(extended < 0 ? ~extended : extended) - (65 - bits);
        }
        default -> throw unsupported(i);
      };
    } else throw unsupported(i);
    put(d, value & mask(bits));
  }

  private static boolean signedProduct(int i) { return (i & (1 << 23)) == 0; }

  private void transfer(int d, long address, int size, boolean vector, boolean load, int signBits) {
    if (vector) {
      if (load) {
        v[d] = mem.read(address, Math.min(8, size));
        hi[d] = size == 16 ? mem.read(address + 8, 8) : 0;
      } else {
        mem.write(address, Math.min(8, size), v[d]);
        if (size == 16) mem.write(address + 8, 8, hi[d]);
      }
    } else if (load) {
      long value = mem.read(address, size);
      put(d, signBits == 0 ? value : signed(value, size * 8) & mask(signBits));
    } else mem.write(address, size, reg(d));
  }

  private void memory(int i) {
    int d = i & 31, n = rn(i), sz = i >>> 30;
    int op = i >>> 22 & 3;
    boolean vector = (i & (1 << 26)) != 0;
    if ((i & 0x3b000000) == 0x18000000) { // literal
      if (sz == 3) {
        if (vector) throw unsupported(i);
        return; // PRFM
      }
      long address = pc + (i << 8 >> 13 << 2);
      boolean sign = !vector && sz == 2;
      transfer(d, address, sign ? 4 : 4 << sz, vector, true, sign ? 64 : 0);
    } else if ((i & 0x3a000000) == 0x28000000) { // pair
      int mode = i >>> 23 & 3;
      boolean load = (op & 1) != 0, sign = !vector && sz == 1;
      if (sz == 3 || sign && !load) throw unsupported(i);
      int size = vector ? 4 << sz : sz == 2 ? 8 : 4;
      long delta = (i << 10 >> 25) * size;
      long address = x[n] + (mode == 1 ? 0 : delta);
      transfer(d, address, size, vector, load, sign ? 64 : 0);
      transfer(ra(i), address + size, size, vector, load, sign ? 64 : 0);
      if ((mode & 1) != 0) x[n] += delta;
    } else if ((i & 0x3f000000) == 0x08000000) {
      exclusive(i, x[n], 1 << sz);
    } else if ((i & 0x3f200c00) == 0x38200000) {
      atomic(i, x[n], 1 << sz);
    } else if ((i & 0x3a000000) == 0x38000000) {
      boolean sign = !vector && op >= 2;
      if (sign && sz == 3 && op == 2) return; // PRFM
      if (sign && (sz == 3 || op == 3 && sz == 2)) throw unsupported(i);
      if (vector && op >= 2) {
        if (sz != 0) throw unsupported(i);
        sz = 4;
      }
      long offset;
      int mode = 0;
      if ((i & (1 << 24)) != 0) offset = (i >>> 10 & 4095) << sz;
      else if ((i & (1 << 21)) != 0) {
        int type = i >>> 13 & 7;
        if ((i & 3072) != 2048 || (type & 2) == 0) throw unsupported(i);
        offset = extend(reg(rm(i)), type) << ((i & 4096) != 0 ? sz : 0);
      } else {
        mode = i >>> 10 & 3;
        offset = i << 11 >> 23;
      }
      long address = x[n] + (mode == 1 ? 0 : offset);
      transfer(d, address, 1 << sz, vector, sign || (op & 1) != 0, sign ? (op == 2 ? 64 : 32) : 0);
      if ((mode & 1) != 0) x[n] += offset;
    } else if ((i & 0xbe000000) == 0x0c000000) ArmSimd.structure(this, i);
    else throw unsupported(i);
  }

  private long exclusiveAddress;

  // The shared ArmMemory monitor supplies acquire/release ordering. A write to any
  // address can conservatively invalidate an LDXR reservation, even an ABA change.
  private void exclusive(int i, long address, int size) {
    int d = i & 31, s = rm(i), t = ra(i);
    boolean ordered = (i & (1 << 23)) != 0, load = (i & (1 << 22)) != 0, pair = (i & (1 << 21)) != 0;
    synchronized (mem) {
      if (ordered && pair) { // CAS, CASA, CASL, CASAL
        if (t != 31) throw unsupported(i);
        long old = mem.read(address, size);
        if ((reg(s) & mask(8 * size)) == old) mem.write(address, size, reg(d));
        put(s, old);
        return;
      }
      if (pair && size < 4 || !pair && t != 31 || (load || ordered) && s != 31) throw unsupported(i);
      int bytes = pair ? size * 2 : size;
      if (load) {
        put(d, mem.read(address, size));
        if (pair) put(t, mem.read(address + size, size));
        if (!ordered) {
          exclusiveAddress = address;
          exclusiveBytes = bytes;
          reservation = mem.writes;
        }
      } else {
        boolean valid = exclusiveAddress == address && exclusiveBytes == bytes && mem.writes == reservation;
        if (ordered || valid) {
          mem.write(address, size, reg(d));
          if (pair) mem.write(address + size, size, reg(t));
        }
        if (!ordered) {
          put(s, valid ? 0 : 1);
          exclusiveBytes = 0;
        }
      }
    }
  }

  private void atomic(int i, long address, int size) {
    int op = i >>> 12 & 15, bits = size * 8;
    long operand = reg(rm(i)) & mask(bits);
    synchronized (mem) {
      long old = mem.read(address, size);
      long result = switch (op) {
        case 0 -> old + operand;
        case 1 -> old & ~operand;
        case 2 -> old ^ operand;
        case 3 -> old | operand;
        case 4 -> Math.max(signed(old, bits), signed(operand, bits));
        case 5 -> Math.min(signed(old, bits), signed(operand, bits));
        case 6 -> Long.compareUnsigned(old, operand) >= 0 ? old : operand;
        case 7 -> Long.compareUnsigned(old, operand) <= 0 ? old : operand;
        case 8 -> operand;
        case 12 -> old; // LDAPR
        default -> throw unsupported(i);
      };
      if (op != 12) mem.write(address, size, result);
      put(i & 31, old);
    }
  }
}
