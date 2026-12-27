package dev.apksim;

import java.util.*;

/** Binary manifest launch selection for the standalone engine. No Android PackageManager on this class path. */
public final class ArtManifest implements Axml.Visitor {
  private String pkg, application, activity, launcher, versionName;
  private int versionCode, versionCodeMajor;

  public String versionName() { return versionName; }
  public int versionCode() { return versionCode; }
  public long longVersionCode() { return (long) versionCodeMajor << 32 | Integer.toUnsignedLong(versionCode); }
  private int best = Integer.MIN_VALUE, priority;
  private boolean main, category, applicationBack;
  private boolean singleTop, view, defaults, restricted;
  private final Set<String> schemes = new HashSet<>();
  private final Map<String, Set<String>> links = new HashMap<>();
  // The platform's Theme.Dialog, Holo, DeviceDefault and Material dialog styles (including Light).
  private static final Set<String> DIALOG_THEMES = Set.of("@0x103000b", "@0x103006f", "@0x1030073",
      "@0x103012e", "@0x1030132", "@0x1030225", "@0x1030239");
  private final Set<String> permissions = new HashSet<>();
  private final Set<String> dialogs = new HashSet<>();
  private final Set<String> platformBack = new HashSet<>();
  private final Map<String, String> targets = new LinkedHashMap<>();

  private int appFlags;
  public int appFlags() { return appFlags; }

  private static int integer(String value) {
    if (value == null) return 0;
    try { return Long.decode(value).intValue(); }
    catch (NumberFormatException ignored) { return 0; }
  }

  public record Info(boolean enabled, int theme, int configChanges, String parentActivityName,
                     int label, Map<String, Object> metadata) {
    Info(Map<String, String> attrs) {
      this(!"false".equals(attrs.get("android:enabled")), resource(attrs.get("android:theme")),
          integer(attrs.get("android:configChanges")), attrs.get("android:parentActivityName"),
          resource(attrs.get("android:label")), new HashMap<>());
    }
  }
  private Info appInfo, current;
  private final Map<String, Info> services = new HashMap<>(), components = new HashMap<>();
  private final Map<String, Info> receivers = new HashMap<>();
  private final Map<String, String> aliases = new HashMap<>();
  public Info receiver(String name) { return receivers.get(name); }
  public String activityTarget(String name) { return descriptor(aliases.getOrDefault(name, name)); }
  public Info appInfo() { return appInfo; }
  public Info component(boolean service, String name) { return (service ? services : components).get(name); }

  private static int resource(String value) {
    if (value == null || !value.startsWith("@0x")) return 0;
    try { return Integer.parseUnsignedInt(value.substring(3), 16); }
    catch (NumberFormatException ignored) { return 0; }
  }

  private static Object literal(String value) {
    if ("true".equals(value) || "false".equals(value)) return Boolean.valueOf(value);
    try { return Integer.valueOf(value); }
    catch (NumberFormatException ignored) { return value; }
  }

  public ArtManifest(byte[] bytes) {
    Axml.parse(bytes, Integer.MAX_VALUE, false, this);
    if (pkg == null || pkg.isBlank()) throw new IllegalArgumentException("missing manifest package");
  }

  private String qualify(String name) {
    if (name == null || name.isBlank()) throw new IllegalArgumentException("missing component name");
    if (name.startsWith(".")) return pkg + name;
    return name.contains(".") ? name : pkg + "." + name;
  }

