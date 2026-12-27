package dev.apksim.art;

import java.util.HashMap;
import java.util.Map;

/** ANativeWindow software buffers. A raster worker locks tightly packed RGBA_8888 guest bytes.
 * Only the completed pixels cross to the SurfaceView, never guest pointers. */
final class ArmWindow {
  private final ArmMemory mem;
  private final Map<Long, Window> windows = new HashMap<>();

  private static final class Window {
    final GuestSurface surface;
    int references = 1;
    int width, height;
    long bits;
    byte[] pixels;
    Window(GuestSurface surface) { this.surface = surface; }
  }

  ArmWindow(ArmMemory mem) { this.mem = mem; }

  private long lock(Window window, long buffer, long dirty) {
    if (window.pixels != null) return -16;
    GuestSurface surface = window.surface;
    if (!surface.valid()) return -19;
    int width = surface.width(), height = surface.height();
    if (width <= 0 || height <= 0 || (long) width * height > (ArmMemory.LIMIT - mem.used()) / 4) return -12;
    mem.put(buffer, new byte[56]); // ANativeWindow_Buffer on AArch64
    mem.write(buffer, 4, width);
    mem.write(buffer + 4, 4, height);
    mem.write(buffer + 8, 4, width);
    mem.write(buffer + 12, 4, 1);
    if (dirty != 0) {
      // We do not retain the last guest buffer. Ask the producer to repaint the whole frame.
      mem.write(dirty, 8, 0);
      mem.write(dirty + 8, 4, width);
      mem.write(dirty + 12, 4, height);
    }
    byte[] pixels = new byte[width * height * 4];
    window.bits = mem.allocateShared(pixels);
    mem.write(buffer + 16, 8, window.bits);
    window.width = width;
    window.height = height;
    window.pixels = pixels;
    return 0;
  }

  private static int straight(int premultiplied, int alpha) {
    return Math.min(255, (premultiplied * 255 + alpha / 2) / alpha);
  }

  private long post(Window window) {
    byte[] bytes = window.pixels;
    if (bytes == null) return -22;
    mem.free(window.bits);
    window.pixels = null;
    if (!window.surface.valid()) return -19;
    int[] argb = new int[bytes.length / 4];
    for (int i = 0, p = 0; i < argb.length; i++, p += 4) {
      int a = bytes[p + 3] & 255;
      if (a == 0) continue;
      int r = bytes[p] & 255, g = bytes[p + 1] & 255, b = bytes[p + 2] & 255;
      if (a != 255) { r = straight(r, a); g = straight(g, a); b = straight(b, a); }
      argb[i] = a << 24 | r << 16 | g << 8 | b;
    }
    window.surface.post(argb, window.width, window.height, window.width);
    return 0;
  }

  synchronized long call(String name, long[] x, ArmRuntime.State state) {
    long handle = x[0];
    if (name.equals("ANativeWindow_fromSurface")) {
      if (handle != state.env || !(state.refs.ref(x[1]) instanceof Vm.Obj obj)
          || !obj.type.equals(GuestSurface.SURFACE) || !(obj.data instanceof GuestSurface surface)
          || !surface.valid()) return 0;
      for (var item : windows.entrySet()) if (item.getValue().surface == surface) {
        item.getValue().references++;
        return item.getKey();
      }
      handle = mem.allocate(8);
      windows.put(handle, new Window(surface));
      return handle;
    }
    Window window = windows.get(handle);
    if (window == null) return -22;
    switch (name) {
      case "ANativeWindow_acquire": window.references++; return 0;
      case "ANativeWindow_release":
        if (--window.references == 0) {
          if (window.pixels != null) mem.free(window.bits);
          windows.remove(handle);
          mem.free(handle);
        }
        return 0;
      case "ANativeWindow_getWidth": return window.surface.width();
      case "ANativeWindow_getHeight": return window.surface.height();
      case "ANativeWindow_getFormat": return 1;
      case "ANativeWindow_lock": return lock(window, x[1], x[2]);
      case "ANativeWindow_unlockAndPost": return post(window);
      default: throw new UnsupportedOperationException("ARM64 window " + name);
    }
  }
}
