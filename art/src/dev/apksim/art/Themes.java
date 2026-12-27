package dev.apksim.art;

import dev.apksim.art.Resources.Value;
import dev.apksim.art.Vm.Obj;
import java.util.*;

/** A theme holds ordered style IDs. Resolve only the attributes actually requested by the guest. */
final class Themes {
  static final String THEME = "Landroid/content/res/Resources$Theme;";
  static final String ARRAY = "Landroid/content/res/TypedArray;";
  static final String VALUE = "Landroid/util/TypedValue;";
  private static final String KEY = "@theme";
  private final List<Integer> styles = new ArrayList<>();

  private static Obj create() {
    Obj result = new Obj(THEME);
    result.data = new Themes();
    return result;
  }

  private static Obj current(Obj context) {
    synchronized (context) {
      if (context.fields == null) context.fields = Collections.synchronizedMap(new HashMap<>());
      return (Obj) context.fields.computeIfAbsent(KEY, key -> create());
    }
  }

  static void set(Obj context, int style) {
    if (style != 0) ((Themes) current(context).data).apply(style, true);
  }

  static void textAppearance(Vm vm, View view, int style) {
    Themes theme = (Themes) current((Obj) view.context).data;
    Resources resources = vm.resources;
    Resolved size = theme.resolve(resources, resources.style(style, 0x01010095), true);
    if (size != null && size.value.type() == 5) view.textSize = Math.round(Resources.pixels(size.value.data()));
    Resolved emphasis = theme.resolve(resources, resources.style(style, 0x01010097), true);
    if (emphasis != null) view.bold = (emphasis.value.data() & 1) != 0;
    Resolved color = theme.resolve(resources, resources.style(style, 0x01010098), true);
    if (color != null && color.value.type() >= 28 && color.value.type() <= 31) view.textColor = color.value.data();
  }

  private void apply(int style, boolean force) {
    if (style == 0) return;
    int index = styles.indexOf(style);
    if (index >= 0) {
      if (!force) return;
      styles.remove(index);
    }
    styles.add(force ? 0 : styles.size(), style);
  }

  private Value attribute(Resources resources, int attr) {
    for (int style : styles) {
      Value v = resources.style(style, attr);
      if (v != null) return v;
    }
    return null;
  }

  private record Resolved(Value value, int id, String text) {
    void put(Obj target) {
      if (target.fields == null) target.fields = new HashMap<>();
      target.fields.put("type", value.type());
      target.fields.put("data", value.data());
      target.fields.put("assetCookie", id >>> 24 == 1 ? 1 : 2);
      target.fields.put("resourceId", id);
      target.fields.put("string", text);
    }
  }

  private Resolved resolve(Resources resources, Value value, boolean references) {
    int id = 0;
    for (int n = 0; n < 16 && value != null; n++) {
      if (value.type() == 2) {
        value = attribute(resources, value.data());
        continue;
      }
      if (value.type() == 1 && references) {
        id = value.data();
        if (id == 0) return null;
        Value result = resources.resolve(id, 0);
        if (result != null) {
          value = result;
          continue;
        }
      }
      return new Resolved(value, id, value.type() == 3 ? resources.string(value.data()) : null);
    }
    return null;
  }

  // XML has its own string pool. Only values loaded through resource references
  // belong to resources.arsc, so keep the literal when reading the XML directly.
  private record Attributes(Themes theme, int[] keys, Layouts.Attributes xml, int defaultStyle) {
    Resolved get(Resources resources, int index) {
      int key = keys[index];
      if (key == 0) return null;
      Value value = null;
      if (xml != null) {
        value = xml.get(key);
        if (value != null && value.type() == 3) return new Resolved(value, 0, xml.text(key));
        if (value == null) value = resources.style(xml.ref("style", 0), key);
      }
      if (value == null && defaultStyle != 0) value = resources.style(defaultStyle, key);
      if (value == null) value = theme.attribute(resources, key);
      return theme.resolve(resources, value, true);
    }
  }

