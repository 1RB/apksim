package dev.apksim.art;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.ZipFile;

/** Scalar resources. Resolve individual entries in the APK's table without expanding its string pool. */
final class Resources {
  private final Vm vm;
  private ByteBuffer table;
  private Path apk;
  private boolean noTable;
  private int strings;
  private final Map<Integer, int[]> chunks = new HashMap<>();
  private int configuration;
  private final Vm.Obj assets = new Vm.Obj("Landroid/content/res/AssetManager;");
  private Locale locale = Locale.US;
  private final Vm.Obj list = new Vm.Obj("Landroid/os/LocaleList;");
  private final Vm.Obj manager = new Vm.Obj("Landroid/app/LocaleManager;");

  Resources(Vm vm) { this.vm = vm; }

  void configure(Path apk, String tag) {
    this.apk = apk;
    table = null;
    noTable = false;
    chunks.clear();
    try {
      locale = new Locale.Builder().setLanguageTag(tag.replace('_', '-')).build();
    } catch (IllformedLocaleException e) {
      throw new IllegalArgumentException("invalid --locale " + tag);
    }
    if (locale.getLanguage().isEmpty()) throw new IllegalArgumentException("invalid --locale " + tag);
  }

  Locale locale() { return locale; }

  private synchronized void load() {
    if (table != null || apk == null || noTable) return;
    try (ZipFile zip = new ZipFile(apk.toFile())) {
      var entry = zip.getEntry("resources.arsc");
      if (entry == null) { noTable = true; return; }
      if (entry.getSize() < 12 || entry.getSize() > 256L << 20) throw new IOException("invalid resources.arsc size");
      try (var in = zip.getInputStream(entry)) {
        table = Apk.readEntry(in, (int) entry.getSize(), entry.getSize()).order(ByteOrder.LITTLE_ENDIAN);
      }
      if (u16(0) != 2) throw new IOException("invalid resources.arsc");
      strings = u16(2);
      if (u16(strings) != 1) throw new IOException("missing resource string pool");
    } catch (IOException e) {
      throw new IllegalArgumentException(e.getMessage(), e);
    }
  }

  private int u16(int p) { return Short.toUnsignedInt(table.getShort(p)); }
  private int u8(int p) { return Byte.toUnsignedInt(table.get(p)); }
  private int end(int p) {
    int size = table.getInt(p + 4);
    if (size < 8 || size > table.limit() - p) throw new IllegalArgumentException("invalid resource chunk");
    return p + size;
  }

  String string(int index) {
    return string(strings, index);
  }

  private String string(int strings, int index) { return string(table, strings, index); }

  static String string(ByteBuffer table, int strings, int index) {
    if (index < 0 || index >= table.getInt(strings + 8)) throw new IllegalArgumentException("bad resource string index");
    int at = strings + table.getInt(strings + 20) + table.getInt(strings + Short.toUnsignedInt(table.getShort(strings + 2)) + index * 4);
    boolean utf8 = (table.getInt(strings + 16) & 256) != 0;
    int size;
    if (utf8) {
      at += Byte.toUnsignedInt(table.get(at)) > 127 ? 2 : 1; // skip character count, use byte count
      size = Byte.toUnsignedInt(table.get(at++));
      if (size > 127) size = (size & 127) * 256 + Byte.toUnsignedInt(table.get(at++));
    } else {
      size = Short.toUnsignedInt(table.getShort(at));
      at += 2;
      if (size > 32767) {
        size = (size & 32767) * 65536 + Short.toUnsignedInt(table.getShort(at));
        at += 2;
      }
      size = Math.multiplyExact(size, 2);
    }
    if (at < strings || at > table.limit() - size || size > table.getInt(strings + 4) - (at - strings)) throw new IllegalArgumentException("bad resource string size");
    return (utf8 ? StandardCharsets.UTF_8 : StandardCharsets.UTF_16LE).decode(table.slice(at, size)).toString();
  }

