package dev.apksim.art;

import static dev.apksim.art.Compose.*;
import dev.apksim.art.Vm.Obj;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/** Compose UI nodes and immutable modifier chains, measured by the same tree as Android widgets. */
final class ComposeLayout {
  private static final String MODIFIER = PREFIX + "ui/Modifier;";
  private static final String LAZY = PREFIX + "foundation/lazy/";
  private final Compose c;

  ComposeLayout(Compose c) { this.c = c; }

  private record Modifier(Modifier outer, Consumer<View> operation) {
    void apply(View view) {
      if (outer != null) outer.apply(view);
      operation.accept(view);
    }
  }

  private Obj append(Object base, Consumer<View> operation) {
    return obj(MODIFIER, new Modifier(data(base) instanceof Modifier m ? m : null, operation));
  }

  void apply(View v, Object modifier) {
    if (data(modifier) instanceof Modifier chain) chain.apply(v);
  }

  private static int number(Object value) { return data(value) instanceof Integer n ? n : 0; }
  private static float decimal(Object value) { return Float.intBitsToFloat((int) value); }
  private static int px(Object dp) { return Math.round(2f * decimal(dp)); }
  private static int[] padding(String[] params, Object[] a, int i) {
    if (data(a[i]) instanceof int[] insets) return insets;
    if (a[i] == null) return new int[4];
    int l = px(a[i]), t = l, r = l, b = l;
    if (params.length > i + 1 && params[i+1].equals("F")) {
      t = b = px(a[i+1]);
      if (params.length > i + 3 && params[i+2].equals("F")) {
        r = px(a[i+2]);
        b = px(a[i+3]);
      }
    }
    return new int[]{l, t, r, b};
  }

  private static void pad(View view, int[] p) {
    view.padLeft += p[0];
    view.padTop += p[1];
    view.padRight += p[2];
    view.padBottom += p[3];
  }

  private static void shape(View v, Object shape) {
    if (data(shape) instanceof Integer n) v.radius = n;
    else if (data(shape) instanceof String s) {
      v.shape = s;
      v.radius = switch (s) {
        case "Circle" -> Math.max(v.sizeW, v.sizeH) / 2;
        case "Large", "LargeIncreased" -> 40;
        case "ExtraLarge", "ExtraLargeIncreased" -> 64;
        default -> 0;
      };
    }
  }

  private static final class Semantics {
    boolean tagsAsIds;
    String text = "";
  }

  private record Policy(String axis, int gap, int gravity, boolean spaceBetween) {}
  private void update(Object value, Object setter) {
    View v = c.parent;
    switch ((String) data(setter)) {
      case "getSetMeasurePolicy" -> {
        Policy policy = (Policy) data(value);
        v.linear = !policy.axis.equals("Box");
        v.vertical = policy.axis.equals("Column");
        v.gap = policy.gap;
        v.spaceBetween = policy.spaceBetween;
        v.gravity = policy.gravity;
      }
      case "getSetModifier" -> apply(v, value);
      case "getSetResolvedCompositionLocals", "getSetCompositeKeyHash" -> {
        // These are read from the current group and activity during guest composition.
      }
      default -> throw new UnsupportedOperationException("Unsupported node property " + setter);
    }
  }

  /** Consume upward drag in a collapsible bar first and expand it after the list reaches the top. */
  static final class Collapse {
    int offset, limit;
    int consume(int delta) {
      int old = offset;
      offset = Math.max(0, Math.min(limit, offset + delta));
      return offset - old;
    }
  }

  private static final class Scroll {
    int first, offset;
    // Keep a bounded history for reverse scrolling instead of retaining a cell for every visited row.
    final Map<Integer, Integer> heights = new LinkedHashMap<>() {
      @Override protected boolean removeEldestEntry(Map.Entry<Integer, Integer> first) { return size() > 256; }
    };
    void shift(int pixels) {
      offset += pixels;
      while (first > 0 && offset < 0) offset += heights.getOrDefault(--first, 144);
      while (heights.containsKey(first) && offset >= heights.get(first)) offset -= heights.get(first++);
      offset = Math.max(0, offset);
    }
    Scroll(int first, int offset) { this.first = first; this.offset = offset; }
  }

