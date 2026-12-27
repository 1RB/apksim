package dev.apksim.art;

import dev.apksim.art.Vm.Obj;
import java.util.*;

/** Guest-only notification state. No OS notification, sound or external action is posted. */
final class GuestNotifications {
  static final String MANAGER = "Landroid/app/NotificationManager;";
  static final String CHANNEL = "Landroid/app/NotificationChannel;";
  static final String NOTIFICATION = "Landroid/app/Notification;";
  private record Key(String tag, int id) {}
  private final Map<Key, Obj> active = new HashMap<>();
  private final Map<String, Obj> channels = new LinkedHashMap<>();

  static final class Channel {
    final String id;
    final int importance;
    Object name, sound, attributes;
    long[] vibration;
    boolean vibrate, lights;
    int lightColor;

    Channel(String id, Object name, int importance) {
      this.id = Objects.requireNonNull(id);
      this.name = name;
      this.importance = importance;
    }

    Object invoke(String method, Object[] args) {
      switch (method) {
        case "getId()Ljava/lang/String;" -> { return id; }
        case "getName()Ljava/lang/CharSequence;" -> { return name; }
        case "getImportance()I" -> { return importance; }
        case "setName(Ljava/lang/CharSequence;)V" -> name = args[0];
        case "enableVibration(Z)V" -> vibrate = (int) args[0] != 0;
        case "shouldVibrate()Z" -> { return vibrate ? 1 : 0; }
        case "enableLights(Z)V" -> lights = (int) args[0] != 0;
        case "shouldShowLights()Z" -> { return lights ? 1 : 0; }
        case "setLightColor(I)V" -> lightColor = (int) args[0];
        case "getLightColor()I" -> { return lightColor; }
        case "setSound(Landroid/net/Uri;Landroid/media/AudioAttributes;)V" -> {
          sound = args[0];
          attributes = args[1];
        }
        case "getSound()Landroid/net/Uri;" -> { return sound; }
        case "getAudioAttributes()Landroid/media/AudioAttributes;" -> { return attributes; }
        case "setVibrationPattern([J)V" -> {
          vibration = args[0] == null ? null : ((long[]) args[0]).clone();
          vibrate = vibration != null && vibration.length > 0;
        }
        case "getVibrationPattern()[J" -> { return vibration == null ? null : vibration.clone(); }
        // No notification policy access in the guest.
        case "setBypassDnd(Z)V" -> {}
        case "canBypassDnd()Z" -> { return 0; }
        default -> throw new UnsupportedOperationException(CHANNEL + "." + method);
      }
      return null;
    }
  }

  synchronized Object invoke(AndroidContext context, Obj self, String method, Object[] args) {
    if (self.type.equals(CHANNEL)) {
      if (method.equals("<init>(Ljava/lang/String;Ljava/lang/CharSequence;I)V")) {
        self.data = new Channel((String) args[0], args[1], (int) args[2]);
        return null;
      }
      return ((Channel) self.data).invoke(method, args);
    }
    boolean allowed = context.permission(AndroidContext.NOTIFY) == 0;
    switch (method) {
      case "areNotificationsEnabled()Z" -> { return allowed ? 1 : 0; }
      case "canUseFullScreenIntent()Z", "isNotificationPolicyAccessGranted()Z" -> { return 0; }
      case "createNotificationChannel(" + CHANNEL + ")V" -> {
        Obj peer = (Obj) args[0];
        Channel channel = (Channel) peer.data;
        Obj old = channels.putIfAbsent(channel.id, peer);
        if (old != null) ((Channel) old.data).name = channel.name;
      }
      case "getNotificationChannel(Ljava/lang/String;)" + CHANNEL -> { return channels.get(args[0]); }
      case "getNotificationChannels()Ljava/util/List;" -> { return new ArrayList<>(channels.values()); }
      case "deleteNotificationChannel(Ljava/lang/String;)V" -> channels.remove(args[0]);
      case "notify(I" + NOTIFICATION + ")V", "notify(Ljava/lang/String;I" + NOTIFICATION + ")V" -> {
        if (allowed) {
          int offset = args.length - 2;
          active.put(new Key(offset == 0 ? null : (String) args[0], (int) args[offset]), (Obj) args[offset + 1]);
        }
      }
      case "cancel(I)V", "cancel(Ljava/lang/String;I)V" ->
          active.remove(new Key(args.length == 1 ? null : (String) args[0], (int) args[args.length - 1]));
      case "cancelAll()V" -> active.clear();
      default -> throw new UnsupportedOperationException(MANAGER + "." + method);
    }
    return null;
  }
}
