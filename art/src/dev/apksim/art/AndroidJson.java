package dev.apksim.art;

import java.util.*;

/** The object and array writing subset of Android org.json, used for platform messages. */
final class AndroidJson {
  static final String OBJECT = "Lorg/json/JSONObject;", ARRAY = "Lorg/json/JSONArray;";
  static final Vm.Obj NULL = new Vm.Obj("Ljava/lang/Object;");

  private static String quote(String text) {
    if (text == null) return "\"\"";
    StringBuilder out = new StringBuilder("\"");
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      switch (c) {
        case '"', '/', '\\' -> out.append('\\').append(c);
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        case '\t' -> out.append("\\t");
        case '\f' -> out.append("\\f");
        case '\b' -> out.append("\\b");
        default -> {
          if (c < ' ') out.append("\\u").append(HexFormat.of().toHexDigits(c));
          else out.append(c);
        }
      }
    }
    return out.append('"').toString();
  }

  private static String encode(Object value, int depth) {
    if (value == null || value == NULL) return "null";
    if (depth >= 128) throw new UnsupportedOperationException("JSON nesting limit");
    if (value instanceof Vm.Obj o) value = o.data;
    if (value instanceof Boolean || value instanceof Number n && Double.isFinite(n.doubleValue())) return value.toString();
    if (value instanceof String text) return quote(text);
    if (value instanceof Map<?, ?> map) {
      StringJoiner out = new StringJoiner(",", "{", "}");
      map.forEach((k, v) -> out.add(quote((String) k) + ":" + encode(v, depth + 1)));
      return out.toString();
    }
    if (value instanceof Collection<?> list) {
      StringJoiner out = new StringJoiner(",", "[", "]");
      for (Object item : list) out.add(encode(item, depth + 1));
      return out.toString();
    }
    throw new UnsupportedOperationException("unsupported JSON value");
  }

  @SuppressWarnings("unchecked")
  static Object invoke(String owner, Vm.Obj self, String key, Object[] a) {
    switch (key) {
      case "quote(Ljava/lang/String;)Ljava/lang/String;" -> { return quote((String) a[0]); }
      case "<init>()V" -> self.data = owner.equals(OBJECT) ? new LinkedHashMap<>() : new ArrayList<>();
      case "<init>(Ljava/util/Map;)V" -> self.data = new LinkedHashMap<>((Map<?, ?>) Interpreter.identity(a[0]));
      case "<init>(Ljava/util/Collection;)V" -> self.data = new ArrayList<>((Collection<?>) Interpreter.identity(a[0]));
      case "toString()Ljava/lang/String;" -> { return encode(self, 0); }
      case "put(Ljava/lang/String;Ljava/lang/Object;)" + OBJECT, "put(Ljava/lang/String;Z)" + OBJECT,
           "put(Ljava/lang/String;I)" + OBJECT, "put(Ljava/lang/String;D)" + OBJECT, "put(Ljava/lang/String;J)" + OBJECT -> {
        Map<String, Object> map = (Map<String, Object>) self.data;
        Object value = Core.host(a[1], key.substring("put(Ljava/lang/String;".length(), key.indexOf(')')));
        if (value == null) map.remove(a[0]);
        else map.put((String) a[0], value);
        return self;
      }
      case "put(Ljava/lang/Object;)" + ARRAY, "put(I)" + ARRAY, "put(Z)" + ARRAY, "put(J)" + ARRAY, "put(D)" + ARRAY -> {
        ((List<Object>) self.data).add(Core.host(a[0], key.substring(4, key.indexOf(')'))));
        return self;
      }
      default -> throw new UnsupportedOperationException(owner + "." + key);
    }
    return null;
  }
}