  /** The DSL declares ranges. Only invoke item bodies for the viewport and one overscan row. */
  private final class Lazy {
    final boolean grid;
    final Scroll state;
    final int columns;
    final View column;
    int index, extent, cells;
    View row;

    Lazy(boolean grid, Object[] a) {
      this.grid = grid;
      int i = grid ? 1 : 0;
      state = data(a[i+1]) instanceof Scroll s ? s : (Scroll) c.saveable(new Object[0], null, () -> new Scroll(0, 0));
      column = c.add("Column", a[i]);
      if (a[i+2] != null) pad(column, (int[]) data(a[i+2]));
      column.gap = number(a[i+4]);
      columns = grid ? Math.max(1, (c.vm.framework.width - column.padLeft - column.padRight)
          / Math.max(1, number(a[0]) + number(a[6]))) : 1;
      column.onScroll = delta -> {
        int remaining = index > state.first && extent >= c.vm.framework.height
            ? c.vm.framework.height : Math.max(0, extent + column.padBottom - column.height);
        state.shift(Math.min(delta, remaining));
        c.invalidate();
      };
      column.scrollY = state.offset;
      extent = -state.offset;
    }

    void items(int count, Object body, boolean indexed) {
      Obj scope = new Obj(LAZY + (grid ? "grid/LazyGridItemScope;" : "LazyItemScope;"));
      for (int i = 0; i < count && extent < c.vm.framework.height; i++) {
        if (index++ < state.first) continue;
        boolean cell = grid && indexed;
        if (cell && cells == 0) {
          row = c.add("Row", null);
          row.sizeW = -1;
          row.gap = column.gap;
        }
        View item;
        if (cell) {
          View old = c.parent;
          c.parent = row;
          item = c.add("Box", null);
          c.parent = old;
          item.weight = 1;
        } else {
          item = c.add("Box", null);
          item.sizeW = -1;
        }
        int n = i;
        c.item(index - 1, item, () -> {
          if (indexed) c.content(body, scope, Interpreter.boxed(n));
          else c.content(body, scope);
        });
        if (!cell || ++cells == columns) {
          View line = cell ? row : item;
          line.measure(c.vm.framework.width - column.padLeft - column.padRight);
          int height = Math.max(1, line.measuredHeight + column.gap);
          if (cell) {
            for (int k = 0; k < cells; k++) state.heights.put(index - cells + k, k == 0 ? height : 0);
          } else state.heights.put(index - 1, height);
          extent += height;
          cells = 0;
        }
      }
    }
  }

