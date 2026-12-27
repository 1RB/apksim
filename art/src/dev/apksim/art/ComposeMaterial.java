package dev.apksim.art;

import java.util.*;

/**
 * Material composables take slots (guest Kotlin functions) plus compiler-generated change/default masks.
 * Use the same view tree for measurement, accessibility, input and painting. Sizes here are pixels at 2x.
 */
final class ComposeMaterial {
  private ComposeMaterial() {}

  private static int param(String[] types, String suffix) {
    for (int i = 0; i < types.length; i++) if (types[i].endsWith(suffix)) return i;
    return -1;
  }

  private static boolean enabled(Object[] a, String[] types, int index) {
    // All current Material signatures here use one default mask for their first 31 parameters.
    int composer = param(types, "/Composer;");
    return index >= composer || !types[index].equals("Z") || (int) a[index] != 0
        || ((int) a[a.length - 1] & (1 << index)) != 0;
  }

  private static int tint(Object value, int fallback) {
    if (value == null) return fallback;
    int color = Compose.color(value);
    return color == 0 ? fallback : color;
  }

  private static void fill(View v) { v.sizeW = v.sizeH = -1; }

  private static void scaffold(Compose c, Object[] a) {
    View root = c.add("Column", a[0]);
    fill(root);
    root.background = tint(a[6], 0xfffaf8fd);
    c.in(root, () -> {
      c.content(a[1]);
      View middle = c.add("Box", null);
      middle.sizeW = -1;
      middle.weight = 1;
      c.in(middle, () -> {
        c.content(a[9], c.padding(0, 0, 0, 0));
        c.content(a[3]);
        int start = middle.children.size();
        c.content(a[4]);
        for (int i = start; i < middle.children.size(); i++) {
          View fab = middle.children.get(i);
          boolean center = (int) a[5] == 1;
          fab.align = center ? 81 : 85;
          if (!center) fab.dx -= 32;
          fab.dy -= 32;
        }
      });
      c.content(a[2]);
    });
  }

  private static void appBar(Compose c, Object[] a, boolean large) {
    View bar = c.add("Row", a[1]);
    bar.sizeH = large ? 228 : 144;
    if (large && Compose.data(a[10]) instanceof ComposeLayout.Collapse state) {
      state.limit = bar.sizeH - 144;
      bar.sizeH -= state.offset;
    }
    bar.sizeW = -1;
    bar.padLeft += 32;
    bar.padRight += 12;
    bar.gravity = 16;
    bar.gap = 8;
    c.in(bar, () -> {
      c.content(a[large ? 3 : 2]);
      View title = c.add("Column", null);
      title.weight = 1;
      c.in(title, () -> {
        c.content(a[0]);
        if (large) c.content(a[2]);
      });
      c.content(a[large ? 4 : 3], c.scope("Row"));
    });
  }

  private static void text(Compose c, Object[] a, String[] types) {
    View text = c.add("TextView", a[1]);
    text.text = Objects.toString(a[0], "");
    text.gravity = 16;
    text.textColor = tint(a[2], text.textColor);
    int style = param(types, "/TextStyle;");
    String font = style < 0 ? "" : Objects.toString(Compose.data(a[style]), "");
    text.bold = font.contains("Emphasized") || font.contains("Title");
    text.textSize = font.contains("Display") ? 62 : font.contains("Headline") ? 48 :
        font.contains("TitleLarge") ? 40 : font.contains("TitleMedium") || font.contains("BodyLarge") ? 32 :
        font.contains("Label") ? 25 : 28;
  }

  private static void icon(Compose c, Object[] a) {
    View icon = c.add("ImageView", a[2]);
    icon.icon = Objects.toString(Compose.data(a[0]), "");
    icon.description = Objects.toString(a[1], "");
    icon.textColor = tint(a[3], icon.textColor);
    if (icon.sizeW == -2) icon.sizeW = 48;
    if (icon.sizeH == -2) icon.sizeH = 48;
  }

