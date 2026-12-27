package dev.apksim.art;

import dev.apksim.ArtManifest;
import dev.apksim.art.Vm.Obj;
import dev.apksim.dex.DexFile.FieldRef;
import java.io.FileNotFoundException;
import java.util.*;

/**
 * Device facts for one offline guest. No host identity, package catalogue, persistent preferences,
 * network or hardware is exposed. Each launch starts with one freshly installed package.
 */
final class AndroidContext {
  private static final String WIDGET = "Landroid/appwidget/AppWidgetManager;";
  private static final String DM = "Landroid/hardware/display/DisplayManager;";
  private static final String WM = "Landroid/view/WindowManager;";
  private static final String METRICS = "Landroid/view/WindowMetrics;";
  private static final String DISPLAY = "Landroid/view/Display;";
  private static final String CONFIG = "Landroid/content/res/Configuration;";
  private static final String PM = "Landroid/content/pm/PackageManager;";
  private static final String AM = "Landroid/app/ActivityManager;";
  private static final String PROCESS_INFO = "Landroid/app/ActivityManager$RunningAppProcessInfo;";
  private static final String MEMORY_INFO = "Landroid/app/ActivityManager$MemoryInfo;";
  private static final String IMM = "Landroid/view/inputmethod/InputMethodManager;";
  private static final String UI = "Landroid/app/UiModeManager;";
  private static final String USER = "Landroid/os/UserManager;";
  private static final String SENSORS = "Landroid/hardware/SensorManager;";
  private static final String ZONE = "Landroid/icu/util/TimeZone;";
  private static final String WIFI = "Landroid/net/wifi/WifiManager;";
  private static final String WIFI_INFO = "Landroid/net/wifi/WifiInfo;";
  private static final String NETWORK = "Landroid/net/ConnectivityManager;";
  private static final String PREFERENCES = "Landroid/content/SharedPreferences;";
  private static final String EDITOR = "Landroid/content/SharedPreferences$Editor;";
  private static final String ACCESSIBILITY = "Landroid/view/accessibility/AccessibilityManager;";
  private static final String TEXT_SERVICES = "Landroid/view/textservice/TextServicesManager;";
  private static final Map<String, String> SERVICES = Map.ofEntries(
      Map.entry("appwidget", WIDGET), Map.entry("jobscheduler", GuestJobs.SCHEDULER), Map.entry("activity", AM),
      Map.entry("notification", GuestNotifications.MANAGER),
      Map.entry("shortcut", Shortcuts.MANAGER), Map.entry("wifi", WIFI), Map.entry("display", DM), Map.entry("connectivity", NETWORK), Map.entry("user", USER), Map.entry("sensor", SENSORS),
      Map.entry("uimode", UI), Map.entry("input_method", IMM), Map.entry("accessibility", ACCESSIBILITY),
      Map.entry("textservices", TEXT_SERVICES), Map.entry("location", "Landroid/location/LocationManager;"));
  private static final Set<String> NORMAL = Set.of("android.permission.VIBRATE", "android.permission.ACCESS_NETWORK_STATE",
      "android.permission.WAKE_LOCK", "android.permission.ACCESS_WIFI_STATE", "android.permission.INTERNET");
  private static final int UID = 10000;
  private final Vm vm;
  private final GuestAlarms alarms;
  private final GuestNotifications notifications = new GuestNotifications();
  private final GuestContent content = new GuestContent();
  final String pkg;
  private final long installed = System.currentTimeMillis();
  private final Map<String, Obj> objects = new HashMap<>();
  private final Set<Object> accessibilityListeners = Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
  private final Set<Object> explorationListeners = Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
  private final Map<String, Obj> preferences = Collections.synchronizedMap(new HashMap<>());
  private final Set<Object> displayListeners = Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
  private final Set<Object> callbacks = Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
  private final Map<Object, Obj> receivers = Collections.synchronizedMap(new IdentityHashMap<>());
  private String androidId;
  volatile int nightMode = 1;
  private final Map<String, Descriptor> descriptors = Collections.synchronizedMap(new HashMap<>());

  Obj descriptor(int fd) {
    Descriptor d = descriptors.get("/proc/self/fd/" + fd);
    return d == null ? null : d.file;
  }
  private int nextDescriptor = 3;
  private record Descriptor(int fd, Obj file, String path) {
    String link() { return "/proc/self/fd/" + fd; }
  }

  AndroidContext(Vm vm, String pkg) {
    this.vm = vm;
    this.alarms = new GuestAlarms(vm);
    this.pkg = pkg;
  }


  synchronized Obj instance(String descriptor) {
    return objects.computeIfAbsent(descriptor, vm::allocate);
  }

  private static boolean windowField(FieldRef f) {
    return f.owner().equals("Landroid/view/WindowManager$LayoutParams;") && f.type().equals("I")
        && switch (f.name()) {
          case "layoutInDisplayCutoutMode", "flags", "softInputMode", "gravity", "width", "height", "type" -> true;
          default -> false;
        };
  }

  private static boolean configurationField(FieldRef f) {
    return f.owner().equals(CONFIG) && (f.type().equals("I") || f.type().equals("F"));
  }

  static void put(FieldRef f, Object receiver, Object value) {
    if (receiver instanceof Obj o && (GuestCanvas.geometry(f.owner()) || f.owner().equals(Themes.VALUE) || f.owner().equals(Loopers.MESSAGE) || f.owner().equals(MEMORY_INFO)
        || configurationField(f) || windowField(f) || o.data instanceof View.Params && (f.type().equals("I") || f.name().equals("weight") && f.type().equals("F")))) {
      if (o.fields == null) o.fields = new HashMap<>();
      o.fields.put(f.name(), value);
      return;
    }
    throw new UnsupportedOperationException("Android field write " + f);
  }

  private final Map<String, Integer> enabledStates = new java.util.concurrent.ConcurrentHashMap<>();

  boolean enabled(String name, ArtManifest.Info info) {
    if (info == null) return false;
    return switch (enabledStates.getOrDefault(name, 0)) {
      case 0 -> info.enabled();
      case 1 -> true;
      default -> false;
    };
  }

  String activity(String type) {
    String name = type.substring(1, type.length() - 1).replace('/', '.');
    ArtManifest manifest = vm.framework.manifest;
    if (manifest == null) return type;
    if (!enabled(name, manifest.component(false, name)))
      throw new Vm.Thrown(vm.allocate("Landroid/content/ActivityNotFoundException;"));
    return manifest.activityTarget(name);
  }

  private String componentName(Object target) {
    String name = (String) vm.call(target, "getClassName", "()Ljava/lang/String;");
    ArtManifest manifest = vm.framework.manifest;
    if (!pkg.equals(vm.call(target, "getPackageName", "()Ljava/lang/String;")))
      throw new Vm.Thrown(new SecurityException("different package"));
    if (manifest == null || manifest.component(false, name) == null && manifest.component(true, name) == null
        && manifest.receiver(name) == null) throw new Vm.Thrown(new IllegalArgumentException("Unknown component " + name));
    return name;
  }

