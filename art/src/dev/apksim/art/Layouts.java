package dev.apksim.art;

import dev.apksim.art.Resources.Value;
import dev.apksim.art.Vm.Obj;
import java.io.*;
import java.nio.*;
import java.util.*;

/** Inflate an Android binary XML resource in the activity's guest context. */
final class Layouts {
  static final String INFLATER = "Landroid/view/LayoutInflater;";
  private static final String ATTRS = "Landroid/util/AttributeSet;";
  private static final String VIEW = "Landroid/view/View;";
  private static final String CONTEXT = "Landroid/content/Context;";
  private final Vm vm;
  private final Obj context;
  private Obj factory;
  private boolean factory2, installed;

  private Layouts(Vm vm, Obj context) {
    this.vm = vm;
    this.context = context;
  }

  private Obj cloneFor(Obj owner) {
    Obj copy = vm.allocate(INFLATER);
    Layouts inflater = new Layouts(vm, owner);
    inflater.factory = factory;
    inflater.factory2 = factory2;
    copy.data = inflater;
    return copy;
  }

  static Obj from(Vm vm, Obj context) {
    if (context == null) throw new Vm.Thrown(new NullPointerException("layout inflater context"));
    if (context.fields == null) context.fields = new HashMap<>();
    return (Obj) context.fields.computeIfAbsent("@layout_inflater", key -> {
      Obj result = vm.allocate(INFLATER);
      result.data = new Layouts(vm, context);
      return result;
    });
  }

  static Object invoke(Vm vm, Obj self, String method, Object[] args) {
    if (method.equals("from(Landroid/content/Context;)Landroid/view/LayoutInflater;"))
      return from(vm, (Obj) args[0]);
    Layouts inflater = (Layouts) self.data;
    switch (method) {
      case "getContext()Landroid/content/Context;": return inflater.context;
      case "getFactory()Landroid/view/LayoutInflater$Factory;": return inflater.factory;
      case "getFactory2()Landroid/view/LayoutInflater$Factory2;": return inflater.factory2 ? inflater.factory : null;
      case "setFactory(Landroid/view/LayoutInflater$Factory;)V":
      case "setFactory2(Landroid/view/LayoutInflater$Factory2;)V":
        if (inflater.installed) throw new Vm.Thrown(new IllegalStateException("factory already installed"));
        inflater.installed = true;
        inflater.factory = (Obj) Objects.requireNonNull(args[0]);
        inflater.factory2 = method.startsWith("setFactory2");
        return null;
      case "cloneInContext(Landroid/content/Context;)Landroid/view/LayoutInflater;":
        return inflater.cloneFor((Obj) args[0]);
      case "inflate(ILandroid/view/ViewGroup;)Landroid/view/View;":
      case "inflate(ILandroid/view/ViewGroup;Z)Landroid/view/View;":
        return inflater.inflate((int) args[0], (Obj) args[1], args.length == 2 ? args[1] != null : (int) args[2] != 0);
      default: throw new UnsupportedOperationException(INFLATER + "." + method);
    }
  }

  record Attr(String namespace, String name, int id, Value value, String literal) {
    String string() {
      return switch (value.type()) {
        case 1 -> "@" + value.data();
        case 2 -> "?" + value.data();
        case 3 -> literal;
        case 18 -> Boolean.toString(value.data() != 0);
        default -> Integer.toString(value.data());
      };
    }
  }

  static final class Attributes {
    final List<Attr> items = new ArrayList<>();
    Attr byName(String name) {
      for (Attr a : items) if (a.name.equals(name)) return a;
      return null;
    }
    Value get(int id) {
      for (Attr a : items) if (a.id == id) return a.value;
      return null;
    }
    String text(int id) {
      for (Attr a : items) if (a.id == id) return a.literal;
      return null;
    }
    int ref(String name, int fallback) {
      Attr a = byName(name);
      return a != null && a.value.type() == 1 ? a.value.data() : fallback;
    }