  private static void field(Compose c, Object[] a) {
    View row = c.add("Row", a[2]);
    row.background = 0xffeeeaf2;
    row.radius = 56;
    row.padLeft += 28;
    row.padRight += 22;
    row.gravity = 16;
    row.gap = 18;
    if (row.sizeH == -2) row.sizeH = 112 + row.padTop + row.padBottom;
    c.in(row, () -> {
      c.content(a[8]); // leading icon
      View edit = c.add("EditText", null);
      edit.weight = 1;
      edit.text = Objects.toString(a[0], "");
      edit.textSize = 32;
      edit.sizeH = -1;
      // Read the actual label/placeholder lambda. Keep the result as the editable node's hint.
      View hint = c.add("Box", null);
      c.in(hint, () -> c.content(a[7] != null ? a[7] : a[6]));
      for (View label : hint.visible()) if (!label.text.isEmpty()) { edit.hint = label.text; break; }
      row.children.remove(hint);
      c.input(edit, a[1]);
      c.content(a[9]);
    });
  }

  private static void listItem(Compose c, Object[] a) {
    View row = c.add("Row", a[2]);
    row.sizeW = -1;
    row.background = tint(a[11], 0xfff2eff6);
    row.gravity = 16;
    row.radius = 18;
    row.padLeft += 28;
    row.padRight += 8;
    row.padTop += 24;
    row.padBottom += 24;
    row.gap = 24;
    c.click(row, a[0]);
    c.in(row, () -> {
      c.content(a[4]);
      View copy = c.add("Column", null);
      copy.weight = 1;
      copy.gap = 4;
      c.in(copy, () -> {
        c.content(a[6]);
        c.content(a[15]);
        c.content(a[7]);
      });
      c.content(a[5]);
    });
  }

  private static void button(Compose c, String name, Object[] a, String[] types) {
    boolean toggle = name.equals("ToggleButton") || name.equals("IconToggleButton");
    boolean selected = toggle && (int) a[0] != 0;
    boolean fab = name.endsWith("FloatingActionButton");
    boolean icon = name.startsWith("Icon");
    int modifier = param(types, "/Modifier;");
    View button = c.add(icon || fab ? "Box" : "Row", a[modifier]);
    button.gravity = 17;
    button.gap = 12;
    if (fab) {
      if (button.sizeW == -2) button.sizeW = 112;
      if (button.sizeH == -2) button.sizeH = 112;
      button.background = tint(a[3], 0xffe4ddff);
      button.textColor = tint(a[4], button.textColor);
      button.radius = Math.max(28, button.sizeW / 4);
    } else if (icon) {
      if (button.sizeW == -2) button.sizeW = 96;
      if (button.sizeH == -2) button.sizeH = 96;
    } else {
      button.padLeft += 30;
      button.padRight += 30;
      if (button.sizeH == -2) button.sizeH = 84;
      button.radius = 44;
      if (!name.equals("TextButton")) button.background = selected ? 0xffd1c2fc : 0xffebe6f2;
    }
    if (!fab) button.enabled = enabled(a, types, name.equals("ToggleButton") ? 4 : modifier + 1);
    if (toggle) c.toggle(button, a[1], !selected);
    else c.click(button, a[0]);
    int content = param(types, "/Composer;") - 1;
    c.in(button, () -> {
      if (name.equals("ToggleButton")) c.content(a[5]);
      if (types[content].endsWith("/Function3;")) c.content(a[content], c.scope("Row"));
      else c.content(a[content]);
    });
  }

  private static void navigation(Compose c, Object[] a, boolean rail) {
    View bar = c.add(rail ? "Column" : "Row", a[0]);
    bar.background = 0xfff0edf5;
    bar.gravity = 17;
    bar.sizeW = rail ? 188 : -1;
    bar.sizeH = rail ? -1 : 160;
    c.in(bar, () -> {
      if (rail) c.content(a[4]);
      c.content(a[rail ? 8 : 5]);
    });
  }

  private static void navigationItem(Compose c, Object[] a, boolean rail) {
    View item = c.add("Column", a[rail ? 5 : 4]);
    if (rail) item.sizeW = -1;
    else item.weight = 1;
    item.sizeH = 136;
    item.gap = 8;
    item.gravity = 17;
    c.click(item, a[1]);
    c.in(item, () -> {
      View indicator = c.add("Box", null);
      indicator.gravity = 17;
      indicator.sizeW = 126;
      indicator.sizeH = 64;
      indicator.radius = 32;
      if ((int) a[0] != 0) indicator.background = 0xffdcd1f8;
      c.in(indicator, () -> c.content(a[2]));
      c.content(a[3]);
    });
  }

  private static float endpoint(Compose c, Object range, String method, float fallback) {
    if (range == null) return fallback;
    Object value = c.vm.call(range, method, "()Ljava/lang/Comparable;");
    return ((Number) Interpreter.identity(value)).floatValue();
  }