  // Match device, locale, orientation, night mode, density and Android version qualifiers.
  // Never pick e.g. a night-mode or landscape override just because it occurs first.
  private int score(int cfg) {
    int length = table.getInt(cfg);
    if (length < 28 || length > 256) return -1;
    for (int i = 4; i < length; i++) {
      if (i >= 8 && i < 13 || i == 14 || i == 15 || i == 24 || i == 25 || i == 29) continue;
      if (u8(cfg + i) != 0) return -1;
    }
    int score = u16(cfg + 24);
    if (score > 37) return -1;
    int dpi = u16(cfg + 14);
    if (dpi == 65534) score += 512; // anydpi
    else if (dpi == 65535) score += 64; // nodpi
    else if (dpi != 0) score += dpi == 320 ? 384 : 128;
    int orientation = u8(cfg + 12);
    if (orientation != 0) {
      if (orientation != (vm.framework.tv ? 2 : 1)) return -1;
      score += 1024;
    }
    int mode = length > 29 ? u8(cfg + 29) : 0;
    if ((mode & 15) != 0) {
      if ((mode & 15) != (vm.framework.tv ? 4 : 1)) return -1;
      score += 2048;
    }
    if ((mode & 48) != 0) {
      if ((mode & 48) != (vm.framework.context.nightMode == 2 ? 32 : 16)) return -1;
      score += 1024;
    }
    for (int i = 8; i < 12; i += 2) {
      if (u16(cfg + i) == 0) continue;
      String match = i == 8 ? locale.getLanguage() : locale.getCountry();
      if (match.length() != 2 || match.charAt(0) != u8(cfg + i) || match.charAt(1) != u8(cfg + i + 1)) return -1;
      score += 8192;
    }
    return score;
  }

  private int offset(int t, int index) {
    int flags = u8(t + 9), count = table.getInt(t + 12), offsets = t + u16(t + 2);
    if ((flags & 1) != 0) { // Sparse index/offset pairs.
      for (int i = 0; i < count; i++)
        if (u16(offsets + 4 * i) == index) return 4 * u16(offsets + 4 * i + 2);
      return -1;
    }
    if (index >= count) return -1;
    if ((flags & 2) == 0) return table.getInt(offsets + 4 * index);
    int units = u16(offsets + 2 * index);
    return units == 65535 ? -1 : 4 * units;
  }

  record Value(int type, int data) {}

  private int packageAt(int number) {
    load();
    if (table != null) for (int p = u16(2); p < end(0); p = end(p))
      if (u16(p) == 0x200 && table.getInt(p + 8) == number) return p;
    return -1;
  }

  // A theme can ask for hundreds of entries in the same table. Cache only offsets for
  // matching configurations of the requested type. Leave strings and values in the APK.
  private synchronized int[] typeChunks(int id) {
    int config = vm.framework.context.nightMode * 2 + (vm.framework.tv ? 1 : 0);
    if (configuration != config) {
      configuration = config;
      chunks.clear();
    }
    int key = id >>> 16;
    int[] cached = chunks.get(key);
    if (cached != null) return cached;
    int p = packageAt(id >>> 24);
    if (p < 0) return new int[0];
    List<Integer> types = new ArrayList<>();
    for (int t = p + u16(p + 2); t < end(p); t = end(t)) {
      if (u16(t) == 0x201 && u8(t + 8) == (key & 255) && score(t + 20) >= 0) types.add(t);
    }
    types.sort(Comparator.comparingInt(t -> -score(t + 20)));
    int[] result = types.stream().mapToInt(Integer::intValue).toArray();
    chunks.put(key, result);
    return result;
  }

  private int find(int id) {
    for (int t : typeChunks(id)) {
      int offset = offset(t, id & 65535);
      if (offset >= 0) return t + table.getInt(t + 16) + offset;
    }
    return -1;
  }

