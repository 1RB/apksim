package dev.apksim.art;

import dev.apksim.art.Vm.Obj;
import dev.apksim.art.Layouts.Tag;
import dev.apksim.art.Resources.Value;
import java.awt.*;
import java.awt.geom.Path2D;
import java.util.List;
import java.util.ArrayList;

/** APK color and path drawables. Keep geometry in viewport coordinates until draw time. */
final class Drawables {
  static final String BASE = "Landroid/graphics/drawable/Drawable;";
  static final String SHAPE = "Landroid/graphics/drawable/ShapeDrawable;";
  private static final String OVAL = "Landroid/graphics/drawable/shapes/OvalShape;";
  static final String BITMAP = "Landroid/graphics/drawable/BitmapDrawable;";
  private Obj shapePaint, bitmap;
  private boolean oval;
  static final String GRADIENT = "Landroid/graphics/drawable/GradientDrawable;";
  private boolean shape;
  private float corner, border;
  private int borderColor;
  static final String LAYERS = "Landroid/graphics/drawable/LayerDrawable;";
  static final String INSET = "Landroid/graphics/drawable/InsetDrawable;";
  static final String RIPPLE = "Landroid/graphics/drawable/RippleDrawable;";
  private record Child(Obj peer, int id, int l, int t, int r, int b) {}
  private List<Child> children;
  private Obj ripple;
  private static final String COLOR = "Landroid/graphics/drawable/ColorDrawable;";
  private static final String VECTOR = "Landroid/graphics/drawable/VectorDrawable;";
  private static final String STATE = "Landroid/graphics/drawable/Drawable$ConstantState;";
  private record Part(Path2D path, int fill, int stroke, float line) {}
  private List<Part> parts;
  private int color, alpha = 255, changing;
  int width = -1, height = -1;
  private int x, y, right, bottom;
  private Integer tint;
  private Vm guest;
  private Obj bounds, callback, filter;
  private int level, direction;
  private int[] states = new int[0];
  private float vw, vh;
  private boolean visible = true;

  private static Value value(Vm vm, Tag tag, String key) {
    var a = tag.attrs().byName(key);
    if (a == null) return null;
    Value v = a.value();
    return v.type() == 1 ? vm.resources.resolve(v.data(), 0) : v;
  }

  private static float size(Vm vm, Tag tag, String key) {
    Value v = value(vm, tag, key);
    if (v == null) return 0;
    return switch (v.type()) {
      case 4 -> Float.intBitsToFloat(v.data());
      case 5 -> Resources.pixels(v.data());
      default -> v.data();
    };
  }

  private static int color(Vm vm, Tag tag, String key) {
    Value v = value(vm, tag, key);
    return v != null && v.type() >= 28 && v.type() <= 31 ? v.data() : 0;
  }

  static Obj load(Vm vm, int id) { return load(vm, id, 0); }

  private static Obj load(Vm vm, int id, int depth) {
    if (depth > 16) throw vm.resources.missing(id);
    Value v = vm.resources.resolve(id, 0);
    if (v == null) throw vm.resources.missing(id);
    if (v.type() >= 28 && v.type() <= 31) return vmColor(vm, v.data());
    if (v.type() != 3 || !vm.resources.string(v.data()).endsWith(".xml"))
      throw new UnsupportedOperationException("unsupported drawable 0x" + Integer.toHexString(id));
    return xml(vm, id, Layouts.read(vm, id), depth);
  }