    Object invoke(String method, Object[] args) {
      String key = method.substring(0, method.indexOf('('));
      switch (key) {
        case "getAttributeCount": return items.size();
        case "getPositionDescription": return "Binary XML";
        case "getIdAttributeResourceValue": return ref("id", (int) args[0]);
        case "getStyleAttribute": return ref("style", 0);
        case "getIdAttribute": case "getClassAttribute": {
          Attr a = byName(key.equals("getIdAttribute") ? "id" : "class");
          return a == null ? null : a.string();
        }
      }
      Attr a = null;
      if (args[0] instanceof Integer index) a = items.get(index);
      else for (Attr item : items)
        if (item.name.equals(args[1]) && Objects.equals(item.namespace, args[0])) { a = item; break; }
      if (a == null) return key.equals("getAttributeValue") ? null : args[args.length - 1];
      return switch (key) {
        case "getAttributeName" -> a.name;
        case "getAttributeNamespace" -> a.namespace;
        case "getAttributeNameResource" -> a.id;
        case "getAttributeValue" -> a.string();
        case "getAttributeResourceValue" -> a.value.type() == 1 ? a.value.data() : args[args.length - 1];
        case "getAttributeBooleanValue" -> a.value.data() == 0 ? 0 : 1;
        case "getAttributeIntValue", "getAttributeUnsignedIntValue", "getAttributeFloatValue" -> a.value.data();
        default -> throw new UnsupportedOperationException(ATTRS + "." + method);
      };
    }
  }

  static final String PARSER = "Landroid/content/res/XmlResourceParser;";

  static final class Pull {
    private record Event(int kind, int depth, Tag tag) {}
    private final List<Event> events = new ArrayList<>();
    private int index;
    private void visit(Tag node, int depth) {
      events.add(new Event(2, depth, node));
      for (Tag child : node.children) visit(child, depth + 1);
      events.add(new Event(3, depth, node));
    }
    static Obj open(Vm vm, int id) {
      Pull p = new Pull();
      p.events.add(new Event(0, 0, null));
      p.visit(read(vm, id), 1);
      p.events.add(new Event(1, 0, null));
      Obj result = vm.allocate(PARSER);
      result.data = p;
      return result;
    }
    Attributes attributes() {
      Event e = events.get(index);
      return e.kind == 2 ? e.tag.attrs : null;
    }
    Object call(String method, Object[] args) {
      Event e = events.get(index);
      switch (method) {
        case "close()V":
          events.clear();
          events.add(new Event(1, 0, null));
          index = 0;
          return null;
        case "getName()Ljava/lang/String;": return e.tag == null ? null : e.tag.name;
        case "getText()Ljava/lang/String;": return null;
        case "getEventType()I": return e.kind;
        case "getDepth()I": return e.depth;
        case "getAttributeCount()I": return e.kind == 2 ? e.tag.attrs.items.size() : -1;
        case "next()I": case "nextToken()I": case "nextTag()I":
          if (index < events.size() - 1) index++;
          return events.get(index).kind;
        case "getPositionDescription()Ljava/lang/String;": return "Binary XML event " + index;
        default:
          if (e.kind == 2) return e.tag.attrs.invoke(method, args);
          throw new UnsupportedOperationException(PARSER + "." + method);
      }
    }
  }

  record Tag(String name, Attributes attrs, List<Tag> children) {}

