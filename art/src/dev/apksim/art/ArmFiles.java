package dev.apksim.art;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** Bionic directory descriptors and read-only streams backed by this VM's private GuestFiles. */
final class ArmFiles {
  // Guest process metadata only. Never inspect the host JVM's /proc entries.
  private static final byte[] EXECUTABLE = "/system/bin/app_process64".getBytes(StandardCharsets.UTF_8);
  private final ArmRuntime rt;
  private final ArmMemory mem;
  private final Map<Long, Vm.Obj> inputs = new ConcurrentHashMap<>();
  private final Map<Long, Directory> directories = new ConcurrentHashMap<>();
  private final Map<Integer, String> dirFds = new ConcurrentHashMap<>();
  private final AtomicInteger nextDir = new AtomicInteger(0x20000000);

  private static final class Directory {
    final String[] names;
    int index;
    Directory(String[] names) { this.names = names; }
  }

  ArmFiles(ArmRuntime rt) { this.rt = rt; mem = rt.mem; }

  boolean close(int fd) { return dirFds.remove(fd) != null; }

  long call(String name, ArmCpu cpu) {
    long[] x = cpu.x;
    long a = x[0], b = x[1], c = x[2];
    switch (name) {
      case "readlink": case "__readlink_chk": case "readlinkat": {
        if (name.equals("readlinkat")) { a = b; b = c; c = x[3]; }
        if (name.equals("__readlink_chk") && Long.compareUnsigned(c, x[3]) > 0)
          throw new IllegalArgumentException("ARM64 readlink exceeds buffer");
        if (c <= 0) { mem.write(cpu.tls + 96, 4, 22); return -1; }
        String path = mem.string(a, 1024);
        if (!path.equals("/proc/self/exe")) {
          boolean exists = (int) rt.vm.call(rt.vm.storage.file(path), "exists", "()Z") != 0;
          mem.write(cpu.tls + 96, 4, exists ? 22 : 2);
          return -1;
        }
        int n = (int) Math.min(c, EXECUTABLE.length);
        mem.put(b, Arrays.copyOf(EXECUTABLE, n)); // readlink does not include NUL
        return n;
      }
      case "lstat": case "lstat64": case "fstatat": case "fstatat64": case "fstat": case "stat": {
        String path;
        if (name.startsWith("fstatat")) {
          path = mem.string(b, 1024);
          if (!path.startsWith("/") && (int) a != -100) {
            String dir = dirFds.get((int) a);
            if (dir == null) { mem.write(cpu.tls + 96, 4, 9); return -1; }
            path = dir + "/" + path;
          }
          b = c;
        } else path = name.equals("fstat") ? dirFds.get((int) a) : mem.string(a, 1024);
        if ("/proc/self/exe".equals(path) && (name.startsWith("lstat") ||
            name.startsWith("fstatat") && (x[3] & 0x100) != 0)) {
          mem.put(b, new byte[128]);
          mem.write(b + 8, 8, Integer.toUnsignedLong(path.hashCode()));
          mem.write(b + 16, 4, 0120777);
          mem.write(b + 20, 4, 1);
          mem.write(b + 48, 8, EXECUTABLE.length);
          return 0;
        }
        if (path == null) { mem.write(cpu.tls + 96, 4, 9); return -1; }
        Vm.Obj file = rt.vm.storage.file(path);
        if ((int) rt.vm.call(file, "exists", "()Z") == 0) { mem.write(cpu.tls + 96, 4, 2); return -1; }
        boolean dir = (int) rt.vm.call(file, "isDirectory", "()Z") != 0;
        long bytes = (long) rt.vm.call(file, "length", "()J");
        long mtime = (long) rt.vm.call(file, "lastModified", "()J");
        mem.put(b, new byte[128]); // Android LP64 struct stat
        mem.write(b + 8, 8, Integer.toUnsignedLong(path.hashCode()));
        mem.write(b + 16, 4, dir ? 0040700 : 0100600);
        mem.write(b + 20, 4, 1);
        mem.write(b + 24, 4, 10000);
        mem.write(b + 28, 4, 10000);
        mem.write(b + 48, 8, bytes);
        mem.write(b + 56, 4, 4096);
        mem.write(b + 64, 8, (bytes + 511) / 512);
        mem.write(b + 88, 8, mtime / 1000);
        mem.write(b + 96, 8, (mtime % 1000) * 1_000_000);
        return 0;
      }
      case "__open_2": case "open": case "__openat_2": case "openat": case "mkdirat": case "faccessat": {
        if (name.equals("open") || name.equals("__open_2")) { c = b; b = a; a = -100; }
        String path = mem.string(b, 1024);
        if (!path.startsWith("/") && (int) a != -100) {
          String dir = dirFds.get((int) a);
          if (dir == null) { mem.write(cpu.tls + 96, 4, 9); return -1; }
          path = dir + "/" + path;
        }
        Vm.Obj file = rt.vm.storage.file(path);
        boolean exists = (int) rt.vm.call(file, "exists", "()Z") != 0;
        if (name.equals("mkdirat")) {
          if ((int) rt.vm.call(file, "mkdir", "()Z") != 0) return 0;
          mem.write(cpu.tls + 96, 4, exists ? 17 : 13);
          return -1;
        }
        if (!exists) { mem.write(cpu.tls + 96, 4, 2); return -1; }
        if (name.equals("faccessat") && c == 0) return 0;
        if ((c & 0x4000) == 0) throw new UnsupportedOperationException("ARM64 openat regular file");
        if ((int) rt.vm.call(file, "isDirectory", "()Z") == 0) { mem.write(cpu.tls + 96, 4, 20); return -1; }
        if (dirFds.size() >= 1024) { mem.write(cpu.tls + 96, 4, 24); return -1; }
        int fd = nextDir.getAndIncrement();
        dirFds.put(fd, path);
        return fd;
      }
      case "dup": {
        String path = dirFds.get((int) a);
        if (path == null) { mem.write(cpu.tls + 96, 4, 9); return -1; }
        if (dirFds.size() >= 1024) { mem.write(cpu.tls + 96, 4, 24); return -1; }
        int fd = nextDir.getAndIncrement();
        dirFds.put(fd, path);
        return fd;
      }
      case "opendir": case "fdopendir": {
        String path = name.equals("opendir") ? mem.string(a, 1024) : dirFds.get((int) a);
        if (path == null) { mem.write(cpu.tls + 96, 4, 9); return 0; }
        Vm.Obj dir = rt.vm.storage.file(path);
        String[] names = (String[]) rt.vm.call(dir, "list", "()[Ljava/lang/String;");
        if (names == null) { mem.write(cpu.tls + 96, 4, 2); return 0; }
        if (directories.size() >= 1024) { mem.write(cpu.tls + 96, 4, 24); return 0; }
        long handle = mem.allocate(280);
        if (name.equals("fdopendir")) dirFds.remove((int) a);
        directories.put(handle, new Directory(names));
        return handle;
      }
      case "readdir": {
        Directory it = directories.get(a);
        if (it == null) { mem.write(cpu.tls + 96, 4, 9); return 0; }
        if (it.index >= it.names.length) return 0;
        byte[] text = (it.names[it.index++] + "\0").getBytes(StandardCharsets.UTF_8);
        if (text.length > 256) { mem.write(cpu.tls + 96, 4, 36); return 0; }
        mem.write(a + 16, 2, 280);
        mem.put(a + 19, text);
        return a;
      }
      case "rewinddir": {
        Directory dir = directories.get(a);
        if (dir == null) { mem.write(cpu.tls + 96, 4, 9); return -1; }
        dir.index = 0;
        return 0;
      }
      case "closedir":
        if (directories.remove(a) == null) { mem.write(cpu.tls + 96, 4, 9); return -1; }
        mem.free(a);
        return 0;
      case "fopen": {
        String mode = mem.string(b, 16);
        if (!mode.matches("r[be]*")) { mem.write(cpu.tls + 96, 4, 30); return 0; } // EROFS
        if (inputs.size() >= 1024) { mem.write(cpu.tls + 96, 4, 24); return 0; }
        Vm.Obj stream = rt.vm.allocate("Ljava/io/FileInputStream;");
        try {
          rt.vm.call(stream, "<init>", "(Ljava/lang/String;)V", mem.string(a, 4096));
        } catch (Vm.Thrown e) {
          mem.write(cpu.tls + 96, 4, 2); // ENOENT
          return 0;
        }
        long handle = mem.allocate(8);
        inputs.put(handle, stream);
        return handle;
      }
      case "fread": {
        if (b == 0 || c == 0) return 0;
        Vm.Obj stream = inputs.get(x[3]);
        if (stream == null) { mem.write(cpu.tls + 96, 4, 9); return 0; }
        int count = ArmLibc.size((long) ArmLibc.size(b) * ArmLibc.size(c));
        byte[] buf = new byte[Math.min(count, GuestFiles.LIMIT)];
        int n = (int) rt.vm.call(stream, "read", "([BII)I", buf, 0, buf.length);
        if (n < 0) return 0;
        mem.put(a, n == buf.length ? buf : Arrays.copyOf(buf, n));
        return n / b;
      }
      case "fclose": {
        Vm.Obj stream = inputs.remove(a);
        if (stream == null) { mem.write(cpu.tls + 96, 4, 9); return -1; }
        mem.free(a);
        rt.vm.call(stream, "close", "()V");
        return 0;
      }
      default: throw new UnsupportedOperationException("ARM64 file import " + name);
    }
  }
}