  private String packageName(int p) {
    int len = 0;
    while (len < 256 && u16(p + 12 + len) != 0) len += 2;
    return StandardCharsets.UTF_16LE.decode(table.slice(p + 12, len)).toString();
  }

  private String keyName(int p, int entry) {
    int index = (u16(entry + 2) & 8) == 0 ? table.getInt(entry + 4) : u16(entry);
    return string(p + table.getInt(p + 276), index);
  }

  private String name(int id, String method) {
    int entry = find(id);
    if (entry < 0) throw missing(id);
    int p = packageAt(id >>> 24);
    if (method.startsWith("getResourcePackageName")) return packageName(p);
    if (method.startsWith("getResourceEntryName")) return keyName(p, entry);
    String type = string(p + table.getInt(p + 268), (id >>> 16 & 255) - 1);
    return method.startsWith("getResourceTypeName") ? type : packageName(p) + ":" + type + "/" + keyName(p, entry);
  }

  int identifier(String name, String type, String pkg) {
    int colon = name.indexOf(':');
    if (colon >= 0) {
      pkg = name.substring(0, colon);
      name = name.substring(colon + 1);
    }
    int slash = name.indexOf('/');
    if (slash >= 0) {
      type = name.substring(0, slash);
      name = name.substring(slash + 1);
    }
    int p = packageAt(0x7f);
    if (p < 0 || type == null || pkg != null && !pkg.equals(packageName(p))) return 0;
    int types = p + table.getInt(p + 268);
    for (int i = 0; i < Math.min(255, table.getInt(types + 8)); i++) {
      if (!type.equals(string(types, i))) continue;
      int base = 0x7f000000 | (i + 1) << 16;
      for (int t : typeChunks(base)) {
        int n = Math.min(65536, table.getInt(t + 12));
        for (int pos = 0; pos < n; pos++) {
          int index = (u8(t + 9) & 1) != 0 ? u16(t + u16(t + 2) + 4 * pos) : pos;
          int offset = (u8(t + 9) & 1) != 0 ? 4 * u16(t + u16(t + 2) + 4 * pos + 2) : offset(t, index);
          if (offset >= 0 && name.equals(keyName(p, t + table.getInt(t + 16) + offset))) return base | index;
        }
      }
    }
    return 0;
  }

  // A style is a bag of ResTable_map records keyed by attribute ID. Return the original
  // typed value so the theme can distinguish a resource reference from a literal.
  Value style(int styleId, int attrId) {
    for (int depth = 0; depth < 32 && styleId != 0; depth++) {
      int entry = find(styleId);
      if (entry < 0) break;
      if ((u16(entry + 2) & 1) == 0) {
        Value v = raw(entry);
        if (v.type != 1) break;
        styleId = v.data;
        continue;
      }
      for (int at = entry + u16(entry), n = count(entry); n > 0; n--, at += 12) {
        if (table.getInt(at) == attrId) return new Value(u8(at + 7), table.getInt(at + 8));
      }
      styleId = table.getInt(entry + 8);
    }
    return null;
  }

  private int count(int entry) {
    int n = table.getInt(entry + 12);
    if (u16(entry) < 16 || n < 0 || n > (table.limit() - entry - u16(entry)) / 12)
      throw new IllegalArgumentException("bad resource bag size");
    return n;
  }

  private Value raw(int entry) {
    int flags = u16(entry + 2);
    if ((flags & 1) != 0) return null; // bag
    boolean compact = (flags & 8) != 0;
    int value = compact ? entry : entry + u16(entry);
    int type = u8(value + 3), data = table.getInt(value + 4);
    return new Value(type, data);
  }

  Value rawValue(int id) {
    if (id == 0x0106000b) return new Value(28, 0xffffffff); // android.R.color.white
    if (id == 0x0106000c) return new Value(28, 0xff000000); // android.R.color.black
    if (id == 0x0106000d) return new Value(28, 0); // android.R.color.transparent
    if ((id >>> 16) == 0x106) return Colors.system(id);
    int entry = find(id);
    return entry < 0 ? null : raw(entry);
  }