  // A single layout only. Decode the values actually referenced by tags, keeping the local
  // string pool independent of the APK-wide resource pool. Cap both nesting and include expansion.
  private static final class Parser {
    final ByteBuffer b;
    final Map<Integer, String> strings = new HashMap<>();
    int pool, map, mapCount;
    int budget;
    Parser(byte[] data) {
      b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
      budget = data.length * 2 + 65536;
    }
    int u16(int at) { return Short.toUnsignedInt(b.getShort(at)); }
    String string(int i) {
      if (i == -1) return null;
      return strings.computeIfAbsent(i, index -> {
        String result = Resources.string(b, pool, index);
        if ((budget -= result.length()) < 0) throw new IllegalArgumentException("excessive XML strings");
        return result;
      });
    }
    Tag parse() {
      if (u16(0) != 3 || u16(2) != 8 || b.getInt(4) != b.limit()) throw new IllegalArgumentException("invalid binary XML");
      Tag root = null;
      Deque<Tag> stack = new ArrayDeque<>();
      int remaining = 8192;
      for (int at = 8; at < b.limit();) {
        int size = b.getInt(at + 4);
        if (size < 8 || size > b.limit() - at) throw new IllegalArgumentException("invalid XML chunk");
        switch (u16(at)) {
          case 1 -> pool = at;
          case 0x180 -> { map = at + 8; mapCount = (size - 8) / 4; }
          case 0x102 -> {
            int base = at + 16 + u16(at + 24), stride = u16(at + 26), count = u16(at + 28);
            if (base < at + 36 || stride < 20 || count > (at + size - base) / stride || stack.size() >= 128
                || --remaining < 0 || count > 1024) throw new IllegalArgumentException("invalid XML attributes");
            Attributes set = new Attributes();
            for (int i = 0; i < count; i++) {
              int p = base + i * stride, name = b.getInt(p + 4);
              int id = name >= 0 && name < mapCount ? b.getInt(map + 4 * name) : 0;
              Value value = new Value(b.get(p + 15) & 255, b.getInt(p + 16));
              set.items.add(new Attr(string(b.getInt(p)), string(name), id, value,
                  value.type() == 3 ? string(value.data()) : null));
            }
            Tag tag = new Tag(string(b.getInt(at + 20)), set, new ArrayList<>());
            if (!stack.isEmpty()) stack.peek().children.add(tag);
            else if (root == null) root = tag;
            else throw new IllegalArgumentException("multiple XML roots");
            stack.push(tag);
          }
          case 0x103 -> {
            if (stack.isEmpty() || !stack.pop().name.equals(string(b.getInt(at + 20))))
              throw new IllegalArgumentException("mismatched XML end tag");
          }
        }
        at += size;
      }
      if (root == null || !stack.isEmpty()) throw new IllegalArgumentException("incomplete XML");
      return root;
    }
  }

  static Tag read(Vm vm, int id) {
    String path = vm.resources.text(id);
    if (!path.startsWith("res/")) throw new IllegalArgumentException("invalid layout path");
    try (InputStream stream = vm.resources.classResource(path)) {
      if (stream == null) throw new IllegalArgumentException("missing " + path);
      return new Parser(stream.readAllBytes()).parse();
    } catch (IOException e) { throw new Vm.Thrown(e); }
  }

  private Value resolved(Attr a) {
    if (a.value.type() == 1) return vm.resources.resolve(a.value.data(), 0);
    if (a.value.type() != 2) return a.value;
    Obj theme = (Obj) vm.call(context, "getTheme", "()" + Themes.THEME);
    Obj out = vm.construct(Themes.VALUE);
    if ((int) vm.call(theme, "resolveAttribute", "(I" + Themes.VALUE + "Z)Z", a.value.data(), out, 1) == 0) return null;
    return new Value((int) out.fields.get("type"), (int) out.fields.get("data"));
  }

  private int dimension(Attributes attrs, String name, int fallback) {
    Attr a = attrs.byName(name);
    if (a == null) return fallback;
    Value v = resolved(a);
    if (v == null) return fallback;
    return v.type() == 5 ? Math.round(Resources.pixels(v.data())) : v.data();
  }

