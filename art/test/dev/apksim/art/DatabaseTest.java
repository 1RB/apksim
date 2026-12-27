package dev.apksim.art;

import java.util.*;
import java.nio.file.Path;
import java.util.concurrent.*;

public final class DatabaseTest {
  private static void expect(Object value, Object expected) {
    if (!Objects.deepEquals(value, expected)) throw new AssertionError(value + " != " + expected);
  }
  private static void transactions(Path path) throws Exception {
    Apk apk = Apk.read(path);
    Vm vm = new Vm(apk.files(), apk.manifest().packageName());
    try (var databases = vm.framework.database; var workers = vm.threads) {
      Vm.Obj helper = vm.allocate("Ldev/apksim/composeapp/Db;");
      vm.call(helper, "<init>", "(Landroid/content/Context;)V", vm.allocate("Landroid/content/Context;"));
      Object db = vm.call(helper, "getWritableDatabase", "()Landroid/database/sqlite/SQLiteDatabase;");
      vm.call(db, "beginTransaction", "()V");
      vm.call(helper, "rename", "(JLjava/lang/String;)V", 1L, "uncommitted");
      CountDownLatch entered = new CountDownLatch(1);
      FutureTask<Object> task = new FutureTask<>(() -> {
        expect(vm.call(db, "inTransaction", "()Z"), 0);
        entered.countDown();
        vm.call(helper, "rename", "(JLjava/lang/String;)V", 2L, "committed");
        return vm.call(db, "rawQuery", "(Ljava/lang/String;[Ljava/lang/String;)Landroid/database/Cursor;",
            "select title from trips order by id", null);
      });
      Thread t = new Thread(task);
      t.setDaemon(true);
      t.start();
      try {
        if (!entered.await(5, TimeUnit.SECONDS)) throw new AssertionError("missing database worker");
        try { task.get(100, TimeUnit.MILLISECONDS); throw new AssertionError("cross-thread transaction"); }
        catch (TimeoutException expected) {}
      } finally {
        vm.call(db, "endTransaction", "()V"); // roll back only this thread's update
      }
      Object cursor = task.get(5, TimeUnit.SECONDS);
      for (String name : List.of("Italian vacation", "committed")) {
        expect(vm.call(cursor, "moveToNext", "()Z"), 1);
        expect(vm.call(cursor, "getString", "(I)Ljava/lang/String;", 0), name);
      }
      vm.call(cursor, "close", "()V");
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length != 0) transactions(Path.of(args[0]));
    try (Database.Connection db = Database.connect()) {
      db.run("CREATE TABLE people (id INTEGER PRIMARY KEY, name TEXT UNIQUE, number REAL, content BLOB)");
      byte[] bytes = {0, 1, 2, -1};
      String name = "Café\0🍏";
      expect(db.run("INSERT INTO people (name, number, content) VALUES (?, ?, ?)", name, 2.5, bytes).lastId(), 1L);
      expect(db.run("SELECT * FROM people").rows().get(0), new Object[]{1L, name, 2.5, bytes});
      db.run("BEGIN");
      expect(db.run("UPDATE people SET name=? WHERE id=?", "new", 1L).changes(), 1);
      db.run("ROLLBACK");
      expect(db.run("SELECT name FROM people").rows().get(0)[0], name);
      expect(db.run("SELECT NULL, ?, ?", "", new byte[0]).rows().get(0), new Object[]{null, "", new byte[0]});
      for (String sql : List.of("ATTACH ':memory:' AS second", "PRAGMA writable_schema = ON", "select load_extension('')")) {
        try { db.run(sql); throw new AssertionError("accepted " + sql); }
        catch (Database.Error expected) {}
      }
    }
    System.out.println("SQLite checks passed");
  }
}