  record PackageItem(String name, ArtManifest.Info info, Obj metadata, boolean enabled) {}

  private Obj packageItem(String type, Object target, int flags) {
    ArtManifest manifest = vm.framework.manifest;
    boolean app = type.equals("ApplicationInfo");
    Object owner = app ? target : vm.call(target, "getPackageName", "()Ljava/lang/String;");
    String name = app ? pkg : (String) vm.call(target, "getClassName", "()Ljava/lang/String;");
    ArtManifest.Info info = manifest == null || !pkg.equals(owner) ? null :
        app ? manifest.appInfo() : manifest.component(type.equals("ServiceInfo"), name);
    boolean active = app || enabled(name, info);
    if (info == null || (!active && (flags & 0x200) == 0))
      throw new Vm.Thrown(vm.allocate("Landroid/content/pm/PackageManager$NameNotFoundException;"));
    Obj item = vm.allocate("Landroid/content/pm/" + type + ";");
    item.data = new PackageItem(name, info, (flags & 0x80) != 0 ? Extras.metadata(info.metadata()) : null, active);
    return item;
  }

  static Object field(Vm vm, FieldRef f, Object receiver) {
    if (receiver instanceof Obj o && f.owner().equals("Landroid/database/Observable;") && f.name().equals("mObservers"))
      return o.data;
    if (f.owner().equals(WindowEdges.WINDOW) && f.name().equals("CONSUMED")) {
      Obj empty = vm.framework.context.instance(WindowEdges.WINDOW);
      empty.data = 7;
      return empty;
    }
    if (f.owner().equals(WindowEdges.EDGES)) {
      if (f.name().equals("NONE")) return WindowEdges.edges(0, 0, 0, 0);
      if (receiver instanceof Obj o && o.fields != null && o.fields.containsKey(f.name())) return o.fields.get(f.name());
    }
    if (receiver instanceof Obj o && (GuestCanvas.geometry(f.owner()) || f.owner().equals(Themes.VALUE) || f.owner().equals(Loopers.MESSAGE) || f.owner().equals(MEMORY_INFO)))
      return o.fields == null ? Vm.zero(f.type()) : o.fields.getOrDefault(f.name(), Vm.zero(f.type()));
    if (receiver instanceof Obj o && o.data instanceof PackageItem item) {
      return switch (f.name()) {
        case "metaData" -> item.metadata;
        case "name" -> item.name;
        case "packageName" -> vm.framework.context.pkg;
        case "enabled" -> item.enabled ? 1 : 0;
        case "theme" -> item.info.theme();
        case "configChanges" -> item.info.configChanges();
        case "flags" -> vm.framework.manifest.appFlags();
        case "parentActivityName" -> item.info.parentActivityName();
        case "labelRes" -> item.info.label();
        case "dataDir" -> "/data/user/0/" + vm.framework.context.pkg;
        // APK libraries are mapped in place. Advertise only the guest install path, never a host path.
        case "nativeLibraryDir" -> "/data/app/" + vm.framework.context.pkg + "/lib/"
            + (vm.natives.abi().equals("arm64-v8a") ? "arm64" : vm.natives.abi());
        default -> throw new UnsupportedOperationException("Android package field " + f);
      };
    }
    if (configurationField(f) && receiver instanceof Obj o && o.fields != null) {
      if (o.fields.containsKey(f.name())) return o.fields.get(f.name());
      if (o.data == Configuration.EXPLICIT) return 0; // blank Configuration rather than current device values
    }
    if (windowField(f) && receiver instanceof Obj o)
      return o.fields == null ? 0 : o.fields.getOrDefault(f.name(), 0);
    if (receiver instanceof Obj o && o.data instanceof View.Params size && f.type().equals("F") && f.name().equals("weight"))
      return o.fields == null ? Float.floatToIntBits(size.weight()) : o.fields.getOrDefault("weight", Float.floatToIntBits(size.weight()));
    if (receiver instanceof Obj o && o.data instanceof View.Params size && f.type().equals("I")) {
      if (o.fields != null && o.fields.containsKey(f.name())) return o.fields.get(f.name());
      return switch (f.name()) {
        case "width" -> size.width();
        case "height" -> size.height();
        case "gravity", "leftMargin", "topMargin", "rightMargin", "bottomMargin" -> 0;
        default -> throw new UnsupportedOperationException("Android layout field " + f);
      };
    }
    if (receiver == null && (f.owner().equals("Landroid/text/Layout$Alignment;") || f.owner().equals("Landroid/widget/ImageView$ScaleType;") || f.owner().startsWith("Landroid/graphics/") && f.type().equals(f.owner())
        || f.owner().equals("Landroid/view/ViewOutlineProvider;") && f.type().equals(f.owner())
        || f.owner().equals("Landroid/view/View;") && f.type().equals("Landroid/util/Property;")))
      return vm.framework.graphics.constant(f.type(), f.name());
    AndroidContext context = vm.framework.context;
    if (f.type().equals(Extras.URI_TYPE) && f.owner().startsWith(GuestContent.MEDIA))
      return context.content.uri(f.owner(), f.name());
    boolean tv = vm.framework.tv;
    return switch (f.owner() + "." + f.name()) {
      case "Landroid/os/Environment;.DIRECTORY_DCIM" -> "DCIM";
      case "Landroid/os/Environment;.DIRECTORY_DOWNLOADS" -> "Download";
      case "Landroid/os/Environment;.DIRECTORY_PICTURES" -> "Pictures";
      case "Landroid/os/Environment;.DIRECTORY_MOVIES" -> "Movies";
      case "Landroid/os/Environment;.DIRECTORY_MUSIC" -> "Music";
      case "Landroid/os/Environment;.DIRECTORY_DOCUMENTS" -> "Documents";
      case "Landroid/text/TextUtils$TruncateAt;.END" -> context.instance(f.type());
      case "Landroid/os/Build;.SUPPORTED_ABIS", "Landroid/os/Build;.SUPPORTED_64_BIT_ABIS" -> new String[]{vm.natives.abi()};
      case "Landroid/os/Build;.SUPPORTED_32_BIT_ABIS" -> new String[0];
      case "Landroid/os/Build;.CPU_ABI" -> vm.natives.abi();
      case "Landroid/os/Build;.CPU_ABI2" -> "";
      case "Landroid/os/Build;.MODEL" -> tv ? "apksim TV" : "apksim Phone";
      case "Landroid/os/Build;.FINGERPRINT" -> "apksim/standalone/generic:17/ART/1:user/test-keys";
      case "Landroid/os/Build;.DEVICE", "Landroid/os/Build;.PRODUCT" -> "generic";
      case "Landroid/os/Build;.SERIAL" -> "unknown";
      case "Landroid/os/Build;.MANUFACTURER", "Landroid/os/Build;.BRAND" -> "apksim";
      case "Landroid/os/Build$VERSION;.RELEASE" -> "17";
      case "Landroid/os/Build$VERSION;.SDK_INT" -> 37;
      case "Landroid/util/DisplayMetrics;.widthPixels" -> vm.framework.width;
      case "Landroid/util/DisplayMetrics;.heightPixels" -> vm.framework.height;
      case "Landroid/util/DisplayMetrics;.densityDpi", "Landroid/content/res/Configuration;.densityDpi" -> 320;
      case "Landroid/util/DisplayMetrics;.density", "Landroid/util/DisplayMetrics;.scaledDensity" -> Float.floatToIntBits(2f);
      case "Landroid/content/res/Configuration;.keyboard" -> 1;
      case "Landroid/content/res/Configuration;.keyboardHidden", "Landroid/content/res/Configuration;.hardKeyboardHidden" -> 2;
      case "Landroid/content/res/Configuration;.smallestScreenWidthDp" -> Math.min(vm.framework.width, vm.framework.height) / 2;
      case "Landroid/content/res/Configuration;.fontScale" -> Float.floatToIntBits(1f);
      case "Landroid/content/res/Configuration;.fontWeightAdjustment" -> 0;
      case "Landroid/content/res/Configuration;.screenWidthDp" -> vm.framework.width / 2;
      case "Landroid/content/res/Configuration;.screenHeightDp" -> vm.framework.height / 2;
      case "Landroid/content/res/Configuration;.orientation" -> tv ? 2 : 1;
      case "Landroid/content/res/Configuration;.uiMode" -> (context.nightMode == 2 ? 32 : 16) | (tv ? 4 : 1);
      case "Landroid/content/pm/ConfigurationInfo;.reqTouchScreen" -> tv ? 1 : 3;
      case "Landroid/content/pm/ConfigurationInfo;.reqNavigation" -> tv ? 2 : 1;
      case "Landroid/content/pm/PackageInfo;.versionName" -> vm.framework.manifest.versionName();
      case "Landroid/content/pm/PackageInfo;.versionCode" -> vm.framework.manifest.versionCode();
      case "Landroid/content/pm/PackageInfo;.applicationInfo" -> context.packageItem("ApplicationInfo", context.pkg, 0);
      // No verified signing identities or installer for a directly opened local APK.
      case "Landroid/content/pm/PackageInfo;.signingInfo", "Landroid/content/pm/PackageInfo;.signatures" -> null;
      case "Landroid/content/pm/PackageInfo;.packageName", PROCESS_INFO + ".processName" -> context.pkg;
      case "Landroid/content/pm/PackageInfo;.firstInstallTime", "Landroid/content/pm/PackageInfo;.lastUpdateTime" -> context.installed;
      case PROCESS_INFO + ".pid" -> (int) ProcessHandle.current().pid();
      case PROCESS_INFO + ".uid" -> UID;
      case PROCESS_INFO + ".importance" -> ((Obj) receiver).data == null ? 0 : ((Obj) receiver).data;
      default -> throw new UnsupportedOperationException("Android field " + f);
    };
  }

