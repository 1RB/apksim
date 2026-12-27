package dev.apksim.art;

import dev.apksim.art.Vm.Obj;
import java.util.*;

/** Private SQLite databases scoped to one launch. Never pass guest filenames to the host library. */
final class Database implements AutoCloseable {
  private static final String PREFIX = "Landroid/database/sqlite/SQLite";
  private static final String PROGRAM = PREFIX + "Program;";
  private static final String STATEMENT = PREFIX + "Statement;";
  private static final String QUERY = PREFIX + "Query;";
  private static final String DRIVER = PREFIX + "CursorDriver;";
  private static final String SQL_CURSOR = PREFIX + "Cursor;";
  private static final String CLOSEABLE = PREFIX + "Closable;";
  private static final String HELPER = "Landroid/database/sqlite/SQLiteOpenHelper;";
  private static final String DB = "Landroid/database/sqlite/SQLiteDatabase;";
  private static final String VALUES = "Landroid/content/ContentValues;";
  private static final String CURSOR = "Landroid/database/Cursor;";
  private final Map<String, Connection> databases = new HashMap<>();
  // The monitor protects each statement. A transaction additionally owns its
  // connection between calls, including calls made via a second SQLiteOpenHelper.
  private final Map<Connection, Handle> transactions = new IdentityHashMap<>();
  private int temporary;

  static boolean handles(String owner) {
    return switch (owner) {
      case HELPER, DB, VALUES, CURSOR, PROGRAM, STATEMENT, QUERY, SQL_CURSOR, CLOSEABLE -> true;
      default -> false;
    };
  }

  record Table(String[] names, List<Object[]> rows, long lastId, int changes) {}
  interface Connection extends AutoCloseable {
    Table run(String sql, Object... args);
    @Override void close();
  }

  static Connection connect() {
    try {
      return (Connection) Class.forName("dev.apksim.art.Sqlite").getDeclaredConstructor().newInstance();
    } catch (ReflectiveOperationException | LinkageError error) {
      Throwable cause = error.getCause() == null ? error : error.getCause();
      throw new UnsupportedOperationException("SQLite needs a JDK 22+ build and system SQLite library: " + cause, cause);
    }
  }

  private static final class Helper {
    final String name;
    final int version;
    Obj handle;
    boolean opening;

    Helper(String name, int version) {
      if (version < 1) throw new Vm.Thrown(new IllegalArgumentException("invalid database version"));
      this.name = name;
      this.version = version;
    }
  }

  private final class Handle {
    final Connection connection;
    boolean closed, successful;
    Thread owner;
    Handle(Connection c) { connection = c; }

    Table run(String sql, Object... args) {
      for (;;) {
        if (closed) throw new Vm.Thrown(new IllegalStateException("database is closed"));
        Handle active = transactions.get(connection);
        if (active == null || active.owner == Thread.currentThread()) break;
        if (!active.owner.isAlive()) {
          active.finish(false);
          continue;
        }
        try { Database.this.wait(250); }
        catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new Vm.Thrown(new IllegalStateException("interrupted waiting for SQLite", e));
        }
      }
      return connection.run(sql, args);
    }

    void finish(boolean commit) {
      try {
        connection.run(commit ? "COMMIT" : "ROLLBACK");
      } catch (Error e) {
        if (commit) connection.run("ROLLBACK");
        throw e;
      } finally {
        owner = null;
        transactions.remove(connection);
        Database.this.notifyAll();
      }
    }

