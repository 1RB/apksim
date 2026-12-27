package dev.apksim.art;

import java.lang.foreign.*;
import java.lang.invoke.*;
import java.nio.file.Path;
import java.util.*;
import static java.lang.foreign.MemorySegment.NULL;
import static java.lang.foreign.ValueLayout.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** JDK 22+ adapter to the system SQLite. No JDBC driver or extra process. */
final class Sqlite implements Database.Connection {
  private static final Linker LINKER = Linker.nativeLinker();
  private static final SymbolLookup LIB = library();

  private static SymbolLookup library() {
    String os = System.getProperty("os.name");
    if (os.startsWith("Windows"))
      return SymbolLookup.libraryLookup(Path.of(System.getenv("SystemRoot"), "System32", "winsqlite3.dll"), Arena.global());
    if (os.startsWith("Mac"))
      return SymbolLookup.libraryLookup(Path.of("/usr/lib/libsqlite3.dylib"), Arena.global());
    return SymbolLookup.libraryLookup("libsqlite3.so.0", Arena.global());
  }

  private static MethodHandle fn(String name, ValueLayout result, ValueLayout... args) {
    return LINKER.downcallHandle(LIB.find("sqlite3_" + name).orElseThrow(), FunctionDescriptor.of(result, args));
  }

  private static final MethodHandle
      OPEN = fn("open", JAVA_INT, ADDRESS, ADDRESS),
      CLOSE = fn("close_v2", JAVA_INT, ADDRESS),
      AUTHORIZE = fn("set_authorizer", JAVA_INT, ADDRESS, ADDRESS, ADDRESS),
      LIMIT = fn("limit", JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT),
      ERROR = fn("errmsg", ADDRESS, ADDRESS),
      PREPARE = fn("prepare_v2", JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS),
      FINALIZE = fn("finalize", JAVA_INT, ADDRESS),
      STEP = fn("step", JAVA_INT, ADDRESS),
      ARG_COUNT = fn("bind_parameter_count", JAVA_INT, ADDRESS),
      BIND_NULL = fn("bind_null", JAVA_INT, ADDRESS, JAVA_INT),
      BIND_LONG = fn("bind_int64", JAVA_INT, ADDRESS, JAVA_INT, JAVA_LONG),
      BIND_DOUBLE = fn("bind_double", JAVA_INT, ADDRESS, JAVA_INT, JAVA_DOUBLE),
      BIND_TEXT = fn("bind_text", JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS),
      BIND_BLOB = fn("bind_blob", JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS),
      COUNT = fn("column_count", JAVA_INT, ADDRESS),
      NAME = fn("column_name", ADDRESS, ADDRESS, JAVA_INT),
      TYPE = fn("column_type", JAVA_INT, ADDRESS, JAVA_INT),
      LONG = fn("column_int64", JAVA_LONG, ADDRESS, JAVA_INT),
      DOUBLE = fn("column_double", JAVA_DOUBLE, ADDRESS, JAVA_INT),
      BYTES = fn("column_bytes", JAVA_INT, ADDRESS, JAVA_INT),
      TEXT = fn("column_text", ADDRESS, ADDRESS, JAVA_INT),
      BLOB = fn("column_blob", ADDRESS, ADDRESS, JAVA_INT),
      ID = fn("last_insert_rowid", JAVA_LONG, ADDRESS),
      CHANGES = fn("changes", JAVA_INT, ADDRESS);

  private static String string(MemorySegment address) {
    return address.equals(NULL) ? "" : address.reinterpret(1 << 20).getString(0);
  }

  // SQLITE_DENY for ATTACH, DETACH, arbitrary pragmas and extensions. ATTACH includes VACUUM INTO.
  private static int authorize(MemorySegment userdata, int op, MemorySegment a, MemorySegment b,
                               MemorySegment db, MemorySegment source) {
    try {
      return switch (op) {
        case 24, 25, 29, 30 -> 1;
        case 19 -> switch (string(a).toLowerCase(Locale.ROOT)) {
          case "user_version", "table_info", "index_list", "index_info", "index_xinfo",
               "foreign_keys", "foreign_key_list", "recursive_triggers" -> 0;
          case "query_only" -> b.equals(NULL) ? 0 : 1;
          case "temp_store" -> "MEMORY".equalsIgnoreCase(string(b)) ? 0 : 1;
          default -> 1;
        };
        case 31 -> "load_extension".equalsIgnoreCase(string(b)) ? 1 : 0;
        default -> 0;
      };
    } catch (Throwable ignored) { return 1; } // No exception can cross the native callback boundary.
  }

