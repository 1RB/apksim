package dev.apksim.art;

import dev.apksim.art.Vm.Obj;
import java.util.ArrayList;
import java.util.List;

/** One-shot Choreographer callbacks on the display's 60 Hz main looper. */
final class FrameCallbacks {
  static final String CHOREOGRAPHER = "Landroid/view/Choreographer;";
  static final String DATA = "Landroid/view/Choreographer$FrameData;";
  static final String TIMELINE = "Landroid/view/Choreographer$FrameTimeline;";
  private static final long FRAME_NS = 1_000_000_000L / 60;
  private final Obj owner = new Obj(CHOREOGRAPHER);
  private final List<Frame> pending = new ArrayList<>();

  private final class Frame implements Dynamic.Target {
    final Object callback;
    final boolean vsync;
    final Obj task = new Obj("Ljava/lang/Runnable;");
    Frame(Object callback, boolean vsync) {
      this.callback = callback;
      this.vsync = vsync;
      task.data = this;
    }
    public boolean matches(String key) { return key.equals("run()V"); }
    public Object call(Vm vm, String key, Object[] words) {
      synchronized (pending) { if (!pending.remove(this)) return null; }
      long time = System.nanoTime();
      if (!vsync) return vm.call(callback, "doFrame", "(J)V", time);
      Obj data = new Obj(DATA);
      data.data = time;
      return vm.call(callback, "onVsync", "(" + DATA + ")V", data);
    }
  }

  Object invoke(Vm vm, Obj self, String method, Object[] a) {
    switch (method) {
      case "getInstance()" + CHOREOGRAPHER -> {
        if (!vm.threads.isMain()) throw new Vm.Thrown(new IllegalStateException("Choreographer needs the main looper"));
        return owner;
      }
      case "postFrameCallback(Landroid/view/Choreographer$FrameCallback;)V",
           "postFrameCallbackDelayed(Landroid/view/Choreographer$FrameCallback;J)V",
           "postVsyncCallback(Landroid/view/Choreographer$VsyncCallback;)V" -> {
        Frame frame = new Frame(a[0], method.startsWith("postVsync"));
        long delay = a.length == 1 ? 0 : Math.max(0, (long) a[1]);
        synchronized (pending) {
          pending.add(frame);
          vm.framework.loopers.post(owner, frame.task, Math.max(1, delay + FRAME_NS / 1_000_000));
        }
      }
      case "removeFrameCallback(Landroid/view/Choreographer$FrameCallback;)V",
           "removeVsyncCallback(Landroid/view/Choreographer$VsyncCallback;)V" -> {
        synchronized (pending) {
          pending.removeIf(frame -> {
            if (frame.callback != a[0] || frame.vsync != method.startsWith("removeVsync")) return false;
            vm.framework.loopers.remove(owner, frame.task);
            return true;
          });
        }
      }
      case "getFrameTimeNanos()J" -> { return self.data; }
      case "getFrameTimelines()[" + TIMELINE -> {
        Obj timeline = new Obj(TIMELINE);
        timeline.data = (long) self.data + FRAME_NS;
        Obj[] result = {timeline};
        vm.registerArray(result, "[" + TIMELINE);
        return result;
      }
      case "getExpectedPresentationTimeNanos()J" -> { return self.data; }
      default -> throw new UnsupportedOperationException("Choreographer." + method);
    }
    return null;
  }
}