    void close() {
      if (owner != null) finish(false);
      closed = true;
      Database.this.notifyAll();
    }
  }

  private Obj open(Vm vm, Obj owner, Helper helper) {
    if (helper.opening) throw new Vm.Thrown(new IllegalStateException("recursive database open"));
    if (helper.handle != null && !((Handle) helper.handle.data).closed) return helper.handle;
    helper.opening = true;
    try {
      String name = helper.name == null ? "\0memory" + temporary++ : helper.name;
      Handle h = new Handle(databases.computeIfAbsent(name, ignored -> connect()));
      Obj db = vm.allocate(DB);
      db.data = h;
      if (vm.hasMethod(owner, "onConfigure", "(" + DB + ")V")) vm.call(owner, "onConfigure", "(" + DB + ")V", db);
      int version = ((Number) h.run("PRAGMA user_version").rows.get(0)[0]).intValue();
      if (version != helper.version) {
        h.run("BEGIN");
        try {
          if (version == 0) vm.call(owner, "onCreate", "(" + DB + ")V", db);
          else vm.call(owner, version > helper.version ? "onDowngrade" : "onUpgrade", "(" + DB + "II)V", db, version, helper.version);
          h.run("PRAGMA user_version = " + helper.version);
          h.run("COMMIT");
        } catch (RuntimeException e) {
          h.run("ROLLBACK");
          throw e;
        }
      }
      if (vm.hasMethod(owner, "onOpen", "(" + DB + ")V")) vm.call(owner, "onOpen", "(" + DB + ")V", db);
      return helper.handle = db;
    } finally {
      helper.opening = false;
    }
  }

  private static final class Values extends LinkedHashMap<String,Object> {}

  private static Object values(Obj self, String name, Object[] a) {
    if (name.equals("<init>")) {
      Values map = new Values();
      if (a.length == 1 && a[0] instanceof Obj o) map.putAll((Values) o.data);
      self.data = map;
      return null;
    }
    Values map = (Values) self.data;
    switch (name) {
      case "put" -> map.put((String) a[0], Interpreter.identity(a[1]));
      case "putNull" -> map.put((String) a[0], null);
      case "clear" -> map.clear();
      case "remove" -> map.remove(a[0]);
      case "size" -> { return map.size(); }
      case "containsKey" -> { return map.containsKey(a[0]) ? 1 : 0; }
      case "get" -> { return Interpreter.boxed(map.get(a[0])); }
      case "getAsString" -> { return Objects.toString(map.get(a[0]), null); }
      default -> throw new UnsupportedOperationException(VALUES + "." + name);
    }
    return null;
  }

  private static String quote(String name) { return "\"" + name.replace("\"", "\"\"") + "\""; }
  private static Object[] params(Object args) { return args == null ? new Object[0] : (Object[]) args; }
  private static String where(Object clause) { return clause == null || clause.equals("") ? "" : " WHERE " + clause; }

  private static final class Program {
    private final Handle handle;
    private final String sql;
    private final List<Object> args = new ArrayList<>();
    private boolean closed;
    Program(Handle handle, String sql) { this.handle = handle; this.sql = sql; }

    Table run() {
      if (closed) throw new Vm.Thrown(new IllegalStateException("closed SQLite program"));
      return handle.run(sql, args.toArray());
    }

    Object invoke(String name, Object[] a) {
      if (name.equals("close")) { closed = true; args.clear(); return null; }
      if (closed) throw new Vm.Thrown(new IllegalStateException("closed SQLite program"));
      switch (name) {
        case "bindNull", "bindString", "bindLong", "bindDouble", "bindBlob" -> {
          int index = (int) a[0];
          if (index <= 0 || index > 32766) throw new Vm.Thrown(new IllegalArgumentException("bind index " + index));
          Object value = switch (name) {
            case "bindNull" -> null;
            case "bindDouble" -> Double.longBitsToDouble((long) a[1]);
            case "bindBlob" -> ((byte[]) a[1]).clone();
            default -> a[1];
          };
          while (args.size() < index) args.add(null);
          args.set(index - 1, value);
        }
        case "clearBindings" -> Collections.fill(args, null);
        case "execute" -> run();
        case "executeInsert" -> {
          Table t = run();
          return t.changes == 0 ? -1L : t.lastId;
        }
        case "executeUpdateDelete" -> { return run().changes; }
        case "simpleQueryForString", "simpleQueryForLong" -> {
          Table t = run();
          if (t.rows.isEmpty()) throw new Vm.Thrown(new Obj(PREFIX + "DoneException;"));
          Object v = t.rows.get(0)[0];
          if (name.equals("simpleQueryForString")) return Objects.toString(v, null);
          return v == null ? 0L : v instanceof Number n ? n.longValue() : Long.parseLong(v.toString());
        }
        default -> throw new UnsupportedOperationException(PROGRAM + "." + name);
      }
      return null;
    }
  }

  private Object database(Vm vm, Obj peer, Handle h, String name, Object[] a) {
    switch (name) {
      case "compileStatement" -> {
        Obj statement = vm.allocate(STATEMENT);
        statement.data = new Program(h, (String) a[0]);
        return statement;
      }
      case "rawQueryWithFactory" -> {
        if (a.length > 4 && a[4] != null) throw new UnsupportedOperationException("query cancellation signal");
        Program request = new Program(h, (String) a[1]);
        Collections.addAll(request.args, params(a[2]));
        if (a[0] == null) return cursor(request.run());
        Obj query = vm.allocate(QUERY);
        query.data = request;
        return vm.call(a[0], "newCursor", "(" + DB + DRIVER + "Ljava/lang/String;" + QUERY + ")" + CURSOR,
            peer, vm.allocate(DRIVER), a[3], query);
      }
      case "execSQL" -> h.run((String) a[0], params(a.length == 1 ? null : a[1]));
      case "insert", "insertOrThrow", "replace", "replaceOrThrow" -> {
        Values v = (Values) ((Obj) a[2]).data;
        StringJoiner keys = new StringJoiner(","), marks = new StringJoiner(",");
        for (String key : v.keySet()) { keys.add(quote(key)); marks.add("?"); }
        if (v.isEmpty() && a[1] != null) { keys.add(quote((String) a[1])); marks.add("NULL"); }
        String op = name.startsWith("replace") ? "REPLACE" : "INSERT";
        String suffix = keys.length() == 0 ? " DEFAULT VALUES" : "(" + keys + ") VALUES(" + marks + ")";
        try {
          return h.run(op + " INTO " + quote((String) a[0]) + suffix, v.values().toArray()).lastId;
        } catch (Database.Error e) {
          if (name.endsWith("OrThrow")) throw e;
          return -1L;
        }
      }
      case "update" -> {
        Values v = (Values) ((Obj) a[1]).data;
        StringJoiner columns = new StringJoiner(",");
        for (String key : v.keySet()) columns.add(quote(key) + "=?");
        List<Object> values = new ArrayList<>(v.values());
        Collections.addAll(values, params(a[3]));
        return h.run("UPDATE " + quote((String) a[0]) + " SET " + columns + where(a[2]), values.toArray()).changes;
      }
      case "delete" -> { return h.run("DELETE FROM " + quote((String) a[0]) + where(a[1]), params(a[2])).changes; }
      case "query" -> {
        int first = a[0] instanceof Integer ? 1 : 0;
        String[] columns = (String[]) a[first + 1];
        StringBuilder sql = new StringBuilder("SELECT ");
        if (first == 1 && (int) a[0] != 0) sql.append("DISTINCT ");
        sql.append(columns == null || columns.length == 0 ? "*" : String.join(",", columns));
        sql.append(" FROM ").append(a[first]).append(where(a[first + 2]));
        String[] clauses = {" GROUP BY ", " HAVING ", " ORDER BY ", " LIMIT "};
        for (int i = 0; i < clauses.length && first + 4 + i < a.length; i++)
          if (a[first + 4 + i] instanceof String value && !value.isEmpty()) sql.append(clauses[i]).append(value);
        Obj result = vm.allocate(CURSOR);
        result.data = new Cursor(h.run(sql.toString(), params(a[first + 3])));
        return result;
      }
      case "getVersion" -> { return ((Number) h.run("PRAGMA user_version").rows.get(0)[0]).intValue(); }
      case "rawQuery" -> {
        if (a.length > 2 && a[2] != null) throw new UnsupportedOperationException("query cancellation signal");
        Obj result = vm.allocate(CURSOR);
        result.data = new Cursor(h.run((String) a[0], params(a[1])));
        return result;
      }
      case "enableWriteAheadLogging", "isWriteAheadLoggingEnabled" -> { return 0; }
      case "disableWriteAheadLogging" -> { return null; }
      case "setMaxSqlCacheSize" -> {
        if ((int) a[0] < 0 || (int) a[0] > 100) throw new Vm.Thrown(new IllegalArgumentException("SQL cache size"));
      }
      case "isOpen" -> { return h.closed ? 0 : 1; }
      case "close" -> h.close();
      case "beginTransaction", "beginTransactionNonExclusive" -> {
        h.run("BEGIN IMMEDIATE");
        h.owner = Thread.currentThread();
        transactions.put(h.connection, h);
        h.successful = false;
      }
      case "inTransaction" -> { return h.owner == Thread.currentThread() ? 1 : 0; }
      case "setTransactionSuccessful" -> {
        if (h.owner != Thread.currentThread() || h.successful) throw new Vm.Thrown(new IllegalStateException());
        h.successful = true;
      }
      case "endTransaction" -> {
        if (h.owner != Thread.currentThread()) throw new Vm.Thrown(new IllegalStateException());
        h.finish(h.successful);
      }
      default -> throw new UnsupportedOperationException(DB + "." + name);
    }
    return null;
  }

  static Obj cursor(Table table) {
    Obj result = new Obj(CURSOR);
    result.data = new Cursor(table);
    return result;
  }

  private static final class Cursor {
    Table table;
    int position = -1;
    Cursor(Table table) { this.table = table; }

    Object invoke(String name, Object[] a) {
      if (name.equals("close")) { table = null; return null; }
      if (name.equals("isClosed")) return table == null ? 1 : 0;
      if (table == null) throw new Vm.Thrown(new IllegalStateException("closed cursor"));
      int count = table.rows.size();
      switch (name) {
        case "getCount": return count;
        case "getPosition": return position;
        case "getColumnNames": return table.names.clone();
        case "getColumnName": return table.names[(int) a[0]];
        case "getColumnCount": return table.names.length;
        case "getColumnIndex": case "getColumnIndexOrThrow":
          for (int i = 0; i < table.names.length; i++) if (table.names[i].equalsIgnoreCase((String) a[0])) return i;
          if (name.endsWith("OrThrow")) throw new Vm.Thrown(new IllegalArgumentException((String) a[0]));
          return -1;
        case "moveToFirst": case "moveToLast": case "moveToNext": case "moveToPrevious": case "moveToPosition":
          int next = switch (name) {
            case "moveToFirst" -> 0;
            case "moveToLast" -> count - 1;
            case "moveToNext" -> position + 1;
            case "moveToPrevious" -> position - 1;
            default -> (int) a[0];
          };
          position = Math.max(-1, Math.min(next, count));
          return position >= 0 && position < count ? 1 : 0;
      }
      if (a.length != 1 || !(a[0] instanceof Integer i)) throw new UnsupportedOperationException(CURSOR + "." + name);
      Object v = table.rows.get(position)[i];
      return switch (name) {
        case "getString" -> Objects.toString(v, null);
        case "getBlob" -> v == null ? null : ((byte[]) v).clone();
        case "isNull" -> v == null ? 1 : 0;
        case "getType" -> v == null ? 0 : v instanceof Long ? 1 : v instanceof Double ? 2 : v instanceof String ? 3 : 4;
        case "getLong" -> v == null ? 0L : v instanceof Number n ? n.longValue() : Long.parseLong((String) v);
        case "getInt" -> v == null ? 0 : v instanceof Number n ? n.intValue() : Integer.parseInt((String) v);
        case "getDouble" -> Double.doubleToRawLongBits(v == null ? 0 : Double.parseDouble(v.toString()));
        case "getFloat" -> Float.floatToRawIntBits(v == null ? 0 : Float.parseFloat(v.toString()));
        default -> throw new UnsupportedOperationException(CURSOR + "." + name);
      };
    }
  }

  static final class Error extends RuntimeException { Error(String message) { super(message); } }

  synchronized Object invoke(Vm vm, String owner, String method, Obj self, Object[] a) {
    String name = method.substring(0, method.indexOf('('));
    try {
      if (owner.equals(VALUES)) return values(self, name, a);
      if (self != null && self.data instanceof Program p) return p.invoke(name, a);
      if (owner.equals(SQL_CURSOR) && name.equals("<init>")) {
        self.data = new Cursor(((Program) ((Obj) a[a.length - 1]).data).run());
        return null;
      }
      if (self != null && self.data instanceof Cursor c) return c.invoke(name, a);
      if (owner.equals(DB) || owner.equals(CLOSEABLE) && self.data instanceof Handle)
        return database(vm, self, (Handle) self.data, name, a);
      switch (method) {
        case "getDatabaseName()Ljava/lang/String;": return ((Helper) self.data).name;
        case "setWriteAheadLoggingEnabled(Z)V": return null; // In-memory private databases cannot use WAL.
        case "<init>(Landroid/content/Context;Ljava/lang/String;Landroid/database/sqlite/SQLiteDatabase$CursorFactory;ILandroid/database/DatabaseErrorHandler;)V":
        case "<init>(Landroid/content/Context;Ljava/lang/String;Landroid/database/sqlite/SQLiteDatabase$CursorFactory;I)V":
          if (a[2] != null) throw new UnsupportedOperationException("custom SQLite cursor factory");
          self.data = new Helper((String) a[1], (int) a[3]);
          return null;
        case "getReadableDatabase()" + DB: case "getWritableDatabase()" + DB:
          return open(vm, self, (Helper) self.data);
        case "close()V":
          Helper helper = (Helper) self.data;
          if (helper.handle != null) ((Handle) helper.handle.data).close();
          return null;
        case "onConfigure(" + DB + ")V": case "onOpen(" + DB + ")V": return null;
        default: throw new UnsupportedOperationException(owner + "." + method);
      }
    } catch (Error e) {
      Obj error = vm.allocate("Landroid/database/sqlite/SQLiteException;");
      error.data = e.getMessage();
      throw new Vm.Thrown(error);
    }
  }

  @Override public synchronized void close() {
    for (Handle handle : List.copyOf(transactions.values())) handle.close();
    databases.values().forEach(Connection::close);
    databases.clear();
  }
}