  private void bind(View view, Attributes attrs) {
    view.id = attrs.ref("id", view.id);
    for (Attr a : attrs.items) {
      if (a.namespace == null || !a.namespace.equals("http://schemas.android.com/apk/res/android")) continue;
      switch (a.name) {
        case "text", "hint", "contentDescription", "onClick", "tag", "format12Hour", "format24Hour", "timeZone" -> {
          Value value = resolved(a);
          if (value == null || value.type() != 3) continue;
          String text = a.literal == null ? vm.resources.string(value.data()) : a.literal;
          switch (a.name) {
            case "text" -> view.text = text;
            case "hint" -> view.hint = text;
            case "tag" -> view.tag = text;
            case "format12Hour" -> vm.call(view.peer, "setFormat12Hour", "(Ljava/lang/CharSequence;)V", text);
            case "format24Hour" -> vm.call(view.peer, "setFormat24Hour", "(Ljava/lang/CharSequence;)V", text);
            case "timeZone" -> vm.call(view.peer, "setTimeZone", "(Ljava/lang/String;)V", text);
            case "contentDescription" -> view.description = text;
            case "onClick" -> view.click = (Runnable) () -> vm.call(context, text, "(Landroid/view/View;)V", view.peer);
          }
        }
        case "maxLines" -> view.maxLines = dimension(attrs, "maxLines", view.maxLines);
        case "src" -> {
          if (a.value.type() == 1 && a.value.data() != 0) view.image = Drawables.load(vm, a.value.data());
        }
        case "orientation" -> view.vertical = a.value.data() == 1;
        case "gravity" -> view.gravity = a.value.data();
        case "enabled" -> view.enabled = a.value.data() != 0;
        case "visibility" -> view.visibility = a.value.data() << 2;
        case "textSize" -> view.textSize = dimension(attrs, "textSize", view.textSize);
        case "textColor", "background" -> {
          Value color = resolved(a);
          if (color != null && color.type() >= 28 && color.type() <= 31) {
            if (a.name.equals("textColor")) view.textColor = color.data();
            else view.background = color.data();
          } else if (a.name.equals("background") && a.value.type() == 1 && color != null && color.type() == 3
              && vm.resources.string(color.data()).endsWith(".xml")) {
            view.backgroundDrawable = Drawables.load(vm, a.value.data());
          }
        }
      }
    }
    int p = dimension(attrs, "padding", 0);
    view.padLeft = dimension(attrs, "paddingLeft", dimension(attrs, "paddingStart", p));
    view.padRight = dimension(attrs, "paddingRight", dimension(attrs, "paddingEnd", p));
    view.padTop = dimension(attrs, "paddingTop", p);
    view.padBottom = dimension(attrs, "paddingBottom", p);
  }

  static Obj params(Vm vm, Obj context, Obj target, Object[] args) {
    if (args.length == 1 && args[0] instanceof Obj source && source.data instanceof View.Params params) {
      target.data = params;
      if (source.fields != null) target.fields = new HashMap<>(source.fields);
    } else if (args.length == 2 && args[1] instanceof Obj xml && xml.data instanceof Attributes attrs) {
      Layouts inflater = (Layouts) from(vm, context).data;
      int w = inflater.dimension(attrs, "layout_width", -2), h = inflater.dimension(attrs, "layout_height", -2);
      Attr weight = attrs.byName("layout_weight");
      target.data = new View.Params(w, h, weight == null ? 0 : Float.intBitsToFloat(weight.value.data()));
      if (target.fields == null) target.fields = new HashMap<>();
      int margin = inflater.dimension(attrs, "layout_margin", 0);
      int horizontal = inflater.dimension(attrs, "layout_marginHorizontal", margin);
      int vertical = inflater.dimension(attrs, "layout_marginVertical", margin);
      target.fields.put("leftMargin", inflater.dimension(attrs, "layout_marginLeft", inflater.dimension(attrs, "layout_marginStart", horizontal)));
      target.fields.put("rightMargin", inflater.dimension(attrs, "layout_marginRight", inflater.dimension(attrs, "layout_marginEnd", horizontal)));
      target.fields.put("topMargin", inflater.dimension(attrs, "layout_marginTop", vertical));
      target.fields.put("bottomMargin", inflater.dimension(attrs, "layout_marginBottom", vertical));
      target.fields.put("gravity", inflater.dimension(attrs, "layout_gravity", 0));
      if (target.type.equals("Landroid/widget/RelativeLayout$LayoutParams;")) {
        for (String rule : new String[]{"above", "below", "alignParentBottom", "alignParentEnd",
            "alignParentRight", "centerInParent", "centerHorizontal", "centerVertical",
            "alignTop", "alignBottom", "alignLeft", "alignRight", "alignStart", "alignEnd",
            "toStartOf", "toEndOf", "toLeftOf", "toRightOf"}) {
          Attr attr = attrs.byName("layout_" + rule);
          if (attr != null) {
            // RelativeLayout's start and end rules follow the guest's LTR layout direction.
            String field = switch (rule) {
              case "toLeftOf", "toStartOf" -> "leftOf";
              case "toRightOf", "toEndOf" -> "rightOf";
              case "alignStart" -> "alignLeft";
              case "alignEnd" -> "alignRight";
              default -> rule;
            };
            target.fields.put(field, attr.value.data());
          }
        }
      }
    } else if (args.length >= 2 && args[0] instanceof Integer w && args[1] instanceof Integer h) {
      boolean gravity = target.type.equals("Landroid/widget/FrameLayout$LayoutParams;");
      target.data = new View.Params(w, h, args.length == 3 && !gravity ? Float.intBitsToFloat((int) args[2]) : 0);
      if (args.length == 3 && gravity) {
        if (target.fields == null) target.fields = new HashMap<>();
        target.fields.put("gravity", args[2]);
      }
    } else throw new UnsupportedOperationException("layout parameters for " + target.type);
    return target;
  }