  private static final MemorySegment POLICY = policy();
  private static MemorySegment policy() {
    FunctionDescriptor signature = FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS);
    try {
      return LINKER.upcallStub(MethodHandles.lookup().findStatic(Sqlite.class, "authorize", signature.toMethodType()),
          signature, Arena.global());
    } catch (ReflectiveOperationException e) { throw new ExceptionInInitializerError(e); }
  }

  private MemorySegment db = NULL;

  Sqlite() {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment handle = arena.allocate(ADDRESS);
      int code = (int) OPEN.invokeExact(arena.allocateFrom(":memory:"), handle);
      db = handle.get(ADDRESS, 0);
      if (db.equals(NULL)) throw new Database.Error("SQLite allocation failed");
      check(code);
      run("PRAGMA temp_store=MEMORY");
      run("PRAGMA max_page_count=2048");
      check((int) AUTHORIZE.invokeExact(db, POLICY, NULL));
      int previous = (int) LIMIT.invokeExact(db, 0, 8 << 20); // SQLITE_LIMIT_LENGTH
    } catch (Throwable t) {
      close();
      throw failure(t);
    }
  }

  private static RuntimeException failure(Throwable t) {
    if (t instanceof RuntimeException e) return e;
    if (t instanceof Error e) throw e;
    return new IllegalStateException(t);
  }

  private void check(int code) throws Throwable {
    if (code != 0) throw new Database.Error(string((MemorySegment) ERROR.invokeExact(db)));
  }

  private void bind(Arena arena, MemorySegment stmt, int i, Object value) throws Throwable {
    if (value == null) check((int) BIND_NULL.invokeExact(stmt, i));
    else if (value instanceof Double || value instanceof Float)
      check((int) BIND_DOUBLE.invokeExact(stmt, i, ((Number) value).doubleValue()));
    else if (value instanceof Number n) check((int) BIND_LONG.invokeExact(stmt, i, n.longValue()));
    else if (value instanceof Boolean b) check((int) BIND_LONG.invokeExact(stmt, i, b ? 1L : 0L));
    else {
      boolean blob = value instanceof byte[];
      byte[] bytes = blob ? (byte[]) value : value.toString().getBytes(UTF_8);
      if (bytes.length > (8 << 20)) throw new Database.Error("SQLite value too large");
      MemorySegment data = bytes.length == 0 ? arena.allocate(1) : arena.allocateFrom(JAVA_BYTE, bytes);
      MethodHandle fn = blob ? BIND_BLOB : BIND_TEXT;
      check((int) fn.invokeExact(stmt, i, data, bytes.length, NULL)); // Statement finalized before arena closes.
    }
  }

  @Override public synchronized Database.Table run(String sql, Object... args) {
    if (db.equals(NULL)) throw new Database.Error("SQLite closed");
    if (sql.indexOf('\0') >= 0) throw new Database.Error("embedded NUL in SQL");
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment handle = arena.allocate(ADDRESS);
      check((int) PREPARE.invokeExact(db, arena.allocateFrom(sql), -1, handle, NULL));
      MemorySegment stmt = handle.get(ADDRESS, 0);
      if (stmt.equals(NULL)) throw new Database.Error("empty SQL");
      try {
        if (args.length != (int) ARG_COUNT.invokeExact(stmt)) throw new Database.Error("incorrect SQL argument count");
        for (int i = 0; i < args.length; i++) bind(arena, stmt, i + 1, Interpreter.identity(args[i]));
        String[] names = new String[(int) COUNT.invokeExact(stmt)];
        for (int i = 0; i < names.length; i++) names[i] = string((MemorySegment) NAME.invokeExact(stmt, i));
        List<Object[]> rows = new ArrayList<>();
        long size = 0;
        for (;;) {
          int code = (int) STEP.invokeExact(stmt);
          if (code == 101) break;
          if (code != 100) check(code);
          size += 32L + 32L * names.length;
          Object[] row = new Object[names.length];
          for (int i = 0; i < row.length; i++) {
            int type = (int) TYPE.invokeExact(stmt, i);
            if (type == 1) row[i] = (long) LONG.invokeExact(stmt, i);
            else if (type == 2) row[i] = (double) DOUBLE.invokeExact(stmt, i);
            else if (type == 3 || type == 4) {
              MethodHandle fn = type == 3 ? TEXT : BLOB;
              MemorySegment data = (MemorySegment) fn.invokeExact(stmt, i);
              int n = (int) BYTES.invokeExact(stmt, i);
              size += 2L * n;
              if (size > (8 << 20)) throw new Database.Error("cursor exceeds 8 MiB");
              byte[] bytes = n == 0 ? new byte[0] : data.reinterpret(n).toArray(JAVA_BYTE);
              row[i] = type == 3 ? new String(bytes, UTF_8) : bytes;
            }
          }
          if (size > (8 << 20)) throw new Database.Error("cursor exceeds 8 MiB");
          rows.add(row);
        }
        return new Database.Table(names, rows, (long) ID.invokeExact(db), (int) CHANGES.invokeExact(db));
      } finally {
        int code = (int) FINALIZE.invokeExact(stmt);
      }
    } catch (Throwable t) { throw failure(t); }
  }

  @Override public synchronized void close() {
    if (db.equals(NULL)) return;
    try {
      check((int) CLOSE.invokeExact(db));
      db = NULL;
    } catch (Throwable t) { throw failure(t); }
  }
}
