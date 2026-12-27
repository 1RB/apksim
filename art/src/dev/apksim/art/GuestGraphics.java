package dev.apksim.art;

import static dev.apksim.art.GuestCanvas.*;
import dev.apksim.art.Vm.Obj;
import java.awt.*;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Bridges software View callbacks, TextureView buffers and float property animations to the frame loop. */
final class GuestGraphics {
  static final String TEXTURE = "Landroid/view/TextureView;";
  private static final String SURFACE = "Landroid/graphics/SurfaceTexture;";
  private final Vm vm;
  private final Map<String, Obj> constants = new HashMap<>();
  private final List<Animator> animations = new ArrayList<>();
  private final List<Texture> attached = new ArrayList<>();
  private boolean callbacks;
  private long nextFrame;

  GuestGraphics(Vm vm) { this.vm = vm; }

  Object constant(String type, String name) {
    return constants.computeIfAbsent(type + "." + name, ignored -> {
      Obj o = vm.allocate(type);
      o.data = name;
      return o;
    });
  }

  Layer layer(View v) {
    if (v.layer == null) v.layer = new Layer(v);
    return v.layer;
  }

  void created(View v) {
    if (!v.peer.type.startsWith("Landroid/")) {
      Measurements callbacks = new Measurements(vm, v);
      if (callbacks.measure || callbacks.layout || callbacks.resize) v.callbacks = callbacks;
      boolean draw = vm.hasMethod(v.peer, "onDraw", DRAW);
      boolean group = vm.hasMethod(v.peer, "dispatchDraw", DRAW);
      if (draw || group) {
        layer(v).draw = draw;
        layer(v).group = group;
      }
    }
    if (v.role.equals("SurfaceView")) {
      layer(v).surface = new GuestSurface(vm);
      callbacks = true;
    }
    if (v.role.equals("TextureView")) {
      layer(v).texture = new Texture(v);
      callbacks = true;
    }
  }

  final class Layer {
    final View view;
    boolean draw, group;
    Texture texture;
    GuestSurface surface;
    float x, y, z, alpha = 1, scaleX = 1, scaleY = 1, elevation, rotationY;
    Obj effect;
    Object outline = constant("Landroid/view/ViewOutlineProvider;", "BACKGROUND");
    Obj observer, stateList;
    Layouts.Tag activeState;
    Animator stateAnimator;
    List<Object> preDraw, onDraw;

    Layer(View view) { this.view = view; }

