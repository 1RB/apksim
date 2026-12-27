package dev.apksim.art;

import dev.apksim.art.Vm.Obj;

/** MotionEvent subset for the tap, drag and two-finger pinch controls. Positions are in device pixels. */
record Touches(int action, long down, long when, int x, int y, int radius, View view) {
  static final String TYPE = "Landroid/view/MotionEvent;";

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