  private static void slider(Compose c, Object[] a, String[] types) {
    float low = endpoint(c, a[4], "getStart", 0);
    float high = endpoint(c, a[4], "getEndInclusive", 1);
    float value = Float.intBitsToFloat((int) a[0]);
    float fraction = high > low ? Math.min(1, Math.max(0, (value - low) / (high - low))) : 0;
    int steps = (int) a[5];
    View slider = c.add("Row", a[2]);
    if (slider.sizeW == -2) slider.sizeW = -1;
    if (slider.sizeH == -2) slider.sizeH = 96;
    slider.gravity = 16;
    slider.enabled = enabled(a, types, 3);
    if (slider.enabled) slider.onDrag = x -> {
      float f = Math.min(1, Math.max(0, (x - 8f) / Math.max(1, slider.width - 16)));
      if (steps > 0) f = Math.round(f * (steps + 1f)) / (steps + 1f);
      c.call(a[1], Interpreter.boxed(low + (high - low) * f));
      if (a[6] != null) c.call(a[6]);
    };
    c.in(slider, () -> {
      for (int i = 0; i < 3; i++) {
        View part = c.add("Box", null);
        part.weight = i == 0 ? fraction : i == 2 ? 1 - fraction : 0;
        part.sizeW = i == 1 ? 16 : 0;
        part.sizeH = i == 1 ? 80 : 24;
        part.radius = 8;
        part.background = i == 2 ? 0xffdfd8ec : 0xff6750a4;
      }
    });
  }

