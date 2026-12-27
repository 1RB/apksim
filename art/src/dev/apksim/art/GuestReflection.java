package dev.apksim.art;

import dev.apksim.art.Vm.Obj;
import dev.apksim.art.Vm.Type;
import dev.apksim.dex.DexFile;
import java.lang.reflect.Modifier;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Guest metadata is decoded directly from DEX, without exposing host Class or ClassLoader objects. */
final class GuestReflection {
  private final Vm vm;
  private static final String SYSTEM = "Ldalvik/annotation/";
  private static final String ANNOTATION = "Ljava/lang/annotation/Annotation;";

  private final Map<String, Obj> packages = new java.util.concurrent.ConcurrentHashMap<>();

  private record GuestPackage(String name) implements Dynamic.Target {
    public boolean matches(String key) {
      return key.equals("getName()Ljava/lang/String;") || key.equals("toString()Ljava/lang/String;");
    }
    public Object call(Vm vm, String key, Object[] words) {
      return key.startsWith("getName") ? name : "package " + name;
    }
  }

  private final Obj loader = new Obj("Ljava/lang/ClassLoader;");

  GuestReflection(Vm vm) { this.vm = vm; }

  // A resource URL can only refer to an entry in the APK. Neither the host URL
  // handlers nor its classpath or service providers are reachable through it.
  private record Resource(String name) implements Dynamic.Target {
    public boolean matches(String key) {
      return switch (key) {
        case "openConnection()Ljava/net/URLConnection;", "getInputStream()Ljava/io/InputStream;",
            "openStream()Ljava/io/InputStream;", "setUseCaches(Z)V", "toString()Ljava/lang/String;",
            "toExternalForm()Ljava/lang/String;", "getProtocol()Ljava/lang/String;" -> true;
        default -> false;
      };
    }
    public Object call(Vm vm, String key, Object[] words) {
      if (key.startsWith("openConnection")) {
        Obj connection = new Obj("Ljava/net/URLConnection;");
        connection.data = this;
        return connection;
      }
      if (key.startsWith("setUseCaches")) return null;
      if (key.startsWith("getProtocol")) return "apk";
      if (key.startsWith("to")) return "apk:/" + name;
      return vm.resources.classResource(name);
    }
  }