  @Override public void startTag(String tag, Map<String, String> attrs) {
    String name = attrs.get("android:name");
    switch (tag) {
      case "manifest" -> {
        pkg = attrs.get("package");
        versionName = attrs.get("android:versionName");
        versionCode = integer(attrs.get("android:versionCode"));
        versionCodeMajor = integer(attrs.get("android:versionCodeMajor"));
      }
      case "uses-permission", "uses-permission-sdk-23" -> {
        if (name != null) permissions.add(name);
      }
      case "application" -> {
        if ("false".equals(attrs.get("android:enabled"))) throw new IllegalArgumentException("application disabled");
        appInfo = current = new Info(attrs);
        if (!"false".equals(attrs.get("android:hasCode"))) appFlags |= 4;
        if ("true".equals(attrs.get("android:debuggable"))) appFlags |= 2;
        if ("true".equals(attrs.get("android:largeHeap"))) appFlags |= 0x100000;
        if (name != null) application = qualify(name);
        applicationBack = "true".equals(attrs.get("android:enableOnBackInvokedCallback"));
      }
      case "provider" -> current = null;
      case "receiver" -> receivers.put(qualify(name), current = new Info(attrs));
      case "service" -> services.put(qualify(name), current = new Info(attrs));
      case "meta-data" -> {
        if (current != null && name != null) {
          int id = resource(attrs.get("android:resource"));
          String value = attrs.get("android:value");
          if (id != 0) current.metadata.put(name, id);
          else if (value != null && !value.startsWith("@")) current.metadata.put(name, literal(value));
        }
      }
      case "activity", "activity-alias" -> {
        components.put(qualify(name), current = new Info(attrs));
        if (tag.equals("activity-alias")) aliases.put(qualify(name), qualify(attrs.get("android:targetActivity")));
        if (!"false".equals(attrs.get("android:enabled"))) {
          activity = qualify(name);
          String mode = attrs.get("android:launchMode");
          singleTop = tag.equals("activity") && "true".equals(attrs.get("android:exported")) &&
              ("1".equals(mode) || "0x1".equals(mode) || "singleTop".equals(mode));
          if (DIALOG_THEMES.contains(attrs.getOrDefault("android:theme", ""))) dialogs.add(descriptor(activity));
          if (tag.equals("activity") && Boolean.parseBoolean(
              attrs.getOrDefault("android:enableOnBackInvokedCallback", Boolean.toString(applicationBack)))) {
            platformBack.add(descriptor(activity));
          }
          targets.put(activity, qualify(attrs.getOrDefault("android:targetActivity", name)));
        }
      }
      case "intent-filter" -> {
        main = category = view = defaults = restricted = false;
        schemes.clear();
        priority = 0;
        String p = attrs.get("android:priority");
        if (p != null && !p.startsWith("@")) priority = Integer.parseInt(p);
      }
      case "action" -> {
        main |= "android.intent.action.MAIN".equals(name);
        view |= "android.intent.action.VIEW".equals(name);
      }
      case "category" -> {
        category |= "android.intent.category.LAUNCHER".equals(name)
            || "android.intent.category.LEANBACK_LAUNCHER".equals(name);
        defaults |= "android.intent.category.DEFAULT".equals(name);
      }
      case "data" -> {
        String scheme = attrs.get("android:scheme");
        if (scheme != null && attrs.size() == 1) schemes.add(scheme);
        else restricted = true; // No host, path, MIME or port matching yet.
      }
    }
  }

  @Override public void endTag(String tag) {
    switch (tag) {
      case "activity", "activity-alias", "service", "receiver", "provider" -> current = appInfo;
      case "application" -> current = null;
    }
    if (tag.equals("activity") || tag.equals("activity-alias")) activity = null;
    if (tag.equals("intent-filter") && activity != null && singleTop && view && defaults && !restricted)
      links.computeIfAbsent(descriptor(activity), key -> new HashSet<>()).addAll(schemes);
    if (tag.equals("intent-filter") && activity != null && main && category && (launcher == null || priority > best)) {
      launcher = activity;
      best = priority;
    }
  }

  public Set<String> activities() { return Collections.unmodifiableSet(targets.keySet()); }
  public boolean acceptsLink(String type, String scheme) {
    return scheme != null && links.getOrDefault(type, Set.of()).contains(scheme);
  }

  public String packageName() { return pkg; }
  private static String descriptor(String name) { return "L" + name.replace('.', '/') + ";"; }
  public boolean requests(String permission) { return permissions.contains(permission); }
  public boolean dialog(String type) { return dialogs.contains(type); }
  public boolean platformBack(String type) { return platformBack.contains(type); }
  public String application() { return application == null ? null : descriptor(application); }

  public String activity(String requested) {
    if (requested == null) {
      if (launcher == null) throw new IllegalArgumentException("no launcher activity, use --activity NAME");
      return descriptor(targets.get(launcher));
    }
    String name = requested.startsWith(pkg + "/") ? requested.substring(pkg.length() + 1) : requested;
    if (name.startsWith(".")) name = qualify(name);
    String match = null;
    for (var entry : targets.entrySet()) {
      if (!entry.getKey().equals(name) && (name.contains(".") || !entry.getKey().endsWith("." + name))) continue;
      if (match != null) throw new IllegalArgumentException("ambiguous activity " + requested);
      match = entry.getValue();
    }
    if (match == null) throw new IllegalArgumentException("no enabled activity " + requested);
    return descriptor(match);
  }
}
