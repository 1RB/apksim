package dev.apksim.art;

import dev.apksim.art.Vm.Obj;
import java.util.HashMap;
import java.util.Map;

/** The single-window display has no cutout or persistent system bars. Builders can override edge sizes. */
final class WindowEdges {
  static final String WINDOW = "Landroid/view/WindowInsets;", BUILDER = "Landroid/view/WindowInsets$Builder;";
  static final String TYPE = "Landroid/view/WindowInsets$Type;", EDGES = "Landroid/graphics/Insets;";

  static Obj edges(int left, int top, int right, int bottom) {
    Obj result = new Obj(EDGES);
    result.fields = Map.of("left", left, "top", top, "right", right, "bottom", bottom);
    return result;
  }

  static Object invoke(String owner, Obj self, String method, Object[] args, boolean ime) {
    if (owner.equals(TYPE)) return switch (method) {
      case "statusBars()I" -> 1;
      case "navigationBars()I" -> 2;
      case "captionBar()I" -> 4;
      case "ime()I" -> 8;
      case "systemGestures()I" -> 16;
      case "mandatorySystemGestures()I" -> 32;
      case "tappableElement()I" -> 64;
      case "displayCutout()I" -> 128;
      case "systemOverlays()I" -> 512;
      case "systemBars()I" -> 1 | 2 | 4 | 512;
      default -> throw new UnsupportedOperationException(owner + method);
    };
    switch (method) {
      case "of(IIII)" + EDGES:
        return edges((int) args[0], (int) args[1], (int) args[2], (int) args[3]);
      case "<init>()V": case "<init>(" + WINDOW + ")V":
        self.fields = new HashMap<>();
        if (args.length > 0 && args[0] instanceof Obj src && src.fields != null) self.fields.putAll(src.fields);
        return null;
      case "build()" + WINDOW: {
        Obj result = new Obj(WINDOW);
        result.fields = new HashMap<>(self.fields);
        return result;
      }
      case "consumeDisplayCutout()" + WINDOW: case "consumeStableInsets()" + WINDOW:
      case "consumeSystemWindowInsets()" + WINDOW: {
        Obj result = new Obj(WINDOW);
        result.fields = self.fields == null ? new HashMap<>() : new HashMap<>(self.fields);
        int consumed = self.data instanceof Integer n ? n : 0;
        int mask = method.startsWith("consumeDisplay") ? 128 : method.startsWith("consumeStable") ? 0 : 7;
        for (int bit = 1; bit <= 512; bit <<= 1)
          if ((mask & bit) != 0) result.fields.remove(Integer.toString(bit));
        result.data = consumed | (mask == 128 ? 1 : mask == 0 ? 2 : 4);
        return result;
      }
      case "setInsets(I" + EDGES + ")" + BUILDER: {
        int mask = (int) args[0];
        for (int bit = 1; bit <= 512; bit <<= 1)
          if ((mask & bit) != 0) self.fields.put(Integer.toString(bit), args[1]);
        return self;
      }
      case "getInsets(I)" + EDGES: case "getInsetsIgnoringVisibility(I)" + EDGES: {
        int mask = (int) args[0];
        Obj result = edges(0, 0, 0, 0);
        result.fields = new HashMap<>(result.fields);
        if (self.fields != null) for (int bit = 1; bit <= 512; bit <<= 1) {
          if ((mask & bit) == 0 || !(self.fields.get(Integer.toString(bit)) instanceof Obj edge)) continue;
          edge.fields.forEach((name, value) -> result.fields.merge(name, value, (x, y) -> Math.max((int) x, (int) y)));
        }
        return result;
      }
      case "getDisplayCutout()Landroid/view/DisplayCutout;": return null;
      case "isConsumed()Z": return Integer.valueOf(7).equals(self.data) ? 1 : 0;
      case "isRound()Z": return 0;
      case "isVisible(I)Z": return (int) args[0] == 8 && ime ? 1 : 0;
      default: throw new UnsupportedOperationException(owner + "." + method);
    }
  }
}
