package dev.apksim.art;

import dev.apksim.art.Vm.Obj;

/** MotionEvent subset for the tap, drag and two-finger pinch controls. Positions are in device pixels. */
record Touches(int action, long down, long when, int x, int y, int radius, View view) {
  static final String TYPE = "Landroid/view/MotionEvent;";

  static final class Gesture {
    static final String TYPE = "Landroid/view/GestureDetector;";
    static final String SIMPLE = "Landroid/view/GestureDetector$SimpleOnGestureListener;";
    private static final String EVENT = "(" + Touches.TYPE + ")Z";
    private static final String MOTION = "(" + Touches.TYPE + Touches.TYPE + "FF)Z";
    private final Object listener;
    private Obj first;
    private Touches previous;
    private boolean dragging, held;

    private Gesture(Object listener) { this.listener = listener; }

    private Object event(Vm vm, Obj event) {
      Touches e = (Touches) event.data;
      int action = e.action & 255;
      if (action == 0) {
        first = event;
        previous = e;
        dragging = held = false;
        return vm.call(listener, "onDown", EVENT, first);
      }
      if (first == null) return 0;
      Touches start = (Touches) first.data;
      if (action == 3) { first = null; return 0; }
      if (action == 2) {
        dragging |= Math.hypot(e.x - start.x, e.y - start.y) > 16;
        if (dragging && !held) {
          int dx = previous.x - e.x, dy = previous.y - e.y;
          previous = e;
          return vm.call(listener, "onScroll", MOTION, first, event, Float.floatToIntBits(dx), Float.floatToIntBits(dy));
        }
      }
      long elapsed = e.when - start.when;
      if (!held && !dragging && elapsed >= 500) {
        vm.call(listener, "onLongPress", "(" + Touches.TYPE + ")V", first);
        held = true;
      }
      if (action == 1) {
        Obj down = first;
        first = null;
        if (!held && !dragging) return vm.call(listener, "onSingleTapUp", EVENT, event);
        if (!held && elapsed > 0) {
          float factor = 1000f / elapsed, vx = (e.x - start.x) * factor, vy = (e.y - start.y) * factor;
          if (Math.max(Math.abs(vx), Math.abs(vy)) >= 100)
            return vm.call(listener, "onFling", MOTION, down, event, Float.floatToIntBits(vx), Float.floatToIntBits(vy));
        }
      }
      return 0;
    }

    static Object invoke(Vm vm, Obj self, String method, Object[] args) {
      return switch (method) {
        case "<init>(Landroid/content/Context;Landroid/view/GestureDetector$OnGestureListener;)V",
             "<init>(Landroid/content/Context;Landroid/view/GestureDetector$OnGestureListener;Landroid/os/Handler;)V" -> {
          self.data = new Gesture(args[1]);
          yield null;
        }
        case "<init>()V", "onLongPress(" + Touches.TYPE + ")V", "onShowPress(" + Touches.TYPE + ")V" -> null;
        case "onDown" + EVENT, "onSingleTapUp" + EVENT, "onFling" + MOTION, "onScroll" + MOTION -> 0;
        case "onTouchEvent" + EVENT -> ((Gesture) self.data).event(vm, (Obj) args[0]);
        default -> throw new UnsupportedOperationException(TYPE + "." + method);
      };
    }
  }

  static final class Scale {
    static final String TYPE = "Landroid/view/ScaleGestureDetector;";
    static final String SIMPLE = "Landroid/view/ScaleGestureDetector$SimpleOnScaleGestureListener;";
    private static final String CALLBACK = "(" + TYPE + ")Z";
    private final Object listener;
    private boolean active;
    private float previous, current, x, y, factor = 1;
    private long time, delta;

    private Scale(Object listener) { this.listener = listener; }

    private void event(Vm vm, Obj detector, Touches e) {
      int action = e.action & 255;
      x = e.x - e.view.left;
      y = e.y - e.view.top;
      delta = e.when - time;
      time = e.when;
      if (action == 5) {
        factor = 1;
        previous = current = 2f * e.radius;
        active = (int) vm.call(listener, "onScaleBegin", CALLBACK, detector) != 0;
      } else if (active && action == 2) {
        current = 2f * e.radius;
        factor = previous == 0 ? 1 : current / previous;
        if ((int) vm.call(listener, "onScale", CALLBACK, detector) != 0) previous = current;
      } else if (active && (action == 6 || action == 1 || action == 3)) {
        vm.call(listener, "onScaleEnd", "(" + TYPE + ")V", detector);
        active = false;
      }
    }