  private static final Set<String> MEDIA = Set.of("android.permission.READ_MEDIA_IMAGES",
      "android.permission.READ_MEDIA_VIDEO", "android.permission.READ_MEDIA_AUDIO", "android.permission.ACCESS_MEDIA_LOCATION",
      "android.permission.READ_MEDIA_VISUAL_USER_SELECTED", "android.permission.READ_EXTERNAL_STORAGE");
  private final Set<String> granted = new HashSet<>(), denied = new HashSet<>();

  synchronized int permission(String name) {
    return (NORMAL.contains(name) || granted.contains(name)) && declared(name) ? 0 : -1;
  }

  static final String NOTIFY = "android.permission.POST_NOTIFICATIONS";
  static final String MANAGE_MEDIA = "android.permission.MANAGE_MEDIA";
  static final String MANAGE_FILES = "android.permission.MANAGE_EXTERNAL_STORAGE";

  synchronized void specialAccess(String permission, boolean allow) {
    if (!MANAGE_FILES.equals(permission) && !MANAGE_MEDIA.equals(permission)) throw new IllegalArgumentException(permission);
    if (allow && declared(permission)) granted.add(permission);
    else granted.remove(permission);
  }

  boolean declared(String name) {
    return vm.framework.manifest != null && vm.framework.manifest.requests(name);
  }

  synchronized boolean requestable(String name) {
    return (MEDIA.contains(name) || NOTIFY.equals(name)) && declared(name) && !granted.contains(name);
  }

  synchronized int[] decide(String[] names, boolean allow) {
    int[] result = new int[names.length];
    for (int i = 0; i < names.length; i++) {
      String name = names[i];
      if (requestable(name)) {
        if (allow) { granted.add(name); denied.remove(name); }
        else denied.add(name);
      }
      result[i] = permission(name);
    }
    return result;
  }

  private synchronized Object settings(String owner, String method, Object[] a) {
    if (method.equals("getUriFor(Ljava/lang/String;)Landroid/net/Uri;")) {
      String table = owner.substring(owner.lastIndexOf('$') + 1, owner.length() - 1).toLowerCase(Locale.ROOT);
      String key = java.net.URLEncoder.encode((String) a[0], java.nio.charset.StandardCharsets.UTF_8).replace("+", "%20");
      return vm.callStatic(Extras.URI_TYPE, "parse", "(Ljava/lang/String;)" + Extras.URI_TYPE, "content://settings/" + table + "/" + key);
    }
    if (method.equals("getString(Landroid/content/ContentResolver;Ljava/lang/String;)Ljava/lang/String;")) {
      if (owner.endsWith("$Secure;") && "android_id".equals(a[1])) {
        if (androidId == null) androidId = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        return androidId;
      }
      if (owner.endsWith("$System;") && "screen_brightness".equals(a[1])) return "128";
      if (owner.endsWith("$Secure;") && "ui_night_mode".equals(a[1])) return Integer.toString(nightMode);
      return null;
    }
    if (method.equals("getFloat(Landroid/content/ContentResolver;Ljava/lang/String;F)F")) {
      if (owner.endsWith("$System;") && "font_scale".equals(a[1])) return Float.floatToIntBits(1f);
      String text = (String) settings(owner, "getString(Landroid/content/ContentResolver;Ljava/lang/String;)Ljava/lang/String;", a);
      if (text == null) return a[2];
      try { return Float.floatToIntBits(Float.parseFloat(text)); }
      catch (NumberFormatException ignored) { return a[2]; }
    }
    if (method.equals("getLong(Landroid/content/ContentResolver;Ljava/lang/String;J)J")) {
      String text = (String) settings(owner, "getString(Landroid/content/ContentResolver;Ljava/lang/String;)Ljava/lang/String;", a);
      try { return Long.parseLong(text); }
      catch (NumberFormatException ignored) { return a[2]; }
    }
    if (method.equals("getInt(Landroid/content/ContentResolver;Ljava/lang/String;)I") ||
        method.equals("getInt(Landroid/content/ContentResolver;Ljava/lang/String;I)I")) {
      if (owner.endsWith("$System;") && "screen_brightness".equals(a[1])) return 128;
      if (a.length == 3) return a[2];
      throw new Vm.Thrown(vm.allocate("Landroid/provider/Settings$SettingNotFoundException;"));
    }
    throw new UnsupportedOperationException(owner + "." + method);
  }

