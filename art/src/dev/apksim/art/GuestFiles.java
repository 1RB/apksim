package dev.apksim.art;

import dev.apksim.art.Vm.Obj;
import dev.apksim.dex.DexFile.FieldRef;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Private to one guest. Paths use Android separators even on Windows. They are keys in a bounded map,
 * never arguments to a host filesystem API. Streams hold the file itself so renaming or unlinking works.
 */
final class GuestFiles {
  private static final String FILE = "Ljava/io/File;", IN = "Ljava/io/FileInputStream;", OUT = "Ljava/io/FileOutputStream;";
  private static final String READER = "Ljava/io/FileReader;", WRITER = "Ljava/io/FileWriter;", RANDOM = "Ljava/io/RandomAccessFile;";
  private static final String CHANNEL = "Ljava/nio/channels/FileChannel;", LOCK = "Ljava/nio/channels/FileLock;";
  private static final String INTERRUPTIBLE = "Ljava/nio/channels/spi/AbstractInterruptibleChannel;";
  private static final String EXTERNAL = "/storage/emulated/0";
  static final int LIMIT = 8 * 1024 * 1024;
  private static final int MAX_ENTRIES = 1024, MAX_PATH = 1024;
  private static final byte[] EMPTY = new byte[0];
  private final Vm vm;
  private final String data, files, external;
  private final Map<String, Node> tree = new LinkedHashMap<>();
  // Count unlinked files still held by streams against the same quota. No strong reference to abandoned handles.
  private final Map<Node, Boolean> unlinked = new WeakHashMap<>();
  private int serial;
  private long nextId;

  GuestFiles(Vm vm, String pkg) {
    this.vm = vm;
    data = "/data/user/0/" + pkg;
    files = data + "/files";
    external = EXTERNAL + "/Android/data/" + pkg;
    for (String root : new String[]{data, external}) {
      for (String p = root; p != null; p = parent(p)) tree.put(p, new Node(true));
    }
  }

  static boolean handles(String owner) {
    return switch (owner) {
      case FILE, IN, OUT, READER, WRITER, RANDOM, CHANNEL, INTERRUPTIBLE, LOCK -> true;
      default -> false;
    };
  }

  private static String base(String owner) {
    return switch (owner) {
      case IN -> "Ljava/io/InputStream;";
      case OUT -> "Ljava/io/OutputStream;";
      case READER -> "Ljava/io/InputStreamReader;";
      case WRITER -> "Ljava/io/OutputStreamWriter;";
      default -> "Ljava/lang/Object;";
    };
  }

  static boolean assignable(Vm vm, String actual, String target) {
    if (actual.equals(CHANNEL) || actual.equals(INTERRUPTIBLE) || actual.equals(LOCK))
      return actual.equals(CHANNEL) && target.equals(INTERRUPTIBLE) ||
          target.equals("Ljava/io/Closeable;") || target.equals("Ljava/lang/AutoCloseable;");
    if (actual.equals(FILE)) return target.equals("Ljava/io/Serializable;") || target.equals("Ljava/lang/Comparable;");
    if (actual.equals(RANDOM)) return target.equals("Ljava/io/DataInput;") || target.equals("Ljava/io/DataOutput;")
        || target.equals("Ljava/io/Closeable;") || target.equals("Ljava/lang/AutoCloseable;");
    return vm.assignable(base(actual), target);
  }

  static Object field(FieldRef f) {
    return switch (f.name()) {
      case "separator" -> "/";
      case "separatorChar" -> (int) '/';
      case "pathSeparator" -> ":";
      case "pathSeparatorChar" -> (int) ':';
      default -> throw new UnsupportedOperationException(f.toString());
    };
  }

  private static int bit(boolean b) { return b ? 1 : 0; }

  private record Name(String path) {
    @Override public String toString() { return path; }
  }

