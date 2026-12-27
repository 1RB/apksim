package dev.apksim.art;

import dev.apksim.art.Vm.Obj;
import java.util.ArrayList;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** Primitive extras for explicit intents and bundles. Crossing the activity boundary takes a copy. */
final class Extras {
  static final String INTENT = "Landroid/content/Intent;";
  static final String BUNDLE = "Landroid/os/Bundle;";
  final String target;
  private String action, packageName, mimeType;
  private int flags;
  private Obj data;
  static final String URI_TYPE = "Landroid/net/Uri;";
  private final Map<String, Object> values = new HashMap<>();

  Extras(String target) { this.target = target; }

  // The request code and these fields identify an explicit PendingIntent. Extras do not.
  record Filter(String target, String pkg, String action, String type, URI data) {}
  Filter filter() { return new Filter(target, packageName, action, mimeType, data == null ? null : (URI) data.data); }

  static Map<String, Object> values(Obj bundle) {
    return bundle == null ? Map.of() : java.util.Collections.unmodifiableMap(((Extras) bundle.data).values);
  }

  static Obj metadata(Map<String, Object> values) {
    if (values.isEmpty()) return null;
    Obj result = new Obj(BUNDLE);
    Extras extras = new Extras(null);
    extras.values.putAll(values);
    result.data = extras;
    return result;
  }

  static Obj copy(Obj item) {
    if (item == null) return null;
    Obj result = new Obj(item.type);
    Extras source = (Extras) item.data;
    Extras dest = new Extras(source.target);
    result.data = dest;
    dest.action = source.action;
    dest.flags = source.flags;
    dest.data = source.data;
    dest.packageName = source.packageName;
    dest.mimeType = source.mimeType;
    source.values.forEach((key, value) -> dest.values.put(key, value instanceof byte[] b ? b.clone()
        : value instanceof Obj bundle && bundle.data instanceof Extras ? copy(bundle)
        : Interpreter.identity(value) instanceof ArrayList<?> list ? new ArrayList<>(list) : value));
    return result;
  }

  /** UriMatcher tests child patterns in registration order, one path segment at a time. */
  static final class Matcher {
    static final String TYPE = "Landroid/content/UriMatcher;";
    private final Map<String, Matcher> children = new java.util.LinkedHashMap<>();
    private int code = -1;

    private Matcher next(String token) {
      for (var child : children.entrySet()) {
        String pattern = child.getKey();
        if (pattern.equals("*") || (pattern.equals("#") ? token.chars().allMatch(c -> c >= '0' && c <= '9')
            : pattern.equals(token))) return child.getValue();
      }
      return null;
    }

    private int match(URI uri) {
      Matcher node = this;
      if (uri.getAuthority() != null) node = node.next(uri.getAuthority());
      for (String part : segments(uri)) {
        if (node == null) return -1;
        node = node.next(part);
      }
      return node == null ? -1 : node.code;
    }

    static Object invoke(Obj self, String method, Object[] args) {
      Matcher root = (Matcher) self.data;
      switch (method) {
        case "<init>(I)V" -> {
          Matcher node = new Matcher();
          node.code = (int) args[0];
          self.data = node;
        }
        case "addURI(Ljava/lang/String;Ljava/lang/String;I)V" -> {
          if ((int) args[2] < 0) throw new Vm.Thrown(new IllegalArgumentException("negative code"));
          Matcher node = root.children.computeIfAbsent((String) args[0], k -> new Matcher());
          if (args[1] instanceof String path) for (String part : path.split("/")) {
            if (!part.isEmpty()) node = node.children.computeIfAbsent(part, k -> new Matcher());
          }
          node.code = (int) args[2];
        }
        case "match(" + URI_TYPE + ")I" -> { return root.match((URI) ((Obj) args[0]).data); }
        default -> throw new UnsupportedOperationException(TYPE + "." + method);
      }
      return null;
    }
  }

