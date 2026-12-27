package dev.apksim.art;

import java.nio.file.Path;
import java.util.List;

/** Guest JNI table tests independent of a host JNI installation or compiler. */
public final class ArmJniTest {
  private static void check(boolean ok) {
    if (!ok) throw new AssertionError();
  }

  private static void invalid(Runnable call) {
    try { call.run(); } catch (IllegalArgumentException expected) { return; }
    throw new AssertionError("JNI accepted a stale reference or invalid local frame");
  }

  public static void main(String[] args) throws Exception {
    Path apk = Path.of("testapks/arm64-fixture/arm64-fixture.apk");
    Vm vm = new Vm(List.of(), "test.jni");
    vm.natives.enable(apk, true);
    ArmRuntime rt = vm.natives.armRuntime();
    ArmCpu cpu = new ArmCpu(rt.mem);
    ArmJni.Refs refs = rt.jni.new Refs();
    int before = rt.mem.used();
    int outer = refs.push();
    invalid(() -> rt.jni.call(20, cpu, refs));
    java.nio.ByteBuffer message = java.nio.ByteBuffer.allocateDirect(8);
    message.put((byte) 57);
    cpu.x[1] = refs.local(message);
    long mapped = rt.jni.call(230, cpu, refs);
    check(rt.jni.call(230, cpu, refs) == mapped && rt.jni.call(231, cpu, refs) == 8);
    check(rt.mem.read(mapped, 1) == 57);
    rt.mem.write(mapped, 1, 42);
    refs.pop(outer);
    check(message.position() == 1 && message.get(0) == 42);
    check(rt.mem.used() == before);
    outer = refs.push();
    long owned = cpu.x[1] = rt.mem.allocate(16);
    rt.mem.write(owned, 1, 34);
    cpu.x[2] = 16;
    cpu.x[1] = rt.jni.call(229, cpu, refs);
    java.nio.ByteBuffer received = (java.nio.ByteBuffer) refs.ref(cpu.x[1]);
    check(received.isDirect() && received.get(0) == 34);
    check(rt.jni.call(230, cpu, refs) == owned && rt.jni.call(231, cpu, refs) == 16);
    received.put(4, (byte) 85);
    refs.pop(outer);
    check(rt.mem.read(owned + 4, 1) == 85);
    rt.mem.free(owned);
    cpu.x[2] = 0;
    outer = refs.push();
    String value = "a\0\u00e9\u6c34\ud83d\ude80";
    long string = refs.local(value);
    cpu.x[1] = string;
    check(rt.jni.call(168, cpu, refs) == 14);
    long buffer = rt.jni.call(169, cpu, refs);
    cpu.x[1] = buffer;
    long decoded = rt.jni.call(167, cpu, refs);
    check(refs.ref(decoded).equals(value));
    cpu.x[1] = string;
    cpu.x[2] = buffer;
    rt.jni.call(170, cpu, refs);
    check(rt.mem.used() == before);

    cpu.x[1] = 4;
    rt.jni.call(19, cpu, refs);
    long inner = refs.local(value);
    cpu.x[1] = inner;
    long kept = rt.jni.call(20, cpu, refs);
    invalid(() -> refs.ref(inner));
    check(refs.ref(kept) == value);
    cpu.x[1] = kept;
    long global = rt.jni.call(21, cpu, refs);
    refs.pop(outer);
    invalid(() -> refs.ref(kept));
    check(refs.ref(global) == value);
    cpu.x[1] = global;
    long weak = rt.jni.call(226, cpu, refs);
    cpu.x[1] = weak;
    check(rt.jni.call(232, cpu, refs) == 3);
    check(refs.ref(weak) == value);
    rt.jni.call(227, cpu, refs);
    invalid(() -> refs.ref(weak));
    cpu.x[1] = global;
    rt.jni.call(22, cpu, refs);
    invalid(() -> refs.ref(global));

    // Even a failed call must release temporary storage and allow orderly VM teardown.
    try {
      rt.function(ArmRuntime.JNI + 20 * 4);
      throw new AssertionError("missing frame");
    } catch (IllegalArgumentException expected) {
      check(expected.getMessage().contains("PopLocalFrame"));
    }
    check(rt.function(ArmRuntime.JNI + 4 * 4) == 0x10006);
    vm.threads.close();
    check(rt.mem.used() == before);
    ArmLibcTest.run(apk);
    System.out.println("ARM64 JNI checks passed");
  }
}
