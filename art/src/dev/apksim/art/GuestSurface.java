package dev.apksim.art;

import dev.apksim.art.Vm.Obj;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;

/** A SurfaceView's software buffer. Guest callbacks run on the UI thread, posts may come from a raster worker. */
final class GuestSurface {
  static final String VIEW = "Landroid/view/SurfaceView;";
  static final String HOLDER = "Landroid/view/SurfaceHolder;";
  static final String SURFACE = "Landroid/view/Surface;";
  private final Vm vm;
  final Obj holder, surface;
  private final List<Object> callbacks = new ArrayList<>();
  private volatile int width, height;
  private volatile boolean valid;
  private int fixedWidth, fixedHeight, format = 4, activeFormat;
  private boolean creating;
  private BufferedImage image;

  GuestSurface(Vm vm) {
    this.vm = vm;
    holder = vm.allocate(HOLDER);
    surface = vm.allocate(SURFACE);
    holder.data = surface.data = this;
  }

  boolean valid() { return valid; }
  int width() { return width; }
  int height() { return height; }

  synchronized void post(int[] argb, int w, int h, int stride) {
    if (!valid || width != w || height != h) return; // resized while the frame was being drawn
    if (stride < w || ((long) h - 1) * stride + w > argb.length)
      throw new IllegalArgumentException("Invalid Surface buffer");
    if (image == null) image = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
    image.setRGB(0, 0, w, h, argb, 0, stride);
    vm.framework.surfacePosted();
  }

  synchronized void draw(Graphics2D g, View v) {
    if (valid && image != null) g.drawImage(image, v.left, v.top, v.width, v.height, null);
  }

  void size(View v) {
    int w = fixedWidth > 0 ? fixedWidth : v.width, h = fixedHeight > 0 ? fixedHeight : v.height;
    if (!v.attached || v.visibility != 0 || w <= 0 || h <= 0) {
      detach();
      return;
    }
    if ((long) w * h > 16_777_216) throw new IllegalArgumentException("oversize Surface");
    if (valid && width == w && height == h && format == activeFormat) return;
    creating = !valid;
    synchronized (this) {
      image = null;
      width = w;
      height = h;
      activeFormat = format;
      valid = true;
    }
    // Never hold the pixel lock during callbacks. These can block until a native worker has drawn.
    try {
      var listeners = List.copyOf(callbacks);
      if (creating) for (Object o : listeners) vm.call(o, "surfaceCreated", "(" + HOLDER + ")V", holder);
      for (Object o : listeners)
        vm.call(o, "surfaceChanged", "(" + HOLDER + "III)V", holder, activeFormat, w, h);
    } finally {
      creating = false;
    }
  }

  void detach() {
    if (!valid) return;
    try {
      for (Object o : List.copyOf(callbacks)) vm.call(o, "surfaceDestroyed", "(" + HOLDER + ")V", holder);
    } finally {
      release();
    }
  }

  private synchronized void release() {
    valid = false;
    image = null;
    width = height = 0;
  }

  Object invoke(String method, Object[] a) {
    switch (method) {
      case "addCallback(Landroid/view/SurfaceHolder$Callback;)V" -> {
        if (!callbacks.contains(a[0])) callbacks.add(a[0]);
      }
      case "removeCallback(Landroid/view/SurfaceHolder$Callback;)V" -> callbacks.remove(a[0]);
      case "getSurface()Landroid/view/Surface;" -> { return surface; }
      case "getSurfaceFrame()Landroid/graphics/Rect;" -> {
        Obj rect = vm.allocate("Landroid/graphics/Rect;");
        vm.call(rect, "set", "(IIII)V", 0, 0, width, height);
        return rect;
      }
      case "setFormat(I)V" -> { format = (int) a[0]; vm.framework.invalidate(); }
      case "setFixedSize(II)V", "setSizeFromLayout()V" -> {
        fixedWidth = a.length == 0 ? 0 : (int) a[0];
        fixedHeight = a.length == 0 ? 0 : (int) a[1];
        vm.framework.invalidate();
      }
      case "isCreating()Z" -> { return creating ? 1 : 0; }
      case "isValid()Z" -> { return valid ? 1 : 0; }
      case "release()V" -> release();
      default -> throw new UnsupportedOperationException("Surface." + method);
    }
    return null;
  }
}
