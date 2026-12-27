package dev.apksim.art;

import dev.apksim.art.Vm.Obj;
import java.awt.*;
import java.awt.geom.*;
import java.awt.image.*;
import java.util.ArrayDeque;

/** A software Canvas lives only for the duration of a draw or TextureView lock. */
final class GuestCanvas implements AutoCloseable {
  static final String TYPE = "Landroid/graphics/Canvas;";
  static final String DRAW = "(Landroid/graphics/Canvas;)V";
  final Obj peer = new Obj(TYPE);
  private final ArrayDeque<Graphics2D> saved = new ArrayDeque<>();
  private final int width, height;
  private final View focus;
  Graphics2D g;

  GuestCanvas(Graphics2D g, int width, int height, View focus) {
    this.g = g;
    this.width = width;
    this.height = height;
    this.focus = focus;
    peer.data = this;
  }

  static BufferedImage buffer(int w, int h) {
    if (w <= 0 || h <= 0 || (long) w * h > 16_777_216)
      throw new Vm.Thrown(new IllegalArgumentException("bad canvas size " + w + "x" + h));
    return new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB_PRE);
  }

  void drawChildren(View parent) {
    Graphics2D absolute = (Graphics2D) g.create();
    try {
      absolute.translate(-parent.left, -parent.top);
      for (View child : parent.children) child.draw(absolute, focus);
    } finally {
      absolute.dispose();
    }
  }

  @Override public void close() {
    while (!saved.isEmpty()) restore();
    g.dispose();
    g = null;
  }

  private void restore() {
    if (saved.isEmpty()) throw new Vm.Thrown(new IllegalStateException("unbalanced restore"));
    g.dispose();
    g = saved.pop();
  }

  static final class Ink {
    int color = 0xff000000;
    boolean aa, stroke;
    float width, textSize = 16;
    int cap = BasicStroke.CAP_BUTT, join = BasicStroke.JOIN_MITER;
    Obj mask, xfer, colorFilter;
    Ink() {}
    Ink(Ink src) {
      color = src.color;
      aa = src.aa;
      stroke = src.stroke;
      width = src.width;
      textSize = src.textSize;
      cap = src.cap;
      join = src.join;
      mask = src.mask;
      xfer = src.xfer;
      colorFilter = src.colorFilter;
    }
  }

  static float f(Object value) { return Float.intBitsToFloat((int) value); }
  static Object data(Object peer) { return peer == null ? null : ((Obj) peer).data; }

  private static Shape rounded(Object[] a) {
    return new RoundRectangle2D.Float(f(a[0]), f(a[1]), f(a[2]) - f(a[0]), f(a[3]) - f(a[1]),
        2 * f(a[4]), 2 * f(a[5]));
  }

  record Filter(int color, String mode) {
    int apply(int pixel) {
      return switch (mode) {
        case "SRC_IN" -> (((pixel >>> 24) * (color >>> 24) + 127) / 255 << 24) | (color & 0xffffff);
        case "SRC" -> color;
        default -> throw new UnsupportedOperationException("unsupported color filter mode " + mode);
      };
    }
  }

  private void draw(Shape shape, Object paint) {
    Ink ink = (Ink) data(paint);
    if (ink.stroke) shape = new BasicStroke(Math.max(1, ink.width), ink.cap, ink.join).createStrokedShape(shape);
    if (ink.mask != null) {
      blur(g, shape, (float) ink.mask.data, ink.color);
      return;
    }
    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, ink.aa ? RenderingHints.VALUE_ANTIALIAS_ON : RenderingHints.VALUE_ANTIALIAS_OFF);
    int color = ink.colorFilter == null ? ink.color : ((Filter) ink.colorFilter.data).apply(ink.color);
    g.setColor(new Color(color, true));
    Composite inherited = g.getComposite();
    try {
      if (ink.xfer != null) g.setComposite((Composite) ink.xfer.data);
      g.fill(shape);
    } finally {
      g.setComposite(inherited);
    }
  }

  // Three moving averages approximate a Gaussian alpha mask. Blur only the shape's bounds
  // and its penumbra, independent of the size of the surrounding window.
  static void blur(Graphics2D out, Shape shape, float radius, int color) {
    Rectangle bounds = shape.getBounds();
    int r = Math.max(1, Math.min(256, Math.round(radius * .57735f)));
    bounds.grow(r * 3 + 1, r * 3 + 1);
    if (!out.hitClip(bounds.x, bounds.y, bounds.width, bounds.height)) return;
    int w = bounds.width, h = bounds.height;
    BufferedImage mask = buffer(w, h);
    Graphics2D g = mask.createGraphics();
    try {
      g.translate(-bounds.x, -bounds.y);
      g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
      g.setColor(Color.WHITE);
      g.fill(shape);
    } finally {
      g.dispose();
    }
    int[] pixels = ((DataBufferInt) mask.getRaster().getDataBuffer()).getData();
    int[] temp = new int[pixels.length];
    for (int i = 0; i < pixels.length; i++) pixels[i] >>>= 24;
    for (int pass = 0; pass < 3; pass++) {
      average(pixels, temp, w, h, r);
      average(temp, pixels, h, w, r);
    }
    int alpha = color >>> 24, red = color >> 16 & 255, green = color >> 8 & 255, blue = color & 255;
    for (int i = 0; i < pixels.length; i++) {
      int a = (pixels[i] * alpha + 127) / 255;
      pixels[i] = a << 24 | red * a / 255 << 16 | green * a / 255 << 8 | blue * a / 255;
    }
    out.drawImage(mask, bounds.x, bounds.y, null);
  }

  private static void average(int[] src, int[] dst, int w, int h, int r) {
    for (int y = 0; y < h; y++) {
      int sum = 0, start = y * w;
      for (int x = -r; x < w; x++) {
        if (x + r < w) sum += src[start + x + r];
        if (x > r) sum -= src[start + x - r - 1];
        if (x >= 0) dst[x * h + y] = (sum + r) / (2 * r + 1);
      }
    }
  }

  static boolean geometry(String owner) {
    return rect(owner) || owner.equals("Landroid/graphics/PointF;") || owner.equals("Landroid/graphics/Point;");
  }

  static boolean rect(String owner) {
    return owner.equals("Landroid/graphics/Rect;") || owner.equals("Landroid/graphics/RectF;");
  }

  static int coordinate(Obj o, String key) {
    return o.fields == null ? 0 : (int) o.fields.getOrDefault(key, 0);
  }

  private static Object rectangle(Obj o, String method, Object[] args) {
    boolean fp = o.type.equals("Landroid/graphics/RectF;");
    if (o.fields == null) o.fields = new java.util.HashMap<>();
    if (method.startsWith("set(") || method.startsWith("<init>(") || method.equals("setEmpty()V")) {
      String[] keys = {"left", "top", "right", "bottom"};
      for (int i = 0; i < 4; i++) {
        int value = 0;
        if (args.length == 4) value = (int) args[i];
        if (args.length == 1 && args[0] instanceof Obj other) {
          value = coordinate(other, keys[i]);
          if (fp && !o.type.equals(other.type)) value = Float.floatToRawIntBits(value);
        }
        o.fields.put(keys[i], value);
      }
      return null;
    }
    int l = coordinate(o, "left"), t = coordinate(o, "top"), r = coordinate(o, "right"), b = coordinate(o, "bottom");
    return switch (method) {
      case "width()I" -> r - l;
      case "height()I" -> b - t;
      case "centerX()I" -> (l + r) >> 1;
      case "centerY()I" -> (t + b) >> 1;
      case "exactCenterX()F" -> Float.floatToRawIntBits((l + r) * .5f);
      case "exactCenterY()F" -> Float.floatToRawIntBits((t + b) * .5f);
      case "width()F" -> Float.floatToRawIntBits(f(r) - f(l));
      case "height()F" -> Float.floatToRawIntBits(f(b) - f(t));
      case "centerX()F" -> Float.floatToRawIntBits((f(l) + f(r)) * .5f);
      case "centerY()F" -> Float.floatToRawIntBits((f(t) + f(b)) * .5f);
      case "isEmpty()Z" -> (fp ? f(l) >= f(r) || f(t) >= f(b) : l >= r || t >= b) ? 1 : 0;
      case "contains(II)Z" -> (int) args[0] >= l && (int) args[0] < r && (int) args[1] >= t && (int) args[1] < b ? 1 : 0;
      default -> throw new UnsupportedOperationException(o.type + "." + method);
    };
  }

  private static Rectangle2D bounds(Obj rect) {
    int l = coordinate(rect, "left"), t = coordinate(rect, "top");
    int r = coordinate(rect, "right"), b = coordinate(rect, "bottom");
    if (rect.type.equals("Landroid/graphics/RectF;"))
      return new Rectangle2D.Float(f(l), f(t), f(r) - f(l), f(b) - f(t));
    return new Rectangle(l, t, r - l, b - t);
  }

  private static void combine(Area dest, Area other, Object op) {
    switch ((String) data(op)) {
      case "DIFFERENCE" -> dest.subtract(other);
      case "INTERSECT" -> dest.intersect(other);
      case "UNION" -> dest.add(other);
      case "XOR" -> dest.exclusiveOr(other);
      case "REVERSE_DIFFERENCE" -> {
        other.subtract(dest);
        dest.reset();
        dest.add(other);
      }
      case "REPLACE" -> { dest.reset(); dest.add(other); }
      default -> throw new UnsupportedOperationException("region operation " + data(op));
    }
  }

  static Object invoke(String owner, Obj self, String method, Object[] a) {
    if (rect(owner)) return rectangle(self, method, a);
    if (owner.equals(TYPE) && method.equals("<init>(Landroid/graphics/Bitmap;)V")) {
      BufferedImage b = (BufferedImage) data(a[0]);
      self.data = new GuestCanvas(b.createGraphics(), b.getWidth(), b.getHeight(), null);
      return null;
    }
    if (owner.equals("Landroid/graphics/Bitmap;")) {
      switch (method) {
        case "recycle()V" -> {
          if (self.data instanceof BufferedImage image) image.flush();
          self.data = null;
          return null;
        }
        case "isRecycled()Z" -> { return self.data == null ? 1 : 0; }
        case "getWidth()I" -> { return ((BufferedImage) self.data).getWidth(); }
        case "getHeight()I" -> { return ((BufferedImage) self.data).getHeight(); }
        case "createBitmap(IILandroid/graphics/Bitmap$Config;)Landroid/graphics/Bitmap;" -> {
          Obj b = new Obj(owner);
          b.data = buffer((int) a[0], (int) a[1]);
          return b;
        }
        case "createBitmap(Landroid/graphics/Bitmap;IIIILandroid/graphics/Matrix;Z)Landroid/graphics/Bitmap;" -> {
          BufferedImage src = (BufferedImage) data(a[0]);
          int x = (int) a[1], y = (int) a[2], w = (int) a[3], h = (int) a[4];
          if (x < 0 || y < 0 || w < 1 || h < 1 || x > src.getWidth() - w || y > src.getHeight() - h)
            throw new Vm.Thrown(new IllegalArgumentException("invalid source rectangle"));
          var t = a[5] == null ? new AffineTransform() : (AffineTransform) data(a[5]);
          var bounds = t.createTransformedShape(new Rectangle(0, 0, w, h)).getBounds2D();
          BufferedImage dst = buffer((int) Math.round(bounds.getWidth()), (int) Math.round(bounds.getHeight()));
          Graphics2D g = dst.createGraphics();
          try {
            if ((int) a[6] != 0)
              g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.translate(-bounds.getX(), -bounds.getY());
            g.drawImage(src.getSubimage(x, y, w, h), t, null);
          } finally { g.dispose(); }
          Obj b = new Obj(owner);
          b.data = dst;
          return b;
        }
      }
    }
    if (self != null && self.data instanceof GuestCanvas c) return c.canvas(method, a);
    switch (owner) {
      case "Landroid/graphics/PorterDuffColorFilter;" -> {
        if (!method.equals("<init>(ILandroid/graphics/PorterDuff$Mode;)V"))
          throw new UnsupportedOperationException(owner + "." + method);
        self.data = new Filter((int) a[0], (String) data(a[1]));
      }
      case "Landroid/graphics/PorterDuffXfermode;" -> {
        if (!method.equals("<init>(Landroid/graphics/PorterDuff$Mode;)V"))
          throw new UnsupportedOperationException(owner + "." + method);
        self.data = switch ((String) data(a[0])) {
          case "SRC" -> AlphaComposite.Src;
          case "SRC_IN" -> AlphaComposite.SrcIn;
          case "SRC_ATOP" -> AlphaComposite.SrcAtop;
          case "SRC_OVER" -> AlphaComposite.SrcOver;
          case "SRC_OUT" -> AlphaComposite.SrcOut;
          case "DST" -> AlphaComposite.Dst;
          case "DST_IN" -> AlphaComposite.DstIn;
          case "DST_ATOP" -> AlphaComposite.DstAtop;
          case "DST_OVER" -> AlphaComposite.DstOver;
          case "DST_OUT" -> AlphaComposite.DstOut;
          case "CLEAR" -> AlphaComposite.Clear;
          case "XOR" -> AlphaComposite.Xor;
          default -> throw new UnsupportedOperationException("unsupported PorterDuff mode " + data(a[0]));
        };
      }
      case "Landroid/graphics/Paint;" -> {
        Ink ink = (Ink) self.data;
        switch (method) {
          case "<init>()V", "<init>(I)V" -> {
            ink = new Ink();
            ink.aa = a.length > 0 && ((int) a[0] & 1) != 0;
            self.data = ink;
          }
          case "<init>(Landroid/graphics/Paint;)V", "set(Landroid/text/TextPaint;)V", "set(Landroid/graphics/Paint;)V" -> self.data = new Ink((Ink) data(a[0]));
          case "setTextSize(F)V" -> ink.textSize = f(a[0]);
          case "getTextSize()F" -> { return Float.floatToIntBits(ink.textSize); }
          case "measureText(Ljava/lang/String;)F", "measureText(Ljava/lang/String;II)F",
               "measureText(Ljava/lang/CharSequence;II)F" -> {
            String text = a[0].toString();
            var font = new java.awt.Font(java.awt.Font.SANS_SERIF, java.awt.Font.PLAIN, 1).deriveFont(ink.textSize);
            return Float.floatToIntBits((float) font.getStringBounds(text, a.length == 1 ? 0 : (int) a[1],
                a.length == 1 ? text.length() : (int) a[2], new java.awt.font.FontRenderContext(null, ink.aa, true)).getWidth());
          }
          case "setColor(I)V" -> ink.color = (int) a[0];
          case "setColorFilter(Landroid/graphics/ColorFilter;)Landroid/graphics/ColorFilter;" -> {
            ink.colorFilter = (Obj) a[0];
            return a[0];
          }
          case "getColorFilter()Landroid/graphics/ColorFilter;" -> { return ink.colorFilter; }
          case "setAlpha(I)V" -> ink.color = ((int) a[0] << 24) | (ink.color & 0xffffff);
          case "getAlpha()I" -> { return ink.color >>> 24; }
          case "getStrokeWidth()F" -> { return Float.floatToIntBits(ink.width); }
          case "setXfermode(Landroid/graphics/Xfermode;)Landroid/graphics/Xfermode;" -> {
            ink.xfer = (Obj) a[0];
            return ink.xfer;
          }
          case "getXfermode()Landroid/graphics/Xfermode;" -> { return ink.xfer; }
          case "getColor()I" -> { return ink.color; }
          case "setAntiAlias(Z)V" -> ink.aa = (int) a[0] != 0;
          case "setStrokeCap(Landroid/graphics/Paint$Cap;)V" -> ink.cap = switch ((String) data(a[0])) {
            case "ROUND" -> BasicStroke.CAP_ROUND;
            case "SQUARE" -> BasicStroke.CAP_SQUARE;
            default -> BasicStroke.CAP_BUTT;
          };
          case "setStrokeJoin(Landroid/graphics/Paint$Join;)V" -> ink.join = switch ((String) data(a[0])) {
            case "ROUND" -> BasicStroke.JOIN_ROUND;
            case "BEVEL" -> BasicStroke.JOIN_BEVEL;
            default -> BasicStroke.JOIN_MITER;
          };
          case "setStrokeWidth(F)V" -> ink.width = f(a[0]);
          case "setStyle(Landroid/graphics/Paint$Style;)V" -> ink.stroke = "STROKE".equals(data(a[0]));
          case "setMaskFilter(Landroid/graphics/MaskFilter;)Landroid/graphics/MaskFilter;" -> {
            ink.mask = (Obj) a[0];
            return a[0];
          }
          default -> throw new UnsupportedOperationException(owner + "." + method);
        }
      }
      case "Landroid/graphics/BlurMaskFilter;" -> {
        if (!method.equals("<init>(FLandroid/graphics/BlurMaskFilter$Blur;)V") || !"NORMAL".equals(data(a[1])))
          throw new UnsupportedOperationException("only normal blur masks");
        self.data = f(a[0]);
      }
      case "Landroid/graphics/Point;", "Landroid/graphics/PointF;" -> {
        if (self.fields == null) self.fields = new java.util.HashMap<>();
        switch (method) {
          case "<init>()V", "<init>(FF)V", "<init>(II)V", "set(FF)V", "set(II)V" -> {
            self.fields.put("x", a.length == 0 ? 0 : a[0]);
            self.fields.put("y", a.length == 0 ? 0 : a[1]);
          }
          case "length()F" -> {
            return Float.floatToIntBits((float) Math.hypot(f(coordinate(self, "x")), f(coordinate(self, "y"))));
          }
          default -> throw new UnsupportedOperationException(owner + "." + method);
        }
      }
      case "Landroid/graphics/Matrix;" -> {
        AffineTransform t = (AffineTransform) self.data;
        // Android's pre operations multiply on the right, like Java2D's concatenate.
        switch (method) {
          case "<init>(Landroid/graphics/Matrix;)V" -> self.data = a[0] == null
              ? new AffineTransform() : new AffineTransform((AffineTransform) data(a[0]));
          case "reset()V" -> t.setToIdentity();
          case "setTranslate(FF)V" -> t.setToTranslation(f(a[0]), f(a[1]));
          case "preRotate(F)Z" -> { t.rotate(Math.toRadians(f(a[0]))); return 1; }
          case "preTranslate(FF)Z" -> { t.translate(f(a[0]), f(a[1])); return 1; }
          case "postTranslate(FF)Z" -> { t.preConcatenate(AffineTransform.getTranslateInstance(f(a[0]), f(a[1]))); return 1; }
          case "postScale(FF)Z" -> { t.preConcatenate(AffineTransform.getScaleInstance(f(a[0]), f(a[1]))); return 1; }
          case "postScale(FFFF)Z" -> {
            double px = f(a[2]), py = f(a[3]);
            AffineTransform scale = AffineTransform.getTranslateInstance(px, py);
            scale.scale(f(a[0]), f(a[1]));
            scale.translate(-px, -py);
            t.preConcatenate(scale);
            return 1;
          }
          case "setRectToRect(Landroid/graphics/RectF;Landroid/graphics/RectF;Landroid/graphics/Matrix$ScaleToFit;)Z" -> {
            var src = bounds((Obj) a[0]);
            var dst = bounds((Obj) a[1]);
            t.setToIdentity();
            if (src.isEmpty()) return 0;
            double sx = dst.getWidth() / src.getWidth(), sy = dst.getHeight() / src.getHeight();
            String fit = (String) data(a[2]);
            if (!"FILL".equals(fit)) sx = sy = Math.min(sx, sy);
            double factor = "CENTER".equals(fit) ? .5 : "END".equals(fit) ? 1 : 0;
            t.translate(dst.getX() + factor * (dst.getWidth() - sx * src.getWidth()),
                dst.getY() + factor * (dst.getHeight() - sy * src.getHeight()));
            t.scale(sx, sy);
            t.translate(-src.getX(), -src.getY());
            return 1;
          }
          case "preScale(FF)Z" -> { t.scale(f(a[0]), f(a[1])); return 1; }
          case "mapPoints([F)V" -> {
            float[] points = (float[]) a[0];
            t.transform(points, 0, points, 0, points.length / 2);
          }
          case "set(Landroid/graphics/Matrix;)V" -> t.setTransform((AffineTransform) data(a[0]));
          case "invert(Landroid/graphics/Matrix;)Z" -> {
            try { ((AffineTransform) data(a[0])).setTransform(t.createInverse()); return 1; }
            catch (NoninvertibleTransformException e) { return 0; }
          }
          default -> throw new UnsupportedOperationException(owner + "." + method);
        }
      }
      case "Landroid/graphics/Region;" -> {
        Area area = (Area) self.data;
        switch (method) {
          case "<init>()V" -> self.data = new Area();
          case "setEmpty()V" -> area.reset();
          case "isEmpty()Z" -> { return area.isEmpty() ? 1 : 0; }
          case "contains(II)Z" -> { return area.contains((int) a[0], (int) a[1]) ? 1 : 0; }
          case "set(Landroid/graphics/Rect;)Z" -> {
            area.reset();
            area.add(new Area(bounds((Obj) a[0])));
            return area.isEmpty() ? 0 : 1;
          }
          case "setPath(Landroid/graphics/Path;Landroid/graphics/Region;)Z" -> {
            Area result = new Area((Shape) data(a[0]));
            result.intersect((Area) data(a[1]));
            self.data = result;
            return result.isEmpty() ? 0 : 1;
          }
          case "op(Landroid/graphics/Region;Landroid/graphics/Region$Op;)Z" -> {
            combine(area, new Area((Area) data(a[0])), a[1]);
            return area.isEmpty() ? 0 : 1;
          }
          default -> throw new UnsupportedOperationException(owner + "." + method);
        }
      }
      case "Landroid/graphics/Path;" -> {
        Path2D path = (Path2D) self.data;
        switch (method) {
          case "<init>()V" -> self.data = new Path2D.Float();
          case "addRoundRect(FFFFFFLandroid/graphics/Path$Direction;)V" -> path.append(rounded(a), false);
          case "arcTo(Landroid/graphics/RectF;FFZ)V", "arcTo(Landroid/graphics/RectF;FF)V",
               "addArc(Landroid/graphics/RectF;FF)V" -> {
            var arc = new Arc2D.Double(bounds((Obj) a[0]), -f(a[1]), -f(a[2]), Arc2D.OPEN);
            path.append(arc, method.startsWith("arcTo") && (a.length == 3 || (int) a[3] == 0));
          }
          case "moveTo(FF)V" -> path.moveTo(f(a[0]), f(a[1]));
          case "lineTo(FF)V" -> {
            if (path.getCurrentPoint() == null) path.moveTo(0, 0);
            path.lineTo(f(a[0]), f(a[1]));
          }
          case "close()V" -> { if (path.getCurrentPoint() != null) path.closePath(); }
          case "reset()V", "rewind()V" -> path.reset();
          case "isEmpty()Z" -> { return path.getCurrentPoint() == null ? 1 : 0; }
          case "addRect(Landroid/graphics/RectF;Landroid/graphics/Path$Direction;)V" ->
              path.append(bounds((Obj) a[0]), false);
          case "transform(Landroid/graphics/Matrix;)V" -> path.transform((AffineTransform) data(a[0]));
          case "op(Landroid/graphics/Path;Landroid/graphics/Path;Landroid/graphics/Path$Op;)Z" -> {
            Area area = new Area((Path2D) data(a[0]));
            combine(area, new Area((Path2D) data(a[1])), a[2]);
            path.reset();
            path.append(area, false);
            return 1;
          }
          case "op(Landroid/graphics/Path;Landroid/graphics/Path$Op;)Z" -> {
            Area area = new Area(path);
            combine(area, new Area((Path2D) data(a[0])), a[1]);
            path.reset();
            path.append(area, false);
            return 1;
          }
          case "computeBounds(Landroid/graphics/RectF;Z)V" -> {
            var b = path.getBounds2D();
            rectangle((Obj) a[0], "set(FFFF)V", new Object[]{Float.floatToIntBits((float) b.getX()),
                Float.floatToIntBits((float) b.getY()), Float.floatToIntBits((float) b.getMaxX()),
                Float.floatToIntBits((float) b.getMaxY())});
          }
          default -> throw new UnsupportedOperationException(owner + "." + method);
        }
      }
      case "Landroid/graphics/Outline;" -> {
        if (!method.equals("setRoundRect(IIIIF)V")) throw new UnsupportedOperationException(owner + "." + method);
        self.data = new RoundRectangle2D.Float((int) a[0], (int) a[1], (int) a[2] - (int) a[0],
            (int) a[3] - (int) a[1], f(a[4]) * 2, f(a[4]) * 2);
      }
      case "Landroid/graphics/Color;" -> {
        switch (method) {
          case "alpha(I)I" -> { return (int) a[0] >>> 24; }
          case "red(I)I" -> { return (int) a[0] >>> 16 & 255; }
          case "green(I)I" -> { return (int) a[0] >>> 8 & 255; }
          case "blue(I)I" -> { return (int) a[0] & 255; }
          case "colorToHSV(I[F)V", "RGBToHSV(III[F)V" -> {
            int rgb = (int) a[0];
            float[] hsv = (float[]) a[a.length - 1];
            if (a.length == 2) Color.RGBtoHSB(rgb >>> 16 & 255, rgb >>> 8 & 255, rgb & 255, hsv);
            else Color.RGBtoHSB(rgb, (int) a[1], (int) a[2], hsv);
            hsv[0] *= 360;
            return null;
          }
        }
        if (!method.equals("HSVToColor([F)I") && !method.equals("HSVToColor(I[F)I"))
          throw new UnsupportedOperationException(owner + "." + method);
        float[] hsv = (float[]) a[a.length - 1];
        int rgb = Color.HSBtoRGB(hsv[0] / 360f, hsv[1], hsv[2]);
        return a.length > 1 ? (int) a[0] << 24 | rgb & 0xffffff : rgb;
      }
      default -> throw new UnsupportedOperationException(owner + "." + method);
    }
    return null;
  }

  private Object canvas(String method, Object[] a) {
    if (g == null) throw new Vm.Thrown(new IllegalStateException("canvas no longer available"));
    switch (method) {
      case "drawBitmap(Landroid/graphics/Bitmap;FFLandroid/graphics/Paint;)V" -> {
        g.drawImage((BufferedImage) data(a[0]), AffineTransform.getTranslateInstance(f(a[1]), f(a[2])), null);
      }
      case "getWidth()I" -> { return width; }
      case "getHeight()I" -> { return height; }
      case "isHardwareAccelerated()Z" -> { return 0; }
      case "save()I" -> {
        saved.push(g);
        g = (Graphics2D) g.create();
        return saved.size();
      }
      case "restore()V" -> restore();
      case "translate(FF)V" -> g.translate(f(a[0]), f(a[1]));
      case "concat(Landroid/graphics/Matrix;)V" -> {
        if (a[0] != null) g.transform((AffineTransform) data(a[0]));
      }
      case "clipPath(Landroid/graphics/Path;Landroid/graphics/Region$Op;)Z" -> {
        Area clip = new Area(g.getClip() == null ? new Rectangle(0, 0, width, height) : g.getClip());
        combine(clip, new Area((Shape) data(a[0])), a[1]);
        g.setClip(clip);
        return clip.isEmpty() ? 0 : 1;
      }
      case "scale(FF)V" -> g.scale(f(a[0]), f(a[1]));
      case "rotate(F)V" -> g.rotate(Math.toRadians(f(a[0])));
      case "clipRect(IIII)Z" -> {
        g.clipRect((int) a[0], (int) a[1], (int) a[2] - (int) a[0], (int) a[3] - (int) a[1]);
        return g.getClipBounds().isEmpty() ? 0 : 1;
      }
      case "drawColor(I)V", "drawColor(ILandroid/graphics/PorterDuff$Mode;)V" -> {
        Object mode = a.length == 1 ? "SRC_OVER" : data(a[1]);
        Composite composite = g.getComposite();
        if ("CLEAR".equals(mode)) g.setComposite(AlphaComposite.Clear);
        else if ("SRC".equals(mode)) g.setComposite(AlphaComposite.Src);
        else if (!"SRC_OVER".equals(mode)) throw new UnsupportedOperationException("PorterDuff." + mode);
        g.setColor(new Color((int) a[0], true));
        g.fillRect(0, 0, width, height);
        g.setComposite(composite);
      }
      case "drawCircle(FFFLandroid/graphics/Paint;)V" ->
          draw(new Ellipse2D.Float(f(a[0]) - f(a[2]), f(a[1]) - f(a[2]), f(a[2]) * 2, f(a[2]) * 2), a[3]);
      case "drawRect(FFFFLandroid/graphics/Paint;)V" ->
          draw(new Rectangle2D.Float(f(a[0]), f(a[1]), f(a[2]) - f(a[0]), f(a[3]) - f(a[1])), a[4]);
      case "drawOval(FFFFLandroid/graphics/Paint;)V" ->
          draw(new Ellipse2D.Float(f(a[0]), f(a[1]), f(a[2]) - f(a[0]), f(a[3]) - f(a[1])), a[4]);
      case "drawRect(Landroid/graphics/RectF;Landroid/graphics/Paint;)V",
           "drawRect(Landroid/graphics/Rect;Landroid/graphics/Paint;)V" -> draw(bounds((Obj) a[0]), a[1]);
      case "drawRoundRect(Landroid/graphics/RectF;FFLandroid/graphics/Paint;)V" -> {
        Rectangle2D r = bounds((Obj) a[0]);
        draw(new RoundRectangle2D.Double(r.getX(), r.getY(), r.getWidth(), r.getHeight(), 2 * f(a[1]), 2 * f(a[2])), a[3]);
      }
      case "drawOval(Landroid/graphics/RectF;Landroid/graphics/Paint;)V" -> {
        Rectangle2D r = bounds((Obj) a[0]);
        draw(new Ellipse2D.Double(r.getX(), r.getY(), r.getWidth(), r.getHeight()), a[1]);
      }
      case "drawArc(Landroid/graphics/RectF;FFZLandroid/graphics/Paint;)V" ->
          draw(new Arc2D.Double(bounds((Obj) a[0]), -f(a[1]), -f(a[2]), (int) a[3] != 0 ? Arc2D.PIE : Arc2D.OPEN), a[4]);
      case "drawRoundRect(FFFFFFLandroid/graphics/Paint;)V" -> draw(rounded(a), a[6]);
      case "drawPath(Landroid/graphics/Path;Landroid/graphics/Paint;)V" -> draw((Shape) data(a[0]), a[1]);
      default -> throw new UnsupportedOperationException(TYPE + "." + method);
    }
    return null;
  }
}
