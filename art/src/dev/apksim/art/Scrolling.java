package dev.apksim.art;

import dev.apksim.art.Vm.Obj;

/** Position over time for guest pager animations. Uses the same clock as the frame loop. */
final class Scrolling {
  static final String CONFIG = "Landroid/view/ViewConfiguration;";
  static final String OVER = "Landroid/widget/OverScroller;";
  static final String SCROLLER = "Landroid/widget/Scroller;";
  static final String EDGE = "Landroid/widget/EdgeEffect;";

  private Object interpolator;
  private int fromX, fromY, x, y, toX, toY, duration;
  private boolean done = true;
  private long start;
  private float pull;

  private boolean step(Vm vm) {
    if (done) return false;
    long elapsed = Math.max(0, vm.framework.now() - start);
    if (elapsed >= duration) {
      done = true;
      x = toX;
      y = toY;
    } else {
      float t = (float) elapsed / duration;
      float weight = interpolator == null ? 1 - (1 - t) * (1 - t) :
          Float.intBitsToFloat((int) vm.call(interpolator, "getInterpolation", "(F)F", Float.floatToIntBits(t)));
      x = fromX + Math.round((toX - fromX) * weight);
      y = fromY + Math.round((toY - fromY) * weight);
    }
    return true;
  }

  static Object invoke(Vm vm, String owner, Obj self, String method, Object[] a) {
    if (owner.equals(CONFIG)) {
      // Virtual device density 2, velocities in pixels per second.
      return switch (method) {
        case "get(Landroid/content/Context;)" + CONFIG -> vm.allocate(CONFIG);
        case "getScaledHorizontalScrollFactor()F", "getScaledVerticalScrollFactor()F" -> Float.floatToIntBits(96f);
        case "getScaledWindowTouchSlop()I" -> 32;
        case "getScaledTouchSlop()I" -> 16;
        case "getScaledPagingTouchSlop()I" -> 32;
        case "getScaledDoubleTapSlop()I" -> 200;
        case "getScaledMaximumFlingVelocity()I" -> 16000;
        case "getScaledMinimumFlingVelocity()I" -> 100;
        case "getScaledEdgeSlop()I" -> 24;
        case "getScaledOverflingDistance()I" -> 12;
        case "getScaledOverscrollDistance()I", "hasPermanentMenuKey()Z", "shouldShowMenuShortcutsWhenKeyboardPresent()Z" -> 0;
        case "getTapTimeout()I" -> 100;
        case "getDoubleTapTimeout()I" -> 300;
        case "getLongPressTimeout()I" -> 500;
        case "getScrollFriction()F" -> Float.floatToIntBits(.015f);
        default -> throw new UnsupportedOperationException(owner + "." + method);
      };
    }
    if (method.startsWith("<init>(")) {
      Scrolling state = new Scrolling();
      if ((owner.equals(SCROLLER) || owner.equals(OVER)) && a.length > 1) state.interpolator = a[1];
      self.data = state;
      return null;
    }
    Scrolling state = (Scrolling) self.data;
    switch (method) {
      case "isFinished()Z" -> { return state.done ? 1 : 0; }
      case "forceFinished(Z)V" -> state.done = (int) a[0] != 0;
      case "computeScrollOffset()Z" -> { return state.step(vm) ? 1 : 0; }
      case "getStartX()I" -> { return state.fromX; }
      case "getStartY()I" -> { return state.fromY; }
      case "getCurrX()I" -> { return state.x; }
      case "getCurrY()I" -> { return state.y; }
      case "getFinalX()I" -> { return state.toX; }
      case "getFinalY()I" -> { return state.toY; }
      case "getDuration()I" -> { return state.duration; }
      case "timePassed()I" -> { return (int) (vm.framework.now() - state.start); }
      case "startScroll(IIII)V", "startScroll(IIIII)V" -> {
        state.fromX = state.x = (int) a[0];
        state.fromY = state.y = (int) a[1];
        state.toX = state.x + (int) a[2];
        state.toY = state.y + (int) a[3];
        state.duration = a.length == 5 ? (int) a[4] : 250;
        state.start = vm.framework.now();
        state.done = false;
      }
      case "abortAnimation()V" -> {
        state.x = state.toX;
        state.y = state.toY;
        state.done = true;
      }
      case "finish()V", "onRelease()V" -> {
        state.done = true;
        state.pull = 0;
      }
      case "getDistance()F" -> { return Float.floatToIntBits(state.pull); }
      case "onPull(F)V", "onPull(FF)V", "onPullDistance(FF)F" -> {
        float previous = state.pull;
        state.pull = Math.max(0, previous + Float.intBitsToFloat((int) a[0]));
        state.done = state.pull == 0;
        return Float.floatToIntBits(state.pull - previous);
      }
      default -> throw new UnsupportedOperationException(owner + "." + method);
    }
    return null;
  }
}
