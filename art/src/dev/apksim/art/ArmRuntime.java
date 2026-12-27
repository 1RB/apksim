package dev.apksim.art;

import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.LongAdder;

/** A VM-local Android/AArch64 ABI. All registers, addresses, ELF data and handles are guest values. */
final class ArmRuntime {
  static final long JNI = 0x70000000L, JAVA_VM = JNI + 0x1000, IMPORTS = JNI + 0x2000, SVC = 0x70fffff0L;
  static final int STACK = 256 << 10, TLS = 64 << 10;
  final Vm vm;
  final ArmMemory mem = new ArmMemory();
  final ArmElf elf;
  final ArmLibc libc;
  final ArmJni jni;
  final long javaVM, envTable;
  private final Map<String, Long> registered = new ConcurrentHashMap<>();
  // Registrations in a failed JNI_OnLoad must not escape. Nested loads commit independently.
  private final ThreadLocal<Map<String, Long>> initializing = new ThreadLocal<>();
  private final Map<String, Long> exports = new ConcurrentHashMap<>();
  private final List<Long> roots = new CopyOnWriteArrayList<>();
  private final Set<String> loaded = new HashSet<>(), loading = new HashSet<>();
  private final Set<String> rejected = new HashSet<>();
  private final Map<String, Long> traps = new HashMap<>();
  private final Map<Long, String> imports = new ConcurrentHashMap<>();
  private final LongAdder instructions = new LongAdder(), calls = new LongAdder();
  private final ThreadLocal<State> threads = new ThreadLocal<>();
  private final java.util.concurrent.atomic.AtomicLong threadIds = new java.util.concurrent.atomic.AtomicLong(0x100000000L);

  final class State {
    final long tls = mem.allocate(TLS + STACK);
    // Handles outlive native stacks until pthread_join or pthread_detach.
    final long threadId = threadIds.incrementAndGet();
    final long env = tls + 128;
    final ArmJni.Refs refs = jni.new Refs();
    ArmCpu current;
    final Map<Integer, Long> specific = new HashMap<>();
    long locale = -1; // LC_GLOBAL_LOCALE
    long dlerror;
    long signalMask;
    int depth;
    State() {
      mem.write(tls, 8, tls);
      mem.write(tls + 40, 8, 0x4b3c3a260079c100L); // Bionic TLS_SLOT_STACK_GUARD
      mem.write(env, 8, envTable);
    }
  }

  ArmRuntime(Vm vm, Path apk) {
    this.vm = vm;
    envTable = table(JNI, 234);
    javaVM = mem.allocate(8);
    mem.write(javaVM, 8, table(JAVA_VM, 8));
    jni = new ArmJni(this);
    libc = new ArmLibc(this);
    elf = new ArmElf(mem, apk, this::resolve, address -> execute(address, false, null, null));
  }

  String stats() {
    return " arm64Calls=" + calls.sum() + " arm64Instructions=" + instructions.sum() + " arm64Bytes=" + mem.used();
  }

  void attach(State state) { threads.set(state); }

  void detach() {
    State s = threads.get();
    if (s != null) {
      libc.looper.detach(s.tls);
      mem.free(s.tls);
      threads.remove();
    }
  }

  private long table(long address, int count) {
    long table = mem.allocate(count * 8);
    for (int i = 3; i < count; i++) mem.write(table + 8L * i, 8, address + i * 4L);
    return table;
  }

  // A missing library function may only be used in a feature the app never enters.
  // Give it a diagnostic trap. No fallback to the host C library or kernel.
  private long resolve(String name) {
    synchronized (traps) {
      return traps.computeIfAbsent(name, n -> {
        long data = libc.dataSymbol(n);
        if (data != 0) return data;
        long address = IMPORTS + 4L * traps.size();
        if (address >= SVC) throw new UnsatisfiedLinkError("ARM64 import limit");
        imports.put(address, n);
        return address;
      });
    }
  }

  private void trap(ArmCpu cpu, long pc) {
    State s = threads.get();
    if (pc == SVC) cpu.x[0] = libc.syscall(cpu.x[8], cpu.x[0], cpu.x[1], cpu.x[2]);
    else if (pc >= IMPORTS) {
      String name = imports.get(pc);
      if (name == null) throw new UnsupportedOperationException("invalid ARM64 trap " + pc);
      cpu.x[0] = libc.call(name, cpu, s);
    } else if (pc >= JAVA_VM) {
      cpu.x[0] = switch ((int) (pc - JAVA_VM) / 4) {
        case 4, 6, 7 -> { mem.write(cpu.x[1], 8, s.env); yield 0; }
        case 5 -> 0;
        default -> throw new UnsupportedOperationException("ARM64 JavaVM slot " + (pc - JAVA_VM) / 4);
      };
    } else {
      try {
        cpu.x[0] = jni.call((int) (pc - JNI) / 4, cpu, s.refs);
      } catch (Vm.Thrown thrown) {
        s.refs.pending = thrown;
        cpu.x[0] = 0;
      }
    }
  }

  void register(Map<String, Long> methods) {
    Map<String, Long> pending = initializing.get();
    (pending == null ? registered : pending).putAll(methods);
  }

  void unregister(String owner) {
    Map<String, Long> pending = initializing.get();
    if (pending == null) registered.keySet().removeIf(k -> k.startsWith(owner));
    else {
      pending.keySet().removeIf(k -> k.startsWith(owner));
      for (String key : registered.keySet()) if (key.startsWith(owner)) pending.put(key, 0L);
    }
  }