  private static Obj xml(Vm vm, int id, Tag tag, int depth) {
    if (depth > 16) throw vm.resources.missing(id);
    if (tag.name().equals("inset")) {
      int source = tag.attrs().ref("drawable", 0);
      Obj inner;
      if (source != 0) inner = load(vm, source, depth + 1);
      else if (tag.children().size() == 1) inner = xml(vm, id, tag.children().get(0), depth + 1);
      else throw vm.resources.missing(id);
      Obj result = vm.allocate(INSET);
      Drawables d = new Drawables();
      result.data = d;
      d.children = new ArrayList<>();
      int[] sides = new int[4];
      String[] keys = {"insetLeft", "insetTop", "insetRight", "insetBottom"};
      for (int i = 0; i < sides.length; i++)
        sides[i] = Math.round(size(vm, tag, tag.attrs().byName(keys[i]) == null ? "inset" : keys[i]));
      d.child(inner, -1, sides[0], sides[1], sides[2], sides[3]);
      return result;
    }
    if (tag.name().equals("layer-list") || tag.name().equals("ripple")) {
      Obj result = vm.allocate(tag.name().equals("ripple") ? RIPPLE : LAYERS);
      Drawables d = new Drawables();
      result.data = d;
      d.children = new ArrayList<>();
      if (result.type.equals(RIPPLE)) d.ripple = Colors.single(color(vm, tag, "color"));
      for (Tag item : tag.children()) {
        int source = item.attrs().ref("drawable", 0);
        Obj peer;
        if (source != 0) peer = load(vm, source, depth + 1);
        else if (item.children().size() == 1) peer = xml(vm, id, item.children().get(0), depth + 1);
        else throw vm.resources.missing(id);
        d.child(peer, item.attrs().ref("id", -1), Math.round(size(vm, item, "left")), Math.round(size(vm, item, "top")),
            Math.round(size(vm, item, "right")), Math.round(size(vm, item, "bottom")));
      }
      return result;
    }
    if (tag.name().equals("shape")) {
      Obj peer = vm.allocate(GRADIENT);
      Drawables d = new Drawables();
      peer.data = d;
      d.shape = true;
      d.oval = (int) size(vm, tag, "shape") == 1;
      for (Tag child : tag.children()) {
        switch (child.name()) {
          case "solid" -> d.color = color(vm, child, "color");
          case "corners" -> d.corner = size(vm, child, "radius");
          case "stroke" -> {
            d.border = size(vm, child, "width");
            d.borderColor = color(vm, child, "color");
          }
          case "size" -> {
            d.width = Math.round(size(vm, child, "width"));
            d.height = Math.round(size(vm, child, "height"));
          }
          default -> throw new UnsupportedOperationException("shape " + child.name());
        }
      }
      return peer;
    }
    if (!tag.name().equals("vector")) throw new UnsupportedOperationException("drawable " + tag.name());
    Obj peer = vm.allocate(VECTOR);
    Drawables d = new Drawables();
    peer.data = d;
    d.width = Math.round(size(vm, tag, "width"));
    d.height = Math.round(size(vm, tag, "height"));
    d.vw = size(vm, tag, "viewportWidth");
    d.vh = size(vm, tag, "viewportHeight");
    if (!(d.vw > 0 && d.vh > 0)) throw vm.resources.missing(id);
    d.parts = new ArrayList<>();
    for (Tag child : tag.children()) {
      if (!child.name().equals("path")) throw new UnsupportedOperationException("vector child " + child.name());
      var path = child.attrs().byName("pathData");
      if (path == null) continue;
      Path2D shape = VectorPath.parse(path.string());
      if (size(vm, child, "fillType") == 1) shape.setWindingRule(Path2D.WIND_EVEN_ODD);
      d.parts.add(new Part(shape, color(vm, child, "fillColor"), color(vm, child, "strokeColor"),
          size(vm, child, "strokeWidth")));
    }
    return peer;
  }

  static Obj vmColor(Vm vm, int argb) {
    Obj peer = vm.allocate(COLOR);
    Drawables d = new Drawables();
    d.color = argb;
    peer.data = d;
    return peer;
  }

  private Drawables copy() {
    Drawables d = new Drawables();
    if (shapePaint != null) {
      d.shapePaint = new Obj(shapePaint.type);
      d.shapePaint.data = new GuestCanvas.Ink((GuestCanvas.Ink) shapePaint.data);
    }
    d.bitmap = bitmap;
    d.shape = shape;
    d.oval = oval;
    d.corner = corner;
    d.border = border;
    d.borderColor = borderColor;
    d.color = color;
    d.alpha = alpha;
    d.parts = parts;
    d.tint = tint;
    d.vw = vw;
    d.vh = vh;
    d.width = width;
    d.height = height;
    d.changing = changing;
    return d;
  }

  private void child(Obj peer, int id, int left, int top, int right, int bottom) {
    if (peer == null) return;
    children.add(new Child(peer, id, left, top, right, bottom));
    Drawables d = (Drawables) peer.data;
    if (d.width >= 0) width = Math.max(width, d.width + left + right);
    if (d.height >= 0) height = Math.max(height, d.height + top + bottom);
  }