  /** java.io.File keeps . and .. in getPath, but removes redundant separators. */
  private static Name name(String raw) {
    Objects.requireNonNull(raw);
    if (raw.length() > MAX_PATH || raw.indexOf('\0') >= 0) throw new Vm.Thrown(new IOException("Invalid guest path"));
    String path = raw.contains("//") ? raw.replaceAll("/+", "/") : raw;
    if (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
    return new Name(path);
  }

  String pathOf(Object f) { return ((Name) ((Obj) f).data).path; }

  Obj file(String path) {
    Obj f = new Obj(FILE);
    f.data = name(path);
    return f;
  }

  private static String parent(String path) {
    int slash = path.lastIndexOf('/');
    return slash < 0 || path.equals("/") ? null : slash == 0 ? "/" : path.substring(0, slash);
  }

  private static String child(String dir, String name) {
    Objects.requireNonNull(name);
    return dir == null ? name : dir + "/" + name;
  }

  private static String absolute(String path) { return path.startsWith("/") ? path : "/" + path; }

  private static String canonical(String path) {
    String full = absolute(path);
    if (full.startsWith("/data/data/")) full = "/data/user/0/" + full.substring("/data/data/".length());
    for (String alias : new String[]{"/sdcard", "/mnt/sdcard", "/storage/self/primary"}) {
      if (full.equals(alias) || full.startsWith(alias + "/")) full = EXTERNAL + full.substring(alias.length());
    }
    if (!full.contains("/.")) return full;
    Deque<String> parts = new ArrayDeque<>();
    for (String part : full.split("/")) {
      if (part.equals("..")) parts.pollLast();
      else if (!part.isEmpty() && !part.equals(".")) parts.addLast(part);
    }
    return "/" + String.join("/", parts);
  }

  private boolean writable(String path) {
    return path.startsWith(data + "/") || path.startsWith(EXTERNAL + "/");
  }

  private static final class Node {
    byte[] bytes;
    int size, handles;
    Obj exclusive;
    long modified = System.currentTimeMillis();
    long id;
    Node(boolean folder) { bytes = folder ? null : EMPTY; }
    boolean folder() { return bytes == null; }
  }

  record Entry(long id, String path, long size, long modified) {}

  synchronized List<Entry> sharedFiles() {
    List<Entry> result = new ArrayList<>();
    tree.forEach((path, node) -> {
      if (node.folder() || !path.startsWith(EXTERNAL + "/") || path.startsWith(EXTERNAL + "/Android/data/")
          || path.startsWith(EXTERNAL + "/Android/obb/") || path.contains("/.")) return;
      for (String dir = parent(path); dir != null; dir = parent(dir))
        if (tree.containsKey(dir + "/.nomedia")) return;
      result.add(new Entry(node.id, path, node.size, node.modified));
    });
    return result;
  }

  private boolean isDir(String path) {
    Node n = tree.get(path);
    return n != null && n.folder();
  }

  private boolean make(String path, boolean folder, boolean parents) {
    if (!writable(path) || tree.containsKey(path) || path.length() > MAX_PATH) return false;
    String dir = parent(path);
    if (!isDir(dir) && !(parents && make(dir, true, true))) return false;
    if (tree.size() + unlinked.size() >= MAX_ENTRIES) return false;
    Node node = new Node(folder);
    node.id = ++nextId;
    tree.put(path, node);
    return true;
  }

  synchronized Obj directory(String path) {
    String key = canonical(name(path).path);
    if (!isDir(key) && !make(key, true, true)) throw new Vm.Thrown(new IOException("Cannot create " + path));
    return file(path);
  }

  String tempDir() { return pathOf(directory(data + "/cache")); }

  private String[] list(String path) {
    if (!isDir(path)) return null;
    List<String> names = new ArrayList<>();
    for (String key : tree.keySet()) {
      if (path.equals(parent(key))) names.add(key.substring(key.lastIndexOf('/') + 1));
    }
    return names.toArray(String[]::new);
  }

  private boolean delete(String path) {
    Node n = tree.get(path);
    if (!writable(path) || n == null || n.folder() && list(path).length > 0) return false;
    tree.remove(path);
    if (n.handles > 0) unlinked.put(n, true);
    return true;
  }

  private boolean rename(String src, String dst) {
    Node n = tree.get(src), old = tree.get(dst);
    if (n == null || !writable(src) || !writable(dst) || !isDir(parent(dst)) || dst.startsWith(src + "/")) return false;
    if (src.equals(dst)) return true;
    if (old != null && (old.folder() != n.folder() || old.folder() && list(dst).length > 0)) return false;
    Map<String, Node> moved = new LinkedHashMap<>();
    String prefix = src + "/";
    for (String key : tree.keySet()) {
      if (!key.equals(src) && !key.startsWith(prefix)) continue;
      String newName = dst + key.substring(src.length());
      if (newName.length() > MAX_PATH) return false;
      moved.put(newName, tree.get(key));
    }
    if (old != null) delete(dst);
    tree.keySet().removeIf(key -> key.equals(src) || key.startsWith(prefix));
    tree.putAll(moved);
    return true;
  }

  private Obj[] asFiles(String prefix, String[] names) {
    if (names == null) return null;
    Obj[] result = new Obj[names.length];
    for (int i = 0; i < names.length; i++) result[i] = file(child(prefix, names[i]));
    vm.registerArray(result, "[" + FILE);
    return result;
  }

  private Object fileMethod(String key, Object receiver, Object[] args) throws IOException {
    switch (key) {
      case "<init>(Ljava/lang/String;)V" -> { ((Obj) receiver).data = name((String) args[0]); return null; }
      case "<init>(Ljava/io/File;Ljava/lang/String;)V", "<init>(Ljava/lang/String;Ljava/lang/String;)V" -> {
        String dir = args[0] instanceof Obj ? pathOf(args[0]) : (String) args[0];
        ((Obj) receiver).data = name(child(dir, (String) args[1]));
        return null;
      }
      case "createTempFile(Ljava/lang/String;Ljava/lang/String;)Ljava/io/File;",
           "createTempFile(Ljava/lang/String;Ljava/lang/String;Ljava/io/File;)Ljava/io/File;" -> {
        String prefix = (String) args[0], suffix = args[1] == null ? ".tmp" : (String) args[1];
        if (prefix.length() < 3 || prefix.contains("/") || suffix.contains("/")) throw new Vm.Thrown(new IllegalArgumentException("temp file name"));
        String dir = args.length == 3 && args[2] != null ? pathOf(args[2]) : tempDir();
        String path;
        do { path = canonical(name(child(dir, prefix + (++serial) + suffix)).path); } while (tree.containsKey(path));
        if (!make(path, false, false)) throw new IOException("Cannot create temporary file");
        return file(path);
      }
    }
    if (receiver == null) throw new UnsupportedOperationException(FILE + "." + key);
    String p = pathOf(receiver);
    String path = p.isEmpty() ? "" : canonical(p);
    Node n = tree.get(path);
    return switch (key) {
      case "getPath()Ljava/lang/String;", "toString()Ljava/lang/String;" -> p;
      case "getName()Ljava/lang/String;" -> p.substring(p.lastIndexOf('/') + 1);
      case "getParent()Ljava/lang/String;" -> parent(p);
      case "getParentFile()Ljava/io/File;" -> parent(p) == null ? null : file(parent(p));
      case "getAbsolutePath()Ljava/lang/String;" -> absolute(p);
      case "getAbsoluteFile()Ljava/io/File;" -> file(absolute(p));
      case "getCanonicalPath()Ljava/lang/String;" -> canonical(p);
      case "getCanonicalFile()Ljava/io/File;" -> file(canonical(p));
      case "isAbsolute()Z" -> bit(p.startsWith("/"));
      case "isHidden()Z" -> bit(p.startsWith(".", p.lastIndexOf('/') + 1));
      case "equals(Ljava/lang/Object;)Z" -> bit(args[0] instanceof Obj o && o.data instanceof Name other && p.equals(other.path));
      case "hashCode()I" -> p.hashCode() ^ 1234321;
      case "compareTo(Ljava/io/File;)I", "compareTo(Ljava/lang/Object;)I" -> p.compareTo(pathOf(args[0]));
      case "exists()Z", "canRead()Z" -> bit(n != null);
      case "canWrite()Z" -> bit(n != null && (writable(path) || path.equals(data) || path.equals(EXTERNAL)));
      case "isDirectory()Z" -> bit(n != null && n.folder());
      case "isFile()Z" -> bit(n != null && !n.folder());
      case "length()J" -> n == null ? 0L : (long) n.size;
      case "lastModified()J" -> n == null ? 0L : n.modified;
      case "mkdir()Z", "mkdirs()Z" -> bit(make(path, true, key.equals("mkdirs()Z")));
      case "createNewFile()Z" -> {
        if (n != null) yield 0;
        if (!make(path, false, false)) throw new IOException("Cannot create " + path);
        yield 1;
      }
      case "delete()Z" -> bit(delete(path));
      case "renameTo(Ljava/io/File;)Z" -> bit(rename(path, canonical(pathOf(args[0]))));
      case "list()[Ljava/lang/String;" -> list(path);
      case "listFiles()[Ljava/io/File;" -> asFiles(p, list(path));
      default -> throw new UnsupportedOperationException(FILE + "." + key);
    };
  }

  private static String simple(Object value) {
    String name = Objects.requireNonNull((String) value);
    if (name.contains("/") || name.equals(".") || name.equals(".."))
      throw new Vm.Thrown(new IllegalArgumentException("Expected a file name"));
    return name;
  }

  static boolean contextMethod(String key) {
    return switch (key) {
      case "getDataDir()Ljava/io/File;", "getFilesDir()Ljava/io/File;", "getCacheDir()Ljava/io/File;",
           "getDatabasePath(Ljava/lang/String;)Ljava/io/File;", "getCodeCacheDir()Ljava/io/File;", "getNoBackupFilesDir()Ljava/io/File;",
           "getDir(Ljava/lang/String;I)Ljava/io/File;", "getExternalFilesDir(Ljava/lang/String;)Ljava/io/File;",
           "getExternalCacheDir()Ljava/io/File;", "getExternalFilesDirs(Ljava/lang/String;)[Ljava/io/File;",
           "getExternalCacheDirs()[Ljava/io/File;", "getFileStreamPath(Ljava/lang/String;)Ljava/io/File;",
           "fileList()[Ljava/lang/String;", "deleteFile(Ljava/lang/String;)Z",
           "openFileInput(Ljava/lang/String;)Ljava/io/FileInputStream;",
           "openFileOutput(Ljava/lang/String;I)Ljava/io/FileOutputStream;" -> true;
      default -> false;
    };
  }

  synchronized Object context(String key, Object[] args) {
    if (key.startsWith("getExternal")) {
      String subdir = key.contains("Cache") ? "cache" : args[0] == null ? "files" : "files/" + simple(args[0]);
      Obj dir = directory(external + "/" + subdir);
      if (!key.contains("Dirs(")) return dir;
      Obj[] dirs = {dir};
      vm.registerArray(dirs, "[" + FILE);
      return dirs;
    }
    switch (key) {
      case "getDataDir()Ljava/io/File;": return directory(data);
      case "getDatabasePath(Ljava/lang/String;)Ljava/io/File;":
        String path = (String) args[0];
        if (path.startsWith("/")) return file(path);
        directory(data + "/databases");
        return file(data + "/databases/" + simple(path));
      case "getCacheDir()Ljava/io/File;": return directory(data + "/cache");
      case "getCodeCacheDir()Ljava/io/File;": return directory(data + "/code_cache");
      case "getNoBackupFilesDir()Ljava/io/File;": return directory(data + "/no_backup");
      case "getDir(Ljava/lang/String;I)Ljava/io/File;": return directory(data + "/app_" + simple(args[0]));
    }
    Obj dir = directory(files);
    if (key.startsWith("getFilesDir(")) return dir;
    if (key.startsWith("fileList(")) return list(files);
    String path = child(files, simple(args[0]));
    if (key.startsWith("getFileStreamPath(")) return file(path);
    if (key.startsWith("deleteFile(")) return bit(delete(path));
    if (key.startsWith("openFileInput(")) {
      Obj in = new Obj(IN);
      vm.call(in, "<init>", "(Ljava/lang/String;)V", path);
      return in;
    }
    int mode = (int) args[1];
    if ((mode & ~0x8000) != 0) throw new Vm.Thrown(new SecurityException("Only private and append modes are supported"));
    Obj out = new Obj(OUT);
    vm.call(out, "<init>", "(Ljava/lang/String;Z)V", path, bit(mode != 0));
    return out;
  }

  // A shared mapping aliases a private guest file, never a host file descriptor. Only
  // full-file, writable mappings are supported. A later resize can replace the backing.
  synchronized byte[] sharedBytes(Obj file, int size) {
    if (file == null || !(file.data instanceof Cursor c) || !c.write || c.node == null
        || size <= 0 || size != c.node.size) return null;
    if (c.node.bytes.length != size) c.node.bytes = Arrays.copyOf(c.node.bytes, size);
    return c.node.bytes;
  }

  private final class Cursor implements Closeable {
    Node node;
    int position;
    final boolean append, write;
    Obj channel;

    Cursor(String raw, boolean write, boolean append, boolean truncate) throws IOException {
      String path = canonical(name(raw).path);
      if (write && !tree.containsKey(path)) make(path, false, false);
      node = tree.get(path);
      if (node == null || node.folder() || write && !writable(path)) throw new FileNotFoundException(path);
      this.write = write;
      this.append = append;
      if (truncate) resize(0);
      node.handles++;
    }

    Node current() throws IOException {
      if (node == null) throw new IOException("Stream closed");
      return node;
    }

    @Override public void close() {
      synchronized (GuestFiles.this) {
        if (node != null && node.exclusive != null && node.exclusive.data == this) node.exclusive = null;
        if (node != null && --node.handles == 0) unlinked.remove(node);
        node = null;
      }
    }

    void resize(long requested) throws IOException {
      Node n = current();
      if (!write) throw new IOException("Read only");
      if (requested < 0 || requested > LIMIT) throw new IOException("Guest storage limit exceeded");
      int size = (int) requested;
      if (size == 0) n.bytes = EMPTY;
      if (size > n.bytes.length) {
        int available = LIMIT;
        for (Node other : tree.values()) if (!other.folder() && other != n) available -= other.bytes.length;
        for (Node other : unlinked.keySet()) if (other != n) available -= other.bytes.length;
        if (size > available) throw new IOException("Guest storage limit exceeded");
        int capacity = Math.min(available, Math.max(size, Math.max(32, n.bytes.length * 2)));
        n.bytes = Arrays.copyOf(n.bytes, capacity);
      }
      if (size > n.size) Arrays.fill(n.bytes, n.size, size, (byte) 0);
      n.size = size;
      n.modified = System.currentTimeMillis();
      if (position > size) position = size;
    }

    final InputStream input = new InputStream() {
      @Override public int available() throws IOException {
        synchronized (GuestFiles.this) {
          return Math.max(0, current().size - position);
        }
      }
      @Override public int read() throws IOException {
        synchronized (GuestFiles.this) {
          return available() == 0 ? -1 : node.bytes[position++] & 255;
        }
      }
      @Override public int read(byte[] buf, int off, int len) throws IOException {
        synchronized (GuestFiles.this) {
          Objects.checkFromIndexSize(off, len, buf.length);
          int count = Math.min(len, available());
          if (count == 0) return len == 0 ? 0 : -1;
          System.arraycopy(node.bytes, position, buf, off, count);
          position += count;
          return count;
        }
      }
      @Override public long skip(long n) throws IOException {
        synchronized (GuestFiles.this) {
          int count = (int) Math.min(Math.max(0L, n), available());
          position += count;
          return count;
        }
      }
      @Override public void close() { Cursor.this.close(); }
    };

    final OutputStream output = new FileOutput();
    final class FileOutput extends OutputStream {
      Cursor cursor() { return Cursor.this; }
      @Override public void write(int value) throws IOException {
        synchronized (GuestFiles.this) {
          prepare(1);
          node.bytes[position++] = (byte) value;
        }
      }
      @Override public void write(byte[] buf, int off, int len) throws IOException {
        synchronized (GuestFiles.this) {
          Objects.checkFromIndexSize(off, len, buf.length);
          if (len == 0) return;
          prepare(len);
          System.arraycopy(buf, off, node.bytes, position, len);
          position += len;
        }
      }
      private void prepare(int count) throws IOException {
        Node n = current();
        if (!write) throw new IOException("Read only");
        if (append) position = n.size;
        long end = (long) position + count;
        if (end > n.size) resize(end);
        else n.modified = System.currentTimeMillis();
      }
      @Override public void close() { Cursor.this.close(); }
    };
  }

  private Object random(Cursor c, String name, String desc, String[] params, Object[] a) throws IOException {
    switch (name + desc) {
      case "close()V": c.close(); return null;
      case "length()J": return (long) c.current().size;
      case "setLength(J)V": c.resize((long) a[0]); return null;
      case "getFilePointer()J": c.current(); return (long) c.position;
      case "seek(J)V":
        c.current();
        long next = (long) a[0];
        if (next < 0 || next > LIMIT) throw new IOException("Invalid seek");
        c.position = (int) next;
        return null;
    }
    if (name.equals("read")) return Core.invoke(vm, base(IN), name, desc, params, c.input, a);
    if (name.startsWith("read") || name.equals("skipBytes"))
      return Core.invoke(vm, "Ljava/io/DataInput;", name, desc, params, new DataInputStream(c.input), a);
    if (name.startsWith("write"))
      return Core.invoke(vm, "Ljava/io/DataOutput;", name, desc, params, new DataOutputStream(c.output), a);
    throw new UnsupportedOperationException(RANDOM + "." + name + desc);
  }

  Object invoke(String owner, String name, String desc, String[] params, Object receiver, Object[] args) {
    // Buffered readers and writers can acquire their own locks before reaching a Cursor.
    // Do not hold the guest filesystem lock while invoking them.
    if (name.equals("getChannel") || owner.equals(CHANNEL) || owner.equals(INTERRUPTIBLE) || owner.equals(LOCK))
      return channel(name + desc, (Obj) receiver);
    if (!owner.equals(FILE) && !owner.equals(RANDOM) && !name.equals("<init>"))
      return Core.invoke(vm, base(owner), name, desc, params, receiver, args);
    return lockedInvoke(owner, name, desc, params, receiver, args);
  }

  // Guest files have no host descriptors. File locks are exclusive per guest node, even across renames.
  private synchronized Object channel(String method, Obj self) {
    Cursor c = self.data instanceof Cursor.FileOutput out ? out.cursor() :
        self.data instanceof Cursor cursor ? cursor : null;
    if (c == null) throw new UnsupportedOperationException(self.type + "." + method);
    switch (method) {
      case "getChannel()" + CHANNEL -> {
        if (c.channel == null) {
          c.channel = new Obj(CHANNEL);
          c.channel.data = c;
        }
        return c.channel;
      }
      case "lock()" + LOCK, "tryLock()" + LOCK -> {
        if (c.node == null) throw new Vm.Thrown(new java.nio.channels.ClosedChannelException());
        if (!c.write) throw new Vm.Thrown(new java.nio.channels.NonWritableChannelException());
        if (c.node.exclusive != null) throw new Vm.Thrown(new java.nio.channels.OverlappingFileLockException());
        Obj lock = new Obj(LOCK);
        lock.data = c;
        c.node.exclusive = lock;
        return lock;
      }
      case "isOpen()Z" -> { return c.node == null ? 0 : 1; }
      case "isValid()Z" -> { return c.node != null && c.node.exclusive == self ? 1 : 0; }
      case "close()V", "release()V" -> {
        if (!self.type.equals(LOCK)) c.close();
        else if (c.node != null && c.node.exclusive == self) c.node.exclusive = null;
        return null;
      }
      default -> throw new UnsupportedOperationException(self.type + "." + method);
    }
  }

  private synchronized Object lockedInvoke(String owner, String name, String desc, String[] params,
                                            Object receiver, Object[] args) {
    try {
      if (owner.equals(FILE)) return fileMethod(name + desc, receiver, args);
      if (!name.equals("<init>")) return random((Cursor) ((Obj) receiver).data, name, desc, params, args);
      if (params.length == 0 || !(params[0].equals(FILE) || params[0].equals("Ljava/lang/String;")))
        throw new UnsupportedOperationException(owner + "." + name + desc);
      String path = params[0].equals(FILE) ? pathOf(args[0]) : (String) args[0];
      Obj stream = (Obj) receiver;
      if (owner.equals(RANDOM)) {
        String mode = (String) args[1];
        if (!Set.of("r", "rw", "rwd", "rws").contains(mode)) throw new Vm.Thrown(new IllegalArgumentException("Invalid mode"));
        stream.data = new Cursor(path, !mode.equals("r"), false, false);
      } else {
        boolean write = owner.equals(OUT) || owner.equals(WRITER);
        if (params.length != 1 && !(write && params.length == 2 && params[1].equals("Z")))
          throw new UnsupportedOperationException(owner + "." + name + desc);
        boolean append = args.length == 2 && (int) args[1] != 0;
        Cursor c = new Cursor(path, write, append, write && !append);
        stream.data = switch (owner) {
          case IN -> c.input;
          case OUT -> c.output;
          case READER -> new InputStreamReader(c.input, StandardCharsets.UTF_8);
          case WRITER -> new OutputStreamWriter(c.output, StandardCharsets.UTF_8);
          default -> throw new AssertionError(owner);
        };
      }
      return null;
    } catch (IOException e) {
      throw new Vm.Thrown(e);
    }
  }
}