  static Obj uri(URI address) {
    Obj obj = new Obj(URI_TYPE);
    obj.data = address;
    return obj;
  }

  static Obj link(String target, URI address) {
    Obj intent = new Obj(INTENT);
    Extras extras = new Extras(target);
    extras.action = "android.intent.action.VIEW";
    extras.data = uri(address);
    intent.data = extras;
    return intent;
  }

  private static String parameter(String query, String name) {
    if (query == null) return null;
    for (String pair : query.split("&")) {
      int at = pair.indexOf('=');
      String key = at == -1 ? pair : pair.substring(0, at);
      if (name.equals(URLDecoder.decode(key, StandardCharsets.UTF_8)))
        return at == -1 ? "" : URLDecoder.decode(pair.substring(at + 1), StandardCharsets.UTF_8);
    }
    return null;
  }

  private static java.util.List<String> segments(URI uri) {
    ArrayList<String> parts = new ArrayList<>();
    if (uri.getRawPath() != null) for (String path : uri.getRawPath().split("/")) {
      if (!path.isEmpty()) parts.add(URLDecoder.decode(path.replace("+", "%2B"), StandardCharsets.UTF_8));
    }
    return java.util.Collections.unmodifiableList(parts);
  }

  static Object address(Obj self, String method, Object[] args) {
    if (method.equals("parse(Ljava/lang/String;)Landroid/net/Uri;")) return uri(URI.create((String) args[0]));
    URI uri = (URI) self.data;
    return switch (method) {
      case "toString()Ljava/lang/String;" -> uri.toString();
      case "getScheme()Ljava/lang/String;" -> uri.getScheme();
      case "getHost()Ljava/lang/String;" -> uri.getHost();
      case "getAuthority()Ljava/lang/String;" -> uri.getAuthority();
      case "getPathSegments()Ljava/util/List;" -> segments(uri);
      case "getLastPathSegment()Ljava/lang/String;" -> {
        var parts = segments(uri);
        yield parts.isEmpty() ? null : parts.get(parts.size() - 1);
      }
      case "getPath()Ljava/lang/String;" -> uri.getPath();
      case "getQuery()Ljava/lang/String;" -> uri.getQuery();
      case "getQueryParameter(Ljava/lang/String;)Ljava/lang/String;" -> parameter(uri.getRawQuery(), (String) args[0]);
      case "getBooleanQueryParameter(Ljava/lang/String;Z)Z" -> {
        String value = parameter(uri.getRawQuery(), (String) args[0]);
        yield value == null ? args[1] : value.equals("0") || value.equalsIgnoreCase("false") ? 0 : 1;
      }
      default -> throw new UnsupportedOperationException(self.type + "." + method);
    };
  }

