package dev.apksim.art;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/** AAsset buffers live in the guest address space until AAsset_close. */
final class ArmAssets {
  private final ArmRuntime rt;
  private final Map<Long, Integer> open = new HashMap<>();
  private long manager;
  private Vm.Obj peer;

  ArmAssets(ArmRuntime rt) { this.rt = rt; }

  synchronized long call(String name, long[] x, ArmRuntime.State state) {
    ArmMemory mem = rt.mem;
    long a = x[0];
    if (name.equals("AAssetManager_fromJava")) {
      if (a != state.env || !(state.refs.ref(x[1]) instanceof Vm.Obj o)
          || !o.type.equals("Landroid/content/res/AssetManager;")) return 0;
      if (peer == null) {
        manager = mem.allocate(8);
        peer = o;
      }
      return manager;
    }
    if (name.equals("AAssetManager_open")) {
      if (a == 0 || a != manager || open.size() >= 1024) return 0;
      String path = mem.string(x[1], 4096);
      try (InputStream in = (InputStream) rt.vm.call(peer, "open", "(Ljava/lang/String;)Ljava/io/InputStream;", path)) {
        byte[] bytes = in.readAllBytes();
        long addr = bytes.length == 0 ? mem.allocate(1) : mem.allocateShared(bytes);
        open.put(addr, bytes.length);
        return addr;
      } catch (Vm.Thrown e) {
        if (!(e.value instanceof IOException)) throw e;
        return 0;
      } catch (IOException e) { return 0; }
    }
    Integer length = open.get(a);
    if (length == null) throw new IllegalArgumentException("invalid ARM64 asset");
    return switch (name) {
      case "AAsset_getLength", "AAsset_getLength64" -> length;
      case "AAsset_getBuffer" -> a;
      case "AAsset_isAllocated" -> 1;
      case "AAsset_close" -> { open.remove(a); mem.free(a); yield 0; }
      default -> throw new UnsupportedOperationException("ARM64 asset " + name);
    };
  }
}