  void render(Obj peer, Graphics2D source, int left, int top, int w, int h, View focus) {
    if (w <= 0 || h <= 0 || !visible) return;
    if (children != null) {
      for (Child c : children) {
        if (ripple != null && c.id == 0x0102002e) continue; // android.R.id.mask
        ((Drawables) c.peer.data).render(c.peer, source, left + c.l, top + c.t, w - c.l - c.r, h - c.t - c.b, focus);
      }
      if (ripple != null) for (int state : states) if (state == 0x010100a7) {
        source.setColor(new Color(Colors.defaultColor(ripple), true));
        source.fillOval(left, top, w, h);
        break;
      }
      return;
    }
    if (guest == null) {
      paint(source, left, top, w, h);
      return;
    }
    guest.call(peer, "setBounds", "(IIII)V", 0, 0, w, h);
    try (GuestCanvas canvas = new GuestCanvas((Graphics2D) source.create(left, top, w, h), w, h, focus)) {
      guest.call(peer, "draw", GuestCanvas.DRAW, canvas.peer);
    }
  }

  private void update(Vm vm, Obj self, int l, int t, int r, int b) {
    if (x == l && y == t && right == r && bottom == b) return;
    x = l;
    y = t;
    right = r;
    bottom = b;
    if (bounds == null) bounds = vm.construct("Landroid/graphics/Rect;");
    vm.call(bounds, "set", "(IIII)V", l, t, r, b);
    if (guest != null) vm.call(self, "onBoundsChange", "(Landroid/graphics/Rect;)V", bounds);
  }

  static Obj filter(Vm vm, Object[] args) {
    Obj result = vm.allocate("Landroid/graphics/PorterDuffColorFilter;");
    result.data = new GuestCanvas.Filter((int) args[0], args.length == 1 ? "SRC_IN" : (String) ((Obj) args[1]).data);
    return result;
  }

  private Color filtered(int color) {
    if (filter != null && filter.data instanceof GuestCanvas.Filter f) color = f.apply(color);
    else if (tint != null) color = new GuestCanvas.Filter(tint, "SRC_IN").apply(color);
    return new Color(color, true);
  }

  private void paint(Graphics2D source, int left, int top, int w, int h) {
    if (!visible || w <= 0 || h <= 0) return;
    Graphics2D g = (Graphics2D) source.create(left, top, w, h);
    try {
      if (alpha != 255) g.setComposite(AlphaComposite.SrcOver.derive(alpha / 255f));
      if (bitmap != null) {
        g.drawImage((java.awt.image.BufferedImage) bitmap.data, 0, 0, w, h, null);
        return;
      }
      if (parts == null) {
        int fill = shapePaint == null ? color : ((GuestCanvas.Ink) shapePaint.data).color;
        g.setColor(filtered(fill));
        if (oval || shape) {
          float inset = border / 2;
          Shape bounds = oval ? new java.awt.geom.Ellipse2D.Float(inset, inset, w - border, h - border)
              : new java.awt.geom.RoundRectangle2D.Float(inset, inset, w - border, h - border, corner * 2, corner * 2);
          g.fill(bounds);
          if (border > 0) {
            g.setStroke(new BasicStroke(border));
            g.setColor(filtered(borderColor));
            g.draw(bounds);
          }
        } else g.fillRect(0, 0, w, h);
        return;
      }
      g.scale(w / vw, h / vh);
      for (Part part : parts) {
        if ((part.fill >>> 24) != 0) {
          g.setColor(filtered(part.fill));
          g.fill(part.path);
        }
        if (part.line > 0 && (part.stroke >>> 24) != 0) {
          g.setStroke(new BasicStroke(part.line));
          g.setColor(filtered(part.stroke));
          g.draw(part.path);
        }
      }
    } finally { g.dispose(); }
  }

