package dev.apksim.art;

import java.util.LinkedHashMap;
import java.util.Objects;

/** Access-ordered Android cache. Guest removal and creation callbacks run outside the cache lock. */
final class AndroidLru {
  private static final String SIZE = "(Ljava/lang/Object;Ljava/lang/Object;)I";
  private static final String CREATE = "(Ljava/lang/Object;)Ljava/lang/Object;";
  private static final String REMOVE = "(ZLjava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V";
  private final LinkedHashMap<Object, Object> map = new LinkedHashMap<>(0, .75f, true);
  private final Vm vm;
  private final Vm.Obj self;
  private int capacity, size, hits, misses, puts, creates, evictions;

  private AndroidLru(Vm vm, Vm.Obj self, int capacity) {
    this.vm = vm;
    this.self = self;
    resize(capacity);
  }

  private synchronized void resize(int capacity) {
    if (capacity <= 0) throw new Vm.Thrown(new IllegalArgumentException("maxSize <= 0"));
    this.capacity = capacity;
  }

  private int weight(Object key, Object value) {
    if (!vm.hasMethod(self, "sizeOf", SIZE)) return 1;
    int weight = (int) vm.call(self, "sizeOf", SIZE, key, value);
    if (weight < 0) throw new Vm.Thrown(new IllegalStateException("negative size"));
    return weight;
  }

  private void removed(boolean eviction, Object key, Object old, Object value) {
    if (vm.hasMethod(self, "entryRemoved", REMOVE))
      vm.call(self, "entryRemoved", REMOVE, eviction ? 1 : 0, key, old, value);
  }

  private void trim(int limit) {
    while (true) {
      Object key, old;
      synchronized (this) {
        if (size < 0 || (map.isEmpty() && size != 0)) throw new Vm.Thrown(new IllegalStateException("inconsistent sizeOf"));
        if (size <= limit || map.isEmpty()) return;
        key = map.keySet().iterator().next();
        old = map.remove(key);
        size -= weight(key, old);
        evictions++;
      }
      removed(true, key, old, null);
    }
  }

  private Object get(Object key) {
    Objects.requireNonNull(key);
    synchronized (this) {
      Object value = map.get(key);
      if (value != null) { hits++; return value; }
      misses++;
    }
    if (!vm.hasMethod(self, "create", CREATE)) return null;
    Object created = vm.call(self, "create", CREATE, key);
    if (created == null) return null;
    Object existing;
    int limit;
    synchronized (this) {
      creates++;
      existing = map.putIfAbsent(key, created);
      if (existing == null) size += weight(key, created);
      limit = capacity;
    }
    if (existing != null) { removed(false, key, created, existing); return existing; }
    trim(limit);
    return created;
  }

  private Object update(Object key, Object value) {
    Objects.requireNonNull(key);
    Object old;
    int limit;
    synchronized (this) {
      if (value == null) old = map.remove(key);
      else {
        puts++;
        size += weight(key, value);
        old = map.put(key, value);
      }
      if (old != null) size -= weight(key, old);
      limit = capacity;
    }
    if (old != null) removed(false, key, old, value);
    if (value != null) trim(limit);
    return old;
  }

  static Object invoke(Vm vm, Vm.Obj self, String method, Object[] a) {
    AndroidLru cache = (AndroidLru) self.data;
    switch (method) {
      case "<init>(I)V" -> self.data = new AndroidLru(vm, self, (int) a[0]);
      case "get" + CREATE -> { return cache.get(a[0]); }
      case "put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;" -> { return cache.update(a[0], Objects.requireNonNull(a[1])); }
      case "remove" + CREATE -> { return cache.update(a[0], null); }
      case "resize(I)V" -> { cache.resize((int) a[0]); cache.trim((int) a[0]); }
      case "trimToSize(I)V" -> cache.trim((int) a[0]);
      case "evictAll()V" -> cache.trim(-1);
      case "sizeOf" + SIZE -> { return 1; }
      case "create" + CREATE, "entryRemoved" + REMOVE -> { return null; }
      default -> {
        synchronized (cache) {
          return switch (method) {
            case "size()I" -> cache.size;
            case "maxSize()I" -> cache.capacity;
            case "hitCount()I" -> cache.hits;
            case "missCount()I" -> cache.misses;
            case "putCount()I" -> cache.puts;
            case "createCount()I" -> cache.creates;
            case "evictionCount()I" -> cache.evictions;
            case "snapshot()Ljava/util/Map;" -> new LinkedHashMap<>(cache.map);
            default -> throw new UnsupportedOperationException("LruCache." + method);
          };
        }
      }
    }
    return null;
  }
}