  static boolean handles(String owner, String method) {
    return owner.equals(THEME) || owner.equals(VALUE) || owner.equals(ARRAY)
        || owner.equals("Landroid/content/res/Resources;") && method.equals("getValue(ILandroid/util/TypedValue;Z)V")
        || method.equals("obtainAttributes(Landroid/util/AttributeSet;[I)" + ARRAY)
        || method.equals("newTheme()" + THEME) || method.startsWith("obtainStyledAttributes(")
        || method.equals("getTheme()" + THEME);
  }

  static Object invoke(Vm vm, String owner, String method, Obj self, Object[] a) {
    if (method.equals("getResources()Landroid/content/res/Resources;"))
      return vm.framework.context.instance("Landroid/content/res/Resources;");
    if (method.equals("newTheme()" + THEME)) return create();
    if (method.equals("getValue(ILandroid/util/TypedValue;Z)V")) {
      int id = (int) a[0];
      Value value = (int) a[2] == 0 ? vm.resources.rawValue(id) : vm.resources.resolve(id, 0);
      if (value == null) throw vm.resources.missing(id);
      new Resolved(value, id, value.type() == 3 ? vm.resources.string(value.data()) : null).put((Obj) a[1]);
      return null;
    }
    if (method.equals("getTheme()" + THEME)) {
      if (owner.equals("Landroid/content/ContextWrapper;") && self.data instanceof Obj base)
        return vm.call(base, "getTheme", "()" + THEME);
      return current(self);
    }
    if (owner.equals(VALUE)) {
      if (method.equals("complexToDimensionPixelSize(ILandroid/util/DisplayMetrics;)I")
          || method.equals("complexToDimensionPixelOffset(ILandroid/util/DisplayMetrics;)I")
          || method.equals("complexToDimension(ILandroid/util/DisplayMetrics;)F")) {
        float px = Resources.pixels((int) a[0]);
        if (method.endsWith("F")) return Float.floatToIntBits(px);
        if (method.startsWith("complexToDimensionPixelOffset")) return (int) px;
        int size = (int) (px + Math.copySign(.5f, px));
        return size == 0 && px != 0 ? (int) Math.signum(px) : size;
      }
      if (method.equals("getFraction(FF)F")) {
        int data = (int) self.fields.getOrDefault("data", 0);
        return Float.floatToIntBits(Resources.pixels(data & ~15) * Float.intBitsToFloat((int) a[data & 1]));
      }
      if (method.equals("applyDimension(IFLandroid/util/DisplayMetrics;)F")) {
        int unit = (int) a[0];
        if (unit < 0 || unit > 5) return 0;
        return Float.floatToIntBits(Float.intBitsToFloat((int) a[1]) * Resources.pixels(0x100 | unit));
      }
      if (method.equals("<init>()V")) {
        self.fields = new HashMap<>();
        return null;
      }
      if (method.equals("getFloat()F")) return self.fields.getOrDefault("data", 0);
      if (method.equals("getDimension(Landroid/util/DisplayMetrics;)F"))
        return Float.floatToIntBits(Resources.pixels((int) self.fields.getOrDefault("data", 0)));
    } else if (owner.equals(ARRAY)) {
      Attributes attrs = (Attributes) self.data;
      if (attrs == null) throw new Vm.Thrown(new RuntimeException("TypedArray recycled"));
      if (method.equals("recycle()V") || method.equals("close()V")) {
        self.data = null;
        return null;
      }
      if (method.equals("length()I")) return attrs.keys.length;
      if (method.equals("getIndexCount()I") || method.equals("getIndex(I)I")) {
        int count = 0;
        for (int i = 0; i < attrs.keys.length; i++) {
          if (attrs.get(vm.resources, i) == null) continue;
          if (a.length == 1 && (int) a[0] == count) return i;
          count++;
        }
        if (a.length != 0) throw new Vm.Thrown(new IndexOutOfBoundsException((int) a[0]));
        return count;
      }
      Resolved item = a.length == 0 ? null : attrs.get(vm.resources, (int) a[0]);
      int type = item == null ? 0 : item.value.type();
      int data = item == null ? 0 : item.value.data();
      switch (method) {
        case "hasValue(I)Z" -> { return type == 0 ? 0 : 1; }
        case "getColorStateList(I)" + Colors.LIST -> {
          if (item == null) return null;
          if (type >= 28 && type <= 31) return Colors.single(data);
          if (item.id == 0) return null;
          Obj theme = new Obj(THEME);
          theme.data = attrs.theme;
          return Colors.load(vm, item.id, theme);
        }
        case "getDrawable(I)Landroid/graphics/drawable/Drawable;" -> {
          if (item == null) return null;
          if (type >= 28 && type <= 31) return Drawables.vmColor(vm, data);
          return item.id == 0 ? null : Drawables.load(vm, item.id);
        }
        case "getType(I)I" -> { return type; }
        case "peekValue(I)Landroid/util/TypedValue;" -> {
          if (item == null) return null;
          Obj out = new Obj(VALUE);
          item.put(out);
          return out;
        }
        case "getFloat(IF)F" -> { return type == 4 ? data : type >= 16 ? Float.floatToIntBits(data) : a[1]; }
        case "getLayoutDimension(II)I", "getDimensionPixelSize(II)I", "getDimensionPixelOffset(II)I", "getDimension(IF)F" -> {
          if (type >= 16 && method.startsWith("getLayoutDimension")) return data;
          if (type != 5) return a[1];
          float px = Resources.pixels(data);
          if (method.equals("getDimension(IF)F")) return Float.floatToIntBits(px);
          if (method.equals("getDimensionPixelOffset(II)I")) return (int) px;
          int size = (int) (px + Math.copySign(.5f, px));
          return size == 0 && px != 0 ? (int) Math.signum(px) : size;
        }
        case "getBoolean(IZ)Z" -> { return type < 16 ? a[1] : data == 0 ? 0 : 1; }
        case "getInt(II)I", "getInteger(II)I", "getColor(II)I" -> { return type < 16 ? a[1] : data; }
        case "getResourceId(II)I" -> { return item == null || item.id == 0 ? a[1] : item.id; }
        case "getString(I)Ljava/lang/String;", "getText(I)Ljava/lang/CharSequence;" -> { return item == null ? null : item.text; }
        case "getValue(ILandroid/util/TypedValue;)Z" -> {
          if (item == null) return 0;
          item.put((Obj) a[1]);
          return 1;
        }
      }
    } else {
      boolean plain = method.startsWith("obtainAttributes(");
      Obj peer = plain ? create() : owner.equals(THEME) ? self : (Obj) vm.call(self, "getTheme", "()" + THEME);
      Themes theme = (Themes) peer.data;
      if (plain || method.startsWith("obtainStyledAttributes(")) {
        int style = a.length == 2 && a[0] instanceof Integer i ? i : 0;
        int[] keys = (int[]) a[a.length == 1 ? 0 : 1];
        if (a.length == 4) {
          Resolved def = theme.resolve(vm.resources, theme.attribute(vm.resources, (int) a[2]), true);
          style = def == null || def.id == 0 ? (int) a[3] : def.id;
        }
        Obj array = new Obj(ARRAY);
        Layouts.Attributes xml = a[0] instanceof Obj o && o.data instanceof Layouts.Attributes attrs ? attrs : null;
        if (a[0] instanceof Obj o && o.data instanceof Layouts.Pull parser) xml = parser.attributes();
        Themes snapshot = new Themes();
        snapshot.styles.addAll(theme.styles);
        array.data = new Attributes(snapshot, keys.clone(), xml, style);
        return array;
      }
      switch (method) {
        case "applyStyle(IZ)V" -> { theme.apply((int) a[0], (int) a[1] != 0); return null; }
        case "setTo(" + THEME + ")V" -> {
          Themes other = (Themes) ((Obj) a[0]).data;
          if (theme != other) {
            theme.styles.clear();
            theme.styles.addAll(other.styles);
          }
          return null;
        }
        // No cached values to discard when the resource configuration changes.
        case "rebase()V" -> { return null; }
        case "resolveAttribute(ILandroid/util/TypedValue;Z)Z" -> {
          Resolved value = theme.resolve(vm.resources, theme.attribute(vm.resources, (int) a[0]), (int) a[2] != 0);
          if (value == null) return 0;
          value.put((Obj) a[1]);
          return 1;
        }
      }
    }
    throw new UnsupportedOperationException(owner + "." + method);
  }
}