  static void emit(Compose c, String name, Object[] a, String[] types) {
    switch (name) {
      case "Scaffold" -> scaffold(c, a);
      case "Slider" -> slider(c, a, types);
      case "HorizontalFloatingToolbar" -> {
        View bar = c.add("Row", a[2]);
        bar.gravity = 17;
        bar.radius = 64;
        bar.background = 0xffe4ddff;
        bar.gap = bar.padLeft = 16;
        c.in(bar, () -> {
          if ((int) a[0] != 0) c.content(a[11], c.scope("Row"));
          c.content(a[1]);
        });
      }
      case "SnackbarHost" -> {
        if (Compose.data(a[0]) instanceof String message) {
          View text = c.add("TextView", a[1]);
          text.align = 81;
          text.dy -= 172;
          text.background = 0xff302d35;
          text.textColor = 0xffffffff;
          text.padTop = text.padBottom = 24;
          text.padLeft = text.padRight = 32;
          text.text = message;
          text.radius = 12;
        }
      }
      case "TopAppBar", "LargeFlexibleTopAppBar" -> appBar(c, a, name.startsWith("Large"));
      case "Text" -> text(c, a, types);
      case "Icon" -> icon(c, a);
      case "TextField", "OutlinedTextField" -> field(c, a);
      case "Surface" -> {
        View surface = c.add("Box", a[0]);
        surface.background = tint(a[2], 0xfff8f6fb);
        surface.textColor = tint(a[3], surface.textColor);
        surface.radius = "Small".equals(Compose.data(a[1])) ? 16 : 48;
        c.in(surface, () -> c.content(a[7]));
      }
      case "Card" -> {
        View card = c.add("Column", a[1]);
        card.radius = 46;
        card.background = tint(a[4], 0xffeeebf6);
        card.enabled = enabled(a, types, 2);
        c.click(card, a[0]);
        c.in(card, () -> c.content(a[8], c.scope("Column")));
      }
      case "SegmentedListItem" -> listItem(c, a);
      case "Button", "TextButton", "FilledTonalButton", "OutlinedButton", "ToggleButton",
           "IconButton", "IconToggleButton", "FloatingActionButton", "VibrantFloatingActionButton" ->
          button(c, name, a, types);
      case "ShortNavigationBar", "WideNavigationRail" -> navigation(c, a, name.startsWith("Wide"));
      case "ShortNavigationBarItem", "WideNavigationRailItem" -> navigationItem(c, a, name.startsWith("Wide"));
      case "Checkbox" -> {
        boolean on = (int) a[0] != 0;
        View control = c.add("Box", a[2]);
        control.sizeW = 48 + control.padLeft + control.padRight;
        control.sizeH = 48 + control.padTop + control.padBottom;
        control.gravity = 17;
        control.enabled = enabled(a, types, 3);
        if (a[1] != null) c.toggle(control, a[1], !on);
        c.in(control, () -> {
          View mark = c.add("ImageView", null);
          mark.sizeW = mark.sizeH = 40;
          mark.icon = on ? "Check" : "Checkbox";
          mark.radius = 6;
          mark.textColor = on ? 0xffffffff : 0xff504d56;
          if (on) mark.background = 0xff6750a4;
        });
      }
      case "Switch" -> {
        boolean on = (int) a[0] != 0;
        View control = c.add("Box", a[2]);
        control.sizeW = 104;
        control.sizeH = 64;
        control.radius = 32;
        control.background = on ? 0xff6750a4 : 0xffddd9e0;
        if (a[1] != null) c.toggle(control, a[1], !on);
        c.in(control, () -> {
          View thumb = c.add("Box", null);
          thumb.sizeW = thumb.sizeH = 44;
          thumb.radius = 22;
          thumb.background = on ? 0xffffffff : 0xff79747e;
          thumb.align = on ? 21 : 19;
          thumb.dx = on ? -10 : 10;
        });
      }
      case "DropdownMenu" -> {
        if ((int) a[0] == 0) return;
        View menu = c.overlay("Column", a[2], a[1]);
        menu.align = 53;
        menu.dx = -20;
        menu.dy = 116;
        menu.sizeW = 480;
        menu.padTop = menu.padBottom = 16;
        menu.background = 0xffebe7f2;
        menu.radius = 24;
        c.in(menu, () -> c.content(a[11], c.scope("Column")));
      }
      case "DatePicker" -> ((ComposeDate) Compose.data(a[0])).render(a[1]);
      case "DatePickerDialog", "AlertDialog" -> {
        View dialog = c.overlay("Column", a[2], a[0]);
        dialog.parent.background = 0x66000000;
        dialog.sizeW = Math.min(c.vm.framework.width - 80, 760);
        dialog.align = dialog.gravity = 17;
        dialog.padTop = dialog.padLeft = dialog.padRight = 48;
        dialog.padBottom = 28;
        dialog.gap = 24;
        dialog.background = 0xfffcf9ff;
        dialog.radius = 56;
        c.in(dialog, () -> {
          if (name.equals("DatePickerDialog")) c.content(a[8], c.scope("Column"));
          else {
            c.content(a[4]);
            c.content(a[5]);
            c.content(a[6]);
          }
          View buttons = c.add("Row", null);
          buttons.align = 5;
          c.in(buttons, () -> { c.content(a[3]); c.content(a[1]); });
        });
      }
      case "CircularProgressIndicator" -> {
        int index = param(types, "/Modifier;");
        View progress = c.add("ImageView", a[index]);
        if (progress.sizeW == -2) progress.sizeW = 80;
        if (progress.sizeH == -2) progress.sizeH = 80;
        progress.textColor = tint(a[index + 1], 0xff6750a4);
        progress.icon = "CircularProgressIndicator";
        float amount = index == 0 ? 0.75f : types[0].equals("F")
            ? Float.intBitsToFloat((int) a[0]) : ((Number) Interpreter.identity(c.call(a[0]))).floatValue();
        progress.arc = Math.round(360 * Math.max(0, Math.min(1, amount)));
      }
      case "LinearProgressIndicator", "LinearWavyProgressIndicator" -> {
        Object progress = Interpreter.identity(c.call(a[0]));
        float value = Math.max(0, Math.min(1, ((Number) progress).floatValue()));
        View track = c.add("Row", a[1]);
        track.sizeH = 12 + track.padTop + track.padBottom;
        c.in(track, () -> {
          for (boolean done : new boolean[]{true, false}) {
            View segment = c.add("Box", null);
            segment.weight = done ? value : 1 - value;
            segment.sizeW = 0;
            segment.sizeH = -1;
            segment.radius = 6;
            segment.background = done ? 0xff6750a4 : 0xffdfd8ec;
          }
        });
      }
      case "DropdownMenuItem" -> {
        View item = c.add("Row", a[2]);
        item.sizeW = -1;
        item.sizeH = 96;
        item.gravity = 16;
        item.gap = 24;
        item.padLeft = 32;
        item.enabled = enabled(a, types, 5);
        c.click(item, a[1]);
        c.in(item, () -> { c.content(a[3]); c.content(a[0]); c.content(a[4]); });
      }
      default -> throw new UnsupportedOperationException("Material composable " + name);
    }
  }
}
