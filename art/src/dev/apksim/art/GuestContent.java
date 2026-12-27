package dev.apksim.art;

import dev.apksim.art.Vm.Obj;
import java.net.URI;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

/** Per-VM content notifications. No queries or subscriptions are sent to the host. */
final class GuestContent {
  static final String RESOLVER = "Landroid/content/ContentResolver;";
  static final String OBSERVER = "Landroid/database/ContentObserver;";
  static final String MEDIA = "Landroid/provider/MediaStore$";
  private static final String CHANGE = "(Z" + Extras.URI_TYPE + ")V";

  final GuestJobs jobs = new GuestJobs();
  private final Map<String, Obj> constants = new HashMap<>();
  record Registration(URI address, boolean descendants, Obj observer) {
    boolean matches(URI uri) {
      if (!Objects.equals(uri.getAuthority(), address.getAuthority())) return false;
      String target = uri.getRawPath(), path = address.getRawPath();
      return path.equals(target) || path.startsWith(target + "/") || descendants && target.startsWith(path + "/");
    }
  }
  private final CopyOnWriteArrayList<Registration> observers = new CopyOnWriteArrayList<>();

  synchronized Obj uri(String owner, String field) {
    String volume = switch (field) {
      case "EXTERNAL_CONTENT_URI" -> "external";
      case "INTERNAL_CONTENT_URI" -> "internal";
      default -> throw new UnsupportedOperationException(owner + "." + field);
    };
    return constants.computeIfAbsent(owner + field, k -> collection(owner, volume));
  }

  private static Obj collection(String owner, String volume) {
    String path = switch (owner) {
      case MEDIA + "Images$Media;" -> "images/media";
      case MEDIA + "Video$Media;" -> "video/media";
      case MEDIA + "Audio$Media;" -> "audio/media";
      case MEDIA + "Files;" -> "file";
      case MEDIA + "Downloads;" -> "downloads";
      default -> throw new UnsupportedOperationException(owner + " collection");
    };
    if (!volume.matches("[a-z0-9_-]+")) throw new Vm.Thrown(new IllegalArgumentException("volume"));
    return Extras.uri(URI.create("content://media/" + volume + "/" + path));
  }

  private static void dispatch(Vm vm, Obj observer, int self, Obj uri) {
    if (observer.data instanceof Obj handler) {
      Obj task = vm.allocate("Ljava/lang/Runnable;");
      task.data = new Dynamic.Target() {
        public boolean matches(String key) { return key.equals("run()V"); }
        public Object call(Vm vm, String key, Object[] words) {
          return vm.call(observer, "onChange", CHANGE, self, uri);
        }
      };
      vm.framework.loopers.post(handler, task, 0);
    } else vm.call(observer, "onChange", CHANGE, self, uri);
  }

  Object invoke(Vm vm, String owner, String method, Obj self, Object[] a) {
    if (owner.equals(OBSERVER)) {
      switch (method) {
        case "<init>(Landroid/os/Handler;)V" -> self.data = a[0];
        case "dispatchChange" + CHANGE -> dispatch(vm, self, (int) a[0], (Obj) a[1]);
        case "onChange" + CHANGE -> vm.call(self, "onChange", "(Z)V", a[0]);
        case "onChange(Z)V" -> { return null; }
        case "deliverSelfNotifications()Z" -> { return 0; }
        default -> throw new UnsupportedOperationException(owner + "." + method);
      }
    } else if (owner.equals(RESOLVER)) {
      switch (method) {
        case "query(Landroid/net/Uri;[Ljava/lang/String;Landroid/os/Bundle;Landroid/os/CancellationSignal;)Landroid/database/Cursor;",
             "query(Landroid/net/Uri;[Ljava/lang/String;Ljava/lang/String;[Ljava/lang/String;Ljava/lang/String;)Landroid/database/Cursor;" -> {
          return GuestMedia.query(vm, a);
        }
        case "registerContentObserver(" + Extras.URI_TYPE + "Z" + OBSERVER + ")V" ->
            observers.add(new Registration((URI) ((Obj) a[0]).data, (int) a[1] != 0, (Obj) Objects.requireNonNull(a[2])));
        case "unregisterContentObserver(" + OBSERVER + ")V" -> observers.removeIf(r -> r.observer == a[0]);
        case "notifyChange(" + Extras.URI_TYPE + OBSERVER + ")V" -> {
          Obj uri = (Obj) a[0];
          jobs.changed(vm, uri);
          for (Registration r : observers) {
            if (!r.matches((URI) uri.data)) continue;
            boolean same = r.observer == a[1];
            if (!same || (int) vm.call(r.observer, "deliverSelfNotifications", "()Z") != 0)
              dispatch(vm, r.observer, same ? 1 : 0, uri);
          }
        }
        default -> throw new UnsupportedOperationException(owner + "." + method);
      }
    } else if (method.equals("getContentUri(Ljava/lang/String;)" + Extras.URI_TYPE)) {
      return collection(owner, (String) a[0]);
    } else throw new UnsupportedOperationException(owner + "." + method);
    return null;
  }
}
