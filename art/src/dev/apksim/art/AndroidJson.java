package dev.apksim.art;

import java.util.*;

/** The platform message subset of Android org.json, used for platform messages. */
final class AndroidJson {
  static final String OBJECT = "Lorg/json/JSONObject;", ARRAY = "Lorg/json/JSONArray;";
  static final Vm.Obj NULL = new Vm.Obj("Ljava/lang/Object;");

  static final String TOKENER = "Lorg/json/JSONTokener;", ERROR = "Lorg/json/JSONException;";

  static boolean handles(String type) {
    return type.equals(OBJECT) || type.equals(ARRAY) || type.equals(TOKENER) || type.equals(ERROR);
  }

  private static Vm.Thrown invalid() {
    Vm.Obj error = new Vm.Obj(ERROR);
    error.data = new IllegalArgumentException("Invalid JSON value");
    return new Vm.Thrown(error);
  }

  private static final class Reader {
    final String text;
    int pos;
    Reader(String text) { this.text = text; }

    private char next() {
      if (pos >= text.length()) throw invalid();
      return text.charAt(pos++);
    }

    private boolean take(char c) {
      while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) pos++;
      if (pos >= text.length() || text.charAt(pos) != c) return false;
      pos++;
      return true;
    }

    private String string() {
      StringBuilder out = new StringBuilder();
      while (true) {
        char c = next();
        if (c == '"') return out.toString();
        if (c < ' ') throw invalid();
        if (c == '\\') c = switch (next()) {
          case '\\' -> '\\';
          case '/' -> '/';
          case '"' -> '"';
          case 'b' -> '\b';
          case 'f' -> '\f';
          case 'n' -> '\n';
          case 'r' -> '\r';
          case 't' -> '\t';
          case 'u' -> {
            int value = 0;
            for (int i = 0; i < 4; i++) {
              int digit = Character.digit(next(), 16);
              if (digit < 0) throw invalid();
              value = value * 16 + digit;
            }
            yield (char) value;
          }
          default -> throw invalid();
        };
        out.append(c);
      }
    }

    Object read(int depth) {
      if (depth >= 128) throw invalid();
      if (take('"')) return string();
      if (take('{')) {
        Vm.Obj object = new Vm.Obj(OBJECT);
        Map<String, Object> map = new LinkedHashMap<>();
        object.data = map;
        if (take('}')) return object;
        do {
          if (!take('"')) throw invalid();
          String name = string();
          if (!take(':')) throw invalid();
          map.put(name, read(depth + 1));
        } while (take(','));
        if (!take('}')) throw invalid();
        return object;
      }
      if (take('[')) {
        Vm.Obj array = new Vm.Obj(ARRAY);
        List<Object> list = new ArrayList<>();
        array.data = list;
        if (take(']')) return array;
        do { list.add(read(depth + 1)); } while (take(','));
        if (!take(']')) throw invalid();
        return array;
      }
      int start = pos;
      while (pos < text.length() && ",]} \n\r\t".indexOf(text.charAt(pos)) < 0) pos++;
      String token = text.substring(start, pos);
      switch (token) {
        case "null": return NULL;
        case "true": return true;
        case "false": return false;
      }
      try {
        long number = Long.parseLong(token);
        if ((int) number == number) return (int) number;
        return number;
      } catch (NumberFormatException e) {
        try {
          double number = Double.parseDouble(token);
          if (Double.isFinite(number)) return number;
        } catch (NumberFormatException ignored) {}
        throw invalid();
      }
    }
  }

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
    if (a.length > 0 && a[0] instanceof Vm.Obj s && s.type.equals("Ljava/lang/String;")) a[0] = s.data;
    switch (key) {
      case "<init>(Ljava/lang/String;)V" -> {
        if (owner.equals(ERROR)) self.data = new IllegalArgumentException((String) a[0]);
        else {
          Reader reader = new Reader((String) a[0]);
          if (owner.equals(TOKENER)) self.data = reader;
          else if (reader.read(0) instanceof Vm.Obj o && o.type.equals(owner)) self.data = o.data;
          else throw invalid();
        }
        return null;
      }
      case "more()Z" -> { Reader r = (Reader) self.data; return r.pos < r.text.length() ? 1 : 0; }
      case "nextValue()Ljava/lang/Object;" -> { return Interpreter.boxed(((Reader) self.data).read(0)); }
      case "length()I" -> { return self.data instanceof List<?> l ? l.size() : ((Map<?, ?>) self.data).size(); }
    }
    if (a.length > 0 && (key.startsWith("get") || key.startsWith("opt") || key.startsWith("isNull(") || key.startsWith("has("))) {
      Object value;
      if (self.data instanceof List<?> l) {
        int index = (int) a[0];
        value = index < 0 || index >= l.size() ? null : l.get(index);
      } else value = ((Map<?, ?>) self.data).get(a[0]);
      if (key.startsWith("isNull(")) return value == null || value == NULL ? 1 : 0;
      if (key.startsWith("has(")) return value == null ? 0 : 1;
      if (value == null && key.startsWith("get")) throw invalid();
      if (key.startsWith("get(") || key.startsWith("opt(")) return Interpreter.boxed(value);
      if (key.startsWith("getString(") || key.startsWith("optString("))
        return value == null ? "" : value instanceof String s ? s : encode(value, 0);
      if (key.startsWith("getJSON") && value instanceof Vm.Obj o && key.endsWith(")" + o.type)) return value;
      if (key.startsWith("getInt(") && value instanceof Number n) return n.intValue();
      if (key.startsWith("getDouble(") && value instanceof Number n) return Double.doubleToRawLongBits(n.doubleValue());
      if (key.startsWith("getBoolean(") || key.startsWith("optBoolean(")) {
        if (value instanceof Boolean b) return b ? 1 : 0;
        if (key.startsWith("opt")) return a.length > 1 ? a[1] : 0;
      }
      throw invalid();
    }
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