  static Object invoke(Vm vm, Obj self, String key, Object[] args) {
    if (key.equals("<init>(" + BASE + ")V") || key.equals("setDrawable(" + BASE + ")V")) {
      Drawables d = self.data instanceof Drawables existing ? existing : new Drawables();
      self.data = d;
      d.children = new ArrayList<>();
      d.child((Obj) args[0], -1, 0, 0, 0, 0);
      return null;
    }
    if (key.equals("<init>([" + BASE + ")V") || key.equals("<init>(" + BASE + "IIII)V")
        || key.equals("<init>(" + Colors.LIST + BASE + BASE + ")V")) {
      Drawables d = new Drawables();
      self.data = d;
      d.children = new ArrayList<>();
      if (args.length == 1) {
        for (Object layer : (Object[]) args[0]) d.child((Obj) layer, -1, 0, 0, 0, 0);
      } else if (args.length == 5) d.child((Obj) args[0], -1, (int) args[1], (int) args[2], (int) args[3], (int) args[4]);
      else {
        d.ripple = (Obj) args[0];
        d.child((Obj) args[1], -1, 0, 0, 0, 0);
        d.child((Obj) args[2], 0x0102002e, 0, 0, 0, 0);
      }
      return null;
    }
    if (key.equals("<init>(Landroid/content/res/Resources;Landroid/graphics/Bitmap;)V") ||
        key.equals("<init>(Landroid/graphics/Bitmap;)V")) {
      Drawables d = new Drawables();
      d.bitmap = (Obj) args[args.length - 1];
      if (d.bitmap != null && d.bitmap.data instanceof java.awt.image.BufferedImage image) {
        d.width = image.getWidth();
        d.height = image.getHeight();
      }
      self.data = d;
      return null;
    }
    if (key.equals("<init>(Landroid/graphics/drawable/shapes/Shape;)V")
        || key.equals("<init>()V") && self.type.equals(SHAPE)) {
      Drawables shape = new Drawables();
      if (args.length == 1 && args[0] != null) {
        if (!vm.isInstance(args[0], OVAL)) throw new UnsupportedOperationException("ShapeDrawable shape " + vm.type(args[0]));
        shape.oval = true;
      }
      shape.shapePaint = vm.construct("Landroid/graphics/Paint;");
      self.data = shape;
      return null;
    }
    if (key.equals("<init>()V") || key.equals("<init>(I)V") && self.type.equals(COLOR)) {
      Drawables d = new Drawables();
      d.shape = self.type.equals(GRADIENT);
      if (!self.type.startsWith("Landroid/") && vm.isInstance(self, BASE)) d.guest = vm;
      if (args.length == 1) d.color = (int) args[0];
      self.data = d;
      return null;
    }
    if (!(self.data instanceof Drawables d)) throw new UnsupportedOperationException(self.type + "." + key);
    switch (key) {
      case "getConstantState()Landroid/graphics/drawable/Drawable$ConstantState;" -> {
        if (d.guest != null || d.children != null) return null;
        Obj state = vm.allocate(STATE);
        state.data = d.copy();
        return state;
      }
      case "newDrawable()" + BASE, "newDrawable(Landroid/content/res/Resources;)" + BASE,
           "newDrawable(Landroid/content/res/Resources;Landroid/content/res/Resources$Theme;)" + BASE -> {
        Obj result = vm.allocate(d.bitmap != null ? BITMAP : d.shape ? GRADIENT : d.shapePaint != null ? SHAPE : d.parts == null ? COLOR : VECTOR);
        result.data = d.copy();
        return result;
      }
      case "getDrawable()" + BASE -> { return d.children.isEmpty() ? null : d.children.get(0).peer; }
      case "getDrawable(I)" + BASE -> { return d.children.get((int) args[0]).peer; }
      case "getNumberOfLayers()I" -> { return d.children.size(); }
      case "findDrawableByLayerId(I)" + BASE -> {
        for (Child child : d.children) if (child.id == (int) args[0]) return child.peer;
        return null;
      }
      case "setColor(" + Colors.LIST + ")V" -> d.ripple = (Obj) args[0];
      case "getBitmap()Landroid/graphics/Bitmap;" -> { return d.bitmap; }
      case "getPaint()Landroid/graphics/Paint;" -> { return d.shapePaint; }
      case "getChangingConfigurations()I" -> { return d.changing; }
      case "setChangingConfigurations(I)V" -> d.changing = (int) args[0];
      case "getIntrinsicWidth()I" -> { return d.width; }
      case "getIntrinsicHeight()I" -> { return d.height; }
      case "getMinimumWidth()I" -> { return Math.max(0, d.width); }
      case "getMinimumHeight()I" -> { return Math.max(0, d.height); }
      case "getOpacity()I" -> { return d.alpha == 255 && d.parts == null && d.color >>> 24 == 255 ? -1 : -3; }
      case "isVisible()Z" -> { return d.visible ? 1 : 0; }
      case "setCallback(Landroid/graphics/drawable/Drawable$Callback;)V" -> d.callback = (Obj) args[0];
      case "getCallback()Landroid/graphics/drawable/Drawable$Callback;" -> { return d.callback; }
      case "invalidateSelf()V" -> {
        if (d.callback != null) vm.call(d.callback, "invalidateDrawable", "(" + BASE + ")V", self);
      }
      case "getLayoutDirection()I" -> { return d.direction; }
      case "setLayoutDirection(I)Z" -> {
        if (d.direction == (int) args[0]) return 0;
        d.direction = (int) args[0];
        return vm.call(self, "onLayoutDirectionChanged", "(I)Z", d.direction);
      }
      case "setLevel(I)Z" -> {
        if (d.level == (int) args[0]) return 0;
        d.level = (int) args[0];
        return vm.call(self, "onLevelChange", "(I)Z", d.level);
      }
      case "getLevel()I" -> { return d.level; }
      case "setColorFilter(ILandroid/graphics/PorterDuff$Mode;)V" -> d.filter = filter(vm, args);
      case "setColorFilter(Landroid/graphics/ColorFilter;)V" -> d.filter = (Obj) args[0];
      case "getColorFilter()Landroid/graphics/ColorFilter;" -> { return d.filter; }
      case "clearColorFilter()V" -> d.filter = null;
      case "getBounds()Landroid/graphics/Rect;" -> {
        if (d.bounds == null) d.bounds = vm.construct("Landroid/graphics/Rect;");
        return d.bounds;
      }
      case "getPadding(Landroid/graphics/Rect;)Z" -> {
        vm.call(args[0], "setEmpty", "()V");
        return 0;
      }
      case "onLevelChange(I)Z", "onStateChange([I)Z", "onLayoutDirectionChanged(I)Z",
           "canApplyTheme()Z", "isAutoMirrored()Z" -> { return 0; }
      case "onBoundsChange(Landroid/graphics/Rect;)V", "jumpToCurrentState()V" -> { return null; }
      case "getColor()I" -> { return d.color; }
      case "getAlpha()I" -> { return d.alpha; }
      case "getCurrent()" + BASE, "mutate()" + BASE -> { return self; }
      case "isStateful()Z" -> { return d.ripple == null ? 0 : 1; }
      case "setState([I)Z" -> {
        if (java.util.Arrays.equals(d.states, (int[]) args[0])) return 0;
        d.states = (int[]) args[0];
        return vm.call(self, "onStateChange", "([I)Z", d.states);
      }
      case "getState()[I" -> { return d.states; }
      case "setTintList(" + Colors.LIST + ")V" -> d.tint = args[0] == null ? null : Colors.defaultColor((Obj) args[0]);
      case "setTint(I)V" -> d.tint = (int) args[0];
      case "setAlpha(I)V" -> d.alpha = Math.max(0, Math.min(255, (int) args[0]));
      case "setVisible(ZZ)Z" -> {
        boolean changed = d.visible != ((int) args[0] != 0);
        d.visible = (int) args[0] != 0;
        return changed ? 1 : 0;
      }
      case "setCornerRadius(F)V" -> d.corner = Float.intBitsToFloat((int) args[0]);
      case "setStroke(II)V" -> { d.border = (int) args[0]; d.borderColor = (int) args[1]; }
      case "setSize(II)V" -> { d.width = (int) args[0]; d.height = (int) args[1]; }
      case "setColor(I)V" -> d.color = (int) args[0];
      case "setBounds(IIII)V" -> {
        d.update(vm, self, (int) args[0], (int) args[1], (int) args[2], (int) args[3]);
      }
      case "setBounds(Landroid/graphics/Rect;)V" -> {
        var fields = ((Obj) args[0]).fields;
        d.update(vm, self, (int) fields.getOrDefault("left", 0), (int) fields.getOrDefault("top", 0),
            (int) fields.getOrDefault("right", 0), (int) fields.getOrDefault("bottom", 0));
      }
      case "draw(Landroid/graphics/Canvas;)V" -> {
        var g = ((GuestCanvas) ((Obj) args[0]).data).g;
        if (d.children == null) d.paint(g, d.x, d.y, d.right - d.x, d.bottom - d.y);
        else d.render(self, g, d.x, d.y, d.right - d.x, d.bottom - d.y, null);
      }
      default -> throw new UnsupportedOperationException(self.type + "." + key);
    }
    return null;
  }
}