  private static final class PreferenceFile {
    final Map<String, Object> values = new HashMap<>();
  }

  private static final class Edit {
    final PreferenceFile file;
    final Map<String, Object> changes = new HashMap<>();
    boolean clear;
    Edit(PreferenceFile file) { this.file = file; }
  }

  private synchronized Object preference(Obj self, String method, Object[] a) {
    if (self.data instanceof PreferenceFile file) {
      switch (method) {
        case "getAll()Ljava/util/Map;" -> {
          Map<String, Object> copy = new HashMap<>();
          file.values.forEach((key, value) -> copy.put(key, value instanceof Set<?> set ? new HashSet<>(set) : value));
          return copy;
        }
        case "getStringSet(Ljava/lang/String;Ljava/util/Set;)Ljava/util/Set;" -> {
          Object value = file.values.get(a[0]);
          if (value == null) return a[1];
          if (!(value instanceof Set<?> set)) throw new Vm.Thrown(new ClassCastException("expected string set"));
          return new HashSet<>(set);
        }
        case "contains(Ljava/lang/String;)Z" -> { return file.values.containsKey(a[0]) ? 1 : 0; }
        case "getString(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", "getBoolean(Ljava/lang/String;Z)Z",
             "getInt(Ljava/lang/String;I)I", "getLong(Ljava/lang/String;J)J" -> {
          Object value = file.values.getOrDefault(a[0], a[1]);
          if (value instanceof Boolean bit) return bit ? 1 : 0;
          return value;
        }
        case "edit()Landroid/content/SharedPreferences$Editor;" -> {
          Obj editor = vm.allocate(EDITOR);
          editor.data = new Edit(file);
          return editor;
        }
      }
    } else if (self.data instanceof Edit edit) {
      switch (method) {
        case "putStringSet(Ljava/lang/String;Ljava/util/Set;)" + EDITOR -> {
          Set<String> values = null;
          if (a[1] != null) {
            values = new HashSet<>();
            Object iter = vm.call(a[1], "iterator", "()Ljava/util/Iterator;");
            while ((int) vm.call(iter, "hasNext", "()Z") != 0)
              values.add((String) vm.call(iter, "next", "()Ljava/lang/Object;"));
          }
          edit.changes.put((String) a[0], values);
        }
        case "remove(Ljava/lang/String;)" + EDITOR -> edit.changes.put((String) a[0], null);
        case "clear()" + EDITOR -> edit.clear = true;
        case "putString(Ljava/lang/String;Ljava/lang/String;)" + EDITOR, "putInt(Ljava/lang/String;I)" + EDITOR,
             "putLong(Ljava/lang/String;J)" + EDITOR, "putBoolean(Ljava/lang/String;Z)" + EDITOR ->
            edit.changes.put((String) a[0], method.startsWith("putBoolean") ? (int) a[1] != 0 : a[1]);
        case "apply()V", "commit()Z" -> {
          if (edit.clear) edit.file.values.clear();
          edit.changes.forEach((k, v) -> {
            if (v == null) edit.file.values.remove(k);
            else edit.file.values.put(k, v);
          });
          edit.clear = false;
          edit.changes.clear();
          return 1;
        }
        default -> throw new UnsupportedOperationException(EDITOR + "." + method);
      }
      return self;
    }
    throw new UnsupportedOperationException(PREFERENCES + "." + method);
  }

  private record Locales(List<Locale> entries) implements Dynamic.Target {
    public boolean matches(String key) {
      return switch (key) {
        case "size()I", "isEmpty()Z", "get(I)Ljava/util/Locale;", "indexOf(Ljava/util/Locale;)I",
             "equals(Ljava/lang/Object;)Z", "hashCode()I", "toLanguageTags()Ljava/lang/String;" -> true;
        default -> false;
      };
    }
    public Object call(Vm vm, String key, Object[] words) {
      return switch (key) {
        case "size()I" -> entries.size();
        case "isEmpty()Z" -> entries.isEmpty() ? 1 : 0;
        case "get(I)Ljava/util/Locale;" -> {
          int i = (int) words[1];
          yield i < 0 || i >= entries.size() ? null : entries.get(i);
        }
        case "indexOf(Ljava/util/Locale;)I" -> entries.indexOf(words[1]);
        case "equals(Ljava/lang/Object;)Z" -> words[1] instanceof Obj o && equals(o.data) ? 1 : 0;
        case "hashCode()I" -> entries.hashCode();
        default -> String.join(",", entries.stream().map(Locale::toLanguageTag).toList());
      };
    }
  }

  private record ScopedResources(Obj resources) {}
  private enum Configuration { EXPLICIT }

  private Map<String, Object> configurationValues(Obj config) {
    Map<String, Object> values = new HashMap<>();
    if (config.data != Configuration.EXPLICIT) {
      values.put("densityDpi", 320);
      values.put("keyboard", 1);
      values.put("keyboardHidden", 2);
      values.put("hardKeyboardHidden", 2);
      values.put("smallestScreenWidthDp", Math.min(vm.framework.width, vm.framework.height) / 2);
      values.put("fontScale", Float.floatToIntBits(1f));
      values.put("fontWeightAdjustment", 0);
      values.put("screenWidthDp", vm.framework.width / 2);
      values.put("screenHeightDp", vm.framework.height / 2);
      values.put("orientation", vm.framework.tv ? 2 : 1);
      values.put("uiMode", (nightMode == 2 ? 32 : 16) | (vm.framework.tv ? 4 : 1));
    }
    if (config.fields != null) values.putAll(config.fields);
    values.values().removeIf(value -> value.equals(0));
    return values;
  }

  private Obj configurationContext(Obj base, Obj delta) {
    Obj result = vm.allocate("Landroid/content/Context;");
    Obj resources = vm.allocate("Landroid/content/res/Resources;");
    Obj config = vm.allocate(CONFIG);
    config.fields = new HashMap<>();
    if (base.data instanceof ScopedResources prior && prior.resources.data instanceof Obj parent)
      config.fields.putAll(parent.fields);
    if (delta.fields != null) delta.fields.forEach((key, value) -> {
      if ((int) value != 0) config.fields.put(key, value);
    });
    resources.data = config;
    result.data = new ScopedResources(resources);
    return result;
  }