  Value resolve(int id, int depth) {
    if (depth > 16) return null;
    Value v = rawValue(id);
    return v != null && v.type == 1 ? resolve(v.data, depth + 1) : v;
  }

  static float pixels(int complex) {
    // The mantissa is a signed 24-bit integer, radix encodes the number of fractional bits.
    float number = Math.scalb((float) (complex >> 8), -switch ((complex >> 4) & 3) {
      case 0 -> 0; case 1 -> 7; case 2 -> 15; default -> 23;
    });
    return number * switch (complex & 15) {
      case 0 -> 1f;
      case 1, 2 -> 2f; // 320 dpi display, fontScale 1
      case 3 -> 320f / 72;
      case 4 -> 320f;
      case 5 -> 320f / 25.4f;
      default -> throw new IllegalArgumentException("invalid dimension");
    };
  }

  private String[] strings(int id) {
    int entry = find(id);
    if (entry < 0 || (u16(entry + 2) & 1) == 0) throw missing(id);
    int size = count(entry);
    String[] values = new String[size];
    for (int i = 0, at = entry + u16(entry); i < size; i++, at += 12) {
      Value value = new Value(u8(at + 7), table.getInt(at + 8));
      if (value.type == 1) value = resolve(value.data, 0);
      if (value != null && value.type == 3) values[i] = string(value.data);
    }
    return values;
  }

  Vm.Thrown missing(int id) {
    Vm.Obj error = vm.allocate("Landroid/content/res/Resources$NotFoundException;");
    error.data = "resource 0x" + Integer.toHexString(id);
    return new Vm.Thrown(error);
  }

  private int data(int id, int first, int last) {
    Value v = resolve(id, 0);
    if (v == null || v.type < first || v.type > last) throw missing(id);
    return v.data;
  }

  String text(int id) { return string(data(id, 3, 3)); }

  // Copy only a requested small asset. Neither the archive nor a host stream escapes into app code.
  private Object asset(String path, boolean list) {
    return entry("assets/", path, list);
  }

  InputStream classResource(String path) {
    try { return (InputStream) entry("", path, false); }
    catch (Vm.Thrown e) {
      if (e.value instanceof FileNotFoundException) return null;
      throw e;
    }
  }

  private Object entry(String prefix, String path, boolean list) {
    String name = prefix + path;
    try {
      if (apk == null || path.startsWith("/") || Arrays.asList(path.split("/")).contains(".."))
        throw new FileNotFoundException(path);
      try (ZipFile zip = new ZipFile(apk.toFile())) {
        if (list) {
          String dir = name.endsWith("/") ? name : name + "/";
          return zip.stream().map(e -> e.getName()).filter(n -> n.startsWith(dir) && n.length() > dir.length())
              .map(n -> n.substring(dir.length()).split("/", 2)[0]).distinct().sorted().toArray(String[]::new);
        }
        var e = zip.getEntry(name);
        if (e == null || e.isDirectory()) throw new FileNotFoundException(path);
        if (e.getSize() < 0 || e.getSize() > (8 << 20)) throw new IOException("asset exceeds 8 MiB");
        try (var in = zip.getInputStream(e)) {
          return new ByteArrayInputStream(in.readNBytes((int) e.getSize()));
        }
      }
    } catch (IOException error) {
      throw new Vm.Thrown(error);
    }
  }

