package dev.apksim.art;

import java.util.ArrayList;
import java.util.Collections;

/** SparseArray keeps entries in ascending key order. indexOfValue compares references. */
final class AndroidSparse {
  private final ArrayList<Long> keys = new ArrayList<>();
  private final ArrayList<Object> values = new ArrayList<>();

  static Object invoke(Vm.Obj self, String method, Object[] a) {
    if (method.equals("<init>()V") || method.equals("<init>(I)V")) {
      if (a.length != 0 && (int) a[0] < 0) throw new Vm.Thrown(new NegativeArraySizeException());
      self.data = new AndroidSparse();
      return null;
    }
    return ((AndroidSparse) self.data).call(method, a);
  }

  private Object call(String method, Object[] a) {
    long key = a.length > 0 && a[0] instanceof Number n ? n.longValue() : 0;
    int i = Collections.binarySearch(keys, key);
    switch (method) {
      case "get(J)Ljava/lang/Object;", "get(JLjava/lang/Object;)Ljava/lang/Object;",
           "get(I)Ljava/lang/Object;", "get(ILjava/lang/Object;)Ljava/lang/Object;" -> {
        return i >= 0 ? values.get(i) : a.length == 2 ? a[1] : null;
      }
      case "get(I)Z", "get(IZ)Z", "get(I)I", "get(II)I" -> {
        return i >= 0 ? values.get(i) : a.length == 2 ? a[1] : 0;
      }
      case "indexOfValue(Z)I", "indexOfValue(I)I" -> { return values.indexOf(a[0]); }
      case "size()I" -> { return keys.size(); }
      case "contains(J)Z", "contains(I)Z" -> { return i >= 0 ? 1 : 0; }
      case "indexOfKey(J)I", "indexOfKey(I)I" -> { return i; }
      case "indexOfValue(Ljava/lang/Object;)I" -> {
        for (int j = 0; j < values.size(); j++) if (values.get(j) == a[0]) return j;
        return -1;
      }
      case "keyAt(I)I" -> { return keys.get((int) a[0]).intValue(); }
      case "keyAt(I)J" -> { return keys.get((int) a[0]); }
      case "valueAt(I)Z", "valueAt(I)I", "valueAt(I)Ljava/lang/Object;" -> { return values.get((int) a[0]); }
      case "setValueAt(IZ)V", "setValueAt(II)V", "setValueAt(ILjava/lang/Object;)V" -> values.set((int) a[0], a[1]);
      case "put(IZ)V", "append(IZ)V", "put(II)V", "append(II)V",
           "put(JLjava/lang/Object;)V", "append(JLjava/lang/Object;)V",
           "put(ILjava/lang/Object;)V", "append(ILjava/lang/Object;)V" -> {
        if (i >= 0) values.set(i, a[1]);
        else { keys.add(~i, key); values.add(~i, a[1]); }
      }
      case "delete(J)V", "remove(J)V", "delete(I)V", "remove(I)V" -> {
        if (i >= 0) { keys.remove(i); values.remove(i); }
      }
      case "removeAt(I)V" -> { keys.remove((int) a[0]); values.remove((int) a[0]); }
      case "clear()V" -> { keys.clear(); values.clear(); }
      default -> throw new UnsupportedOperationException("SparseArray." + method);
    }
    return null;
  }
}