  static Object invoke(Vm vm, Obj self, String method, Object[] args) {
    Extras extras = (Extras) self.data;
    switch (method) {
      case "<init>()V", "<init>(I)V" -> self.data = new Extras(null);
      case "<init>(Ljava/lang/String;)V" -> {
        self.data = new Extras(null);
        ((Extras) self.data).action = (String) args[0];
      }
      case "setPackage(Ljava/lang/String;)Landroid/content/Intent;" -> { extras.packageName = (String) args[0]; return self; }
      case "getPackage()Ljava/lang/String;" -> { return extras.packageName; }
      case "addFlags(I)Landroid/content/Intent;" -> { extras.flags |= (int) args[0]; return self; }
      case "setFlags(I)Landroid/content/Intent;" -> { extras.flags = (int) args[0]; return self; }
      case "removeFlags(I)V" -> extras.flags &= ~(int) args[0];
      case "getFlags()I" -> { return extras.flags; }
      case "setType(Ljava/lang/String;)Landroid/content/Intent;" -> { extras.data = null; extras.mimeType = (String) args[0]; return self; }
      case "getType()Ljava/lang/String;" -> { return extras.mimeType; }
      case "getAction()Ljava/lang/String;" -> { return extras.action; }
      case "setAction(Ljava/lang/String;)Landroid/content/Intent;" -> { extras.action = (String) args[0]; return self; }
      case "isEmpty()Z" -> { return extras.values.isEmpty() ? 1 : 0; }
      case "size()I" -> { return extras.values.size(); }
      case "clear()V" -> extras.values.clear();
      case "keySet()Ljava/util/Set;" -> { return extras.values.keySet(); }
      case "remove(Ljava/lang/String;)V", "removeExtra(Ljava/lang/String;)V" -> extras.values.remove(args[0]);
      case "get(Ljava/lang/String;)Ljava/lang/Object;" -> { return Interpreter.boxed(extras.values.get(args[0])); }
      case "putAll(Landroid/os/Bundle;)V", "putExtras(Landroid/os/Bundle;)Landroid/content/Intent;" -> {
        extras.values.putAll(((Extras) ((Obj) args[0]).data).values);
        return self;
      }
      case "getExtras()Landroid/os/Bundle;" -> {
        if (extras.values.isEmpty()) return null;
        Obj bundle = new Obj(BUNDLE);
        bundle.data = copy(self).data;
        return bundle;
      }
      case "getBoolean(Ljava/lang/String;)Z", "getBoolean(Ljava/lang/String;Z)Z", "getBooleanExtra(Ljava/lang/String;Z)Z" -> {
        return extras.values.get(args[0]) instanceof Boolean b ? (b ? 1 : 0) : args.length == 1 ? 0 : args[1];
      }
      case "putExtra(Ljava/lang/String;Z)Landroid/content/Intent;", "putBoolean(Ljava/lang/String;Z)V" -> {
        extras.values.put((String) args[0], (int) args[1] != 0);
        return self;
      }
      case "getLong(Ljava/lang/String;)J", "getLong(Ljava/lang/String;J)J", "getLongExtra(Ljava/lang/String;J)J" -> {
        return extras.values.get(args[0]) instanceof Long v ? v : args.length == 1 ? 0L : args[1];
      }
      case "<init>(Landroid/content/Context;Ljava/lang/Class;)V" -> self.data = new Extras(((Vm.Type) args[1]).descriptor());
      case "<init>(Landroid/content/Intent;)V", "<init>(Landroid/os/Bundle;)V" -> self.data = copy((Obj) args[0]).data;
      case "getData()Landroid/net/Uri;" -> { return extras.data; }
      case "getDataString()Ljava/lang/String;" -> { return extras.data == null ? null : extras.data.data.toString(); }
      case "setData(Landroid/net/Uri;)Landroid/content/Intent;" -> {
        extras.data = (Obj) args[0];
        extras.mimeType = null;
        return self;
      }
      case "getStringExtra(Ljava/lang/String;)Ljava/lang/String;", "getString(Ljava/lang/String;)Ljava/lang/String;",
           "getString(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;" -> {
        return extras.values.get(args[0]) instanceof String s ? s : args.length == 1 ? null : args[1];
      }
      case "getIntExtra(Ljava/lang/String;I)I", "getInt(Ljava/lang/String;)I", "getInt(Ljava/lang/String;I)I" -> {
        return extras.values.get(args[0]) instanceof Integer i ? i : args.length == 1 ? 0 : args[1];
      }
      case "getSerializableExtra(Ljava/lang/String;)Ljava/io/Serializable;",
           "getSerializable(Ljava/lang/String;)Ljava/io/Serializable;",
           "getSerializableExtra(Ljava/lang/String;Ljava/lang/Class;)Ljava/io/Serializable;",
           "getSerializable(Ljava/lang/String;Ljava/lang/Class;)Ljava/io/Serializable;" -> {
        Object value = Interpreter.boxed(extras.values.get(args[0]));
        if (!vm.isInstance(value, "Ljava/io/Serializable;")) return null;
        return args.length == 1 || vm.isInstance(value, ((Vm.Type) args[1]).descriptor()) ? value : null;
      }
      case "getIntegerArrayList(Ljava/lang/String;)Ljava/util/ArrayList;",
           "getStringArrayList(Ljava/lang/String;)Ljava/util/ArrayList;" -> {
        Object value = extras.values.get(args[0]);
        return Interpreter.identity(value) instanceof ArrayList<?> ? value : null;
      }
      case "getParcelable(Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/Object;",
           "getParcelableExtra(Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/Object;" -> {
        Object value = extras.values.get(args[0]);
        return value != null && vm.isInstance(value, ((Vm.Type) args[1]).descriptor()) ? value : null;
      }
      case "getParcelable(Ljava/lang/String;)Landroid/os/Parcelable;",
           "getParcelableExtra(Ljava/lang/String;)Landroid/os/Parcelable;" -> {
        Object value = extras.values.get(args[0]);
        return value instanceof Obj o && (o.data instanceof Extras || vm.isInstance(o, "Landroid/os/Parcelable;")) ? o : null;
      }
      case "getBundleExtra(Ljava/lang/String;)Landroid/os/Bundle;", "getBundle(Ljava/lang/String;)Landroid/os/Bundle;" -> {
        return extras.values.get(args[0]) instanceof Obj o && o.type.equals(BUNDLE) ? o : null;
      }
      case "getIntArrayExtra(Ljava/lang/String;)[I", "getIntArray(Ljava/lang/String;)[I" -> {
        return extras.values.get(args[0]) instanceof int[] numbers ? numbers : null;
      }
      case "getStringArrayExtra(Ljava/lang/String;)[Ljava/lang/String;", "getStringArray(Ljava/lang/String;)[Ljava/lang/String;" -> {
        return extras.values.get(args[0]) instanceof String[] strings ? strings : null;
      }
      case "getByteArrayExtra(Ljava/lang/String;)[B", "getByteArray(Ljava/lang/String;)[B" -> {
        return extras.values.get(args[0]) instanceof byte[] bytes ? bytes : null;
      }
      case "hasExtra(Ljava/lang/String;)Z", "containsKey(Ljava/lang/String;)Z" -> {
        return extras.values.containsKey(args[0]) ? 1 : 0;
      }
      case "putExtra(Ljava/lang/String;I)Landroid/content/Intent;", "putExtra(Ljava/lang/String;J)Landroid/content/Intent;",
           "putLong(Ljava/lang/String;J)V", "putParcelable(Ljava/lang/String;Landroid/os/Parcelable;)V",
           "putExtra(Ljava/lang/String;Landroid/os/Parcelable;)Landroid/content/Intent;",
           "putExtra(Ljava/lang/String;[B)Landroid/content/Intent;", "putExtra(Ljava/lang/String;Landroid/os/Bundle;)Landroid/content/Intent;",
           "putExtra(Ljava/lang/String;Ljava/lang/String;)Landroid/content/Intent;",
           "putSerializable(Ljava/lang/String;Ljava/io/Serializable;)V",
           "putExtra(Ljava/lang/String;Ljava/io/Serializable;)Landroid/content/Intent;",
           "putIntegerArrayList(Ljava/lang/String;Ljava/util/ArrayList;)V",
           "putStringArrayList(Ljava/lang/String;Ljava/util/ArrayList;)V",
           "putInt(Ljava/lang/String;I)V", "putString(Ljava/lang/String;Ljava/lang/String;)V",
           "putStringArray(Ljava/lang/String;[Ljava/lang/String;)V", "putIntArray(Ljava/lang/String;[I)V",
           "putExtra(Ljava/lang/String;[Ljava/lang/String;)Landroid/content/Intent;", "putExtra(Ljava/lang/String;[I)Landroid/content/Intent;",
           "putBundle(Ljava/lang/String;Landroid/os/Bundle;)V", "putByteArray(Ljava/lang/String;[B)V" -> {
        extras.values.put((String) args[0], args[1]);
        return self;
      }
      default -> throw new UnsupportedOperationException(self.type + "." + method);
    }
    return null;
  }
}