  static Obj generate(Vm vm, View parent, Obj attrs) {
    String type = switch (parent.role) {
      case "LinearLayout", "FrameLayout", "RelativeLayout" -> "Landroid/widget/" + parent.role + "$LayoutParams;";
      case "ScrollView", "HorizontalScrollView" -> "Landroid/widget/FrameLayout$LayoutParams;";
      default -> "Landroid/view/ViewGroup$LayoutParams;";
    };
    return params(vm, (Obj) parent.context, vm.allocate(type), new Object[]{parent.context, attrs});
  }

  private Obj create(Tag tag, Obj parent) {
    Obj attrs = vm.allocate(ATTRS);
    attrs.data = tag.attrs;
    String name = tag.name.equals("view") ? tag.attrs.byName("class").string() : tag.name;
    Obj result = null;
    if (factory != null) result = (Obj) (factory2
        ? vm.call(factory, "onCreateView", "(" + VIEW + "Ljava/lang/String;" + CONTEXT + ATTRS + ")" + VIEW, parent, name, context, attrs)
        : vm.call(factory, "onCreateView", "(Ljava/lang/String;" + CONTEXT + ATTRS + ")" + VIEW, name, context, attrs));
    if (result == null) {
      if (!name.contains(".")) name = (name.equals("View") || name.equals("ViewStub") ? "android.view." : "android.widget.") + name;
      result = vm.allocate("L" + name.replace('.', '/') + ";");
      vm.call(result, "<init>", "(" + CONTEXT + ATTRS + ")V", context, attrs);
    }
    if (!(result.data instanceof View v)) throw new UnsupportedOperationException("expected View for " + name);
    bind(v, tag.attrs);
    return result;
  }

  Obj inflate(int id, Obj parent, boolean attach) {
    Obj result = inflate(read(vm, id), parent, attach && parent != null, null, 0, new int[]{8192});
    return attach && parent != null ? parent : result;
  }

  private Obj inflate(Tag tag, Obj parent, boolean attach, Attributes include, int depth, int[] remaining) {
    if (depth >= 128 || --remaining[0] < 0) throw new IllegalArgumentException("layout expansion limit");
    if (tag.name.equals("include"))
      return inflate(read(vm, tag.attrs.ref("layout", 0)), parent, attach, tag.attrs, depth + 1, remaining);
    if (tag.name.equals("merge")) {
      if (!attach || parent == null) throw new IllegalArgumentException("merge requires an attached parent");
      for (Tag child : tag.children) inflate(child, parent, true, null, depth + 1, remaining);
      return parent;
    }
    Obj result = create(tag, parent);
    View v = (View) result.data;
    if (include != null) v.id = include.ref("id", v.id);
    if (parent != null) {
      Attributes attrs = include != null && include.byName("layout_width") != null ? include : tag.attrs;
      Obj xml = vm.allocate(ATTRS);
      xml.data = attrs;
      Obj lp = (Obj) vm.call(parent, "generateLayoutParams", "(" + ATTRS + ")Landroid/view/ViewGroup$LayoutParams;", xml);
      v.params(lp);
    }
    for (Tag child : tag.children) inflate(child, result, true, null, depth + 1, remaining);
    if (vm.hasMethod(result, "onFinishInflate", "()V")) vm.call(result, "onFinishInflate", "()V");
    if (attach) vm.call(parent, "addView", "(" + VIEW + "Landroid/view/ViewGroup$LayoutParams;)V", result, v.layoutParams);
    return result;
  }
}