  Object invoke(String owner, String method, Obj self, Object[] a) {
    if (owner.equals(GuestNotifications.MANAGER) || owner.equals(GuestNotifications.CHANNEL))
      return notifications.invoke(this, self, method, a);
    if (owner.equals(GuestAlarms.MANAGER) || owner.equals(GuestAlarms.INFO) || owner.equals(GuestAlarms.PENDING))
      return alarms.invoke(method, self, a);
    if (owner.startsWith(GuestJobs.PREFIX)) return content.jobs.invoke(vm, owner, method, self, a);
    if (owner.equals(GuestContent.OBSERVER) || owner.equals(GuestContent.RESOLVER) || owner.startsWith(GuestContent.MEDIA))
      return content.invoke(vm, owner, method, self, a);
    if (owner.equals(Extras.Matcher.TYPE)) return Extras.Matcher.invoke(self, method, a);
    if (owner.equals("Landroid/util/LruCache;")) return AndroidLru.invoke(vm, self, method, a);
    if (owner.equals("Landroid/os/CountDownTimer;")) return Countdown.invoke(vm, self, method, a);
    if (owner.startsWith("Landroid/provider/Settings$")) return settings(owner, method, a);
    if (owner.equals(PREFERENCES) || owner.equals(EDITOR)) return preference(self, method, a);
    if (self != null && vm.isInstance(self, "Landroid/content/Context;")) {
      if (GuestFiles.contextMethod(method)) return vm.storage.context(method, a);
      switch (method) {
        case "getClassLoader()Ljava/lang/ClassLoader;" -> {
          return vm.reflection.loader("Ljava/lang/ClassLoader;", "getSystemClassLoader()Ljava/lang/ClassLoader;", null, a);
        }
        case "getMainExecutor()Ljava/util/concurrent/Executor;" -> { return vm.framework.loopers.mainExecutor(); }
        case "getMainLooper()Landroid/os/Looper;" -> { return vm.framework.loopers.mainLooper(); }
        case "getApplicationInfo()Landroid/content/pm/ApplicationInfo;" -> {
          return packageItem("ApplicationInfo", pkg, 0);
        }
        case "getPackageName()Ljava/lang/String;" -> { return pkg; }
        case "isRestricted()Z" -> { return 0; }
        case "getWindowManager()" + WM -> { return instance(WM); }
        case "createPackageContext(Ljava/lang/String;I)Landroid/content/Context;" -> {
          if (!pkg.equals(a[0])) throw new Vm.Thrown(vm.allocate("Landroid/content/pm/PackageManager$NameNotFoundException;"));
          return vm.allocate("Landroid/content/Context;");
        }
        case "getPackageManager()Landroid/content/pm/PackageManager;" -> { return instance(PM); }
        case "getContentResolver()Landroid/content/ContentResolver;" -> { return instance("Landroid/content/ContentResolver;"); }
        case "createConfigurationContext(Landroid/content/res/Configuration;)Landroid/content/Context;" -> {
          return configurationContext(self, (Obj) a[0]);
        }
        case "getResources()Landroid/content/res/Resources;" -> {
          return self.data instanceof ScopedResources scoped ? scoped.resources : instance("Landroid/content/res/Resources;");
        }
        case "shouldShowRequestPermissionRationale(Ljava/lang/String;)Z" -> {
          synchronized (this) { return denied.contains(a[0]) ? 1 : 0; }
        }
        case "checkPermission(Ljava/lang/String;II)I" -> {
          return (int) a[2] == UID ? permission((String) a[0]) : -1;
        }
        case "checkCallingOrSelfPermission(Ljava/lang/String;)I", "checkSelfPermission(Ljava/lang/String;)I" -> { return permission((String) a[0]); }
        case "getSystemService(Ljava/lang/Class;)Ljava/lang/Object;" -> {
          String type = ((Vm.Type) a[0]).descriptor();
          if (type.equals(GuestAlarms.MANAGER) || type.equals(WM)) return instance(type);
          return SERVICES.containsValue(type) ? instance(type) : null;
        }
        case "getSystemService(Ljava/lang/String;)Ljava/lang/Object;" -> {
          if ("alarm".equals(a[0])) return instance(GuestAlarms.MANAGER);
          if ("window".equals(a[0])) return instance(WM);
          String type = SERVICES.get(a[0]);
          return type == null ? null : instance(type);
        }
        case "getSharedPreferences(Ljava/lang/String;I)Landroid/content/SharedPreferences;" -> {
          return preferences.computeIfAbsent((String) a[0], key -> {
            Obj prefs = vm.allocate(PREFERENCES);
            prefs.data = new PreferenceFile();
            return prefs;
          });
        }
        case "registerReceiver(Landroid/content/BroadcastReceiver;Landroid/content/IntentFilter;I)Landroid/content/Intent;",
             "registerReceiver(Landroid/content/BroadcastReceiver;Landroid/content/IntentFilter;)Landroid/content/Intent;" -> {
          if (a[0] != null) receivers.put(a[0], (Obj) a[1]);
          return null; // No sticky broadcasts on a new instance.
        }
        case "unregisterReceiver(Landroid/content/BroadcastReceiver;)V" -> {
          if (receivers.remove(a[0]) == null) throw new Vm.Thrown(new IllegalArgumentException("Receiver not registered"));
          return null;
        }
      }
    }
    switch (owner + "." + method) {
      case "Landroid/os/Build;.getSerial()Ljava/lang/String;" ->
          throw new Vm.Thrown(new SecurityException("no privileged phone state permission"));
      case "Landroid/os/Process;.myPid()I", "Landroid/system/Os;.getpid()I" -> { return (int) ProcessHandle.current().pid(); }
      case "Landroid/os/Process;.myTid()I", "Landroid/system/Os;.gettid()I" -> { return vm.threads.tid(); }
      case "Landroid/os/Process;.setThreadPriority(I)V", "Landroid/os/Process;.setThreadPriority(II)V",
           "Landroid/os/Process;.getThreadPriority(I)I" -> {
        boolean set = method.startsWith("set");
        int tid = set && a.length == 1 ? 0 : (int) a[0];
        if (tid != 0 && tid != vm.threads.tid()) throw new Vm.Thrown(new IllegalArgumentException("unknown tid"));
        GuestThreads.State state = (GuestThreads.State) vm.threads.current().data;
        if (!set) return state.nice;
        state.nice = Math.max(-20, Math.min(19, (int) a[a.length - 1]));
        return null;
      }
      case "Landroid/os/Process;.myUid()I" -> { return UID; }
      case "Landroid/os/Process;.myProcessName()Ljava/lang/String;", "Landroid/app/Application;.getProcessName()Ljava/lang/String;" -> { return pkg; }
      case "Landroid/content/res/Resources;.getDisplayMetrics()Landroid/util/DisplayMetrics;" -> {
        return instance("Landroid/util/DisplayMetrics;");
      }
      case "Landroid/os/LocaleList;.<init>([Ljava/util/Locale;)V" -> {
        LinkedHashSet<Locale> entries = new LinkedHashSet<>();
        for (Object value : (Object[]) a[0]) entries.add((Locale) Objects.requireNonNull(value));
        self.data = new Locales(List.copyOf(entries));
        return null;
      }
      // A single fixed virtual display. Listeners live until unregistered or VM teardown.
      case DM + ".getDisplay(I)" + DISPLAY -> { return (int) a[0] == 0 ? instance(DISPLAY) : null; }
      case WM + ".getDefaultDisplay()" + DISPLAY -> { return instance(DISPLAY); }
      case WM + ".getCurrentWindowMetrics()" + METRICS, WM + ".getMaximumWindowMetrics()" + METRICS -> {
        Obj metrics = vm.allocate(METRICS);
        metrics.data = vm.allocate("Landroid/graphics/Rect;");
        vm.call(metrics.data, "<init>", "(IIII)V", 0, 0, vm.framework.width, vm.framework.height);
        return metrics;
      }
      case METRICS + ".getBounds()Landroid/graphics/Rect;" -> { return self.data; }
      case METRICS + ".getDensity()F" -> { return Float.floatToIntBits(2f); }
      case METRICS + ".getWindowInsets()Landroid/view/WindowInsets;" -> { return vm.allocate("Landroid/view/WindowInsets;"); }
      case DISPLAY + ".getDisplayId()I" -> { return 0; }
      case DISPLAY + ".getRefreshRate()F" -> { return Float.floatToIntBits(60f); }
      case DM + ".registerDisplayListener(Landroid/hardware/display/DisplayManager$DisplayListener;Landroid/os/Handler;)V",
           DM + ".unregisterDisplayListener(Landroid/hardware/display/DisplayManager$DisplayListener;)V" -> {
        if (a[0] == null) throw new Vm.Thrown(new IllegalArgumentException("null display listener"));
        if (a.length == 1) displayListeners.remove(a[0]);
        else displayListeners.add(a[0]);
        return null;
      }
      // No platform tracing service is active on the standalone device.
      case "Landroid/os/ext/SdkExtensions;.getExtensionVersion(I)I" -> {
        if ((int) a[0] < 30) throw new Vm.Thrown(new IllegalArgumentException("Invalid extension ID"));
        return 0; // No Mainline extension modules installed.
      }
      case "Landroid/os/Trace;.isEnabled()Z", "Landroid/os/Trace;.isTagEnabled(J)Z" -> { return 0; }
      case "Landroid/os/Trace;.beginAsyncSection(Ljava/lang/String;I)V",
           "Landroid/os/Trace;.endAsyncSection(Ljava/lang/String;I)V" -> { return null; }
      case "Landroid/os/Trace;.beginSection(Ljava/lang/String;)V", "Landroid/os/Trace;.endSection()V" -> { return null; }
      case CONFIG + ".getLayoutDirection()I" -> {
        return java.awt.ComponentOrientation.getOrientation(vm.resources.locale()).isLeftToRight() ? 0 : 1;
      }
      case CONFIG + ".equals(Landroid/content/res/Configuration;)Z", CONFIG + ".equals(Ljava/lang/Object;)Z" -> {
        return a[0] instanceof Obj other && other.type.equals(CONFIG)
            && configurationValues(self).equals(configurationValues(other)) ? 1 : 0;
      }
      case CONFIG + ".<init>(Landroid/content/res/Configuration;)V", CONFIG + ".setTo(Landroid/content/res/Configuration;)V" -> {
        self.fields = configurationValues((Obj) a[0]);
        self.data = Configuration.EXPLICIT;
        return null;
      }
      case CONFIG + ".<init>()V", CONFIG + ".setToDefaults()V" -> {
        self.fields = new HashMap<>();
        self.data = Configuration.EXPLICIT;
        self.fields.put("fontScale", Float.floatToIntBits(1f));
        return null;
      }
      case "Landroid/content/res/Resources;.getConfiguration()Landroid/content/res/Configuration;" -> {
        return self.data instanceof Obj scoped && scoped.type.equals(CONFIG) ? scoped : instance(CONFIG);
      }
      case USER + ".isUserUnlocked()Z", USER + ".isSystemUser()Z", USER + ".isUserRunning(I)Z" -> {
        return a.length == 0 || (int) a[0] == 0 ? 1 : 0;
      }
      case USER + ".isProfile()Z", USER + ".isManagedProfile()Z", USER + ".isPrivateProfile()Z",
           USER + ".isGuestUser()Z" -> { return 0; }
      // The standalone device advertises no sensor hardware. Apps use their normal no-device path.
      case SENSORS + ".getSensorList(I)Ljava/util/List;" -> { return Collections.emptyList(); }
      case SENSORS + ".getDefaultSensor(I)Landroid/hardware/Sensor;",
           SENSORS + ".getDefaultSensor(IZ)Landroid/hardware/Sensor;",
           SENSORS + ".unregisterListener(Landroid/hardware/SensorEventListener;)V" -> { return null; }
      case ZONE + ".getDefault()Landroid/icu/util/TimeZone;",
           ZONE + ".getTimeZone(Ljava/lang/String;)Landroid/icu/util/TimeZone;" -> {
        Obj zone = vm.allocate(ZONE);
        zone.data = a.length == 0 ? TimeZone.getDefault() : TimeZone.getTimeZone((String) a[0]);
        return zone;
      }
      case ZONE + ".getID()Ljava/lang/String;" -> { return ((TimeZone) self.data).getID(); }
      case ZONE + ".getOffset(J)I" -> { return ((TimeZone) self.data).getOffset((long) a[0]); }
      case UI + ".getCurrentModeType()I" -> { return vm.framework.tv ? 4 : 1; }
      case UI + ".getNightMode()I" -> { return nightMode; }
      case UI + ".setNightMode(I)V" -> {
        int mode = (int) a[0];
        if (mode < 0 || mode > 3) throw new Vm.Thrown(new IllegalArgumentException("invalid night mode"));
        if (mode != nightMode) {
          nightMode = mode;
          vm.framework.compose.invalidate();
        }
        return null;
      }
      case "Landroid/animation/ValueAnimator;.getDurationScale()F" -> { return Float.floatToIntBits(1f); }
      case ACCESSIBILITY + ".isEnabled()Z", ACCESSIBILITY + ".isTouchExplorationEnabled()Z" -> { return 0; }
      case TEXT_SERVICES + ".isSpellCheckerEnabled()Z" -> { return 0; }
      case TEXT_SERVICES + ".getEnabledSpellCheckerInfos()Ljava/util/List;" -> { return List.of(); }
      case ACCESSIBILITY + ".addAccessibilityStateChangeListener(Landroid/view/accessibility/AccessibilityManager$AccessibilityStateChangeListener;)Z" -> {
        return accessibilityListeners.add(a[0]) ? 1 : 0;
      }
      case ACCESSIBILITY + ".removeAccessibilityStateChangeListener(Landroid/view/accessibility/AccessibilityManager$AccessibilityStateChangeListener;)Z" -> {
        return accessibilityListeners.remove(a[0]) ? 1 : 0;
      }
      case ACCESSIBILITY + ".addTouchExplorationStateChangeListener(Landroid/view/accessibility/AccessibilityManager$TouchExplorationStateChangeListener;)Z" -> {
        return explorationListeners.add(a[0]) ? 1 : 0;
      }
      case ACCESSIBILITY + ".removeTouchExplorationStateChangeListener(Landroid/view/accessibility/AccessibilityManager$TouchExplorationStateChangeListener;)Z" -> {
        return explorationListeners.remove(a[0]) ? 1 : 0;
      }
      case WIDGET + ".getInstance(Landroid/content/Context;)" + WIDGET -> { return instance(WIDGET); }
      // Fresh installs have no home-screen widget instances.
      case WIDGET + ".getAppWidgetIds(Landroid/content/ComponentName;)[I" -> { return new int[0]; }
      case AM + ".isLowRamDevice()Z" -> { return 0; }
      case AM + ".getMemoryClass()I", AM + ".getLargeMemoryClass()I" -> {
        return (int) (Runtime.getRuntime().maxMemory() >>> 20);
      }
      case AM + ".getDeviceConfigurationInfo()Landroid/content/pm/ConfigurationInfo;" -> {
        return vm.allocate("Landroid/content/pm/ConfigurationInfo;");
      }
      case AM + ".getRunningAppProcesses()Ljava/util/List;" -> {
        Obj process = vm.allocate(PROCESS_INFO);
        process.data = 100; // One foreground process.
        return new ArrayList<>(List.of(process));
      }
      case PROCESS_INFO + ".<init>()V", MEMORY_INFO + ".<init>()V" -> { return null; }
      case AM + ".getMemoryInfo(" + MEMORY_INFO + ")V" -> {
        // Same 8 GiB phone and heap accounting as ShadowSimActivityManager on the default engine.
        Runtime heap = Runtime.getRuntime();
        long mb = 1L << 20;
        long available = Math.max(432 * mb, 4600 * mb - (heap.totalMemory() - heap.freeMemory()));
        ((Obj) a[0]).fields = new HashMap<>(Map.of("advertisedMem", 8192 * mb, "totalMem", 7600 * mb,
            "availMem", available, "freeMem", Math.max(216 * mb, available - 2600 * mb),
            "threshold", 216 * mb, "lowMemory", 0));
        return null;
      }
      case AM + ".getMyMemoryState(Landroid/app/ActivityManager$RunningAppProcessInfo;)V" -> {
        ((Obj) a[0]).data = 100;
        return null;
      }
      case PM + ".getComponentEnabledSetting(Landroid/content/ComponentName;)I" -> {
        return enabledStates.getOrDefault(componentName(a[0]), 0);
      }
      case PM + ".setComponentEnabledSetting(Landroid/content/ComponentName;II)V" -> {
        String name = componentName(a[0]);
        int state = (int) a[1];
        if (state < 0 || state > 2) throw new Vm.Thrown(new IllegalArgumentException("component state"));
        if (state == 0) enabledStates.remove(name);
        else enabledStates.put(name, state);
        return null;
      }
      case PM + ".getApplicationInfo(Ljava/lang/String;I)Landroid/content/pm/ApplicationInfo;" -> {
        return packageItem("ApplicationInfo", a[0], (int) a[1]);
      }
      case PM + ".getActivityInfo(Landroid/content/ComponentName;I)Landroid/content/pm/ActivityInfo;" -> {
        return packageItem("ActivityInfo", a[0], (int) a[1]);
      }
      case PM + ".getServiceInfo(Landroid/content/ComponentName;I)Landroid/content/pm/ServiceInfo;" -> {
        return packageItem("ServiceInfo", a[0], (int) a[1]);
      }
      case "Landroid/content/pm/PackageInfo;.getLongVersionCode()J" -> { return vm.framework.manifest.longVersionCode(); }
      case PM + ".getInstallerPackageName(Ljava/lang/String;)Ljava/lang/String;",
           PM + ".getInstallSourceInfo(Ljava/lang/String;)Landroid/content/pm/InstallSourceInfo;" -> {
        if (!pkg.equals(a[0])) throw new Vm.Thrown(vm.allocate("Landroid/content/pm/PackageManager$NameNotFoundException;"));
        return method.startsWith("getInstaller") ? null : instance("Landroid/content/pm/InstallSourceInfo;");
      }
      case "Landroid/content/pm/InstallSourceInfo;.getInstallingPackageName()Ljava/lang/String;",
           "Landroid/content/pm/InstallSourceInfo;.getInitiatingPackageName()Ljava/lang/String;",
           "Landroid/content/pm/InstallSourceInfo;.getOriginatingPackageName()Ljava/lang/String;" -> { return null; }
      case "Landroid/content/pm/InstallSourceInfo;.getPackageSource()I" -> { return 0; }
      case PM + ".getPackageInfo(Ljava/lang/String;I)Landroid/content/pm/PackageInfo;" -> {
        if (!pkg.equals(a[0])) throw new Vm.Thrown(vm.allocate("Landroid/content/pm/PackageManager$NameNotFoundException;"));
        return vm.allocate("Landroid/content/pm/PackageInfo;");
      }
      case "Landroid/media/RingtoneManager;.getDefaultUri(I)Landroid/net/Uri;" -> {
        int type = (int) a[0];
        String setting = (type & 1) != 0 ? "ringtone" : (type & 2) != 0 ? "notification_sound"
            : (type & 4) != 0 ? "alarm_alert" : null;
        return setting == null ? null : Extras.uri(java.net.URI.create("content://settings/system/" + setting));
      }
      case "Landroid/media/RingtoneManager;.getRingtone(Landroid/content/Context;Landroid/net/Uri;)Landroid/media/Ringtone;" -> {
        if (a[1] == null) return null;
        Obj result = vm.allocate("Landroid/media/Ringtone;");
        result.data = ((Obj) a[1]).data;
        return result;
      }
      case "Landroid/media/Ringtone;.getTitle(Landroid/content/Context;)Ljava/lang/String;" -> {
        var uri = (java.net.URI) self.data;
        return switch (uri.toString()) {
          case "content://settings/system/alarm_alert" -> "Default alarm sound";
          case "content://settings/system/notification_sound" -> "Default notification sound";
          case "content://settings/system/ringtone" -> "Default ringtone";
          default -> uri.getPath() == null ? "" : uri.getPath().substring(uri.getPath().lastIndexOf('/') + 1);
        };
      }
      case "Landroid/text/format/DateFormat;.getDateFormat(Landroid/content/Context;)Ljava/text/DateFormat;" -> {
        return java.text.DateFormat.getDateInstance(java.text.DateFormat.SHORT, vm.resources.locale());
      }
      case "Landroid/text/format/DateFormat;.getTimeFormat(Landroid/content/Context;)Ljava/text/DateFormat;" -> {
        return java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT, vm.resources.locale());
      }
      case "Landroid/text/format/DateFormat;.is24HourFormat(Landroid/content/Context;)Z" -> {
        var format = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT, vm.resources.locale());
        return format instanceof java.text.SimpleDateFormat f && f.toPattern().matches(".*[Hk].*") ? 1 : 0;
      }
      case "Landroid/provider/MediaStore;.canManageMedia(Landroid/content/Context;)Z" -> { return permission(MANAGE_MEDIA) == 0 ? 1 : 0; }
      case "Landroid/os/Environment;.isExternalStorageManager()Z" -> { return permission(MANAGE_FILES) == 0 ? 1 : 0; }
      case "Landroid/os/Environment;.isExternalStorageLegacy()Z",
           "Landroid/os/Environment;.isExternalStorageRemovable()Z" -> { return 0; }
      case "Landroid/os/Environment;.isExternalStorageEmulated()Z" -> { return 1; }
      case "Landroid/os/Environment;.getExternalStorageState()Ljava/lang/String;" -> { return "mounted"; }
      case "Landroid/os/Environment;.getExternalStoragePublicDirectory(Ljava/lang/String;)Ljava/io/File;" -> {
        return vm.storage.file("/storage/emulated/0/" + Objects.requireNonNull(a[0]));
      }
      case "Landroid/os/Environment;.getExternalStorageDirectory()Ljava/io/File;" -> {
        return vm.storage.file("/storage/emulated/0");
      }
      case "Landroid/os/ParcelFileDescriptor;.open(Ljava/io/File;I)Landroid/os/ParcelFileDescriptor;" -> {
        // Descriptors are guest handles only. Read-only or read/write, optionally creating the file.
        int mode = (int) a[1];
        if (mode != 0x10000000 && mode != 0x30000000 && mode != 0x38000000)
          throw new UnsupportedOperationException("ParcelFileDescriptor mode " + mode);
        if (descriptors.size() >= 1024 || mode == 0x30000000 && (int) vm.call(a[0], "exists", "()Z") == 0)
          throw new Vm.Thrown(new FileNotFoundException(vm.storage.pathOf(a[0])));
        Obj file = vm.allocate("Ljava/io/RandomAccessFile;");
        vm.call(file, "<init>", "(Ljava/io/File;Ljava/lang/String;)V", a[0], mode == 0x10000000 ? "r" : "rw");
        String path = vm.storage.pathOf(a[0]);
        Descriptor d;
        synchronized (descriptors) {
          if (descriptors.size() >= 1024) throw new Vm.Thrown(new FileNotFoundException(path));
          d = new Descriptor(nextDescriptor++, file, path);
          descriptors.put(d.link(), d);
        }
        Obj handle = vm.allocate("Landroid/os/ParcelFileDescriptor;");
        handle.data = d;
        return handle;
      }
      case "Landroid/os/ParcelFileDescriptor;.getFd()I" -> {
        if (!(self.data instanceof Descriptor d)) throw new Vm.Thrown(new IllegalStateException("closed"));
        return d.fd;
      }
      case "Landroid/os/ParcelFileDescriptor;.close()V" -> {
        if (self.data instanceof Descriptor d) {
          vm.call(d.file, "close", "()V");
          descriptors.remove(d.link());
          self.data = null;
        }
        return null;
      }
      case "Landroid/system/Os;.readlink(Ljava/lang/String;)Ljava/lang/String;" -> {
        Descriptor d = descriptors.get(a[0]);
        String path = d == null ? null : d.path;
        if (path == null) throw new Vm.Thrown(vm.allocate("Landroid/system/ErrnoException;"));
        return path;
      }
      case "Landroid/content/IntentFilter;.<init>()V" -> {
        self.data = new HashSet<>();
        return null;
      }
      case "Landroid/content/IntentFilter;.<init>(Ljava/lang/String;)V" -> {
        self.data = new HashSet<>(List.of(a[0]));
        return null;
      }
      case "Landroid/content/IntentFilter;.addAction(Ljava/lang/String;)V" -> {
        @SuppressWarnings("unchecked") Set<Object> actions = (Set<Object>) self.data;
        actions.add(a[0]);
        return null;
      }
      case "Landroid/content/BroadcastReceiver;.<init>()V", "Landroid/net/ConnectivityManager$NetworkCallback;.<init>()V" -> {
        return null;
      }
      case "Landroid/net/NetworkRequest$Builder;.<init>()V" -> {
        self.data = 0L;
        return null;
      }
      case "Landroid/net/NetworkRequest$Builder;.addCapability(I)Landroid/net/NetworkRequest$Builder;" -> {
        self.data = (long) self.data | (1L << (int) a[0]);
        return self;
      }
      case "Landroid/net/NetworkRequest$Builder;.build()Landroid/net/NetworkRequest;" -> {
        Obj request = vm.allocate("Landroid/net/NetworkRequest;");
        request.data = self.data;
        return request;
      }
      case NETWORK + ".getActiveNetwork()Landroid/net/Network;",
           NETWORK + ".getActiveNetworkInfo()Landroid/net/NetworkInfo;",
           NETWORK + ".getNetworkInfo(I)Landroid/net/NetworkInfo;",
           NETWORK + ".getNetworkCapabilities(Landroid/net/Network;)Landroid/net/NetworkCapabilities;",
           NETWORK + ".getLinkProperties(Landroid/net/Network;)Landroid/net/LinkProperties;" -> { return null; }
      case NETWORK + ".getAllNetworks()[Landroid/net/Network;" -> {
        return Interpreter.newArray(vm, "[Landroid/net/Network;", 0);
      }
      case NETWORK + ".isActiveNetworkMetered()Z", WIFI + ".getWifiState()I" -> { return 1; }
      // Disconnected guest Wi-Fi. Do not expose host network names or addresses.
      case WIFI + ".isWifiEnabled()Z", WIFI_INFO + ".getIpAddress()I" -> { return 0; }
      case WIFI + ".getConnectionInfo()" + WIFI_INFO -> { return instance(WIFI_INFO); }
      case WIFI + ".getDhcpInfo()Landroid/net/DhcpInfo;" -> { return null; }
      case WIFI + ".getScanResults()Ljava/util/List;" -> { return new ArrayList<>(); }
      case WIFI_INFO + ".getSSID()Ljava/lang/String;" -> { return "<unknown ssid>"; }
      case WIFI_INFO + ".getBSSID()Ljava/lang/String;" -> { return null; }
      case WIFI_INFO + ".getNetworkId()I" -> { return -1; }
      // No NICs, so no transitions to deliver. Keep callback references until unregistered as Android does.
      case NETWORK + ".registerNetworkCallback(Landroid/net/NetworkRequest;Landroid/net/ConnectivityManager$NetworkCallback;)V",
           NETWORK + ".registerDefaultNetworkCallback(Landroid/net/ConnectivityManager$NetworkCallback;)V" -> {
        callbacks.add(a[a.length - 1]);
        return null;
      }
      case NETWORK + ".unregisterNetworkCallback(Landroid/net/ConnectivityManager$NetworkCallback;)V" -> {
        if (!callbacks.remove(a[0])) throw new Vm.Thrown(new IllegalArgumentException("Callback not registered"));
        return null;
      }
    }
    throw new UnsupportedOperationException(owner + "." + method);
  }
}
