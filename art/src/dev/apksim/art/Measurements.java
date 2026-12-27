package dev.apksim.art;

import dev.apksim.art.Vm.Obj;

/** Android measurement specs and guest View callbacks. Bounds stored on View are in window coordinates. */
final class Measurements {
  static final String SPEC = "Landroid/view/View$MeasureSpec;";
  static final int EXACT = 1 << 30, LIMIT = 2 << 30, MASK = 3 << 30;
  final Vm vm;
  final boolean measure, layout, resize;

  Measurements(Vm vm, View view) {
    this.vm = vm;
    measure = vm.hasMethod(view.peer, "onMeasure", "(II)V");
    layout = vm.hasMethod(view.peer, "onLayout", "(ZIIII)V");
    resize = vm.hasMethod(view.peer, "onSizeChanged", "(IIII)V");
  }

  static int size(int spec) { return spec & ~MASK; }

  static int resolve(int desired, int spec) {
    return switch (spec & MASK) {
      case EXACT -> size(spec);
      case LIMIT -> Math.min(desired, size(spec));
      default -> desired;
    };
  }

  static int child(int spec, int padding, int value) {
    if (value >= 0) return EXACT | value;
    int available = Math.max(0, size(spec) - padding);
    if ((spec & MASK) == 0) return available;
    return available | (value == -1 ? spec & MASK : LIMIT);
  }

  static void measure(View view, int w, int h) {
    if (view.callbacks != null && view.callbacks.measure)
      view.callbacks.vm.call(view.peer, "onMeasure", "(II)V", w, h);
    else standard(view, w, h);
  }

  static void standard(View view, int w, int h) {
    view.measureDefault(size(w), h);
    view.measuredWidth = resolve(Math.max(view.minimumWidth, view.measuredWidth), w);
    view.measuredHeight = resolve(Math.max(view.minimumHeight, view.measuredHeight), h);
  }

  private static int absolute(int gravity, int direction) {
    if ((gravity & 0x800000) == 0) return gravity;
    gravity &= ~0x800000;
    if (direction == 1 && ((gravity & 7) == 3 || (gravity & 7) == 5)) gravity ^= 6;
    return gravity;
  }

  private static int position(int flags, int start, int end, int size) {
    return switch (flags & 6) {
      case 0 -> start + (end - start - size) / 2;
      case 4 -> end - size;
      default -> start;
    };
  }

  static Object gravity(Vm vm, String method, Object[] a) {
    if (method.equals("getAbsoluteGravity(II)I")) return absolute((int) a[0], (int) a[1]);
    if (!method.equals("apply(IIILandroid/graphics/Rect;Landroid/graphics/Rect;I)V")
        && !method.equals("apply(IIILandroid/graphics/Rect;Landroid/graphics/Rect;)V"))
      throw new UnsupportedOperationException("Gravity." + method);
    int flags = absolute((int) a[0], a.length == 6 ? (int) a[5] : 0);
    Obj rect = (Obj) a[3];
    int l = GuestCanvas.coordinate(rect, "left"), t = GuestCanvas.coordinate(rect, "top");
    int r = GuestCanvas.coordinate(rect, "right"), b = GuestCanvas.coordinate(rect, "bottom");
    int w = (flags & 6) == 6 ? r - l : (int) a[1], h = (flags & 96) == 96 ? b - t : (int) a[2];
    int x = position(flags, l, r, w), y = position(flags >> 4, t, b, h);
    return vm.call(a[4], "set", "(IIII)V", (flags & 8) == 0 ? x : Math.max(l, x),
        (flags & 128) == 0 ? y : Math.max(t, y), (flags & 8) == 0 ? x + w : Math.min(r, x + w),
        (flags & 128) == 0 ? y + h : Math.min(b, y + h));
  }

  static Object spec(String method, Object[] args) {
    int value = (int) args[0];
    return switch (method) {
      case "makeMeasureSpec(II)I" -> size(value) | ((int) args[1] & MASK);
      case "getSize(I)I" -> size(value);
      case "getMode(I)I" -> value & MASK;
      default -> throw new UnsupportedOperationException(SPEC + "." + method);
    };
  }

  static void measureChild(View parent, Object[] args) {
    View view = (View) ((Obj) args[0]).data;
    int px = parent.padLeft + parent.padRight, py = parent.padTop + parent.padBottom;
    if (args.length == 5) {
      px += (int) args[2];
      py += (int) args[4];
      Obj params = view.layoutParams;
      if (params != null && params.fields != null) {
        px += (int) params.fields.getOrDefault("leftMargin", 0) + (int) params.fields.getOrDefault("rightMargin", 0);
        py += (int) params.fields.getOrDefault("topMargin", 0) + (int) params.fields.getOrDefault("bottomMargin", 0);
      }
    }
    measure(view, child((int) args[1], px, view.sizeW), child((int) args[args.length == 5 ? 3 : 2], py, view.sizeH));
  }
}