    void prepare(Graphics2D g) {
      if (x != 0 || y != 0) g.translate(x, y);
      if (scaleX != 1 || scaleY != 1 || rotationY != 0) {
        g.translate(view.x(), view.y());
        // Orthographic projection for the software renderer.
        g.scale(scaleX * Math.cos(Math.toRadians(rotationY)), scaleY);
        g.translate(-view.x(), -view.y());
      }
      if (alpha != 1) {
        float inherited = g.getComposite() instanceof AlphaComposite a ? a.getAlpha() : 1;
        g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, alpha * inherited));
      }
      float elevation = this.elevation + z;
      if (elevation > 0 && outline != null) {
        Obj out = vm.allocate("Landroid/graphics/Outline;");
        vm.call(outline, "getOutline", "(Landroid/view/View;Landroid/graphics/Outline;)V", view.peer, out);
        if (out.data instanceof Shape shape) {
          var position = AffineTransform.getTranslateInstance(view.left, view.top + elevation / 2);
          blur(g, position.createTransformedShape(shape), elevation * 1.5f, 0x40000000);
        }
      }
    }

    void content(Graphics2D parent, View focus) {
      if (onDraw != null) for (Object listener : List.copyOf(onDraw)) vm.call(listener, "onDraw", "()V");
      if (surface != null) surface.draw(parent, view);
      if (texture != null && texture.image != null) {
        Graphics2D g = (Graphics2D) parent.create();
        try {
          g.clipRect(view.left, view.top, view.width, view.height);
          g.translate(view.left, view.top);
          if (texture.matrix != null) g.transform(texture.matrix);
          g.drawImage(texture.image, 0, 0, view.width, view.height, null);
        } finally {
          g.dispose();
        }
      }
      if (draw || group) {
        Graphics2D g = (Graphics2D) parent.create();
        g.translate(view.left, view.top);
        try (GuestCanvas canvas = new GuestCanvas(g, view.width, view.height, focus)) {
          if (draw && !view.skipDraw) vm.call(view.peer, "onDraw", DRAW, canvas.peer);
          if (group) vm.call(view.peer, "dispatchDraw", DRAW, canvas.peer);
        }
      }
    }
  }

  private final class Texture {
    final View view;
    Obj surface;
    Object listener;
    BufferedImage image;
    GuestCanvas locked;
    AffineTransform matrix;
    int width, height, bufferW, bufferH;
    boolean seen;

    Texture(View view) { this.view = view; }

    void size() {
      seen = true;
      boolean fresh = surface == null;
      if (!fresh && view.width == width && view.height == height) return;
      if (fresh) {
        attached.add(this);
        surface = vm.allocate(SURFACE);
        surface.data = this;
      }
      width = bufferW = view.width;
      height = bufferH = view.height;
      if (listener != null) vm.call(listener, fresh ? "onSurfaceTextureAvailable" : "onSurfaceTextureSizeChanged",
          "(Landroid/graphics/SurfaceTexture;II)V", surface, width, height);
    }

    void detach() {
      if (listener != null) vm.call(listener, "onSurfaceTextureDestroyed", "(Landroid/graphics/SurfaceTexture;)Z", surface);
      if (locked != null) locked.close();
      locked = null;
      surface = null;
      image = null;
    }

    Obj lock() {
      if (surface == null || locked != null) return null;
      if (image == null || image.getWidth() != bufferW || image.getHeight() != bufferH) image = buffer(bufferW, bufferH);
      locked = new GuestCanvas(image.createGraphics(), bufferW, bufferH, null);
      return locked.peer;
    }

    void post(Object canvas) {
      if (locked == null || locked.peer != canvas) throw new Vm.Thrown(new IllegalArgumentException("invalid canvas"));
      locked.close();
      locked = null;
      vm.framework.invalidate();
      if (listener != null) vm.call(listener, "onSurfaceTextureUpdated", "(Landroid/graphics/SurfaceTexture;)V", surface);
    }

    Obj snapshot(int w, int h) {
      if (image == null) return null;
      BufferedImage copy = buffer(w, h);
      Graphics2D g = copy.createGraphics();
      try {
        g.drawImage(image, 0, 0, w, h, null);
      } finally {
        g.dispose();
      }
      Obj bitmap = vm.allocate("Landroid/graphics/Bitmap;");
      bitmap.data = copy;
      return bitmap;
    }
  }

  private void visit(View v) {
    if (v.layer != null) {
      if (v.layer.surface != null) v.layer.surface.size(v);
      if (v.layer.texture != null && v.width > 0 && v.height > 0) v.layer.texture.size();
      if (v.layer.preDraw != null) for (Object o : List.copyOf(v.layer.preDraw)) vm.call(o, "onPreDraw", "()Z");
    }
    for (View child : v.children) visit(child);
  }

  void afterLayout(View root) {
    if (!callbacks) return;
    for (Texture t : attached) t.seen = false;
    if (root != null) visit(root);
    attached.removeIf(t -> {
      if (t.seen) return false;
      t.detach();
      return true;
    });
  }

  Obj loadInterpolator(int id) {
    Layouts.Tag tag = Layouts.read(vm, id);
    String kind = tag.name();
    Obj result = vm.allocate("Landroid/view/animation/" + Character.toUpperCase(kind.charAt(0)) + kind.substring(1) + ";");
    switch (kind) {
      case "linearInterpolator", "accelerateDecelerateInterpolator" -> result.data = new float[0];
      case "accelerateInterpolator", "decelerateInterpolator" -> result.data = new float[]{number(tag, "factor", 1)};
      case "pathInterpolator" -> {
        var path = tag.attrs().byName("pathData");
        if (path != null) result.data = VectorPath.parse(path.value().type() == 1
            ? vm.resources.text(path.value().data()) : path.literal());
        else result.data = new float[]{number(tag, "controlX1", 0), number(tag, "controlY1", 0),
            number(tag, "controlX2", 1), number(tag, "controlY2", 1)};
      }
      default -> throw new UnsupportedOperationException("interpolator " + kind);
    }
    return result;
  }

  private static float curve(float t, float a, float b) {
    float u = 1 - t;
    return 3 * u * t * (u * a + t * b) + t * t * t;
  }

  Object interpolator(String owner, String method, Obj self, Object[] args) {
    if (method.equals("<init>()V") || method.equals("<init>(F)V") || method.equals("<init>(FFFF)V")) {
      float[] params = new float[args.length];
      for (int i = 0; i < params.length; i++) params[i] = Float.intBitsToFloat((int) args[i]);
      self.data = params;
      return null;
    }
    if (!method.equals("getInterpolation(F)F")) throw new UnsupportedOperationException(owner + "." + method);
    float t = Float.intBitsToFloat((int) args[0]);
    if (self.data instanceof java.awt.geom.Path2D path) {
      if (t <= 0 || t >= 1) return Float.floatToIntBits(t <= 0 ? 0 : 1);
      float[] point = new float[2];
      float lastX = 0, lastY = 0;
      for (var it = path.getPathIterator(null, .0005); !it.isDone(); it.next()) {
        it.currentSegment(point);
        if (point[0] >= t) return Float.floatToIntBits(lastY + (point[1] - lastY) * (t - lastX) / (point[0] - lastX));
        lastX = point[0];
        lastY = point[1];
      }
      throw new Vm.Thrown(new IllegalArgumentException("path does not end at (1,1)"));
    }
    float[] p = (float[]) self.data;
    float exponent = p.length == 0 ? 2 : 2 * p[0];
    return Float.floatToIntBits(switch (owner) {
      case "Landroid/view/animation/LinearInterpolator;" -> t;
      case "Landroid/view/animation/AccelerateInterpolator;" -> (float) Math.pow(t, exponent);
      case "Landroid/view/animation/DecelerateInterpolator;" -> 1 - (float) Math.pow(1 - t, exponent);
      case "Landroid/view/animation/AccelerateDecelerateInterpolator;" -> (float) (.5 - .5 * Math.cos(t * Math.PI));
      case "Landroid/view/animation/PathInterpolator;" -> {
        float lo = 0, hi = 1;
        for (int i = 0; i < 20; i++) {
          float mid = (lo + hi) * .5f;
          if (curve(mid, p[0], p[2]) < t) lo = mid;
          else hi = mid;
        }
        yield t <= 0 ? 0 : t >= 1 ? 1 : curve((lo + hi) * .5f, p[1], p[3]);
      }
      default -> throw new UnsupportedOperationException(owner + "." + method);
    });
  }

  Obj loadStateList(int id) {
    Layouts.Tag selector = Layouts.read(vm, id);
    if (!selector.name().equals("selector")) throw vm.resources.missing(id);
    Obj result = vm.allocate("Landroid/animation/StateListAnimator;");
    result.data = selector;
    return result;
  }

  private boolean matches(Layouts.Tag item, int[] states) {
    for (Layouts.Attr attr : item.attrs().items) {
      if (!attr.name().startsWith("state_")) continue;
      boolean found = false;
      for (int state : states) if (state == attr.id()) found = true;
      if (found != (attr.value().data() != 0)) return false;
    }
    return true;
  }

  private float number(Layouts.Tag tag, String key, float fallback) {
    var attr = tag.attrs().byName(key);
    if (attr == null) return fallback;
    var value = attr.value();
    if (value.type() == 1) value = vm.resources.resolve(value.data(), 0);
    if (value == null) return fallback;
    return switch (value.type()) {
      case 4 -> Float.intBitsToFloat(value.data());
      case 5 -> Resources.pixels(value.data());
      default -> value.data();
    };
  }

  void updateState(View view) {
    Layer layer = view.layer;
    if (layer == null || layer.stateList == null) return;
    int[] states = (int[]) vm.call(view.peer, "getDrawableState", "()[I");
    if (layer.stateList.data instanceof AnimationSets sets) {
      sets.select(vm, states);
      return;
    }
    Layouts.Tag selector = (Layouts.Tag) layer.stateList.data;
    Layouts.Tag chosen = null;
    for (var item : selector.children()) {
      if (matches(item, states)) { chosen = item; break; }
    }
    if (chosen == layer.activeState) return;
    layer.activeState = chosen;
    animations.remove(layer.stateAnimator);
    if (chosen == null) return;
    if (chosen.children().size() != 1) throw new UnsupportedOperationException("state animator item");
    var tag = chosen.children().get(0);
    var property = tag.attrs().byName("propertyName");
    if (!tag.name().equals("objectAnimator") || property == null || !property.string().equals("elevation"))
      throw new UnsupportedOperationException("state animator " + tag.name());
    float start = number(tag, "valueFrom", layer.elevation);
    float end = number(tag, "valueTo", layer.elevation);
    long duration = (long) number(tag, "duration", 300);
    if (duration <= 0 || view.parent == null || start == end) {
      layer.elevation = end;
      return;
    }
    Animator animator = new Animator(new Object[]{view.peer, "elevation", new float[]{start, end}});
    animator.start = nextFrame = vm.framework.now();
    animator.duration = duration;
    layer.stateAnimator = animator;
    animations.add(animator);
  }

  private final class Animator {
    final View view;
    final String property;
    Obj peer, interpolator;
    List<Object> listeners, updates;
    double[] values;
    long start, duration = 300, iteration;
    int repeat;
    float fraction;
    Object animated;
    boolean reverse, linear, integers, fromCurrent;

    Animator(Object[] a) {
      view = a.length == 3 ? (View) data(a[0]) : null;
      property = view == null ? null : a[1] instanceof String s ? s : (String) data(a[1]);
      if (a.length > 0) values(a[a.length - 1]);
    }

    void values(Object array) {
      integers = array instanceof int[];
      int count = integers ? ((int[]) array).length : ((float[]) array).length;
      if (count == 0) throw new Vm.Thrown(new IllegalArgumentException("animation needs values"));
      fromCurrent = count == 1 && view != null;
      values = new double[Math.max(count, 2)];
      for (int i = 0; i < count; i++)
        values[count == 1 ? 1 : i] = integers ? (double) ((int[]) array)[i] : ((float[]) array)[i];
    }

    void event(String name) {
      if (listeners != null) for (Object listener : listeners.toArray())
        vm.call(listener, "onAnimation" + name, "(Landroid/animation/Animator;)V", peer);
    }

    boolean step(long now) {
      if (view != null && view.parent == null && now < start + duration) return true;
      long elapsed = Math.max(0, now - start);
      boolean done = repeat >= 0 && elapsed / duration > repeat;
      long cycle = done ? repeat : elapsed / duration;
      if (cycle > iteration) {
        iteration = cycle;
        event("Repeat");
      }
      float progress = done ? 1f : (float) (elapsed % duration) / duration;
      if (reverse && (cycle & 1) == 1) progress = 1 - progress;
      if (interpolator != null) fraction = f(vm.call(interpolator, "getInterpolation", "(F)F", Float.floatToIntBits(progress)));
      else fraction = linear ? progress : (float) (.5 - .5 * Math.cos(Math.PI * progress));
      if (values == null) return done;
      double t = fraction * (values.length - 1);
      int index = Math.max(0, Math.min((int) t, values.length - 2));
      double number = values[index] + (t - index) * (values[index + 1] - values[index]);
      float value = (float) number;
      if (peer != null) {
        animated = integers ? Interpreter.boxed((int) number) : Interpreter.boxed(value);
        if (updates != null) for (Object listener : updates.toArray())
          vm.call(listener, "onAnimationUpdate", "(Landroid/animation/ValueAnimator;)V", peer);
      }
      if (view == null) return done;
      switch (property) {
        case "TRANSLATION_X", "translationX" -> layer(view).x = value;
        case "TRANSLATION_Y", "translationY" -> layer(view).y = value;
        case "ROTATION", "rotation" -> view.rotation = value;
        case "elevation" -> layer(view).elevation = value;
        case "TRANSLATION_Z", "translationZ" -> layer(view).z = value;
        case "SCALE_X", "scaleX" -> layer(view).scaleX = value;
        case "SCALE_Y", "scaleY" -> layer(view).scaleY = value;
        case "ALPHA", "alpha" -> layer(view).alpha = alpha(value);
        default -> throw new UnsupportedOperationException("animation property " + property);
      }
      return done;
    }
  }

  long delay(long now) { return animations.isEmpty() ? Long.MAX_VALUE : Math.max(0, nextFrame - now); }

  boolean animate(View root, long now) {
    if (delay(now) > 0) return false;
    // Frame listeners may add or cancel animations while being called.
    for (Animator a : animations.toArray(Animator[]::new)) {
      if (!animations.contains(a)) continue;
      View parent = a.view;
      while (parent != null && parent.parent != null) parent = parent.parent;
      if (parent != null && parent != root) animations.remove(a);
      else if (a.step(now) && animations.remove(a)) a.event("End");
    }
    nextFrame = now + 16;
    return true;
  }

  Object invoke(String owner, Obj self, String method, Object[] a) {
    if (owner.startsWith("Landroid/animation/")) {
      if (owner.equals(AnimationSets.SET) || owner.equals(AnimationSets.STATES) || self != null && self.data instanceof AnimationSets)
        return AnimationSets.invoke(vm, self, method, a);
      if ((method.startsWith("ofFloat(") || method.startsWith("ofInt("))
          && (a.length == 1 || a.length == 3 && data(a[0]) instanceof View) || method.equals("<init>()V")
          && owner.equals("Landroid/animation/ValueAnimator;")) {
        Obj obj = self == null ? vm.allocate(owner) : self;
        Animator animator = new Animator(a);
        animator.peer = obj;
        obj.data = animator;
        return self == null ? obj : null;
      }
      if (self == null || !(self.data instanceof Animator animator))
        throw new UnsupportedOperationException(owner + "." + method);
      switch (method) {
        case "setDuration(J)Landroid/animation/ObjectAnimator;", "setDuration(J)Landroid/animation/ValueAnimator;" -> {
          animator.duration = Math.max(1, (long) a[0]);
          return self;
        }
        case "setInterpolator(Landroid/animation/TimeInterpolator;)V" -> {
          animator.interpolator = (Obj) a[0];
          animator.linear = a[0] == null;
        }
        case "addUpdateListener(Landroid/animation/ValueAnimator$AnimatorUpdateListener;)V" -> {
          if (animator.updates == null) animator.updates = new ArrayList<>();
          animator.updates.add(a[0]);
        }
        case "addListener(Landroid/animation/Animator$AnimatorListener;)V" -> {
          if (animator.listeners == null) animator.listeners = new ArrayList<>();
          animator.listeners.add(a[0]);
        }
        case "removeAllUpdateListeners()V" -> animator.updates = null;
        case "removeAllListeners()V" -> animator.listeners = null;
        case "setFloatValues([F)V", "setIntValues([I)V" -> animator.values(a[0]);
        case "getAnimatedFraction()F" -> { return Float.floatToIntBits(animator.fraction); }
        case "getAnimatedValue()Ljava/lang/Object;" -> { return animator.animated; }
        case "getDuration()J" -> { return animator.duration; }
        case "isRunning()Z", "isStarted()Z" -> { return animations.contains(animator) ? 1 : 0; }
        case "setRepeatCount(I)V" -> animator.repeat = (int) a[0];
        case "setRepeatMode(I)V" -> animator.reverse = (int) a[0] == 2;
        case "end()V" -> {
          if (animations.remove(animator)) {
            animator.step(animator.start + animator.duration);
            animator.event("End");
          }
        }
        case "start()V" -> {
          if (animator.fromCurrent) {
            Layer layer = layer(animator.view);
            animator.values[0] = switch (animator.property) {
              case "TRANSLATION_X", "translationX" -> layer.x;
              case "TRANSLATION_Y", "translationY" -> layer.y;
              case "TRANSLATION_Z", "translationZ" -> layer.z;
              case "ALPHA", "alpha" -> layer.alpha;
              case "elevation" -> layer.elevation;
              case "SCALE_X", "scaleX" -> layer.scaleX;
              case "SCALE_Y", "scaleY" -> layer.scaleY;
              case "ROTATION", "rotation" -> animator.view.rotation;
              default -> throw new UnsupportedOperationException("animation property " + animator.property);
            };
          }
          animator.start = nextFrame = vm.framework.now();
          animator.iteration = 0;
          if (!animations.contains(animator)) animations.add(animator);
          animator.event("Start");
          vm.wakeMain();
        }
        case "cancel()V" -> {
          if (animations.remove(animator)) {
            animator.event("Cancel");
            animator.event("End");
          }
        }
        default -> throw new UnsupportedOperationException(owner + "." + method);
      }
      return null;
    }
    switch (method) {
      case "<init>(Ljava/lang/String;)V" -> {
        if (!owner.equals("Landroid/graphics/RenderNode;")) throw new UnsupportedOperationException(owner + "." + method);
        self.data = new AffineTransform();
      }
      case "getOutline(Landroid/view/View;Landroid/graphics/Outline;)V" -> {
        View view = (View) data(a[0]);
        Obj out = (Obj) a[1];
        out.data = switch (String.valueOf(self.data)) {
          case "BOUNDS" -> new Rectangle(0, 0, view.width, view.height);
          case "PADDED_BOUNDS" -> new Rectangle(view.padLeft, view.padTop,
              view.width - view.padLeft - view.padRight, view.height - view.padTop - view.padBottom);
          case "BACKGROUND" -> view.background == 0 && view.backgroundDrawable == null ? null
              : new Rectangle(0, 0, view.width, view.height);
          default -> throw new UnsupportedOperationException("outline provider " + self.type);
        };
      }
      case "setTranslationX(F)Z", "setTranslationY(F)Z" -> {
        AffineTransform t = (AffineTransform) self.data;
        boolean x = method.startsWith("setTranslationX");
        double old = x ? t.getTranslateX() : t.getTranslateY();
        t.setToTranslation(x ? f(a[0]) : t.getTranslateX(), x ? t.getTranslateY() : f(a[0]));
        return old != f(a[0]) ? 1 : 0;
      }
      // RenderNode can hold an effect, but no hardware canvases are exposed in software mode.
      case "createBlurEffect(FFLandroid/graphics/Shader$TileMode;)Landroid/graphics/RenderEffect;" -> {
        Obj effect = vm.allocate(owner);
        effect.data = new float[] {f(a[0]), f(a[1])};
        return effect;
      }
      case "setRenderEffect(Landroid/graphics/RenderEffect;)Z" -> {
        if (self.fields == null) self.fields = new HashMap<>();
        return self.fields.put("effect", a[0]) == a[0] ? 0 : 1;
      }
      case "addOnPreDrawListener(Landroid/view/ViewTreeObserver$OnPreDrawListener;)V" -> {
        Layer layer = (Layer) self.data;
        if (layer.preDraw == null) layer.preDraw = new ArrayList<>();
        layer.preDraw.add(a[0]);
        callbacks = true;
      }
      case "removeOnPreDrawListener(Landroid/view/ViewTreeObserver$OnPreDrawListener;)V" -> {
        Layer layer = (Layer) self.data;
        if (layer.preDraw != null) layer.preDraw.remove(a[0]);
      }
      case "addOnDrawListener(Landroid/view/ViewTreeObserver$OnDrawListener;)V" -> {
        Layer layer = (Layer) self.data;
        if (layer.onDraw == null) layer.onDraw = new ArrayList<>();
        layer.onDraw.add(a[0]);
      }
      case "removeOnDrawListener(Landroid/view/ViewTreeObserver$OnDrawListener;)V" -> {
        Layer layer = (Layer) self.data;
        if (layer.onDraw != null) layer.onDraw.remove(a[0]);
      }
      case "isAlive()Z" -> { return 1; }
      case "setDefaultBufferSize(II)V" -> {
        Texture texture = (Texture) self.data;
        texture.bufferW = (int) a[0];
        texture.bufferH = (int) a[1];
      }
      case "setScale(FFFF)V" -> {
        var matrix = (AffineTransform) self.data;
        matrix.setToTranslation(f(a[2]), f(a[3]));
        matrix.scale(f(a[0]), f(a[1]));
        matrix.translate(-f(a[2]), -f(a[3]));
      }
      default -> {
        if (owner.equals("Landroid/graphics/Matrix;") && method.equals("<init>()V")) self.data = new AffineTransform();
        else if (!owner.equals("Landroid/view/ViewOutlineProvider;") || !method.equals("<init>()V"))
          return GuestCanvas.invoke(owner, self, method, a);
      }
    }
    return null;
  }

  private static float alpha(float value) { return Math.min(1, Math.max(0, value)); }

  Object widget(View v, String method, Object[] a) {
    switch (method) {
      case "getViewTreeObserver()Landroid/view/ViewTreeObserver;" -> {
        Layer layer = layer(v);
        if (layer.observer == null) {
          layer.observer = vm.allocate("Landroid/view/ViewTreeObserver;");
          layer.observer.data = layer;
        }
        return layer.observer;
      }
      case "getLeft()I" -> { return v.parent == null ? v.left : v.left - v.parent.left + v.parent.scrollX; }
      case "getTop()I" -> { return v.parent == null ? v.top : v.top - v.parent.top + v.parent.scrollY; }
      case "getX()F" -> { return Float.floatToIntBits(layer(v).x + v.left - (v.parent == null ? 0 : v.parent.left)); }
      case "getY()F" -> { return Float.floatToIntBits(layer(v).y + v.top - (v.parent == null ? 0 : v.parent.top)); }
      case "setX(F)V" -> layer(v).x = f(a[0]) - v.left + (v.parent == null ? 0 : v.parent.left);
      case "setY(F)V" -> layer(v).y = f(a[0]) - v.top + (v.parent == null ? 0 : v.parent.top);
      case "setTranslationX(F)V" -> layer(v).x = f(a[0]);
      case "setTranslationY(F)V" -> layer(v).y = f(a[0]);
      case "getTranslationX()F" -> { return Float.floatToIntBits(layer(v).x); }
      case "getTranslationY()F" -> { return Float.floatToIntBits(layer(v).y); }
      case "setScaleX(F)V" -> layer(v).scaleX = f(a[0]);
      case "setScaleY(F)V" -> layer(v).scaleY = f(a[0]);
      case "setRotation(F)V" -> v.rotation = f(a[0]);
      case "setRotationY(F)V" -> layer(v).rotationY = f(a[0]);
      case "setRenderEffect(Landroid/graphics/RenderEffect;)V" -> layer(v).effect = (Obj) a[0];
      case "setAlpha(F)V" -> layer(v).alpha = alpha(f(a[0]));
      case "setStateListAnimator(Landroid/animation/StateListAnimator;)V" -> {
        Layer layer = layer(v);
        animations.remove(layer.stateAnimator);
        layer.stateList = (Obj) a[0];
        layer.activeState = null;
        updateState(v);
      }
      case "getStateListAnimator()Landroid/animation/StateListAnimator;" -> { return layer(v).stateList; }
      case "setTranslationZ(F)V" -> layer(v).z = f(a[0]);
      case "getTranslationZ()F" -> { return Float.floatToIntBits(layer(v).z); }
      case "getScaleX()F" -> { return Float.floatToIntBits(layer(v).scaleX); }
      case "getScaleY()F" -> { return Float.floatToIntBits(layer(v).scaleY); }
      case "getAlpha()F" -> { return Float.floatToIntBits(layer(v).alpha); }
      case "setElevation(F)V" -> layer(v).elevation = f(a[0]);
      case "getElevation()F" -> { return Float.floatToIntBits(layer(v).elevation); }
      case "getOutlineProvider()Landroid/view/ViewOutlineProvider;" -> { return layer(v).outline; }
      case "setOutlineProvider(Landroid/view/ViewOutlineProvider;)V" -> layer(v).outline = a[0];
      case "setClipChildren(Z)V" -> v.noClip = (int) a[0] == 0;
      case "onDraw(Landroid/graphics/Canvas;)V" -> { return null; }
      case "dispatchDraw(Landroid/graphics/Canvas;)V" -> {
        ((GuestCanvas) data(a[0])).drawChildren(v);
        return null;
      }
      case "setSurfaceTextureListener(Landroid/view/TextureView$SurfaceTextureListener;)V" -> layer(v).texture.listener = a[0];
      case "getSurfaceTexture()Landroid/graphics/SurfaceTexture;" -> { return layer(v).texture.surface; }
      case "isAvailable()Z" -> { return layer(v).texture.surface == null ? 0 : 1; }
      case "lockCanvas()Landroid/graphics/Canvas;" -> { return layer(v).texture.lock(); }
      case "unlockCanvasAndPost(Landroid/graphics/Canvas;)V" -> {
        layer(v).texture.post(a[0]);
        return null;
      }
      case "getBitmap(II)Landroid/graphics/Bitmap;" -> { return layer(v).texture.snapshot((int) a[0], (int) a[1]); }
      case "setTransform(Landroid/graphics/Matrix;)V" -> layer(v).texture.matrix = (AffineTransform) data(a[0]);
      case "setOpaque(Z)V", "setLayerType(ILandroid/graphics/Paint;)V" -> {}
      default -> throw new UnsupportedOperationException(v.peer.type + "." + method);
    }
    vm.framework.invalidate();
    return null;
  }
}