  synchronized void load(String name) {
    if (!name.matches("[a-zA-Z0-9_+-][a-zA-Z0-9._+-]{0,199}")) throw new UnsatisfiedLinkError("invalid ARM64 library name");
    if (rejected.contains(name)) throw new UnsatisfiedLinkError("ARM64 JNI_OnLoad previously failed for " + name);
    if (loaded.contains(name) || !loading.add(name)) return;
    try {
      long module = elf.load(name);
      long init = elf.symbol(module, "JNI_OnLoad");
      // During OnLoad the library's exports and registrations can already be called.
      roots.add(module);
      boolean done = false;
      try {
        if (init != 0) {
          Map<String, Long> outer = initializing.get(), pending = new HashMap<>();
          initializing.set(pending);
          try {
            int version = (int) execute(init, true, null, null);
            if (version != 0x10002 && version != 0x10004 && version != 0x10006)
              throw new UnsatisfiedLinkError("ARM64 JNI_OnLoad returned " + version + " for " + name);
            pending.forEach((key, fn) -> {
              if (fn == 0) registered.remove(key);
              else registered.put(key, fn);
            });
          } finally {
            if (outer == null) initializing.remove();
            else initializing.set(outer);
          }
        }
        loaded.add(name);
        done = true;
      } finally {
        if (!done) {
          rejected.add(name);
          roots.remove(Long.valueOf(module));
          exports.clear();
        }
      }
    } finally {
      loading.remove(name);
    }
  }

  private static String mangle(String input) {
    StringBuilder out = new StringBuilder();
    for (int i = 0; i < input.length(); i++) {
      char c = input.charAt(i);
      if (c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9') out.append(c);
      else out.append(switch (c) {
        case '/' -> "_";
        case '_' -> "_1";
        case ';' -> "_2";
        case '[' -> "_3";
        default -> "_0" + HexFormat.of().toHexDigits(c);
      });
    }
    return out.toString();
  }

  private long lookup(String owner, String key) {
    int p = key.indexOf('(');
    String symbol = "Java_" + mangle(owner.substring(1, owner.length() - 1)) + "_" + mangle(key.substring(0, p));
    String full = symbol + "__" + mangle(key.substring(p + 1, key.indexOf(')')));
    for (long module : roots) {
      long target = elf.symbol(module, symbol);
      if (target == 0) target = elf.symbol(module, full);
      if (target != 0) return target;
    }
    throw new UnsatisfiedLinkError("ARM64 native method not found: " + owner + "." + key);
  }

  Object invoke(String owner, String key, int flags, Object[] words) {
    String id = owner + key;
    Map<String, Long> pending = initializing.get();
    Long address = pending == null ? null : pending.get(id);
    if (address == null) address = registered.get(id);
    if (address == null || address == 0) address = exports.computeIfAbsent(id, ignored -> lookup(owner, key));
    Object receiver = Modifier.isStatic(flags) ? vm.classObject(owner) : null;
    calls.increment();
    return execute(address, false, new Call(receiver, key.substring(key.indexOf('('))), words);
  }

  private record Call(Object type, String signature) {}

  long function(long address, long... args) {
    if (args.length > 8) throw new IllegalArgumentException("too many ARM64 register arguments");
    return (long) execute(address, false, null, null, args);
  }

  private Object execute(long address, boolean onLoad, Call method, Object[] words, long... args) {
    State state = threads.get();
    if (state == null) { state = new State(); threads.set(state); }
    ArmCpu parent = state.current;
    ArmCpu cpu = new ArmCpu(mem);
    if (state.depth >= 32) throw new UnsupportedOperationException("ARM64 callback depth exceeded");
    long top = parent == null ? state.tls + TLS + STACK : parent.x[31];
    if (top < state.tls + TLS + 4096 || top > state.tls + TLS + STACK)
      throw new UnsupportedOperationException("ARM64 stack exhausted");
    cpu.x[31] = top;
    cpu.tls = state.tls;
    elf.initTls(cpu.tls);
    ArmJni.Refs refs = state.refs;
    int outerFrame = refs.callFrame;
    int mark = refs.push();
    refs.callFrame = mark;
    state.current = cpu;
    state.depth++;
    Vm.Thrown previous = refs.pending;
    refs.pending = null;
    try {
      if (onLoad) cpu.x[0] = javaVM;
      else if (method == null) System.arraycopy(args, 0, cpu.x, 0, args.length);
      if (method != null) {
        cpu.x[0] = state.env;
        cpu.x[1] = refs.local(method.type != null ? method.type : words[0]);
        // AAPCS64 allocates GP and FP registers independently, then spills in argument order.
        int gp = 2, fp = 0, spill = 0, word = method.type == null ? 1 : 0;
        cpu.x[31] -= (words.length * 8L + 15) & ~15L;
        for (String type : ArmJni.params(method.signature)) {
          long bits = refs.bits(type, words[word]);
          word += Vm.wide(type) ? 2 : 1;
          boolean vector = type.equals("D") || type.equals("F");
          if (vector && fp < 8) cpu.v[fp++] = bits;
          else if (!vector && gp < 8) cpu.x[gp++] = bits;
          else mem.write(cpu.x[31] + 8L * spill++, 8, bits);
        }
      }
      cpu.run(address, this::trap);
      if (refs.pending != null) throw refs.pending;
      if (onLoad) return (int) cpu.x[0];
      if (method == null) return cpu.x[0];
      String ret = method.signature.substring(method.signature.indexOf(')') + 1);
      return refs.value(ret, ret.equals("F") || ret.equals("D") ? cpu.v[0] : cpu.x[0]);
    } finally {
      instructions.add(cpu.instructions);
      refs.pending = previous;
      refs.pop(mark);
      refs.callFrame = outerFrame;
      state.current = parent;
      state.depth--;
    }
  }
}