    static Object invoke(Vm vm, Obj self, String method, Object[] args) {
      Scale scale = self.data instanceof Scale s ? s : null;
      return switch (method) {
        case "<init>(Landroid/content/Context;Landroid/view/ScaleGestureDetector$OnScaleGestureListener;)V" -> {
          self.data = new Scale(args[1]);
          yield null;
        }
        case "<init>()V", "onScaleEnd(" + TYPE + ")V" -> null;
        case "onScaleBegin" + CALLBACK -> 1;
        case "onScale" + CALLBACK -> 0;
        case "onTouchEvent(" + Touches.TYPE + ")Z" -> {
          scale.event(vm, self, (Touches) ((Obj) args[0]).data);
          yield 1;
        }
        case "getFocusX()F" -> Float.floatToIntBits(scale.x);
        case "getFocusY()F" -> Float.floatToIntBits(scale.y);
        case "getPreviousSpan()F" -> Float.floatToIntBits(scale.previous);
        case "getCurrentSpan()F" -> Float.floatToIntBits(scale.current);
        case "getScaleFactor()F" -> Float.floatToIntBits(scale.factor);
        case "getEventTime()J" -> scale.time;
        case "getTimeDelta()J" -> scale.delta;
        case "isInProgress()Z" -> scale.active ? 1 : 0;
        default -> throw new UnsupportedOperationException(TYPE + "." + method);
      };
    }
  }

  private static String label(int action) {
    return switch (action & 255) {
      case 0 -> "ACTION_DOWN";
      case 1 -> "ACTION_UP";
      case 2 -> "ACTION_MOVE";
      case 3 -> "ACTION_CANCEL";
      case 5 -> "ACTION_POINTER_DOWN(" + (action >> 8) + ")";
      case 6 -> "ACTION_POINTER_UP(" + (action >> 8) + ")";
      default -> Integer.toString(action);
    };
  }

  static Object invoke(Obj receiver, String method, Object[] a) {
    if (method.equals("actionToString(I)Ljava/lang/String;")) return label((int) a[0]);
    Touches event = (Touches) receiver.data;
    int index = a.length == 0 ? 0 : (int) a[0];
    int count = event.radius == 0 ? 1 : 2;
    if (method.equals("findPointerIndex(I)I")) return index >= 0 && index < count ? index : -1;
    if (index < 0 || index >= count) throw new Vm.Thrown(new IllegalArgumentException("invalid pointer index"));
    int px = event.x + (index == 0 ? -event.radius : event.radius);
    return switch (method) {
      case "getAction()I" -> event.action;
      case "getActionMasked()I" -> event.action & 255;
      case "getActionIndex()I" -> event.action >> 8;
      case "getPointerCount()I" -> count;
      case "getPointerId(I)I" -> index;
      case "getToolType(I)I" -> 1; // TOOL_TYPE_FINGER
      case "getSource()I" -> 0x1002;
      case "getDownTime()J" -> event.down;
      case "getEventTime()J" -> event.when;
      case "getX()F", "getX(I)F" -> Float.floatToIntBits(px - event.view.left);
      case "getY()F", "getY(I)F" -> Float.floatToIntBits(event.y - event.view.top);
      case "getRawX()F", "getRawX(I)F" -> Float.floatToIntBits(px);
      case "getRawY()F", "getRawY(I)F" -> Float.floatToIntBits(event.y);
      default -> throw new UnsupportedOperationException(TYPE + "." + method);
    };
  }

  private boolean send(Vm vm, Object listener) {
    Obj event = new Obj(TYPE);
    event.data = this;
    return (int) vm.call(listener, "onTouch", "(Landroid/view/View;" + TYPE + ")Z", view.peer, event) != 0;
  }

  static boolean dispatch(Vm vm, View target, int x, int y, int endX, int endY, int from, int to) {
    if (target == null || target.onTouch == null || !target.enabled) return false;
    Object listener = target.onTouch;
    long down = vm.framework.now();
    if (!new Touches(0, down, down, x - from, y, 0, target).send(vm, listener)) return false;
    if (from > 0) new Touches(5 | 256, down, vm.framework.now(), x, y, from, target).send(vm, listener);
    if (from > 0 || x != endX || y != endY)
      new Touches(2, down, vm.framework.now(), endX, endY, to, target).send(vm, listener);
    if (to > 0) new Touches(6 | 256, down, vm.framework.now(), endX, endY, to, target).send(vm, listener);
    new Touches(1, down, vm.framework.now(), endX - to, endY, 0, target).send(vm, listener);
    return true;
  }
}