  Object lookup(String method, Object[] a) {
    return switch (method) {
      case "getXml(I)" + Layouts.PARSER, "getLayout(I)" + Layouts.PARSER, "getAnimation(I)" + Layouts.PARSER ->
          Layouts.Pull.open(vm, (int) a[0]);
      case "getIdentifier(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)I" ->
          identifier((String) a[0], (String) a[1], (String) a[2]);
      case "getResourcePackageName(I)Ljava/lang/String;", "getResourceEntryName(I)Ljava/lang/String;",
           "getResourceTypeName(I)Ljava/lang/String;", "getResourceName(I)Ljava/lang/String;" -> name((int) a[0], method);
      case "getAssets()Landroid/content/res/AssetManager;" -> assets;
      case "list(Ljava/lang/String;)[Ljava/lang/String;" -> asset((String) a[0], true);
      case "open(Ljava/lang/String;)Ljava/io/InputStream;", "open(Ljava/lang/String;I)Ljava/io/InputStream;" ->
          asset((String) a[0], false);
      case "getString(I[Ljava/lang/Object;)Ljava/lang/String;" -> {
        Object[] args = ((Object[]) a[1]).clone();
        for (int i = 0; i < args.length; i++) args[i] = Interpreter.identity(args[i]);
        yield String.format(locale, text((int) a[0]), args);
      }
      case "getSystemService(Ljava/lang/Class;)Ljava/lang/Object;",
           "getSystemService(Ljava/lang/String;)Ljava/lang/Object;" -> manager;
      case "getLocales()Landroid/os/LocaleList;", "getSystemLocales()Landroid/os/LocaleList;" -> list;
      case "get(I)Ljava/util/Locale;" -> (int) a[0] == 0 ? locale : null;
      case "size()I" -> 1;
      case "isEmpty()Z" -> 0;
      case "toLanguageTags()Ljava/lang/String;" -> locale.toLanguageTag();
      case "getString(I)Ljava/lang/String;", "getText(I)Ljava/lang/CharSequence;" -> text((int) a[0]);
      case "getBoolean(I)Z" -> data((int) a[0], 16, 18) == 0 ? 0 : 1;
      case "getStringArray(I)[Ljava/lang/String;", "getTextArray(I)[Ljava/lang/CharSequence;" -> strings((int) a[0]);
      case "getDimension(I)F" -> Float.floatToRawIntBits(pixels(data((int) a[0], 5, 5)));
      case "getDimensionPixelOffset(I)I" -> (int) pixels(data((int) a[0], 5, 5));
      case "getDimensionPixelSize(I)I" -> {
        float n = pixels(data((int) a[0], 5, 5));
        int size = (int) (n + Math.copySign(.5f, n));
        yield size == 0 && n != 0 ? (int) Math.signum(n) : size;
      }
      case "getInteger(I)I" -> switch ((int) a[0]) {
        case 0x010e0000 -> 200; // config_shortAnimTime
        case 0x010e0001 -> 400; // config_mediumAnimTime
        case 0x010e0002 -> 500; // config_longAnimTime
        default -> data((int) a[0], 16, 18);
      };
      case "getColor(I)I", "getColor(ILandroid/content/res/Resources$Theme;)I" -> data((int) a[0], 28, 31);
      default -> throw new UnsupportedOperationException("resource call " + method);
    };
  }

  boolean handles(String owner, String method, Vm.Obj self, Object[] args) {
    if (self == manager || self == list || self == assets) return true;
    if (owner.equals("Landroid/content/res/Configuration;")) return method.equals("getLocales()Landroid/os/LocaleList;");
    if (owner.equals("Landroid/content/res/Resources;")) return !method.startsWith("getDisplayMetrics(") && !method.startsWith("getConfiguration(");
    if (self == null || !method.startsWith("get")) return false;
    boolean match = method.startsWith("getAssets(") || method.startsWith("getString(") || method.startsWith("getText(") || method.startsWith("getColor(")
        || method.startsWith("getSystemService(") && ("locale".equals(args[0])
        || args[0] instanceof Vm.Type type && type.descriptor().equals(manager.type));
    return match && vm.isInstance(self, "Landroid/content/Context;");
  }
}
