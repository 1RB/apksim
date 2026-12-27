package dev.apksim.art;

import dev.apksim.art.Vm.Obj;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/** Launcher shortcuts live in the guest package manager for this launch. */
final class Shortcuts {
  static final String MANAGER = "Landroid/content/pm/ShortcutManager;";
  static final String INFO = "Landroid/content/pm/ShortcutInfo;";
  static final String BUILDER = "Landroid/content/pm/ShortcutInfo$Builder;";
  static final String ICON = "Landroid/graphics/drawable/Icon;";
  private record Entry(String id, Object label, Object description, Obj icon, Obj intent) {}
  private static final class Builder {
    String id;
    Object label, description;
    Obj icon, intent;
  }

  static Object invoke(String owner, Obj self, String method, Object[] a) {
    if (owner.equals(ICON) && method.equals("createWithBitmap(Landroid/graphics/Bitmap;)" + ICON)) {
      Obj icon = new Obj(ICON);
      icon.data = a[0];
      return icon;
    }
    if (owner.equals(BUILDER)) {
      Builder b = (Builder) self.data;
      switch (method) {
        case "<init>(Landroid/content/Context;Ljava/lang/String;)V" -> {
          b = new Builder();
          b.id = (String) a[1];
          self.data = b;
          return null;
        }
        case "setShortLabel(Ljava/lang/CharSequence;)" + BUILDER -> b.label = a[0];
        case "setLongLabel(Ljava/lang/CharSequence;)" + BUILDER -> b.description = a[0];
        case "setIcon(" + ICON + ")" + BUILDER -> b.icon = (Obj) a[0];
        case "setIntent(" + Extras.INTENT + ")" + BUILDER -> b.intent = (Obj) a[0];
        case "build()" + INFO -> {
          if (b.id == null || b.id.isEmpty() || b.label == null || b.intent == null)
            throw new Vm.Thrown(new IllegalArgumentException("shortcut requires ID, short label and intent"));
          Obj shortcut = new Obj(INFO);
          shortcut.data = new Entry(b.id, b.label, b.description, b.icon, Extras.copy(b.intent));
          return shortcut;
        }
        default -> throw new UnsupportedOperationException(owner + "." + method);
      }
      return self;
    }
    if (owner.equals(INFO)) {
      Entry e = (Entry) self.data;
      return switch (method) {
        case "getId()Ljava/lang/String;" -> e.id;
        case "getShortLabel()Ljava/lang/CharSequence;" -> e.label;
        case "getLongLabel()Ljava/lang/CharSequence;" -> e.description;
        case "getIcon()" + ICON -> e.icon;
        case "getIntent()" + Extras.INTENT -> Extras.copy(e.intent);
        default -> throw new UnsupportedOperationException(owner + "." + method);
      };
    }
    if (owner.equals(MANAGER)) {
      switch (method) {
        case "setDynamicShortcuts(Ljava/util/List;)Z" -> {
          var shortcuts = new LinkedHashMap<String, Obj>();
          for (Object item : (List<?>) a[0]) shortcuts.put(((Entry) ((Obj) item).data).id, (Obj) item);
          self.data = List.copyOf(shortcuts.values());
          return 1;
        }
        case "getDynamicShortcuts()Ljava/util/List;" -> { return self.data == null ? new ArrayList<>() : new ArrayList<>((List<?>) self.data); }
        case "removeAllDynamicShortcuts()V" -> { self.data = null; return null; }
      }
    }
    throw new UnsupportedOperationException(owner + "." + method);
  }
}