  Object loader(String owner, String key, Object receiver, Object[] args) {
    switch (key) {
      case "getSystemClassLoader()Ljava/lang/ClassLoader;": return loader;
      case "loadClass(Ljava/lang/String;Z)Ljava/lang/Class;":
      case "loadClass(Ljava/lang/String;)Ljava/lang/Class;": return vm.findClass((String) args[0], false);
      case "getSystemResourceAsStream(Ljava/lang/String;)Ljava/io/InputStream;":
      case "getResourceAsStream(Ljava/lang/String;)Ljava/io/InputStream;": return vm.resources.classResource((String) args[0]);
      case "getResources(Ljava/lang/String;)Ljava/util/Enumeration;":
      case "getSystemResources(Ljava/lang/String;)Ljava/util/Enumeration;":
        Object entry = loader(owner, "getResource(Ljava/lang/String;)Ljava/net/URL;", receiver, args);
        return entry == null ? Collections.emptyEnumeration() : Collections.enumeration(List.of(entry));
      case "getResource(Ljava/lang/String;)Ljava/net/URL;":
        String path = (String) args[0];
        if (vm.resources.classResource(path) == null) return null;
        Obj url = new Obj("Ljava/net/URL;");
        url.data = new Resource(path);
        return url;
      case "load(Ljava/lang/Class;Ljava/lang/ClassLoader;)Ljava/util/ServiceLoader;":
      case "load(Ljava/lang/Class;)Ljava/util/ServiceLoader;":
        Obj result = new Obj(owner);
        List<Object> providers = new ArrayList<>();
        result.data = providers;
        String type = ((Type) args[0]).descriptor();
        InputStream in = vm.resources.classResource("META-INF/services/" + vm.call(args[0], "getName", "()Ljava/lang/String;"));
        if (in != null) {
          new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)).lines()
              .map(line -> line.split("#", 2)[0].trim()).filter(line -> !line.isEmpty()).distinct().forEach(name -> {
                String candidate = ((Type) vm.findClass(name, false)).descriptor();
                if (!vm.assignable(candidate, type)) throw new Vm.Thrown(new ServiceConfigurationError(name));
                providers.add(vm.construct(candidate));
              });
        }
        return result;
      case "iterator()Ljava/util/Iterator;": return ((List<?>) ((Obj) receiver).data).iterator();
      default: throw new UnsupportedOperationException(owner + "." + key);
    }
  }

  private record Parameterized(Object raw, List<Object> arguments) implements Dynamic.Target {
    public boolean matches(String key) { return key.startsWith("getActualTypeArguments(")
        || key.startsWith("getRawType(") || key.startsWith("getOwnerType("); }
    public Object call(Vm vm, String key, Object[] words) {
      if (key.startsWith("getRawType(")) return raw;
      if (key.startsWith("getOwnerType(")) return null;
      Object[] types = arguments.toArray();
      vm.registerArray(types, "[Ljava/lang/reflect/Type;");
      return types;
    }
  }

  private record Wildcard(Object upper, Object lower) implements Dynamic.Target {
    public boolean matches(String key) { return key.startsWith("getUpperBounds(") || key.startsWith("getLowerBounds("); }
    public Object call(Vm vm, String key, Object[] words) {
      Object bound = key.startsWith("getUpperBounds(") ? upper : lower;
      Object[] bounds = bound == null ? new Object[0] : new Object[]{bound};
      vm.registerArray(bounds, "[Ljava/lang/reflect/Type;");
      return bounds;
    }
  }

  // D8 splits long Signature annotations into an array of strings. Resolve only
  // concrete class arguments here, keeping every class literal guest-local.
  final class ClassSignature {
    final String text;
    int index;
    ClassSignature(String text) { this.text = text; }
    Object read(int depth) {
      int start = index;
      char kind = text.charAt(index++);
      if (depth > 64) throw new Vm.Thrown(new java.lang.reflect.GenericSignatureFormatError());
      if (kind == '+' || kind == '-' || kind == '*') {
        Obj wildcard = new Obj("Ljava/lang/reflect/WildcardType;");
        wildcard.data = new Wildcard(kind == '+' ? read(depth + 1) : vm.classObject("Ljava/lang/Object;"),
            kind == '-' ? read(depth + 1) : null);
        return wildcard;
      }
      if (kind != 'L')
        throw new UnsupportedOperationException("non-concrete generic signature " + text);
      while (text.charAt(index) != ';' && text.charAt(index) != '<') index++;
      Object raw = vm.classObject(text.substring(start, index) + ";");
      if (text.charAt(index++) == ';') return raw;
      List<Object> args = new ArrayList<>();
      while (text.charAt(index) != '>') args.add(read(depth + 1));
      if (!text.startsWith(">;", index)) throw new UnsupportedOperationException("nested generic owner " + text);
      index += 2;
      Obj result = new Obj("Ljava/lang/reflect/ParameterizedType;");
      result.data = new Parameterized(raw, List.copyOf(args));
      return result;
    }
  }

  private Object genericParent(String type) {
    if (systemValue(type, "Signature") instanceof List<?> fragments) {
      StringBuilder signature = new StringBuilder();
      fragments.forEach(signature::append);
      try { return new ClassSignature(signature.toString()).read(0); }
      catch (IndexOutOfBoundsException error) {
        throw new Vm.Thrown(new java.lang.reflect.GenericSignatureFormatError());
      }
    }
    String parent = vm.superType(type);
    return parent == null ? null : vm.classObject(parent);
  }

  private record Annotation(String type, Map<String, Object> values) implements Dynamic.Target {
    public boolean matches(String key) { return key.contains("()") && !key.startsWith("getClass("); }

    public Object call(Vm vm, String key, Object[] words) {
      if (key.equals("annotationType()Ljava/lang/Class;")) return vm.classObject(type);
      if (key.equals("hashCode()I")) return hashCode();
      if (key.equals("toString()Ljava/lang/String;")) return "@" + type + values;
      int end = key.indexOf('(');
      String name = key.substring(0, end);
      Object value = values.get(name);
      if (value == null) {
        Annotation defaults = vm.reflection.system(type, "AnnotationDefault");
        if (defaults != null && defaults.values.get("value") instanceof Annotation nested)
          value = nested.values.get(name);
      }
      if (value == null) throw new Vm.Thrown(new IllegalStateException(type + " missing annotation value " + name));
      return materialize(vm, value, key.substring(end + 2));
    }
    Obj peer() {
      Obj obj = new Obj(type);
      obj.data = this;
      return obj;
    }
  }

  private static Object materialize(Vm vm, Object value, String type) {
    if (value instanceof List<?> list) {
      Object array = Interpreter.newArray(vm, type, list.size());
      for (int i = 0; i < list.size(); i++)
        Interpreter.arrayPut(vm, array, i, materialize(vm, list.get(i), type.substring(1)));
      return array;
    }
    if (value instanceof Annotation annotation) return annotation.peer();
    if (value instanceof DexFile.FieldRef field) return vm.get(field, null);
    return value;
  }

  private Annotation decode(DexFile f, DexFile.Cursor c, String type) {
    Map<String, Object> values = new LinkedHashMap<>();
    for (int n = c.uleb(); n > 0; n--) values.put(f.string(c.uleb()), value(f, c));
    return new Annotation(type, values);
  }

  private Object value(DexFile f, DexFile.Cursor c) {
    int header = c.u1(), tag = header & 31;
    if (tag == 28) {
      List<Object> elements = new ArrayList<>();
      for (int n = c.uleb(); n > 0; n--) elements.add(value(f, c));
      return elements;
    }
    if (tag == 29) return decode(f, c, f.type(c.uleb()));
    if (tag == 30) return null;
    if (tag == 31) return header >>> 5;
    int width = 1 + (header >>> 5), shift = 64 - width * 8;
    long bits = 0;
    for (int i = 0; i < width; i++) bits |= (long) c.u1() << (i * 8);
    return switch (tag) {
      case 0, 2, 4 -> (int) (bits << shift >> shift);
      case 3 -> (int) bits;
      case 6 -> bits << shift >> shift;
      case 16 -> (int) (bits << (shift - 32));
      case 17 -> bits << shift;
      case 23 -> f.string((int) bits).intern();
      case 24 -> vm.classObject(f.type((int) bits));
      case 25, 27 -> f.field((int) bits);
      case 26 -> f.method((int) bits);
      default -> throw new UnsupportedOperationException("annotation value " + tag);
    };
  }

  private Map<String, Annotation> annotations(String type, int visibility, String filter) {
    DexFile f = vm.declaringDex(type);
    if (f == null) return Map.of();
    int index = f.classDefIndex(type.substring(1, type.length() - 1));
    int dir = f.i32(f.classDefOffset(index) + 20);
    if (dir == 0) return Map.of();
    return annotations(f, f.i32(dir), visibility, filter);
  }

  private Map<String, Annotation> annotations(DexFile f, int set, int visibility, String filter) {
    if (set == 0) return Map.of();
    Map<String, Annotation> out = new LinkedHashMap<>();
    for (int i = 0; i < f.i32(set); i++) {
      DexFile.Cursor c = f.new Cursor(f.i32(set + 4 + i * 4));
      if (c.u1() != visibility) continue;
      String name = f.type(c.uleb());
      if (filter == null || name.equals(filter)) out.put(name, decode(f, c, name));
    }
    return out;
  }

  Obj memberAnnotation(String owner, boolean field, String name, String descriptor, Type annotation) {
    DexFile f = vm.declaringDex(owner);
    if (f == null) return null;
    int def = f.classDefIndex(owner.substring(1, owner.length() - 1));
    int dir = f.i32(f.classDefOffset(def) + 20);
    if (dir == 0) return null;
    int nFields = f.i32(dir + 4), count = field ? nFields : f.i32(dir + 8);
    int entries = dir + 16 + (field ? 0 : 8 * nFields);
    for (int i = 0; i < count; i++) {
      int entry = entries + i * 8;
      int id = f.i32(entry);
      if (field) {
        DexFile.FieldRef ref = f.field(id);
        if (!ref.name().equals(name) || !ref.type().equals(descriptor)) continue;
      } else {
        DexFile.MethodRef ref = f.method(id);
        if (!ref.name().equals(name) || !ref.descriptor().equals(descriptor)) continue;
      }
      String type = annotation.descriptor();
      Annotation value = annotations(f, f.i32(entry + 4), 1, type).get(type);
      return value == null ? null : value.peer();
    }
    return null;
  }

  private Annotation system(String type, String name) {
    String filter = SYSTEM + name + ";";
    return annotations(type, 2, filter).get(filter);
  }

  private Object systemValue(String type, String name) {
    Annotation item = system(type, name);
    return item == null ? null : item.values.get("value");
  }

  private Map<String, Annotation> runtime(String type, boolean inherited) {
    var all = new LinkedHashMap<>(annotations(type, 1, null));
    if (inherited) {
      for (String parent = vm.superType(type); parent != null; parent = vm.superType(parent)) {
        for (Annotation candidate : annotations(parent, 1, null).values())
          if (!annotations(candidate.type, 1, "Ljava/lang/annotation/Inherited;").isEmpty())
            all.putIfAbsent(candidate.type, candidate);
      }
    }
    return all;
  }

  private String displayName(String d, String key, String binaryName) {
    if (d.startsWith("[")) {
      Object element = vm.call(vm.classObject(d.substring(1)), key.substring(0, key.indexOf('(')), "()Ljava/lang/String;");
      return element == null ? null : element + "[]";
    }
    if (key.startsWith("getTypeName")) return binaryName;
    Annotation inner = system(d, "InnerClass");
    if (key.startsWith("getSimpleName")) {
      if (inner != null) return Objects.toString(inner.values.get("name"), "");
      int offset = binaryName.lastIndexOf('.');
      if (d.startsWith("Ljava/")) offset = Math.max(offset, binaryName.lastIndexOf('$'));
      return binaryName.substring(offset + 1);
    }
    if (inner == null) return binaryName;
    if (inner.values.get("name") == null || system(d, "EnclosingMethod") != null) return null;
    Object parent = systemValue(d, "EnclosingClass");
    if (parent == null) return binaryName;
    String canonical = (String) vm.call(parent, "getCanonicalName", "()Ljava/lang/String;");
    return canonical == null ? null : canonical + "." + inner.values.get("name");
  }

  Object classMethod(Type type, String key, Object[] args) {
    String d = type.descriptor();
    DexFile f = vm.declaringDex(d);
    int index = f == null ? -1 : f.classDefIndex(d.substring(1, d.length() - 1));
    int flags = f == null ? Core.modifiers(d) : f.classAccess(index);
    String name = (String) vm.call(type, "getName", "()Ljava/lang/String;");
    switch (key) {
      case "getPackage()Ljava/lang/Package;":
        if (!d.startsWith("L")) return null;
        return packages.computeIfAbsent(name.substring(0, Math.max(0, name.lastIndexOf('.'))), pkg -> {
          Obj value = new Obj("Ljava/lang/Package;");
          value.data = new GuestPackage(pkg);
          return value;
        });
      case "getPackageName()Ljava/lang/String;":
        if (d.length() == 1) return "java.lang";
        if (d.startsWith("[")) return vm.call(vm.classObject(d.substring(1)), "getPackageName", "()Ljava/lang/String;");
        return name.substring(0, Math.max(0, name.lastIndexOf('.')));
      case "getClassLoader()Ljava/lang/ClassLoader;":
        if (d.startsWith("[")) return vm.call(vm.classObject(d.substring(1)), "getClassLoader", "()Ljava/lang/ClassLoader;");
        return f == null ? null : loader;
      case "getGenericSuperclass()Ljava/lang/reflect/Type;": return genericParent(d);
      case "getInterfaces()[Ljava/lang/Class;":
        String[] interfaces = f == null ? Core.interfaces(d) : f.interfacesOf(index);
        Object[] types = new Object[interfaces.length];
        for (int i = 0; i < types.length; i++) types[i] = vm.classObject(f == null ? interfaces[i] : "L" + interfaces[i] + ";");
        vm.registerArray(types, "[Ljava/lang/Class;");
        return types;
      case "getDeclaredClasses()[Ljava/lang/Class;":
        Object classes = systemValue(d, "MemberClasses");
        return materialize(vm, classes == null ? List.of() : classes, "[Ljava/lang/Class;");
      case "cast(Ljava/lang/Object;)Ljava/lang/Object;":
        if (args[0] == null || vm.isInstance(args[0], d)) return args[0];
        throw new Vm.Thrown(new ClassCastException(vm.type(args[0]) + " cannot be cast to " + d));
      case "asSubclass(Ljava/lang/Class;)Ljava/lang/Class;":
        if (vm.assignable(d, ((Type) args[0]).descriptor())) return type;
        throw new Vm.Thrown(new ClassCastException(d));
      case "isInterface()Z": return Modifier.isInterface(flags) ? 1 : 0;
      case "isSynthetic()Z": return (flags & 0x1000) != 0 ? 1 : 0;
      case "isAnnotation()Z": return (flags & 0x2000) != 0 ? 1 : 0;
      case "getModifiers()I":
        // class_def omits nested-class visibility and static membership.
        // D8 records the Java modifiers on the InnerClass annotation.
        Annotation nested = system(d, "InnerClass");
        return nested == null ? flags : nested.values.getOrDefault("accessFlags", flags);
      case "toString()Ljava/lang/String;": return d.length() == 1 ? name : (Modifier.isInterface(flags) ? "interface " : "class ") + name;
      case "equals(Ljava/lang/Object;)Z": return type == args[0] ? 1 : 0;
      case "hashCode()I": return System.identityHashCode(type);
      case "getDeclaredAnnotations()[Ljava/lang/annotation/Annotation;":
      case "getAnnotations()[Ljava/lang/annotation/Annotation;":
        Object[] result = runtime(d, key.startsWith("getAnnotations")).values().stream().map(Annotation::peer).toArray();
        vm.registerArray(result, "[" + ANNOTATION);
        return result;
      case "isAnnotationPresent(Ljava/lang/Class;)Z":
      case "getAnnotation(Ljava/lang/Class;)Ljava/lang/annotation/Annotation;":
      case "getDeclaredAnnotation(Ljava/lang/Class;)Ljava/lang/annotation/Annotation;":
        Annotation annotation = runtime(d, !key.startsWith("getDeclared")).get(((Type) args[0]).descriptor());
        if (key.startsWith("isAnnotation")) return annotation == null ? 0 : 1;
        return annotation == null ? null : annotation.peer();
      case "getEnclosingMethod()Ljava/lang/reflect/Method;":
      case "getEnclosingConstructor()Ljava/lang/reflect/Constructor;":
        if (!(systemValue(d, "EnclosingMethod") instanceof DexFile.MethodRef method)
            || key.startsWith("getEnclosingConstructor") != method.name().equals("<init>")) return null;
        DexFile enclosing = vm.declaringDex(method.owner());
        if (enclosing == null) return null;
        int parent = enclosing.classDefIndex(method.ownerInternal());
        return new GuestMember(method, null, enclosing.methodAccess(parent, method.name(), method.descriptor())).peer();
      case "getDeclaringClass()Ljava/lang/Class;": return systemValue(d, "EnclosingClass");
      case "getEnclosingClass()Ljava/lang/Class;":
        if (systemValue(d, "EnclosingMethod") instanceof DexFile.MethodRef m) return vm.classObject(m.owner());
        return systemValue(d, "EnclosingClass");
      case "isLocalClass()Z":
        return system(d, "EnclosingMethod") != null && (int) classMethod(type, "isAnonymousClass()Z", null) == 0 ? 1 : 0;
      case "isMemberClass()Z": return systemValue(d, "EnclosingClass") != null ? 1 : 0;
      case "isAnonymousClass()Z":
        Annotation inner = system(d, "InnerClass");
        return inner != null && inner.values.get("name") == null ? 1 : 0;
      case "getSimpleName()Ljava/lang/String;", "getCanonicalName()Ljava/lang/String;", "getTypeName()Ljava/lang/String;":
        return displayName(d, key, name);
      default:
        if (key.matches("get(Declared)?(Field|Method|Constructor)s?\\(.*")) return GuestMember.lookup(vm, d, key, args);
        throw new UnsupportedOperationException("Ljava/lang/Class;." + key);
    }
  }
}