  Object invoke(String owner, String name, String[] params, String ret, Object receiver, Object[] a) {
    switch (name) {
      case "AndroidView" -> {
        if (a.length != 6) throw new UnsupportedOperationException("Reusable AndroidView");
        c.androidView(a[0], a[1], a[2]);
      }
      case "startReusableNode", "startNode" -> c.parent = c.add("Box", null);
      case "createNode" -> {
        if (!"getConstructor".equals(data(a[0]))) throw new UnsupportedOperationException("Custom node constructor");
      }
      case "endNode" -> c.parent = c.parent.parent;
      case "getConstructor", "getSetMeasurePolicy", "getSetModifier", "getSetResolvedCompositionLocals",
           "getSetCompositeKeyHash", "getApplyOnDeactivatedNodeAssertion" -> { return obj(ret, name); }
      case "set", "update" -> update(a[1], a[2]);
      case "reconcile" -> {
        if (!"getApplyOnDeactivatedNodeAssertion".equals(data(a[1]))) throw new UnsupportedOperationException("Custom reconcile");
      }
      case "materializeModifier" -> { return a[1]; }
      case "rowMeasurePolicy", "columnMeasurePolicy" -> {
        String axis = name.startsWith("row") ? "Row" : "Column";
        return obj(ret, new Policy(axis, number(a[0]), number(a[1]), "spaceBetween".equals(data(a[0]))));
      }
      case "maybeCachedBoxMeasurePolicy", "rememberBoxMeasurePolicy" -> {
        return obj(ret, new Policy("Box", 0, number(a[0]), false));
      }
      case "Box", "Spacer" -> c.add(name, a[0]);
      case "getTop", "getTopStart", "getStart" -> { return obj(ret, 0); }
      case "getCenter" -> { return obj(ret, 17); }
      case "getCenterEnd" -> { return obj(ret, 21); }
      case "getCenterVertically" -> { return obj(ret, 16); }
      case "getCenterHorizontally" -> { return obj(ret, 1); }
      case "getBottomEnd" -> { return obj(ret, 85); }
      case "getSpaceBetween" -> { return obj(ret, "spaceBetween"); }
      case "spacedBy" -> { return obj(ret, px(a[0])); }
      case "weight" -> {
        int i = Arrays.asList(params).indexOf(MODIFIER);
        return append(a[i], v -> v.weight = decimal(a[i+1]));
      }
      case "align" -> { return append(a[0], v -> v.align = number(a[1])); }
      case "fillMaxWidth", "fillMaxHeight", "fillMaxSize" -> {
        return append(a[0], v -> {
          if (!name.equals("fillMaxHeight")) v.sizeW = -1;
          if (!name.equals("fillMaxWidth")) v.sizeH = -1;
        });
      }
      case "size", "width", "height" -> {
        if (!params[1].equals("F")) return a[0]; // intrinsic size follows the measured children
        int w = px(a[1]), h = params.length > 2 && params[2].equals("F") ? px(a[2]) : w;
        return append(a[0], v -> {
          if (!name.equals("height")) v.sizeW = w;
          if (!name.equals("width")) v.sizeH = h;
        });
      }
      case "offset" -> { return append(a[0], v -> { v.dx += px(a[1]); v.dy += px(a[2]); }); }
      case "padding" -> {
        int[] p = padding(params, a, 1);
        return append(a[0], v -> pad(v, p));
      }
      case "PaddingValues" -> { return obj(ret, padding(params, a, 0)); }
      case "ShaderBrush" -> {
        if (data(a[0]) instanceof Shader shader) return obj(ret, shader);
        throw new UnsupportedOperationException("Unsupported ShaderBrush source");
      }
      case "background" -> {
        if (data(a[1]) instanceof Shader shader) {
          return append(a[0], v -> {
            v.shader = shader;
            if (a[2] != null) shape(v, a[2]);
          });
        }
        if (!params[1].equals("J")) throw new UnsupportedOperationException("Brush background");
        return append(a[0], v -> {
          v.background = color(a[1]);
          if (a.length > 2) shape(v, a[2]);
        });
      }
      case "clip" -> { return append(a[0], v -> shape(v, a[1])); }
      case "graphicsLayer" -> {
        Obj scope = obj(PREFIX + "ui/graphics/GraphicsLayerScope;", 0);
        c.call(a[1], scope);
        return append(a[0], v -> v.rotation = decimal(scope.data));
      }
      case "setRotationZ" -> ((Obj) receiver).data = a[0];
      case "semantics" -> {
        Semantics semantics = new Semantics();
        Obj scope = obj(PREFIX + "ui/semantics/SemanticsPropertyReceiver;", semantics);
        c.call(a[2], scope);
        return append(a[0], v -> {
          v.tagsAsIds |= semantics.tagsAsIds;
          v.semanticText = semantics.text;
        });
      }
      case "setTestTagsAsResourceId" -> ((Semantics) data(a[0])).tagsAsIds = (int) a[1] != 0;
      case "setText" -> ((Semantics) data(a[0])).text = (String) data(a[1]);
      case "clickable" -> {
        int callback = Arrays.asList(params).indexOf("Lkotlin/jvm/functions/Function0;");
        return append(a[0], v -> {
          v.enabled = (int) a[1] != 0 || a.length > callback + 1 && ((int) a[callback + 1] & 1) != 0;
          c.click(v, a[callback]);
        });
      }
      case "testTag" -> { return append(a[0], v -> v.testTag = (String) a[1]); }
      case "getCheckbox" -> { return 1; }
      case "toggleable" -> { return append(a[0], v -> c.toggle(v, a[5], (int) a[1] == 0)); }
      case "imePadding" -> { return append(a[0], v -> v.padBottom += c.vm.framework.imeInset()); }
      case "consumeWindowInsets" -> { return a[0]; } // Scaffold passes only unconsumed insets
      case "heightIn" -> { return append(a[0], v -> v.sizeH = Math.max(v.sizeH, px(a[1]))); }
      case "rememberTransformableState" -> { return obj(ret, a[0]); }
      case "transformable" -> { return append(a[0], v -> v.onTransform = data(a[1])); }
      case "nestedScroll" -> {
        if (!(data(a[1]) instanceof Collapse connection)) throw new UnsupportedOperationException("Custom nested scroll");
        return append(a[0], v -> v.scrollConnection = connection);
      }
      case "getFirstVisibleItemIndex" -> { return ((Scroll) data(receiver)).first; }
      case "getFirstVisibleItemScrollOffset", "getValue" -> {
        if (data(receiver) instanceof Scroll s) return s.offset;
        throw new UnsupportedOperationException(owner + "." + name);
      }
      case "rememberScrollState" -> { return c.saveable(new Object[0], null, () -> obj(ret, new Scroll(0, (int) a[0]))); }
      case "verticalScroll" -> {
        Scroll state = (Scroll) data(a[1]);
        return append(a[0], v -> {
          v.scrollY = state.offset;
          v.onScroll = delta -> {
            View ancestor = v.parent;
            while (ancestor != null && ancestor.scrollConnection == null) ancestor = ancestor.parent;
            if (ancestor != null && delta > 0) delta -= ancestor.scrollConnection.consume(delta);
            int previous = state.offset;
            state.offset = Math.max(0, Math.min(state.offset + delta, v.measuredHeight - v.height));
            if (ancestor != null && delta < 0) ancestor.scrollConnection.consume(delta + previous - state.offset);
            c.invalidate();
          };
        });
      }
      case "rememberLazyListState", "rememberLazyGridState" -> {
        return c.saveable(new Object[0], null, () -> obj(ret, new Scroll((int) a[0], (int) a[1])));
      }
      case "LazyColumn", "LazyVerticalGrid" -> {
        boolean grid = name.equals("LazyVerticalGrid");
        Lazy list = new Lazy(grid, a);
        Obj scope = obj(LAZY + (grid ? "grid/LazyGridScope;" : "LazyListScope;"), list);
        c.in(list.column, () -> c.call(a[grid ? 10 : 9], scope));
      }
      case "item" -> {
        Lazy list = (Lazy) data(receiver == null ? a[0] : receiver);
        list.items(1, a[Arrays.asList(params).indexOf("Lkotlin/jvm/functions/Function3;")], false);
      }
      case "items" -> ((Lazy) data(receiver)).items((int) a[0], a[a.length - 1], true);
      case "<init>" -> {
        if (owner.endsWith("/KeyboardOptions;")) ((Obj) receiver).data = a;
        else if (owner.endsWith("/GridCells$Adaptive;")) ((Obj) receiver).data = px(a[0]);
        else throw new UnsupportedOperationException(owner + "." + name);
      }
      default -> throw new UnsupportedOperationException(owner + "." + name);
    }
    return null;
  }
}
