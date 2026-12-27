package dev.apksim.art;

import dev.apksim.ArtManifest;
import dev.apksim.art.Vm.Obj;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.StringJoiner;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * Android entry points for the interpreter. One instance per app. UI callbacks and input run
 * on the main thread. Each HandlerThread dispatches its own queue through Loopers.
 */
final class Framework {
  private static final String ACTIVITY = "Landroid/app/Activity;";
  private static final String APPLICATION = "Landroid/app/Application;";
  private static final String VIEW = "Landroid/view/View;";
  private static final String IMM = "Landroid/view/inputmethod/InputMethodManager;";
  private static final String EVENT = "Landroid/view/KeyEvent;";
  private static final String INSETS = "Landroid/view/WindowInsets;";
  private static final String CONTROLLER = "Landroid/view/WindowInsetsController;";
  private record Face(String name, int style) {}
  private static final String TYPEFACE = "Landroid/graphics/Typeface;";
  private static final String DIALOG = "Landroid/app/AlertDialog;";
  private static final String BUILDER = "Landroid/app/AlertDialog$Builder;";
  private static final String COMPONENT = "Landroid/content/ComponentName;";
  private static final String FRAME = "Landroid/widget/FrameLayout;";

  static String parent(String type) {
    return switch (type) {
      case Layouts.PARSER -> "Landroid/util/AttributeSet;";
      case Loopers.THREAD -> "Ljava/lang/Thread;";
      case GuestText.BUILDER -> "Landroid/text/Editable;";
      case "Landroid/text/Editable;" -> "Landroid/text/Spannable;";
      case "Landroid/text/Spannable;" -> "Landroid/text/Spanned;";
      case "Landroid/text/Spanned;" -> "Ljava/lang/CharSequence;";
      case "Landroid/window/OnBackAnimationCallback;" -> "Landroid/window/OnBackInvokedCallback;";
      case "Landroid/content/pm/PackageManager$NameNotFoundException;", "Landroid/provider/Settings$SettingNotFoundException;" ->
          "Landroid/util/AndroidException;";
      case "Landroid/content/res/Resources$NotFoundException;", "Landroid/content/ActivityNotFoundException;" -> "Ljava/lang/RuntimeException;";
      case "Landroid/database/sqlite/SQLiteException;" -> "Landroid/database/SQLException;";
      case "Landroid/database/SQLException;" -> "Ljava/lang/RuntimeException;";
      case "Landroid/database/Cursor;", "Landroid/os/ParcelFileDescriptor;" -> "Ljava/io/Closeable;";
      case "Landroid/app/PendingIntent$CanceledException;", "Landroid/system/ErrnoException;", "Landroid/util/AndroidException;" -> "Ljava/lang/Exception;";
      case DIALOG -> "Landroid/app/Dialog;";
      case ACTIVITY -> "Landroid/view/ContextThemeWrapper;";
      case GuestJobs.SERVICE -> "Landroid/app/Service;";
      case APPLICATION, "Landroid/app/Service;", "Landroid/view/ContextThemeWrapper;" -> "Landroid/content/ContextWrapper;";
      case "Landroid/content/ContextWrapper;" -> "Landroid/content/Context;";
      case "Landroid/widget/RelativeLayout;", "Landroid/widget/GridLayout;", "Landroid/widget/Toolbar;",
           "Landroid/widget/LinearLayout;", FRAME -> "Landroid/view/ViewGroup;";
      case "Landroid/widget/ScrollView;", "Landroid/widget/HorizontalScrollView;" -> FRAME;
      case "Landroid/widget/CheckedTextView;", "Landroid/widget/TextClock;", "Landroid/widget/Chronometer;" -> "Landroid/widget/TextView;";
      case "Landroid/widget/SeekBar;", "Landroid/widget/RatingBar;" -> "Landroid/widget/AbsSeekBar;";
      case "Landroid/widget/AbsSeekBar;" -> "Landroid/widget/ProgressBar;";
      case "Landroid/widget/ListView;", "Landroid/widget/GridView;" -> "Landroid/widget/AbsListView;";
      case "Landroid/widget/AbsListView;" -> "Landroid/widget/AdapterView;";
      case "Landroid/widget/AdapterView;" -> "Landroid/view/ViewGroup;";
      case "Landroid/widget/RadioGroup;" -> "Landroid/widget/LinearLayout;";
      case "Landroid/widget/ImageButton;" -> "Landroid/widget/ImageView;";
      case "Landroid/widget/CheckBox;", "Landroid/widget/RadioButton;", "Landroid/widget/Switch;" -> "Landroid/widget/CompoundButton;";
      case "Landroid/widget/CompoundButton;" -> "Landroid/widget/Button;";
      case "Landroid/widget/Space;", "Landroid/widget/ImageView;", "Landroid/view/ViewStub;", "Landroid/widget/ProgressBar;",
           "Landroid/view/ViewGroup;", "Landroid/widget/TextView;", GuestGraphics.TEXTURE, GuestSurface.VIEW -> VIEW;
      case Drawables.RIPPLE -> Drawables.LAYERS;
      case "Landroid/util/FloatProperty;", "Landroid/util/IntProperty;" -> "Landroid/util/Property;";
      case "Landroid/graphics/drawable/DrawableWrapper;", Drawables.LAYERS, Drawables.INSET, Drawables.BITMAP, Drawables.GRADIENT, Drawables.SHAPE, "Landroid/graphics/drawable/ColorDrawable;", "Landroid/graphics/drawable/VectorDrawable;" -> Drawables.BASE;
      case "Landroid/database/sqlite/SQLiteStatement;", "Landroid/database/sqlite/SQLiteQuery;" ->
          "Landroid/database/sqlite/SQLiteProgram;";
      case "Landroid/database/sqlite/SQLiteProgram;", "Landroid/database/sqlite/SQLiteDatabase;" ->
          "Landroid/database/sqlite/SQLiteClosable;";
      case "Landroid/database/sqlite/SQLiteCursor;" -> "Landroid/database/Cursor;";
      case "Landroid/text/TextPaint;" -> "Landroid/graphics/Paint;";
      case Shader.TYPE -> "Landroid/graphics/Shader;";
      case "Landroid/graphics/BlurMaskFilter;" -> "Landroid/graphics/MaskFilter;";
      case "Landroid/view/animation/LinearInterpolator;", "Landroid/view/animation/AccelerateInterpolator;",
           "Landroid/view/animation/DecelerateInterpolator;", "Landroid/view/animation/AccelerateDecelerateInterpolator;",
           "Landroid/view/animation/PathInterpolator;" -> "Landroid/view/animation/BaseInterpolator;";
      case "Landroid/view/animation/BaseInterpolator;" -> "Landroid/view/animation/Interpolator;";
      case "Landroid/view/animation/Interpolator;" -> "Landroid/animation/TimeInterpolator;";
      case "Landroid/animation/ObjectAnimator;" -> "Landroid/animation/ValueAnimator;";
      case AnimationSets.SET, "Landroid/animation/ValueAnimator;" -> "Landroid/animation/Animator;";
      case "Landroid/widget/EditText;", "Landroid/widget/Button;" -> "Landroid/widget/TextView;";
      case "Landroid/widget/AutoCompleteTextView;" -> "Landroid/widget/EditText;";
      case "Landroid/widget/LinearLayout$LayoutParams;", "Landroid/widget/RelativeLayout$LayoutParams;", "Landroid/widget/FrameLayout$LayoutParams;" ->
          "Landroid/view/ViewGroup$MarginLayoutParams;";
      case "Landroid/view/ViewGroup$MarginLayoutParams;" -> "Landroid/view/ViewGroup$LayoutParams;";
      default -> type.startsWith("Landroid/") ? "Ljava/lang/Object;" : null;
    };
  }

  private final class Screen {
    final Obj activity;
    final Lifecycle lifecycle;
    Obj base;
    final View decor;
    final Obj window = vm.allocate("Landroid/view/Window;");
    Obj intent;
    Obj attributes = vm.allocate("Landroid/view/WindowManager$LayoutParams;");
    final Obj controller = vm.allocate(CONTROLLER);
    Obj backDispatcher, component, taskDescription;
    Object callback, title;
    int label;
    String parentActivity;
    final List<BackCallback> backCallbacks = new ArrayList<>();
    int statusBarColor, navigationBarColor, navigationDivider, appearance, theme;
    boolean decorFits, statusContrast, navigationContrast;
    View focus;
    Alert alert;
    String[] permissionRequest;
    int permissionCode;
    int request = -1, result;
    Obj resultData;
    Object retained;
    boolean finishing, started, resumed, recreate, windowFocused;

    void windowFocus(boolean value) {
      if (windowFocused == value) return;
      windowFocused = value;
      if (!finishing) vm.call(activity, "onWindowFocusChanged", "(Z)V", bit(value));
    }

    void finish() {
      if (finishing) return;
      resultData = Extras.copy(resultData);
      finishing = true;
      closing.add(this);
    }

    Screen(Obj activity, Obj intent) {
      this.activity = activity;
      callback = activity;
      if (manifest != null) {
        ArtManifest.Info info = manifest.component(false, name());
        if (info != null) {
          theme = info.theme();
          label = info.label();
          parentActivity = info.parentActivityName();
        }
        if (label == 0 && manifest.appInfo() != null) label = manifest.appInfo().label();
        if (theme == 0 && manifest.appInfo() != null) theme = manifest.appInfo().theme();
      }
      Themes.set(activity, theme);
      lifecycle = new Lifecycle(vm, activity, applicationCallbacks);
      this.intent = intent;
      decor = new View(vm.allocate(FRAME), FRAME, activity);
      decor.id = 0x01020002; // android.R.id.content until a delegate installs its own content parent
      activity.data = window.data = this;
    }

    String name() {
      return activity.type.substring(1, activity.type.length() - 1).replace('/', '.');
    }

    void focus(View next) {
      if (focus == next) return;
      View old = focus;
      focus = next;
      dirty = true;
      if (old != null && old.onFocus != null) vm.call(old.onFocus, "onFocusChange", "(Landroid/view/View;Z)V", old.peer, 0);
      if (next != null && next.onFocus != null) vm.call(next.onFocus, "onFocusChange", "(Landroid/view/View;Z)V", next.peer, 1);
    }
  }

  /** A modal alert belongs to the activity of its context, including while that activity is stopped. */
  private final class Alert {
    final Screen screen;
    final View overlay;
    final Obj window = vm.allocate("Landroid/view/Window;");
    final View title, message;
    Runnable cancel;
    Obj dialog, context, background;
    Object callback, onCancel, onDismiss, onKey;
    boolean created, cancelable = true, outside;
    int features;
    View content;
    int flags;

    Alert(Screen screen) {
      this.screen = screen;
      context = screen.activity;
      window.data = this;
      overlay = new View(vm.allocate("Landroid/widget/LinearLayout;"), "Landroid/widget/LinearLayout;", screen.activity);
      overlay.vertical = true;
      overlay.gravity = 17;
      overlay.background = 0x80000000;
      title = line(36);
      message = line(28);
    }

    private View line(int size) {
      View v = new View(vm.allocate("Landroid/widget/TextView;"), "Landroid/widget/TextView;", screen.activity);
      v.textSize = size;
      v.background = 0xffffffff;
      v.padLeft = v.padTop = v.padBottom = 20;
      overlay.add(v, new View.Params(width * 4 / 5, -2, 0));
      return v;
    }

    void show() {
      if (screen.alert == this) return;
      if (screen.alert != null) throw new UnsupportedOperationException("multiple alerts");
      if (dialog != null) {
        if (!created) {
          created = true;
          vm.call(dialog, "onCreate", "(Landroid/os/Bundle;)V", (Object) null);
        }
        vm.call(dialog, "onStart", "()V");
      }
      screen.alert = this;
      screen.decor.add(overlay, null);
      // A newly attached modal takes focus. The UI turn below reconciles its visibility with the
      // owner's activity, even if a different looper added the window after the owner's onStop.
      dirty = true;
      modalAttached = true;
      vm.wakeMain();
    }

    void dismiss() {
      if (screen.alert != this) return;
      screen.decor.children.remove(overlay);
      overlay.parent = null;
      screen.alert = null;
      if (dialog != null) {
        vm.call(dialog, "onStop", "()V");
        if (onDismiss != null) vm.call(onDismiss, "onDismiss", "(Landroid/content/DialogInterface;)V", dialog);
      }
      if (screen.resumed) screen.windowFocus(true);
      dirty = true;
    }

    Object invoke(Obj self, String method, Object[] args) {
      switch (method) {
        case "setTitle(Ljava/lang/CharSequence;)V" -> { title.text = text(args[0]); return null; }
        case "setTitle(I)V" -> { title.text = vm.resources.text((int) args[0]); return null; }
        case "setTitle(Ljava/lang/CharSequence;)Landroid/app/AlertDialog$Builder;" -> title.text = text(args[0]);
        case "setMessage(Ljava/lang/CharSequence;)Landroid/app/AlertDialog$Builder;" -> message.text = text(args[0]);
        case "getWindow()Landroid/view/Window;" -> { return window; }
        case "getContext()Landroid/content/Context;" -> { return context; }
        case "getCallback()Landroid/view/Window$Callback;" -> { return callback; }
        case "setCallback(Landroid/view/Window$Callback;)V" -> callback = args[0];
        case "isShowing()Z" -> { return bit(screen.alert == this); }
        case "setCancelable(Z)V" -> cancelable = (int) args[0] != 0;
        case "setCanceledOnTouchOutside(Z)V" -> { outside = (int) args[0] != 0; if (outside) cancelable = true; }
        case "setOnCancelListener(Landroid/content/DialogInterface$OnCancelListener;)V" -> onCancel = args[0];
        case "setOnDismissListener(Landroid/content/DialogInterface$OnDismissListener;)V" -> onDismiss = args[0];
        case "setOnKeyListener(Landroid/content/DialogInterface$OnKeyListener;)V" -> onKey = args[0];
        case "onCreate(Landroid/os/Bundle;)V", "onStart()V", "onStop()V", "onContentChanged()V" -> { return null; }
        case "getOnBackInvokedDispatcher()Landroid/window/OnBackInvokedDispatcher;" -> {
          return vm.call(screen.activity, "getOnBackInvokedDispatcher", "()Landroid/window/OnBackInvokedDispatcher;");
        }
        case "requestWindowFeature(I)Z", "requestFeature(I)Z" -> { features |= 1 << (int) args[0]; return 1; }
        case "hasFeature(I)Z" -> { return bit((features & 1 << (int) args[0]) != 0); }
        case "setFlags(II)V" -> flags = (flags & ~(int) args[1]) | ((int) args[0] & (int) args[1]);
        case "setBackgroundDrawable(Landroid/graphics/drawable/Drawable;)V" -> {
          background = (Obj) args[0];
          if (content != null) content.backgroundDrawable = background;
        }
        case "findViewById(I)Landroid/view/View;" -> {
          View result = overlay.find((int) args[0]);
          return result == null ? null : result.peer;
        }
        case "cancel()V" -> {
          if (onCancel != null) vm.call(onCancel, "onCancel", "(Landroid/content/DialogInterface;)V", dialog);
          dismiss();
        }
        case "getDecorView()Landroid/view/View;" -> { return overlay.peer; }
        case "setContentView(Landroid/view/View;)V" -> {
          for (View child : overlay.children) child.parent = null;
          overlay.children.clear();
          content = view(args[0]);
          if (content.background == 0) content.background = 0xffffffff;
          if (background != null) content.backgroundDrawable = background;
          overlay.add(content, new View.Params(dialog == null ? -2 : width * 9 / 10, -2, 0));
        }
        case "setLayout(II)V" -> {
          if (content == null) throw unsupported(self.type, method);
          content.sizeW = (int) args[0];
          content.sizeH = (int) args[1];
        }
        case "setGravity(I)V" -> overlay.gravity = (int) args[0];
        case "setWindowAnimations(I)V" -> {
          if ((int) args[0] != 0) throw unsupported(self.type, method);
        }
        case "addFlags(I)V" -> flags |= (int) args[0];
        case "dismiss()V" -> dismiss();
        case "show()V" -> show();
        case "create()Landroid/app/AlertDialog;", "show()Landroid/app/AlertDialog;" -> {
          Obj dialog = vm.allocate(DIALOG);
          dialog.data = this;
          if (method.startsWith("show")) show();
          return dialog;
        }
        default -> throw unsupported(self.type, method);
      }
      return self;
    }
  }

  private record Component(String pkg, String name) implements Dynamic.Target {
    public boolean matches(String key) {
      return switch (key) {
        case "getPackageName()Ljava/lang/String;", "getClassName()Ljava/lang/String;",
            "getShortClassName()Ljava/lang/String;", "flattenToString()Ljava/lang/String;",
            "flattenToShortString()Ljava/lang/String;" -> true;
        default -> false;
      };
    }
    public Object call(Vm vm, String key, Object[] words) {
      String shortName = name.startsWith(pkg + ".") ? name.substring(pkg.length()) : name;
      return switch (key) {
        case "getPackageName()Ljava/lang/String;" -> pkg;
        case "getClassName()Ljava/lang/String;" -> name;
        case "getShortClassName()Ljava/lang/String;" -> shortName;
        case "flattenToString()Ljava/lang/String;" -> pkg + "/" + name;
        default -> pkg + "/" + shortName;
      };
    }
  }

  private record Key(int code, int action) {}
  private record Start(Obj intent, int request) {}
  private final ArrayDeque<Start> pending = new ArrayDeque<>();
  private final ArrayDeque<Screen> closing = new ArrayDeque<>();
  final Loopers loopers;
  private final FrameCallbacks frameCallbacks = new FrameCallbacks();
  final GuestGraphics graphics;
  void invalidate() { dirty = true; }
  private final java.util.concurrent.atomic.AtomicBoolean posted = new java.util.concurrent.atomic.AtomicBoolean();
  void surfacePosted() {
    if (!posted.getAndSet(true)) vm.wakeup.run();
  }
  final Database database = new Database();
  final Compose compose;
  private final ArrayDeque<Screen> stack = new ArrayDeque<>();
  private final Vm vm;
  final AndroidContext context;
  ArtManifest manifest;
  private Object app;
  private final List<Object> applicationCallbacks = new ArrayList<>();
  boolean tv;
  int width = 822, height = 1782;
  private boolean dirty, ime, soft, logs = true;
  private int frames;
  private final AtomicInteger nextViewId = new AtomicInteger(1);
  private volatile boolean modalAttached;

  Framework(Vm vm, String packageName) {
    this.vm = vm;
    loopers = new Loopers(vm);
    graphics = new GuestGraphics(vm);
    compose = new Compose(vm);
    context = new AndroidContext(vm, packageName);
  }

  void device(String name) {
    if (!name.equals("phone") && !name.equals("tv")) throw new IllegalArgumentException("ART supports --device phone or tv");
    tv = name.equals("tv");
    width = tv ? 1920 : 822;
    height = tv ? 1080 : 1782;
  }

  void application(String descriptor) {
    app = vm.construct(descriptor == null ? APPLICATION : descriptor);
    Obj base = vm.allocate("Landroid/content/Context;");
    if (manifest != null && manifest.appInfo() != null) {
      Themes.set(base, manifest.appInfo().theme());
      Themes.set((Obj) app, manifest.appInfo().theme());
    }
    vm.call(app, "attachBaseContext", "(Landroid/content/Context;)V", base);
    vm.call(app, "onCreate", "()V");
  }

  void launch(String descriptor) {
    launch(descriptor, java.util.Map.of());
  }

  void launch(String descriptor, java.util.Map<String, Boolean> flags) {
    if (app == null) application(null);
    Obj intent = vm.allocate(Extras.INTENT);
    intent.data = new Extras(descriptor);
    flags.forEach((key, value) -> vm.call(intent, "putExtra", "(Ljava/lang/String;Z)Landroid/content/Intent;", key, bit(value)));
    start(new Start(intent, -1), null, null);
    tick();
  }

  private void pause(Screen s) {
    if (s.resumed) {
      s.windowFocus(false);
      s.lifecycle.run("Pause", null);
      s.resumed = false;
    }
  }

  private void stop(Screen s) {
    if (s.started) {
      s.lifecycle.run("Stop", null);
      s.started = false;
    }
  }

  private void resume(Screen s) {
    if (!s.finishing) {
      s.lifecycle.run("Resume", null);
      s.resumed = true;
      s.windowFocus(s.alert == null);
    }
  }

  // Never start an activity reentrantly inside onCreate or a click listener.
  private void start(Start launch, Obj saved, Object retained) {
    String target = ((Extras) launch.intent.data).target;
    if (target == null) {
      Extras.Filter filter = ((Extras) launch.intent.data).filter();
      String permission = switch (String.valueOf(filter.action())) {
        case "android.settings.REQUEST_MANAGE_MEDIA" -> AndroidContext.MANAGE_MEDIA;
        case "android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION" -> AndroidContext.MANAGE_FILES;
        default -> null;
      };
      if (permission == null || !java.net.URI.create("package:" + context.pkg).equals(filter.data()))
        throw new UnsupportedOperationException("Activity requires an explicit Intent: " + filter.action());
      Screen caller = stack.element();
      // The requesting dialog may have queued its own dismissal on this looper.
      loopers.postMain(() -> specialAccess(caller, permission, launch.request));
      return;
    }
    target = context.activity(target);
    Screen old = saved == null ? stack.peek() : null;
    if (old != null) pause(old);
    Obj activity = vm.construct(target);
    if (!vm.isInstance(activity, ACTIVITY)) throw new IllegalArgumentException("Not an Activity: " + target);
    Screen screen = new Screen(activity, launch.intent);
    screen.request = launch.request;
    screen.retained = retained;
    stack.push(screen);
    vm.call(activity, "attachBaseContext", "(Landroid/content/Context;)V", vm.allocate("Landroid/content/Context;"));
    screen.lifecycle.run("Create", saved);
    if (!screen.finishing) {
      screen.lifecycle.run("Start", null);
      screen.started = true;
      if (saved != null) vm.call(activity, "onRestoreInstanceState", "(Landroid/os/Bundle;)V", saved);
      resume(screen);
    }
    if (old != null && !screen.finishing && (manifest == null || !manifest.dialog(target))) stop(old);
    dirty = true;
    if (tv && screen.focus == null) navigate(61, false);
  }

  private void recreate() {
    Screen screen = stack.element();
    pause(screen);
    stop(screen);
    Obj saved = vm.construct(Extras.BUNDLE);
    screen.lifecycle.run("SaveInstanceState", saved);
    var composition = compose.snapshot(screen.activity);
    Object retained = vm.call(screen.activity, "onRetainNonConfigurationInstance", "()Ljava/lang/Object;");
    attachment(screen.decor, false);
    screen.lifecycle.run("Destroy", null);
    compose.dispose(screen.activity);
    stack.pop();
    start(new Start(screen.intent, screen.request), saved, retained);
    compose.restore(stack.element().activity, composition);
  }

  private void destroy(Screen screen) {
    boolean foreground = stack.peek() == screen;
    pause(screen);
    attachment(screen.decor, false);
    stack.remove(screen);
    if (foreground) {
      ime = false;
      Screen next = stack.peek();
      if (next != null && !next.finishing) {
        if (!next.started) {
          vm.call(next.activity, "onRestart", "()V");
          next.lifecycle.run("Start", null);
          next.started = true;
        }
        if (screen.request >= 0 && !compose.result(next.activity, screen.request, screen.result, screen.resultData))
          vm.call(next.activity, "onActivityResult", "(IILandroid/content/Intent;)V", screen.request, screen.result, screen.resultData);
        resume(next);
      }
      dirty = true;
    }
    stop(screen);
    screen.lifecycle.run("Destroy", null);
    compose.dispose(screen.activity);
  }

  boolean finished() { return stack.isEmpty(); }
  int frames() { return frames; }

  BufferedImage render() {
    Screen screen = stack.element();
    return screen.decor.render(screen.focus);
  }

  void content(Obj activity, View root) {
    Screen screen = (Screen) activity.data;
    Object key = screen.focus == null ? null : screen.focus.focusKey;
    invoke(ACTIVITY, "setContentView", "(Landroid/view/View;)V", activity, new Object[] {root.peer});
    if (key != null) {
      for (View v : root.visible()) {
        if (key.equals(v.focusKey)) { screen.focus(v); break; }
      }
      if (screen.focus == null) ime = false;
    }
  }

  int imeInset() { return ime ? height / 3 : 0; }

  private static final String TEXT_CLOCK = "Landroid/widget/TextClock;";
  private final List<View> clocks = new ArrayList<>();
  private long nextSecond;
  private final java.util.Set<View> scrollFrames = java.util.concurrent.ConcurrentHashMap.newKeySet();
  private long nextScroll;

  private boolean refreshClock(View v, long time) {
    View.TextState state = v.textState();
    Locale locale = vm.resources.locale();
    var formatter = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT, locale);
    boolean h24 = formatter instanceof java.text.SimpleDateFormat f && f.toPattern().matches(".*[Hk].*");
    String pattern = h24 ? state.clock24 : state.clock12;
    if (pattern == null) pattern = h24 ? state.clock12 : state.clock24;
    if (pattern != null) {
      try { formatter = new java.text.SimpleDateFormat(pattern, locale); }
      catch (IllegalArgumentException unsupported) { /* fall back to the system time pattern */ }
    }
    if (state.zone != null) formatter.setTimeZone(java.util.TimeZone.getTimeZone(state.zone));
    String value = formatter.format(new java.util.Date(time));
    if (v.text.equals(value)) return false;
    v.change(value);
    return true;
  }

  long nextDelay() {
    if (compose.pending()) return 0;
    if (dirty || modalAttached || !pending.isEmpty() || !closing.isEmpty() || !finished() && stack.element().recreate) return 0;
    long delay = Math.min(graphics.delay(now()), Math.min(loopers.delay(now()), compose.effects.delay()));
    if (!scrollFrames.isEmpty()) delay = Math.min(delay, Math.max(0, nextScroll - now()));
    return clocks.isEmpty() ? delay : Math.min(delay, Math.max(0, nextSecond - System.currentTimeMillis()));
  }

  void tick() {
    if (posted.getAndSet(false)) dirty = true;
    if (!scrollFrames.isEmpty() && now() >= nextScroll) {
      nextScroll = now() + 16;
      for (View view : List.copyOf(scrollFrames)) {
        scrollFrames.remove(view);
        if (view.attached) vm.call(view.peer, "computeScroll", "()V");
      }
    }
    if (!clocks.isEmpty()) {
      long now = System.currentTimeMillis();
      if (now >= nextSecond || now + 1000 < nextSecond) {
        nextSecond = now - now % 1000 + 1000;
        for (View v : List.copyOf(clocks)) dirty |= refreshClock(v, now);
      }
    }
    // Bound a turn so a runnable that reposts itself cannot starve control.
    for (int i = 0; i < 64 && !finished(); i++) {
      if (modalAttached) {
        modalAttached = false;
        Screen top = stack.element();
        if (top.alert == null || (top.alert.flags & 8) == 0) top.windowFocus(false);
        if (top.resumed && top.alert == null) top.windowFocus(true);
      } else if (!pending.isEmpty()) start(pending.remove(), null, null);
      else if (!closing.isEmpty()) destroy(closing.remove());
      else if (stack.element().recreate) recreate();
      else if (!compose.recompose() && !loopers.dispatch(now(), frames == 0 && dirty) && !compose.effects.dispatch()) break;
    }
    if (finished()) graphics.afterLayout(null);
    else dirty |= graphics.animate(stack.element().decor, now());
    if (dirty && !finished()) {
      attachment(stack.element().decor, true);
      stack.element().decor.layout(width, height);
      frames++;
      dirty = false;
      graphics.afterLayout(stack.element().decor);
      compose.afterLayout(stack.element().activity);
    }
  }

  LongSupplier clock = () -> System.nanoTime() / 1_000_000;
  long now() { return clock.getAsLong(); }
  private static View view(Object peer) { return (View) ((Obj) peer).data; }
  private static int bit(boolean value) { return value ? 1 : 0; }
  private static String text(Object value) { return Objects.toString(Vm.ref(value), ""); }

  private Obj event(int code, int action) {
    Obj event = vm.allocate(EVENT);
    event.data = new Key(code, action);
    return event;
  }

  private static String stackTrace(Object value) {
    if (value == null) return "";
    if (value instanceof Obj obj && obj.data instanceof Throwable) value = obj.data;
    if (!(value instanceof Throwable error)) return value.toString();
    // Log suppresses the entire trace for a failed DNS lookup, even through a wrapper.
    var seen = new java.util.IdentityHashMap<Throwable, Boolean>();
    for (Throwable t = error; t != null && seen.put(t, true) == null; t = t.getCause())
      if (t instanceof java.net.UnknownHostException) return "";
    var out = new StringWriter();
    error.printStackTrace(new PrintWriter(out));
    return out.toString();
  }

  Object invoke(String owner, String name, String descriptor, Object receiver, Object[] a) {
    Obj self = (Obj) receiver;
    String method = name + descriptor;
    if (owner.equals("Landroid/database/DataSetObserver;") && (method.equals("onChanged()V") || method.equals("onInvalidated()V")))
      return null;
    if (owner.equals("Landroid/database/DataSetObservable;") || owner.equals("Landroid/database/Observable;")) {
      if (method.equals("<init>()V")) { self.data = new ArrayList<>(); return null; }
      @SuppressWarnings("unchecked") var observers = (List<Object>) self.data;
      synchronized (observers) {
        switch (method) {
          case "registerObserver(Ljava/lang/Object;)V", "registerObserver(Landroid/database/DataSetObserver;)V" -> {
            if (a[0] == null) throw new Vm.Thrown(new IllegalArgumentException("null observer"));
            if (observers.contains(a[0])) throw new Vm.Thrown(new IllegalStateException("already registered"));
            observers.add(a[0]);
          }
          case "unregisterObserver(Ljava/lang/Object;)V", "unregisterObserver(Landroid/database/DataSetObserver;)V" -> {
            if (!observers.remove(a[0])) throw new Vm.Thrown(new IllegalStateException("not registered"));
          }
          case "unregisterAll()V" -> observers.clear();
          case "notifyChanged()V", "notifyInvalidated()V" -> {
            for (int i = observers.size() - 1; i >= 0; i--)
              vm.call(observers.get(i), name.equals("notifyChanged") ? "onChanged" : "onInvalidated", "()V");
          }
          default -> throw new UnsupportedOperationException(owner + "." + method);
        }
        return null;
      }
    }
    if (owner.equals("Landroid/view/PointerIcon;")) {
      if (method.equals("getSystemIcon(Landroid/content/Context;I)Landroid/view/PointerIcon;")) {
        Obj icon = vm.allocate(owner);
        icon.data = a[1];
        return icon;
      }
      if (method.equals("getType()I")) return self.data;
    }
    if (owner.equals("Landroid/app/ActivityManager$TaskDescription;")) {
      switch (method) {
        case "<init>(Ljava/lang/String;II)V", "<init>(Ljava/lang/String;Landroid/graphics/Bitmap;I)V" -> self.data = a.clone();
        case "getLabel()Ljava/lang/String;" -> { return ((Object[]) self.data)[0]; }
        case "getPrimaryColor()I" -> { return ((Object[]) self.data)[2]; }
        case "getIcon()Landroid/graphics/Bitmap;" -> { return ((Object[]) self.data)[1] instanceof Obj icon ? icon : null; }
        case "getIconResource()I" -> { return ((Object[]) self.data)[1] instanceof Integer icon ? icon : 0; }
        default -> throw new UnsupportedOperationException(owner + "." + method);
      }
      return null;
    }
    if (owner.equals("Landroid/view/Gravity;")) return Measurements.gravity(vm, method, a);
    if (owner.equals(Measurements.SPEC)) return Measurements.spec(method, a);
    if (self == null) {
      switch (method) {
        case "getChildMeasureSpec(III)I" -> { return Measurements.child((int) a[0], (int) a[1], (int) a[2]); }
        case "getDefaultSize(II)I" -> { return ((int) a[1] & Measurements.MASK) == 0 ? a[0] : Measurements.size((int) a[1]); }
        case "combineMeasuredStates(II)I" -> { return (int) a[0] | (int) a[1]; }
        case "resolveSize(II)I", "resolveSizeAndState(III)I" -> {
          int size = Measurements.resolve((int) a[0], (int) a[1]);
          if (a.length == 2) return size;
          int state = (int) a[2] & 0xff000000;
          if (((int) a[1] & Measurements.MASK) == Measurements.LIMIT && size < (int) a[0]) state |= 0x01000000;
          return size | state;
        }
      }
    }
    if (owner.equals(VIEW) && method.equals("generateViewId()I"))
      return nextViewId.getAndUpdate(id -> id == 0xffffff ? 1 : id + 1);
    if (self != null && self.data instanceof Layouts.Attributes attrs) return attrs.invoke(method, a);
    if (owner.equals(VIEW) && method.equals("inflate(Landroid/content/Context;ILandroid/view/ViewGroup;)Landroid/view/View;")) {
      Layouts inflater = (Layouts) Layouts.from(vm, (Obj) a[0]).data;
      return inflater.inflate((int) a[1], (Obj) a[2], a[2] != null);
    }
    if (self != null && self.data instanceof Layouts.Pull p) return p.call(method, a);
    if (owner.equals("Landroid/util/Xml;") && method.equals("asAttributeSet(Lorg/xmlpull/v1/XmlPullParser;)Landroid/util/AttributeSet;"))
      return a[0];
    if (owner.equals("Landroid/text/TextUtils;")) {
      switch (method) {
        case "isEmpty(Ljava/lang/CharSequence;)Z" -> { return bit(a[0] == null || a[0].toString().isEmpty()); }
        case "equals(Ljava/lang/CharSequence;Ljava/lang/CharSequence;)Z" -> {
          return bit(a[0] == a[1] || a[0] != null && a[1] != null && a[0].toString().equals(a[1].toString()));
        }
        case "join(Ljava/lang/CharSequence;[Ljava/lang/Object;)Ljava/lang/String;" -> {
          return String.join(a[0].toString(), java.util.Arrays.stream((Object[]) a[1]).map(String::valueOf).toList());
        }
      }
    }
    if (owner.equals(Shortcuts.BUILDER) || owner.equals(Shortcuts.INFO) || owner.equals(Shortcuts.MANAGER) || owner.equals(Shortcuts.ICON))
      return Shortcuts.invoke(owner, self, method, a);
    if (owner.equals("Landroid/text/StaticLayout;") && method.equals(
        "<init>(Ljava/lang/CharSequence;Landroid/text/TextPaint;ILandroid/text/Layout$Alignment;FFZ)V")) {
      self.data = GuestText.Lines.measure((CharSequence) a[0], (Obj) a[1], (int) a[2]);
      return null;
    }
    if (self != null && self.data instanceof GuestText.Lines lines) {
      switch (method) {
        case "getLineCount()I" -> { return lines.widths().size(); }
        case "getLineWidth(I)F" -> { return Float.floatToIntBits(lines.widths().get((int) a[0])); }
        case "getPaint()Landroid/text/TextPaint;" -> { return lines.paint(); }
      }
    }
    if (owner.equals("Landroid/text/Layout;") && self != null && self.data instanceof View v) {
      switch (method) {
        case "getLineWidth(I)F" -> { return Float.floatToIntBits(v.textWidth(v.text.split("\\n", -1)[(int) a[0]])); }
        case "getPaint()Landroid/text/TextPaint;" -> { return vm.call(v.peer, "getPaint", "()Landroid/text/TextPaint;"); }
      }
    }
    if (owner.equals("Landroid/content/res/Resources;") && method.equals("getSystem()Landroid/content/res/Resources;"))
      return context.instance(owner);
    if (owner.equals(Layouts.INFLATER)) return Layouts.invoke(vm, self, method, a);
    if (owner.equals(FrameCallbacks.CHOREOGRAPHER) || owner.equals(FrameCallbacks.DATA) || owner.equals(FrameCallbacks.TIMELINE))
      return frameCallbacks.invoke(vm, self, method, a);
    if (owner.equals(GuestText.BUILDER) || owner.equals(GuestText.INPUT) || owner.equals(GuestText.SELECTION))
      return GuestText.invoke(owner, self, method, a);
    if (owner.equals(WindowEdges.EDGES) || owner.equals(WindowEdges.BUILDER) || owner.equals(WindowEdges.TYPE)
        || owner.equals(INSETS)) return WindowEdges.invoke(owner, self, method, a, ime);
    if (method.equals("getLayoutInflater()Landroid/view/LayoutInflater;")
        || method.equals("getSystemService(Ljava/lang/String;)Ljava/lang/Object;") && "layout_inflater".equals(a[0])
        || method.equals("getSystemService(Ljava/lang/Class;)Ljava/lang/Object;") && a[0] instanceof Vm.Type t
            && t.descriptor().equals(Layouts.INFLATER))
      return Layouts.from(vm, self.data instanceof Screen screen ? screen.activity : self.data instanceof Alert alert ? alert.context : self);
    if (method.equals("loadStateListAnimator(Landroid/content/Context;I)Landroid/animation/StateListAnimator;"))
      return graphics.loadStateList((int) a[1]);
    if (method.equals("mergeDrawableStates([I[I)[I")) {
      int[] base = (int[]) a[0], more = (int[]) a[1];
      int n = base.length;
      while (n > 0 && base[n - 1] == 0) n--;
      System.arraycopy(more, 0, base, n, more.length);
      return base;
    }
    if (method.equals("loadInterpolator(Landroid/content/Context;I)Landroid/view/animation/Interpolator;"))
      return graphics.loadInterpolator((int) a[1]);
    if (owner.startsWith("Landroid/view/animation/") && owner.endsWith("Interpolator;"))
      return graphics.interpolator(owner, method, self, a);
    if (owner.equals(Scrolling.CONFIG) || owner.equals(Scrolling.OVER) || owner.equals(Scrolling.SCROLLER) || owner.equals(Scrolling.EDGE))
      return Scrolling.invoke(vm, owner, self, method, a);
    if (owner.equals("Landroid/util/FloatProperty;") || owner.equals("Landroid/util/IntProperty;")
        || owner.equals("Landroid/util/Property;")) {
      switch (method) {
        case "<init>(Ljava/lang/String;)V", "<init>(Ljava/lang/Class;Ljava/lang/String;)V" -> {
          self.data = a[a.length - 1];
          return null;
        }
        case "getName()Ljava/lang/String;" -> { return self.data; }
      }
    }
    if (owner.equals(TYPEFACE)) {
      Face face = self != null && self.data instanceof Face f ? f : null;
      switch (method) {
        case "create(Ljava/lang/String;I)" + TYPEFACE, "create(" + TYPEFACE + "I)" + TYPEFACE,
             "create(" + TYPEFACE + "IZ)" + TYPEFACE -> {
          Object source = a[0] instanceof Obj o ? o.data : a[0];
          int style = a.length == 2 ? (int) a[1] : ((int) a[1] >= 600 ? 1 : 0) | ((int) a[2] << 1);
          Obj result = vm.allocate(TYPEFACE);
          result.data = new Face(source instanceof Face parent ? parent.name : Objects.toString(source, "DEFAULT"), style);
          return result;
        }
        case "getStyle()I" -> { return face == null ? 0 : face.style; }
        case "isBold()Z" -> { return face == null ? 0 : face.style & 1; }
        case "isItalic()Z" -> { return face == null ? 0 : face.style >> 1 & 1; }
      }
    }
    if (owner.equals(Shader.TYPE)) return Shader.invoke(self, method, a);
    if (owner.equals("Landroid/util/SparseBooleanArray;") || owner.equals("Landroid/util/SparseIntArray;")
        || owner.equals("Landroid/util/SparseArray;") || owner.equals("Landroid/util/LongSparseArray;"))
      return AndroidSparse.invoke(self, method, a);
    if (method.equals("getDrawable(I)" + Drawables.BASE)
        && (owner.equals("Landroid/content/res/Resources;") || vm.isInstance(self, "Landroid/content/Context;"))
        || method.equals("getDrawable(ILandroid/content/res/Resources$Theme;)" + Drawables.BASE))
      return Drawables.load(vm, (int) a[0]);
    if (owner.equals("Landroid/util/StateSet;") && method.equals("trimStateSet([II)[I")) {
      int[] states = (int[]) a[0];
      int size = (int) a[1];
      return states.length == size ? states : java.util.Arrays.copyOf(states, size);
    }
    if (owner.equals(Colors.LIST)) return Colors.invoke(self, method, a);
    if (method.equals("getColorStateList(I)" + Colors.LIST) && !owner.equals(Themes.ARRAY)
        || method.equals("getColorStateList(ILandroid/content/res/Resources$Theme;)" + Colors.LIST)) {
      Obj theme = a.length > 1 ? (Obj) a[1] : vm.isInstance(self, "Landroid/content/Context;")
          ? (Obj) vm.call(self, "getTheme", "()" + Themes.THEME) : null;
      return Colors.load(vm, (int) a[0], theme);
    }
    if (self != null && self.data instanceof GuestSurface surface) return surface.invoke(method, a);
    if (owner.equals("Landroid/text/TextPaint;")) return graphics.invoke("Landroid/graphics/Paint;", self, method, a);
    if (owner.startsWith("Landroid/graphics/drawable/")) return Drawables.invoke(vm, self, method, a);
    if (Themes.handles(owner, method)) return Themes.invoke(vm, owner, method, self, a);
    if (vm.resources.handles(owner, method, self, a)) return vm.resources.lookup(method, a);
    if (owner.startsWith("Landroid/graphics/") && !method.startsWith("rgb(") && !method.startsWith("argb(")
        || owner.startsWith("Landroid/animation/") && (self != null || name.equals("ofFloat") || name.equals("ofInt"))
        || owner.equals("Landroid/view/ViewTreeObserver;")
        || owner.equals("Landroid/view/ViewOutlineProvider;")) return graphics.invoke(owner, self, method, a);
    if (owner.equals(Touches.Gesture.TYPE) || owner.equals(Touches.Gesture.SIMPLE)) return Touches.Gesture.invoke(vm, self, method, a);
    if (owner.equals(Touches.Scale.TYPE) || owner.equals(Touches.Scale.SIMPLE)) return Touches.Scale.invoke(vm, self, method, a);
    if (owner.equals(Touches.TYPE)) return Touches.invoke(self, method, a);
    if (Database.handles(owner)) return database.invoke(vm, owner, method, self, a);
    if (owner.equals(Extras.URI_TYPE)) return Extras.address(self, method, a);
    if (owner.equals(Extras.INTENT) || owner.equals(Extras.BUNDLE)) return Extras.invoke(vm, self, method, a);
    if (self != null && self.data instanceof Lifecycle lifecycle) return lifecycle.invoke(self, method, a);
    if (method.equals("registerActivityLifecycleCallbacks(Landroid/app/Application$ActivityLifecycleCallbacks;)V")
        || method.equals("unregisterActivityLifecycleCallbacks(Landroid/app/Application$ActivityLifecycleCallbacks;)V")) {
      List<Object> list = self == app ? applicationCallbacks : ((Screen) self.data).lifecycle.callbacks;
      if (name.startsWith("register")) list.add(a[0]);
      else list.removeIf(callback -> callback == a[0]);
      return null;
    }
    if (self != null && self.data instanceof Alert alert) return alert.invoke(self, method, a);
    if (self != null && self.data instanceof View.Params) {
      if (self.fields == null) self.fields = new java.util.HashMap<>();
      switch (method) {
        case "setMargins(IIII)V", "setMarginsRelative(IIII)V" -> {
          self.fields.put("leftMargin", a[0]);
          self.fields.put("topMargin", a[1]);
          self.fields.put("rightMargin", a[2]);
          self.fields.put("bottomMargin", a[3]);
          return null;
        }
        case "setMarginStart(I)V" -> { self.fields.put("leftMargin", a[0]); return null; }
        case "setMarginEnd(I)V" -> { self.fields.put("rightMargin", a[0]); return null; }
        case "getMarginStart()I" -> { return self.fields.getOrDefault("leftMargin", 0); }
        case "getMarginEnd()I" -> { return self.fields.getOrDefault("rightMargin", 0); }
      }
    }
    if (owner.equals("Landroid/widget/RelativeLayout$LayoutParams;") && (name.equals("addRule") || name.equals("removeRule"))) {
      String rule = switch ((int) a[0]) {
        case 0, 16 -> "leftOf";
        case 1, 17 -> "rightOf";
        case 2 -> "above";
        case 3 -> "below";
        case 5, 18 -> "alignLeft";
        case 6 -> "alignTop";
        case 7, 19 -> "alignRight";
        case 8 -> "alignBottom";
        case 9, 20 -> "alignParentLeft";
        case 10 -> "alignParentTop";
        case 11, 21 -> "alignParentRight";
        case 12 -> "alignParentBottom";
        case 13 -> "centerInParent";
        case 14 -> "centerHorizontal";
        case 15 -> "centerVertical";
        default -> throw new UnsupportedOperationException("relative rule " + a[0]);
      };
      if (self.fields == null) self.fields = new java.util.HashMap<>();
      self.fields.put(rule, name.equals("removeRule") ? 0 : a.length == 1 ? -1 : a[1]);
      return null;
    }
    if (name.equals("<init>")) {
      switch (owner) {
        case "Landroid/view/MenuInflater;" -> {
          if (!descriptor.equals("(Landroid/content/Context;)V")) throw unsupported(owner, method);
          self.data = a[0];
          return null;
        }
        case COMPONENT -> {
          if (!descriptor.equals("(Landroid/content/Context;Ljava/lang/Class;)V")
              && !descriptor.equals("(Landroid/content/Context;Ljava/lang/String;)V")
              && !descriptor.equals("(Ljava/lang/String;Ljava/lang/String;)V")) throw unsupported(owner, method);
          if (a[0] == null || a[1] == null) throw new Vm.Thrown(new NullPointerException("component name"));
          String pkg = a[0] instanceof String s ? s : (String) vm.call(a[0], "getPackageName", "()Ljava/lang/String;");
          String cls = a[1] instanceof String s ? s : (String) vm.call(a[1], "getName", "()Ljava/lang/String;");
          self.data = new Component(pkg, cls);
          return null;
        }
        case "Landroid/view/WindowInsetsAnimation$Callback;" -> { self.data = a[0]; return null; }
        case "Landroid/view/accessibility/AccessibilityNodeProvider;",
             "Landroid/content/BroadcastReceiver;", "Landroid/view/View$AccessibilityDelegate;", "Landroid/database/DataSetObserver;",
             ACTIVITY, APPLICATION, "Landroid/view/animation/Animation;", "Landroid/text/Editable$Factory;", "Landroid/app/Fragment;", "Landroid/widget/ArrayAdapter;" -> { return null; }
        case BUILDER, "Landroid/app/Dialog;" -> {
          Obj base = (Obj) a[0];
          while (base.data instanceof Obj parent && vm.isInstance(parent, "Landroid/content/Context;")) base = parent;
          if (!(base.data instanceof Screen screen)) throw unsupported(owner, method);
          Alert alert = new Alert(screen);
          self.data = alert;
          if (owner.equals("Landroid/app/Dialog;")) {
            alert.dialog = self;
            alert.overlay.id = 0x01020002; // android.R.id.content before a guest delegate installs its decor
            for (View child : alert.overlay.children) child.parent = null;
            alert.overlay.children.clear();
            alert.callback = self;
            alert.context = (Obj) a[0];
            if (a.length == 2 && (int) a[1] != 0) {
              alert.context = vm.allocate("Landroid/view/ContextThemeWrapper;");
              vm.call(alert.context, "<init>", "(Landroid/content/Context;I)V", a);
            }
          }
          return null;
        }
        case "Landroid/widget/LinearLayout$LayoutParams;", "Landroid/widget/FrameLayout$LayoutParams;",
             "Landroid/widget/RelativeLayout$LayoutParams;", "Landroid/view/ViewGroup$MarginLayoutParams;",
             "Landroid/view/ViewGroup$LayoutParams;" -> {
          Layouts.params(vm, a.length != 0 && a[0] instanceof Obj o ? o : null, self, a);
          return null;
        }
      }
      if (vm.isInstance(self, VIEW)) {
        View view = new View(self, owner, a[0]);
        graphics.created(view);
        if (owner.equals(TEXT_CLOCK)) refreshClock(view, System.currentTimeMillis());
        if (owner.equals("Landroid/widget/ScrollView;")) view.onScroll = dy -> scroll(view, view.scrollX, view.scrollY + dy);
        return null;
      }
    }
    if (owner.equals("Landroid/util/Log;") && method.equals("isLoggable(Ljava/lang/String;I)Z"))
      return bit(logs && (int) a[1] >= 4);
    if (owner.equals("Landroid/util/Log;") && method.equals("getStackTraceString(Ljava/lang/Throwable;)Ljava/lang/String;"))
      return stackTrace(a[0]);
    if (owner.equals("Landroid/util/Log;") && name.matches("[vdiwe]") && a.length >= 2) {
      if (logs) {
        boolean message = descriptor.startsWith("(Ljava/lang/String;Ljava/lang/String;");
        System.err.println(name.toUpperCase(Locale.ROOT) + "/" + a[0] + ": " + (message ? a[1] : ""));
        if (descriptor.endsWith("Ljava/lang/Throwable;)I")) System.err.print(stackTrace(a[a.length - 1]));
      }
      return 0;
    }
    if (self != null && (self.data instanceof View || owner.equals("Landroid/os/Handler;"))) {
      switch (method) {
        case "postOnAnimation(Ljava/lang/Runnable;)V" -> { return loopers.post(self, a[0], 16); }
        case "post(Ljava/lang/Runnable;)Z", "postDelayed(Ljava/lang/Runnable;J)Z" -> {
          long delay = a.length == 1 ? 0 : Math.max(0, (long) a[1]);
          return loopers.post(self, Vm.ref(a[0]), delay);
        }
        case "removeCallbacks(Ljava/lang/Runnable;)V", "removeCallbacks(Ljava/lang/Runnable;)Z" -> {
          loopers.remove(self, a[0]);
          return 1;
        }
      }
      if (self.data instanceof View v) return widget(v, method, a);
    }
    if (self != null && self.data instanceof Screen screen) {
      switch (method) {
        case "requestPermissions([Ljava/lang/String;I)V" -> {
          String[] requested = ((String[]) a[0]).clone();
          int code = (int) a[1];
          // A single permission window belongs to an activity. An identical request may
          // arrive again in onResume before the main queue has displayed the first one.
          if (screen.permissionRequest == null) {
            screen.permissionRequest = requested;
            screen.permissionCode = code;
            loopers.postMain(() -> requestPermissions(screen, requested, code));
          } else if (screen.permissionCode != code || !java.util.Arrays.equals(requested, screen.permissionRequest)) {
            loopers.postMain(() -> vm.call(screen.activity, "onRequestPermissionsResult",
                "(I[Ljava/lang/String;[I)V", code, new String[0], new int[0]));
          }
          return null;
        }
        case "onRequestPermissionsResult(I[Ljava/lang/String;[I)V" -> { return null; }
        case "getComponentName()Landroid/content/ComponentName;" -> {
          if (screen.component == null) {
            String pkg = (String) context.invoke(ACTIVITY, "getPackageName()Ljava/lang/String;", screen.activity, a);
            screen.component = vm.allocate(COMPONENT);
            screen.component.data = new Component(pkg, screen.name());
          }
          return screen.component;
        }
        case "getOnBackInvokedDispatcher()Landroid/window/OnBackInvokedDispatcher;" -> {
          if (screen.backDispatcher == null) {
            screen.backDispatcher = vm.allocate("Landroid/window/OnBackInvokedDispatcher;");
            screen.backDispatcher.data = screen;
          }
          return screen.backDispatcher;
        }
        case "registerOnBackInvokedCallback(ILandroid/window/OnBackInvokedCallback;)V" -> {
          int priority = (int) a[0];
          if (priority < 0) throw new Vm.Thrown(new IllegalArgumentException("negative priority"));
          if (manifest != null && manifest.platformBack(screen.activity.type)) {
            screen.backCallbacks.removeIf(entry -> entry.callback == a[1]);
            screen.backCallbacks.add(new BackCallback(priority, Objects.requireNonNull(a[1])));
            screen.backCallbacks.sort(Comparator.comparingInt(BackCallback::priority));
          }
          return null;
        }
        case "unregisterOnBackInvokedCallback(Landroid/window/OnBackInvokedCallback;)V" -> {
          screen.backCallbacks.removeIf(entry -> entry.callback == a[0]);
          return null;
        }
        case "invalidateOptionsMenu()V" -> dirty = true;
        case "runOnUiThread(Ljava/lang/Runnable;)V" -> { loopers.runOnUiThread(a[0]); return null; }
        case "setTheme(I)V" -> {
          screen.theme = (int) a[0];
          Themes.set(self, screen.theme);
        }
        case "getThemeResId()I" -> { return screen.theme; }
        case "getWindow()Landroid/view/Window;" -> { return screen.window; }
        case "setBackgroundDrawable(Landroid/graphics/drawable/Drawable;)V" -> {
          screen.decor.backgroundDrawable = (Obj) a[0];
          dirty = true;
        }
        case "getCallback()Landroid/view/Window$Callback;" -> { return screen.callback; }
        case "setCallback(Landroid/view/Window$Callback;)V" -> screen.callback = a[0];
        case "getParentActivityIntent()Landroid/content/Intent;" -> {
          if (screen.parentActivity == null) return null;
          String parent = manifest.activity(screen.parentActivity);
          Obj intent = vm.allocate(Extras.INTENT);
          intent.data = new Extras(parent);
          return intent;
        }
        case "getTitle()Ljava/lang/CharSequence;" -> {
          if (screen.title == null && screen.label != 0) screen.title = vm.resources.text(screen.label);
          return screen.title;
        }
        case "setTitle(Ljava/lang/CharSequence;)V" -> screen.title = a[0];
        case "setTaskDescription(Landroid/app/ActivityManager$TaskDescription;)V" -> screen.taskDescription = (Obj) a[0];
        case "setTitle(I)V" -> screen.title = vm.resources.text((int) a[0]);
        case "attachBaseContext(Landroid/content/Context;)V" -> screen.base = (Obj) a[0];
        case "getBaseContext()Landroid/content/Context;" -> { return screen.base; }
        case "onRetainNonConfigurationInstance()Ljava/lang/Object;" -> { return null; }
        case "getLastNonConfigurationInstance()Ljava/lang/Object;" -> { return screen.retained; }
        case "getFragmentManager()Landroid/app/FragmentManager;" -> { return screen.lifecycle.manager(); }
        case "getDecorView()Landroid/view/View;", "peekDecorView()Landroid/view/View;" -> { return screen.decor.peer; }
        case "getIntent()Landroid/content/Intent;" -> { return screen.intent; }
        case "setIntent(Landroid/content/Intent;)V" -> screen.intent = (Obj) a[0];
        case "getInsetsController()Landroid/view/WindowInsetsController;" -> { return screen.controller; }
        case "setDecorFitsSystemWindows(Z)V" -> screen.decorFits = (int) a[0] != 0;
        case "setNavigationBarContrastEnforced(Z)V" -> screen.navigationContrast = (int) a[0] != 0;
        case "setStatusBarContrastEnforced(Z)V" -> screen.statusContrast = (int) a[0] != 0;
        case "setStatusBarColor(I)V" -> screen.statusBarColor = (int) a[0];
        case "getStatusBarColor()I" -> { return screen.statusBarColor; }
        case "setNavigationBarDividerColor(I)V" -> screen.navigationDivider = (int) a[0];
        case "getNavigationBarDividerColor()I" -> { return screen.navigationDivider; }
        case "setNavigationBarColor(I)V" -> screen.navigationBarColor = (int) a[0];
        case "getNavigationBarColor()I" -> { return screen.navigationBarColor; }
        case "addFlags(I)V", "clearFlags(I)V", "setFlags(II)V" -> {
          if (screen.attributes.fields == null) screen.attributes.fields = new java.util.HashMap<>();
          int flags = (int) screen.attributes.fields.getOrDefault("flags", 0);
          int mask = a.length == 2 ? (int) a[1] : (int) a[0];
          screen.attributes.fields.put("flags", (flags & ~mask) | (name.equals("clearFlags") ? 0 : (int) a[0] & mask));
        }
        case "getAttributes()Landroid/view/WindowManager$LayoutParams;" -> { return screen.attributes; }
        case "setAttributes(Landroid/view/WindowManager$LayoutParams;)V" -> screen.attributes = (Obj) a[0];
        case "setContentView(I)V" -> {
          Layouts inflater = (Layouts) Layouts.from(vm, screen.activity).data;
          Obj child = inflater.inflate((int) a[0], screen.decor.peer, false);
          return invoke(ACTIVITY, "setContentView", "(Landroid/view/View;)V", screen.activity, new Object[]{child});
        }
        case "setContentView(Landroid/view/View;)V" -> {
          if (screen.focus != null) {
            View root = screen.focus;
            while (root.parent != null) root = root.parent;
            if (root == screen.decor) screen.focus(null);
          }
          for (View child : List.copyOf(screen.decor.children)) {
            child.parent = null;
            attachment(child, false);
          }
          screen.decor.children.clear();
          screen.decor.add(view(a[0]), null);
          if (screen.decor.attached) attachment(view(a[0]), true);
          if (screen.callback != null) vm.call(screen.callback, "onContentChanged", "()V");
          dirty = true;
        }
        case "findViewById(I)Landroid/view/View;" -> {
          View found = screen.decor.find((int) a[0]);
          return found == null ? null : found.peer;
        }
        case "hasWindowFocus()Z" -> { return bit(screen.windowFocused); }
        case "recreate()V" -> screen.recreate = true;
        case "finish()V", "onBackPressed()V" -> screen.finish();
        case "startActivityForResult(Landroid/content/Intent;I)V" ->
            pending.add(new Start(Extras.copy((Obj) a[0]), (int) a[1]));
        case "setResult(I)V", "setResult(ILandroid/content/Intent;)V" -> {
          if (!screen.finishing) {
            screen.result = (int) a[0];
            screen.resultData = a.length == 1 ? null : (Obj) a[1];
          }
        }
        case "onSaveInstanceState(Landroid/os/Bundle;)V", "onRestoreInstanceState(Landroid/os/Bundle;)V",
             "onWindowFocusChanged(Z)V", "onActivityResult(IILandroid/content/Intent;)V" -> {}
        case "reportFullyDrawn()V" -> { return null; }
        case "isDestroyed()Z" -> { return bit(!stack.contains(screen)); }
        case "isFinishing()Z" -> { return bit(screen.finishing); }
        case "isChangingConfigurations()Z" -> { return bit(screen.recreate); }
        case "onCreate(Landroid/os/Bundle;)V", "onStart()V", "onRestart()V", "onResume()V", "onPause()V",
             "onStop()V", "onDestroy()V", "onNewIntent(Landroid/content/Intent;)V",
             "onContentChanged()V" -> {}
        default -> { return context(owner, method, self, a); }
      }
      return null;
    }
    switch (owner) {
      case APPLICATION, "Landroid/view/ContextThemeWrapper;", "Landroid/content/ContextWrapper;" -> {
        if (method.equals("<init>(Landroid/content/Context;I)V")) {
          self.data = a[0];
          Obj theme = (Obj) vm.call(self, "getTheme", "()" + Themes.THEME);
          vm.call(theme, "setTo", "(" + Themes.THEME + ")V", vm.call(a[0], "getTheme", "()" + Themes.THEME));
          Themes.set(self, (int) a[1]);
          return null;
        }
        if (method.equals("setTheme(I)V")) {
          Themes.set(self, (int) a[0]);
          return null;
        }
        if (method.equals("onCreate()V") && owner.equals(APPLICATION)) return null;
        if (method.equals("<init>(Landroid/content/Context;)V")) {
          self.data = a[0];
          return null;
        }
        if (method.equals("getResources()Landroid/content/res/Resources;") && self.data instanceof Obj base)
          return vm.call(base, name, descriptor);
        if (method.equals("attachBaseContext(Landroid/content/Context;)V")) {
          if (self.data != null) throw new Vm.Thrown(new IllegalStateException("Base context already set"));
          self.data = a[0];
          return null;
        }
        if (method.equals("getBaseContext()Landroid/content/Context;")) return self.data;
      }
      case "Landroid/graphics/Color;" -> {
        if (method.equals("rgb(III)I")) return 0xff000000 | (int) a[0] << 16 | (int) a[1] << 8 | (int) a[2];
        if (method.equals("argb(IIII)I")) return (int) a[0] << 24 | (int) a[1] << 16 | (int) a[2] << 8 | (int) a[3];
      }
      case Loopers.MESSAGE, Loopers.LOOPER, Loopers.THREAD, Loopers.HANDLER -> { return loopers.invoke(owner, self, method, a); }
      case "Landroid/os/SystemClock;" -> {
        if (method.equals("sleep(J)V")) {
          try {
            Thread.sleep(Math.max(0, (long) a[0]));
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          return null;
        }
        if (method.equals("uptimeMillis()J") || method.equals("elapsedRealtime()J")) return now();
      }
      case "Landroid/content/pm/PackageManager;" -> {
        if (method.equals("getSystemAvailableFeatures()[Landroid/content/pm/FeatureInfo;"))
          return Interpreter.newArray(vm, "[Landroid/content/pm/FeatureInfo;", 0);
        if (method.equals("hasSystemFeature(Ljava/lang/String;)Z")) return 0;
      }
      case ParcelBuffer.TYPE -> { return ParcelBuffer.invoke(self, method, a); }
      case EVENT -> {
        if (method.equals("getAction()I")) return ((Key) self.data).action;
        if (method.equals("getKeyCode()I")) return ((Key) self.data).code;
      }
      case CONTROLLER -> {
        Screen s = stack.element();
        if (method.equals("setSystemBarsAppearance(II)V")) {
          s.appearance = (s.appearance & ~(int) a[1]) | ((int) a[0] & (int) a[1]);
          return null;
        }
        if (method.equals("getSystemBarsAppearance()I")) return s.appearance;
        if ((method.equals("hide(I)V") || method.equals("show(I)V")) && (int) a[0] == 8) {
          ime = soft && name.equals("show");
          return null;
        }
      }
      case IMM -> {
        if (method.equals("isStylusHandwritingAvailable()Z")) return 0;
        if (method.equals("isActive(Landroid/view/View;)Z"))
          return bit(a[0] != null && stack.element().focus == view(a[0]));
        if (method.equals("isAcceptingText()Z"))
          return bit(stack.element().focus != null && stack.element().focus.edit);
        if (method.equals("restartInput(Landroid/view/View;)V")) {
          if (a[0] != null && stack.element().focus == view(a[0]) && view(a[0]).edit) invalidate();
          return null;
        }
        if (method.equals("showSoftInput(Landroid/view/View;I)Z")) {
          if (a[0] == null || stack.element().focus != view(a[0])) return 0;
          ime = soft;
          dirty = true;
          return 1;
        }
        if (method.equals("hideSoftInputFromWindow(Landroid/os/IBinder;I)Z")) {
          ime = false;
          return 1;
        }
      }
    }
    return context(owner, method, self, a);
  }

  private static UnsupportedOperationException unsupported(String owner, String method) {
    return new UnsupportedOperationException(owner + "." + method);
  }

  private Object context(String owner, String method, Obj self, Object[] a) {
    switch (method) {
      case "getApplicationContext()Landroid/content/Context;", "getApplication()Landroid/app/Application;" -> { return app; }
      case "startActivity(Landroid/content/Intent;)V" -> {
        pending.add(new Start(Extras.copy((Obj) a[0]), -1));
        return null;
      }
    }
    return context.invoke(owner, method, self, a);
  }

  private void scroll(View v, int x, int y) {
    if (v.role.equals("ScrollView") || v.role.equals("HorizontalScrollView")) {
      View child = v.children.isEmpty() ? null : v.children.get(0);
      x = child == null ? 0 : Math.max(0, Math.min(child.width - v.width, x));
      y = child == null ? 0 : Math.max(0, Math.min(child.height - v.height, y));
    }
    if (x == v.scrollX && y == v.scrollY) return;
    int oldX = v.scrollX, oldY = v.scrollY;
    v.scrollX = x;
    v.scrollY = y;
    if (vm.hasMethod(v.peer, "onScrollChanged", "(IIII)V"))
      vm.call(v.peer, "onScrollChanged", "(IIII)V", x, y, oldX, oldY);
    dirty = true;
  }

  private void attachment(View v, boolean attached) {
    if (v.attached == attached) return;
    if (!attached && v.layer != null && v.layer.surface != null) v.layer.surface.detach();
    v.attached = attached;
    if (vm.isInstance(v.peer, TEXT_CLOCK)) {
      if (attached) clocks.add(v);
      else clocks.remove(v);
    }
    if (v.attachListeners != null) for (Object listener : List.copyOf(v.attachListeners)) {
      vm.call(listener, attached ? "onViewAttachedToWindow" : "onViewDetachedFromWindow", "(Landroid/view/View;)V", v.peer);
    }
    for (View child : List.copyOf(v.children)) attachment(child, attached);
  }

  private void childChanged(View parent, View child, boolean added) {
    if (parent.attached) attachment(child, added);
    if (parent.hierarchyListener != null)
      vm.call(parent.hierarchyListener, added ? "onChildViewAdded" : "onChildViewRemoved",
          "(Landroid/view/View;Landroid/view/View;)V", parent.peer, child.peer);
  }

  private Object widget(View v, String method, Object[] a) {
    switch (method) {
      // The platform saves source attributes only when debug_view_attributes is enabled.
      case "saveAttributeDataForStyleable(Landroid/content/Context;[ILandroid/util/AttributeSet;Landroid/content/res/TypedArray;II)V" -> { return null; }
      case "setOnHierarchyChangeListener(Landroid/view/ViewGroup$OnHierarchyChangeListener;)V" -> v.hierarchyListener = a[0];
      case "setOnApplyWindowInsetsListener(Landroid/view/View$OnApplyWindowInsetsListener;)V" -> v.insetsListener = a[0];
      case "setWindowInsetsAnimationCallback(Landroid/view/WindowInsetsAnimation$Callback;)V" -> v.insetsAnimation = a[0];
      case "setDescendantFocusability(I)V" -> v.descendantFocusability = (int) a[0];
      case "getDescendantFocusability()I" -> { return v.descendantFocusability; }
      case "setHorizontalScrollBarEnabled(Z)V" -> v.horizontalBar = (int) a[0] != 0;
      case "setVerticalScrollBarEnabled(Z)V" -> v.verticalBar = (int) a[0] != 0;
      case "isHorizontalScrollBarEnabled()Z" -> { return bit(v.horizontalBar); }
      case "isVerticalScrollBarEnabled()Z" -> { return bit(v.verticalBar); }
      case "setScrollContainer(Z)V" -> v.scrollContainer = (int) a[0] != 0;
      case "isScrollContainer()Z" -> { return bit(v.scrollContainer); }
      case "setNestedScrollingEnabled(Z)V" -> v.nestedScrolling = (int) a[0] != 0;
      case "isNestedScrollingEnabled()Z" -> { return bit(v.nestedScrolling); }
      case "setImportantForAutofill(I)V" -> v.autofill = (int) a[0];
      case "setAutoHandwritingEnabled(Z)V" -> v.autoHandwriting = (int) a[0] != 0;
      case "isAutoHandwritingEnabled()Z" -> { return bit(v.autoHandwriting); }
      case "getImportantForAutofill()I" -> { return v.autofill; }
      case "setOverScrollMode(I)V" -> v.overScrollMode = (int) a[0];
      case "getOverScrollMode()I" -> { return v.overScrollMode; }
      case "setFillViewport(Z)V" -> v.fillViewport = (int) a[0] != 0;
      case "isFillViewport()Z" -> { return bit(v.fillViewport); }
      case "setClipToPadding(Z)V" -> v.clipPadding = (int) a[0] != 0;
      case "getClipToPadding()Z" -> { return bit(v.clipPadding); }
      case "isInEditMode()Z" -> { return 0; }
      case "setSaveFromParentEnabled(Z)V" -> v.saveFromParent = (int) a[0] != 0;
      case "isSaveFromParentEnabled()Z" -> { return bit(v.saveFromParent); }
      case "getTransitionName()Ljava/lang/String;" -> { return v.transitionName; }
      case "setTransitionName(Ljava/lang/String;)V" -> v.transitionName = (String) a[0];
      case "getRootView()Landroid/view/View;" -> {
        View root = v;
        while (root.parent != null) root = root.parent;
        return root.peer;
      }
      case "requestApplyInsets()V", "requestFitSystemWindows()V" -> {
        if (v.attached && !v.pendingInsets) {
          v.pendingInsets = true;
          loopers.postMain(() -> {
            v.pendingInsets = false;
            if (v.attached) vm.call(v.peer, "dispatchApplyWindowInsets", "(" + INSETS + ")" + INSETS, vm.allocate(INSETS));
          });
        }
        return null;
      }
      case "onApplyWindowInsets(" + INSETS + ")" + INSETS -> { return a[0]; }
      case "dispatchApplyWindowInsets(" + INSETS + ")" + INSETS -> {
        Object result = v.insetsListener == null
            ? vm.call(v.peer, "onApplyWindowInsets", "(" + INSETS + ")" + INSETS, a[0])
            : vm.call(v.insetsListener, "onApplyWindowInsets", "(" + VIEW + INSETS + ")" + INSETS, v.peer, a[0]);
        if ((int) vm.call(result, "isConsumed", "()Z") == 0)
          for (View child : List.copyOf(v.children))
            vm.call(child.peer, "dispatchApplyWindowInsets", "(" + INSETS + ")" + INSETS, result);
        return result;
      }
      case "setSaveEnabled(Z)V" -> v.saveEnabled = (int) a[0] != 0;
      case "isSaveEnabled()Z" -> { return bit(v.saveEnabled); }
      case "setKeyboardNavigationCluster(Z)V" -> v.keyboardCluster = (int) a[0] != 0;
      case "isKeyboardNavigationCluster()Z" -> { return bit(v.keyboardCluster); }
      case "setTouchscreenBlocksFocus(Z)V" -> v.blocksFocus = (int) a[0] != 0;
      case "getTouchscreenBlocksFocus()Z" -> { return bit(v.blocksFocus); }
      case "setFocusableInTouchMode(Z)V" -> {
        v.focusInTouch = (int) a[0] != 0;
        if (v.focusInTouch) v.focusable = true;
      }
      case "isFocusable()Z" -> { return bit(v.focusable); }
      case "isFocusableInTouchMode()Z" -> { return bit(v.focusInTouch); }
      case "isPressed()Z" -> { return bit(v.pressed); }
      case "isSelected()Z" -> { return bit(v.selected); }
      case "isActivated()Z" -> { return bit(v.activated); }
      case "setPressed(Z)V", "setSelected(Z)V", "setActivated(Z)V" -> {
        boolean on = (int) a[0] != 0;
        if (method.startsWith("setPressed")) v.pressed = on;
        else if (method.startsWith("setSelected")) v.selected = on;
        else v.activated = on;
        graphics.updateState(v);
      }
      case "setMinimumHeight(I)V" -> v.minimumHeight = (int) a[0];
      case "getMinimumHeight()I", "getSuggestedMinimumHeight()I" -> { return v.minimumHeight; }
      case "setMinimumWidth(I)V" -> v.minimumWidth = (int) a[0];
      case "getMinimumWidth()I", "getSuggestedMinimumWidth()I" -> { return v.minimumWidth; }
      case "getOrientation()I" -> { return bit(v.vertical); }
      case "getGravity()I" -> { return v.gravity; }
      case "getClipChildren()Z" -> { return bit(!v.noClip); }
      case "isLaidOut()Z" -> { return bit(v.width > 0 || v.height > 0); }
      case "addOnLayoutChangeListener(Landroid/view/View$OnLayoutChangeListener;)V" -> {
        if (v.layoutListeners == null) v.layoutListeners = new ArrayList<>();
        View.LayoutListener listener = new View.LayoutListener(vm, a[0]);
        if (!v.layoutListeners.contains(listener)) v.layoutListeners.add(listener);
      }
      case "removeOnLayoutChangeListener(Landroid/view/View$OnLayoutChangeListener;)V" -> {
        if (v.layoutListeners != null) v.layoutListeners.removeIf(listener -> listener.peer() == a[0]);
      }
      case "addOnAttachStateChangeListener(Landroid/view/View$OnAttachStateChangeListener;)V" -> {
        if (v.attachListeners == null) v.attachListeners = new ArrayList<>();
        v.attachListeners.add(a[0]);
        return null;
      }
      case "removeOnAttachStateChangeListener(Landroid/view/View$OnAttachStateChangeListener;)V" -> {
        if (v.attachListeners != null) v.attachListeners.removeIf(o -> o == a[0]);
        return null;
      }
      case "findOnBackInvokedDispatcher()Landroid/window/OnBackInvokedDispatcher;" -> {
        if (!v.attached || stack.isEmpty()) return null;
        return vm.call(stack.element().activity, "getOnBackInvokedDispatcher", "()Landroid/window/OnBackInvokedDispatcher;");
      }
      case "isAttachedToWindow()Z" -> {
        View root = v;
        while (root.parent != null) root = root.parent;
        for (Screen s : stack) if (root == s.decor || s.alert != null && root == s.alert.overlay) return 1;
        return 0;
      }
      case "setFitsSystemWindows(Z)V" -> v.fitsSystemWindows = (int) a[0] != 0;
      case "getFitsSystemWindows()Z" -> { return bit(v.fitsSystemWindows); }
      case "getLayoutDirection()I" -> { return v.layoutDirection; }
      case "setLayoutDirection(I)V" -> v.layoutDirection = (int) a[0];
      case "setImportantForAccessibility(I)V" -> v.accessibility = (int) a[0];
      case "getImportantForAccessibility()I" -> { return v.accessibility; }
      case "setAccessibilityDelegate(Landroid/view/View$AccessibilityDelegate;)V" -> v.accessibilityDelegate = a[0];
      case "getAccessibilityDelegate()Landroid/view/View$AccessibilityDelegate;" -> { return v.accessibilityDelegate; }
      case "checkLayoutParams(Landroid/view/ViewGroup$LayoutParams;)Z" -> { return bit(a[0] != null); }
      case "generateDefaultLayoutParams()Landroid/view/ViewGroup$LayoutParams;" -> {
        Obj lp = vm.allocate("Landroid/view/ViewGroup$LayoutParams;");
        lp.data = new View.Params(-2, -2, 0);
        return lp;
      }
      case "generateLayoutParams(Landroid/view/ViewGroup$LayoutParams;)Landroid/view/ViewGroup$LayoutParams;" -> {
        return Layouts.params(vm, (Obj) v.context, vm.allocate("Landroid/view/ViewGroup$LayoutParams;"), a);
      }
      case "generateLayoutParams(Landroid/util/AttributeSet;)Landroid/view/ViewGroup$LayoutParams;" -> {
        return Layouts.generate(vm, v, (Obj) a[0]);
      }
      case "addView(Landroid/view/View;)V", "addView(Landroid/view/View;I)V",
           "addView(Landroid/view/View;Landroid/view/ViewGroup$LayoutParams;)V",
           "addView(Landroid/view/View;ILandroid/view/ViewGroup$LayoutParams;)V" -> {
        View child = view(a[0]);
        int index = a.length > 1 && a[1] instanceof Integer i ? i : -1;
        if (index > v.children.size()) throw new Vm.Thrown(new IndexOutOfBoundsException(index));
        Obj params = a.length > 1 && a[a.length - 1] instanceof Obj lp ? lp : child.layoutParams;
        v.add(child, params == null ? null : (View.Params) params.data);
        if (index >= 0) {
          v.children.remove(v.children.size() - 1);
          v.children.add(index, child);
        }
        if (params != null) child.params(params);
        else if (v.role.equals("ScrollView")) child.sizeH = -2;
        childChanged(v, child, true);
      }
      case "indexOfChild(Landroid/view/View;)I" -> { return a[0] == null ? -1 : v.children.indexOf(view(a[0])); }
      case "removeAllViews()V", "removeAllViewsInLayout()V" -> {
        for (View child : List.copyOf(v.children)) {
          v.children.remove(child);
          child.parent = null;
          childChanged(v, child, false);
        }
      }
      case "removeView(Landroid/view/View;)V", "removeViewAt(I)V" -> {
        View child = a[0] instanceof Integer i ? v.children.get(i) : view(a[0]);
        if (v.children.remove(child)) {
          child.parent = null;
          childChanged(v, child, false);
        }
      }
      case "getLayoutParams()Landroid/view/ViewGroup$LayoutParams;" -> { return v.layoutParams; }
      case "setLayoutParams(Landroid/view/ViewGroup$LayoutParams;)V" -> v.params((Obj) a[0]);
      case "requestLayout()V" -> {
        for (View node = v; node != null; node = node.parent) node.layoutRequested = true;
        if (v.layoutParams != null) v.params(v.layoutParams);
      }
      case "forceLayout()V" -> v.layoutRequested = true;
      case "isLayoutRequested()Z" -> { return bit(v.layoutRequested); }
      case "getBaseline()I" -> { return v.text.isEmpty() ? -1 : v.padTop + v.textSize; }
      case "scrollBy(II)V" -> scroll(v, v.scrollX + (int) a[0], v.scrollY + (int) a[1]);
      case "scrollTo(II)V" -> scroll(v, (int) a[0], (int) a[1]);
      case "getScrollX()I" -> { return v.scrollX; }
      case "getScrollY()I" -> { return v.scrollY; }
      case "onScrollChanged(IIII)V" -> { return null; }
      case "addView(Landroid/view/View;II)V" -> v.add(view(a[0]), new View.Params((int) a[1], (int) a[2], 0));
      case "setWillNotDraw(Z)V" -> v.skipDraw = (int) a[0] != 0;
      case "willNotDraw()Z" -> { return bit(v.skipDraw); }
      case "getTag()Ljava/lang/Object;" -> { return v.tag; }
      case "setTag(Ljava/lang/Object;)V" -> v.tag = a[0];
      case "setTag(ILjava/lang/Object;)V" -> v.tag((int) a[0], a[1]);
      case "getTag(I)Ljava/lang/Object;" -> { return v.tags == null ? null : v.tags.get(a[0]); }
      case "findViewWithTag(Ljava/lang/Object;)Landroid/view/View;" -> {
        View found = v.tagged(a[0]);
        return found == null ? null : found.peer;
      }
      case "getParent()Landroid/view/ViewParent;" -> { return v.parent == null ? null : v.parent.peer; }
      case "getResources()Landroid/content/res/Resources;" -> {
        return vm.call(v.context, "getResources", "()Landroid/content/res/Resources;");
      }
      case "getSystemUiVisibility()I" -> { return v.systemUi; }
      case "setSystemUiVisibility(I)V" -> v.systemUi = (int) a[0];
      case "cancelPendingInputEvents()V" -> { return null; } // Input dispatch completes synchronously.
      case "onFinishInflate()V" -> { return null; }
      case "getChildCount()I" -> { return v.children.size(); }
      case "getChildAt(I)Landroid/view/View;" -> {
        int i = (int) a[0];
        return i < 0 || i >= v.children.size() ? null : v.children.get(i).peer;
      }
      case "setOrientation(I)V" -> v.vertical = (int) a[0] == 1;
      case "setGravity(I)V" -> v.gravity = (int) a[0];
      case "setId(I)V" -> v.id = (int) a[0];
      case "getId()I" -> { return v.id; }
      case "findViewById(I)Landroid/view/View;" -> {
        View result = v.find((int) a[0]);
        return result == null ? null : result.peer;
      }
      case "getPaddingLeft()I", "getPaddingStart()I" -> { return v.padLeft; }
      case "getPaddingTop()I" -> { return v.padTop; }
      case "getPaddingRight()I", "getPaddingEnd()I" -> { return v.padRight; }
      case "getPaddingBottom()I" -> { return v.padBottom; }
      case "setPadding(IIII)V", "setPaddingRelative(IIII)V" -> {
        v.padLeft = (int) a[0];
        v.padTop = (int) a[1];
        v.padRight = (int) a[2];
        v.padBottom = (int) a[3];
      }
      case "hasWindowFocus()Z" -> {
        View root = stack.element().alert == null ? stack.element().decor : stack.element().alert.overlay;
        for (View p = v; p != null; p = p.parent) if (p == root) return 1;
        return 0;
      }
      case "isHardwareAccelerated()Z" -> { return 0; }
      case "measure(II)V" -> { Measurements.measure(v, (int) a[0], (int) a[1]); return null; }
      case "onMeasure(II)V" -> { Measurements.standard(v, (int) a[0], (int) a[1]); return null; }
      case "measureChild(Landroid/view/View;II)V", "measureChildWithMargins(Landroid/view/View;IIII)V" -> {
        Measurements.measureChild(v, a);
        return null;
      }
      case "setMeasuredDimension(II)V" -> {
        v.measuredWidth = (int) a[0] & 0xffffff;
        v.measuredHeight = (int) a[1] & 0xffffff;
        return null;
      }
      case "getMeasuredWidth()I", "getMeasuredWidthAndState()I" -> { return v.measuredWidth; }
      case "getMeasuredHeight()I", "getMeasuredHeightAndState()I" -> { return v.measuredHeight; }
      case "getMeasuredState()I" -> { return 0; }
      case "layout(IIII)V" -> {
        int x = (int) a[0], y = (int) a[1];
        v.place(x + (v.parent == null ? 0 : v.parent.left - v.parent.scrollX), y + (v.parent == null ? 0 : v.parent.top - v.parent.scrollY),
            (int) a[2] - x, (int) a[3] - y);
        return null;
      }
      case "onLayout(ZIIII)V" -> { v.placeChildren(); return null; }
      case "onSizeChanged(IIII)V" -> { return null; }
      case "getRight()I" -> { return v.left + v.width - (v.parent == null ? 0 : v.parent.left - v.parent.scrollX); }
      case "getBottom()I" -> { return v.top + v.height - (v.parent == null ? 0 : v.parent.top - v.parent.scrollY); }
      case "getWidth()I" -> { return v.width; }
      case "getHeight()I" -> { return v.height; }
      case "setBackgroundColor(I)V" -> {
        v.backgroundDrawable = null;
        v.background = (int) a[0];
      }
      case "setBackgroundResource(I)V" -> {
        v.background = 0;
        v.backgroundDrawable = (int) a[0] == 0 ? null : Drawables.load(vm, (int) a[0]);
      }
      case "setForeground(Landroid/graphics/drawable/Drawable;)V" -> v.foregroundDrawable = (Obj) a[0];
      case "getForeground()Landroid/graphics/drawable/Drawable;" -> { return v.foregroundDrawable; }
      case "setBackgroundDrawable(Landroid/graphics/drawable/Drawable;)V",
           "setBackground(Landroid/graphics/drawable/Drawable;)V" -> {
        v.background = 0;
        v.backgroundDrawable = (Obj) a[0];
      }
      case "getBackground()Landroid/graphics/drawable/Drawable;" -> {
        if (v.backgroundDrawable == null && v.background != 0) v.backgroundDrawable = Drawables.vmColor(vm, v.background);
        return v.backgroundDrawable;
      }
      case "setVisibility(I)V" -> v.visibility = (int) a[0];
      case "getVisibility()I" -> { return v.visibility; }
      case "setEnabled(Z)V" -> {
        v.enabled = (int) a[0] != 0;
        graphics.updateState(v);
      }
      case "getDrawableState()[I" -> { return vm.call(v.peer, "onCreateDrawableState", "(I)[I", 0); }
      case "onCreateDrawableState(I)[I" -> {
        int[] states = new int[(int) a[0] + bit(v.enabled) + bit(v.pressed) + bit(v.activated) + bit(v.selected)];
        int i = 0;
        if (v.enabled) states[i++] = 0x0101009e;
        if (v.pressed) states[i++] = 0x010100a7;
        if (v.selected) states[i++] = 0x010100a1;
        if (v.activated) states[i] = 0x010102fe;
        return states;
      }
      case "jumpDrawablesToCurrentState()V" -> {
        if (v.backgroundDrawable != null) vm.call(v.backgroundDrawable, "jumpToCurrentState", "()V");
        if (v.image != null) vm.call(v.image, "jumpToCurrentState", "()V");
        if (v.textState().compound != null)
          for (Object icon : v.textState().compound)
            if (icon instanceof Obj drawable) vm.call(drawable, "jumpToCurrentState", "()V");
      }
      case "drawableStateChanged()V" -> graphics.updateState(v);
      case "refreshDrawableState()V" -> vm.call(v.peer, "drawableStateChanged", "()V");
      case "isEnabled()Z" -> { return bit(v.enabled); }
      case "addTextChangedListener(Landroid/text/TextWatcher;)V" -> {
        View.TextState state = v.textState();
        state.vm = vm;
        if (state.watchers == null) state.watchers = new ArrayList<>();
        state.watchers.add(a[0]);
      }
      case "removeTextChangedListener(Landroid/text/TextWatcher;)V" -> {
        List<Object> watchers = v.textState().watchers;
        if (watchers != null) watchers.remove(a[0]);
      }
      case "setOnEditorActionListener(Landroid/widget/TextView$OnEditorActionListener;)V" -> v.textState().editorListener = a[0];
      case "setEditableFactory(Landroid/text/Editable$Factory;)V" -> v.textState().editableFactory = a[0];
      case "getEditableText()Landroid/text/Editable;" -> { return v.edit ? v.text : null; }
      case "onCheckIsTextEditor()Z" -> { return bit(v.edit && v.textState().inputType != 0); }
      case "setScrollIndicators(I)V", "setScrollIndicators(II)V" -> {
        int mask = a.length == 2 ? (int) a[1] : -1;
        v.scrollIndicators = (v.scrollIndicators & ~mask) | ((int) a[0] & mask);
      }
      case "getScrollIndicators()I" -> { return v.scrollIndicators; }
      case "setFilters([Landroid/text/InputFilter;)V" -> v.textState().filters = a[0];
      case "getFilters()[Landroid/text/InputFilter;" -> {
        if (v.textState().filters == null) v.textState().filters = Interpreter.newArray(vm, "[Landroid/text/InputFilter;", 0);
        return v.textState().filters;
      }
      case "getTransformationMethod()Landroid/text/method/TransformationMethod;" -> {
        View.TextState state = v.textState();
        if (state.transform == null && v.password)
          state.transform = vm.allocate("Landroid/text/method/PasswordTransformationMethod;");
        return state.transform;
      }
      case "setTransformationMethod(Landroid/text/method/TransformationMethod;)V" -> {
        v.textState().transform = a[0];
        v.password = vm.isInstance(a[0], "Landroid/text/method/PasswordTransformationMethod;");
      }
      case "setCompoundDrawablePadding(I)V" -> v.textState().compoundPadding = (int) a[0];
      case "getCompoundDrawablePadding()I" -> { return v.textState().compoundPadding; }
      case "getTextAlignment()I" -> { return v.textState().alignment; }
      case "setTextAlignment(I)V" -> v.textState().alignment = (int) a[0];
      case "getCompoundDrawables()[" + Drawables.BASE, "getCompoundDrawablesRelative()[" + Drawables.BASE -> {
        Object[] result = (Object[]) Interpreter.newArray(vm, "[" + Drawables.BASE, 4);
        Object[] compound = v.textState().compound;
        if (compound != null) System.arraycopy(compound, 0, result, 0, 4);
        return result;
      }
      case "setCompoundDrawables(" + Drawables.BASE + Drawables.BASE + Drawables.BASE + Drawables.BASE + ")V",
           "setCompoundDrawablesRelative(" + Drawables.BASE + Drawables.BASE + Drawables.BASE + Drawables.BASE + ")V",
           "setCompoundDrawablesWithIntrinsicBounds(" + Drawables.BASE + Drawables.BASE + Drawables.BASE + Drawables.BASE + ")V",
           "setCompoundDrawablesRelativeWithIntrinsicBounds(" + Drawables.BASE + Drawables.BASE + Drawables.BASE + Drawables.BASE + ")V" ->
          v.textState().compound = a.clone();
      case "getKeyListener()Landroid/text/method/KeyListener;" -> { return v.textState().keyListener; }
      case "setKeyListener(Landroid/text/method/KeyListener;)V" -> v.textState().keyListener = a[0];
      case "getInputType()I" -> { return v.textState().inputType; }
      case "setRawInputType(I)V" -> v.textState().inputType = (int) a[0];
      case "getTypeface()Landroid/graphics/Typeface;" -> { return v.textState().typeface; }
      case "setTypeface(Landroid/graphics/Typeface;)V", "setTypeface(Landroid/graphics/Typeface;I)V" -> {
        v.textState().typeface = a[0];
        if (a.length > 1) v.bold = ((int) a[1] & 1) != 0;
        else if (a[0] instanceof Obj o && o.data instanceof Face face) v.bold = (face.style & 1) != 0;
      }
      case "getPaintFlags()I" -> { return v.textState().paintFlags; }
      case "setPaintFlags(I)V" -> v.textState().paintFlags = (int) a[0];
      case "setFormat12Hour(Ljava/lang/CharSequence;)V", "setFormat24Hour(Ljava/lang/CharSequence;)V", "setTimeZone(Ljava/lang/String;)V" -> {
        String format = a[0] == null ? null : a[0].toString();
        if (method.startsWith("setFormat12")) v.textState().clock12 = format;
        else if (method.startsWith("setFormat24")) v.textState().clock24 = format;
        else v.textState().zone = format;
        refreshClock(v, System.currentTimeMillis());
      }
      case "getFormat12Hour()Ljava/lang/CharSequence;" -> { return v.textState().clock12; }
      case "getFormat24Hour()Ljava/lang/CharSequence;" -> { return v.textState().clock24; }
      case "getTimeZone()Ljava/lang/String;" -> { return v.textState().zone; }
      case "getLineCount()I" -> { return Math.min(v.maxLines, 1 + (int) v.text.chars().filter(c -> c == '\n').count()); }
      case "getLayout()Landroid/text/Layout;" -> {
        Obj layout = vm.allocate("Landroid/text/Layout;");
        layout.data = v;
        return layout;
      }
      case "getPaint()Landroid/text/TextPaint;" -> {
        Obj paint = vm.allocate("Landroid/text/TextPaint;");
        vm.call(paint, "<init>", "()V");
        vm.call(paint, "setTextSize", "(F)V", Float.floatToIntBits(v.textSize));
        return paint;
      }
      case "getTextSize()F" -> { return Float.floatToIntBits(v.textSize); }
      case "setTextSize(IF)V" -> v.textSize = Math.round(Float.intBitsToFloat((int) a[1]) * ((int) a[0] == 0 ? 1 : 2));
      case "setAllCaps(Z)V" -> v.allCaps = (int) a[0] != 0;
      case "setAutoSizeTextTypeWithDefaults(I)V" -> {
        int type = (int) a[0];
        if (type != 0 && type != 1) throw new Vm.Thrown(new IllegalArgumentException("invalid text size type"));
        v.textState().autoSize = type == 1;
      }
      case "getAutoSizeTextType()I" -> { return bit(v.textState().autoSize); }
      case "setMaxLines(I)V" -> v.maxLines = (int) a[0];
      case "getMaxLines()I" -> { return v.maxLines; }
      case "setEllipsize(Landroid/text/TextUtils$TruncateAt;)V" -> v.ellipsizeEnd = a[0] != null;
      case "setText(I)V" -> v.text = (int) a[0] == 0 ? "" : vm.resources.text((int) a[0]);
      case "setHint(I)V" -> v.hint = vm.resources.text((int) a[0]);
      case "setText(Ljava/lang/CharSequence;)V" -> v.change(text(a[0]));
      case "append(Ljava/lang/CharSequence;)V" -> v.change(v.text + text(a[0]));
      case "getText()Ljava/lang/CharSequence;", "getText()Landroid/text/Editable;" -> { return v.text; }
      case "getScaleType()Landroid/widget/ImageView$ScaleType;" -> {
        return v.scaleType != null ? v.scaleType : graphics.constant("Landroid/widget/ImageView$ScaleType;", "FIT_CENTER");
      }
      case "setScaleType(Landroid/widget/ImageView$ScaleType;)V" -> v.scaleType = (Obj) a[0];
      case "setImageMatrix(Landroid/graphics/Matrix;)V" -> {
        v.imageMatrix = vm.construct("Landroid/graphics/Matrix;");
        if (a[0] != null) vm.call(v.imageMatrix, "set", "(Landroid/graphics/Matrix;)V", a[0]);
      }
      case "getImageMatrix()Landroid/graphics/Matrix;" -> {
        if (v.imageMatrix == null) v.imageMatrix = vm.construct("Landroid/graphics/Matrix;");
        return v.imageMatrix;
      }
      case "setImageTintList(" + Colors.LIST + ")V" -> {
        v.imageTint = (Obj) a[0];
        if (v.image != null) vm.call(v.image, "setTintList", "(" + Colors.LIST + ")V", a[0]);
      }
      case "getImageTintList()" + Colors.LIST -> { return v.imageTint; }
      case "setImageBitmap(Landroid/graphics/Bitmap;)V" -> {
        Obj drawable = null;
        if (a[0] != null) {
          drawable = vm.allocate(Drawables.BITMAP);
          Drawables.invoke(vm, drawable, "<init>(Landroid/graphics/Bitmap;)V", a);
        }
        vm.call(v.peer, "setImageDrawable", "(" + Drawables.BASE + ")V", drawable);
      }
      case "setImageResource(I)V", "setImageDrawable(" + Drawables.BASE + ")V" -> {
        v.image = a[0] instanceof Integer id ? id == 0 ? null : Drawables.load(vm, id) : (Obj) a[0];
        if (v.image != null && v.imageTint != null) vm.call(v.image, "setTintList", "(" + Colors.LIST + ")V", v.imageTint);
        if (v.image != null && v.imageFilter != null)
          vm.call(v.image, "setColorFilter", "(Landroid/graphics/ColorFilter;)V", v.imageFilter);
      }
      case "setColorFilter(ILandroid/graphics/PorterDuff$Mode;)V", "setColorFilter(I)V",
           "setColorFilter(Landroid/graphics/ColorFilter;)V", "clearColorFilter()V" -> {
        v.imageFilter = a.length == 0 ? null : a[0] instanceof Integer ? Drawables.filter(vm, a) : (Obj) a[0];
        if (v.image != null) vm.call(v.image, "setColorFilter", "(Landroid/graphics/ColorFilter;)V", v.imageFilter);
      }
      case "getColorFilter()Landroid/graphics/ColorFilter;" -> { return v.imageFilter; }
      case "setLinkTextColor(I)V" -> v.textState().linkColor = (int) a[0];
      case "getLinkTextColors()" + Colors.LIST -> { return Colors.single(v.textState().linkColor); }
      case "setHintTextColor(I)V" -> v.hintColor = (int) a[0];
      case "getCurrentHintTextColor()I" -> { return v.hintColor; }
      case "getDrawable()" + Drawables.BASE -> { return v.image; }
      case "setTextColor(" + Colors.LIST + ")V" -> v.textColor = Colors.defaultColor((Obj) a[0]);
      case "getTextColors()" + Colors.LIST -> { return Colors.single(v.textColor); }
      case "getCurrentTextColor()I" -> { return v.textColor; }
      case "setTextColor(I)V" -> v.textColor = (int) a[0];
      case "setTextAppearance(I)V", "setTextAppearance(Landroid/content/Context;I)V" ->
          Themes.textAppearance(vm, v, (int) a[a.length - 1]);
      case "setTextSize(F)V" -> v.textSize = Math.round(Float.intBitsToFloat((int) a[0]) * 2);
      case "setHint(Ljava/lang/CharSequence;)V" -> v.hint = text(a[0]);
      case "getContentDescription()Ljava/lang/CharSequence;" -> { return v.description.isEmpty() ? null : v.description; }
      case "setPointerIcon(Landroid/view/PointerIcon;)V" -> v.pointerIcon = (Obj) a[0];
      case "getPointerIcon()Landroid/view/PointerIcon;" -> { return v.pointerIcon; }
      case "setTooltipText(Ljava/lang/CharSequence;)V" -> v.tooltip = a[0];
      case "getTooltipText()Ljava/lang/CharSequence;" -> { return v.tooltip; }
      case "setClickable(Z)V" -> v.clickableOverride = (int) a[0] != 0;
      case "isClickable()Z" -> { return bit(v.clickable()); }
      case "setContentDescription(Ljava/lang/CharSequence;)V" -> v.description = text(a[0]);
      case "setInputType(I)V" -> {
        v.textState().inputType = (int) a[0];
        v.textState().transform = null;
        int type = (int) a[0] & 0xfff;
        v.password = type == 0x81 || type == 0xe1 || type == 0x12;
      }
      case "getContext()Landroid/content/Context;" -> { return v.context; }
      case "getHolder()Landroid/view/SurfaceHolder;" -> { return v.layer.surface.holder; }
      case "getWindowToken()Landroid/os/IBinder;" -> { return vm.allocate("Landroid/os/IBinder;"); }
      case "getRootWindowInsets()Landroid/view/WindowInsets;" -> { return vm.allocate(INSETS); }
      case "getWindowInsetsController()Landroid/view/WindowInsetsController;" -> { return stack.element().controller; }
      case "setOnTouchListener(Landroid/view/View$OnTouchListener;)V" -> v.onTouch = a[0];
      case "setOnDragListener(Landroid/view/View$OnDragListener;)V" -> v.dragListener = a[0];
      case "dispatchDragEvent(Landroid/view/DragEvent;)Z" -> {
        if (v.enabled && v.dragListener != null && (int) vm.call(v.dragListener, "onDrag",
            "(Landroid/view/View;Landroid/view/DragEvent;)Z", v.peer, a[0]) != 0) return 1;
        return vm.call(v.peer, "onDragEvent", "(Landroid/view/DragEvent;)Z", a[0]);
      }
      case "onDragEvent(Landroid/view/DragEvent;)Z" -> { return 0; }
      case "bringToFront()V" -> {
        if (v.parent != null) vm.call(v.parent.peer, "bringChildToFront", "(Landroid/view/View;)V", v.peer);
      }
      case "bringChildToFront(Landroid/view/View;)V" -> {
        View child = view(a[0]);
        if (v.children.remove(child)) v.children.add(child);
      }
      case "offsetTopAndBottom(I)V" -> v.top += (int) a[0];
      case "offsetLeftAndRight(I)V" -> v.left += (int) a[0];
      case "setChildrenDrawingOrderEnabled(Z)V" -> v.customOrder = (int) a[0] != 0 ? vm : null;
      case "isChildrenDrawingOrderEnabled()Z" -> { return bit(v.customOrder != null); }
      case "getChildDrawingOrder(II)I" -> { return a[1]; }
      case "hasOnClickListeners()Z" -> { return bit(v.click != null); }
      case "setLongClickable(Z)V" -> v.longClickable = (int) a[0] != 0;
      case "isLongClickable()Z" -> { return bit(v.longClickable); }
      case "setOnLongClickListener(Landroid/view/View$OnLongClickListener;)V" -> {
        v.longClickable = true;
        v.longClick = a[0];
      }
      case "hasOnLongClickListeners()Z" -> { return bit(v.longClick != null); }
      case "performLongClick()Z", "performLongClick(FF)Z" -> {
        return v.longClick == null ? 0 : vm.call(v.longClick, "onLongClick", "(Landroid/view/View;)Z", v.peer);
      }
      case "setOnClickListener(Landroid/view/View$OnClickListener;)V" -> {
        if (a[0] != null) v.clickableOverride = true;
        v.click = a[0];
      }
      case "setOnFocusChangeListener(Landroid/view/View$OnFocusChangeListener;)V" -> v.onFocus = a[0];
      case "setOnKeyListener(Landroid/view/View$OnKeyListener;)V" -> v.onKey = a[0];
      case "playSoundEffect(I)V" -> { return null; } // no guest audio device
      case "performClick()Z" -> { return bit(click(v)); }
      case "setFocusable(Z)V" -> v.focusable = (int) a[0] != 0;
      case "requestFocus()Z" -> {
        if (!v.focusable || !v.enabled || v.visibility != 0) return 0;
        stack.element().focus(v);
        return 1;
      }
      case "isFocused()Z" -> { return bit(!stack.isEmpty() && stack.element().focus == v); }
      case "getFocusedChild()Landroid/view/View;" -> {
        View current = stack.isEmpty() ? null : stack.element().focus;
        while (current != null && current.parent != v) current = current.parent;
        return current != null ? current.peer : null;
      }
      case "hasFocus()Z", "findFocus()Landroid/view/View;", "clearFocus()V" -> {
        View focus = stack.isEmpty() ? null : stack.element().focus;
        View ancestor = focus;
        while (ancestor != null && ancestor != v) ancestor = ancestor.parent;
        if (method.equals("hasFocus()Z")) return bit(ancestor != null);
        if (method.startsWith("findFocus")) return ancestor != null ? focus.peer : null;
        if (ancestor != null) stack.element().focus(null);
      }
      case "showDropDown()V" -> v.dropdown = true;
      case "dismissDropDown()V" -> v.dropdown = false;
      case "isPopupShowing()Z" -> { return bit(v.dropdown); }
      case "onKeyPreIme(ILandroid/view/KeyEvent;)Z" -> {
        if ((int) a[0] != 4 || !v.dropdown) return 0;
        if (((Key) ((Obj) a[1]).data).action == 1) v.dropdown = false;
        return 1;
      }
      case "computeScroll()V" -> { return null; }
      case "postInvalidateOnAnimation()V", "postInvalidate()V" -> {
        if (vm.hasMethod(v.peer, "computeScroll", "()V")) scrollFrames.add(v);
        invalidate();
      }
      case "invalidate(IIII)V",
           "invalidate(Landroid/graphics/Rect;)V" -> invalidate();
      case "setCursorVisible(Z)V", "setThreshold(I)V", "setAdapter(Landroid/widget/ListAdapter;)V",
           "invalidate()V" -> {}
      default -> { return graphics.widget(v, method, a); }
    }
    dirty = true;
    return null;
  }

  // Runtime permissions are scoped to this VM. Media access never opens a host file.
  private void requestPermissions(Screen screen, String[] names, int code) {
    if (!stack.contains(screen) || screen.finishing) return;
    boolean ask = java.util.Arrays.stream(names).anyMatch(context::requestable);
    Alert prompt = ask ? new Alert(screen) : null;
    java.util.function.Consumer<Boolean> answer = allow -> {
      screen.permissionRequest = null;
      if (prompt != null) prompt.dismiss();
      int[] result = context.decide(names, allow);
      vm.call(screen.activity, "onRequestPermissionsResult", "(I[Ljava/lang/String;[I)V", code, names, result);
    };
    if (!ask) { answer.accept(false); return; }
    if (java.util.Arrays.asList(names).contains(AndroidContext.NOTIFY)) {
      askAccess(prompt, names.length == 1 ? "Allow notifications?" : "Allow notifications and media access?",
          "Only on this simulated device.", answer);
    } else askAccess(prompt, "Allow access to media?", "Only media on this simulated device.", answer);
  }

  private void specialAccess(Screen screen, String permission, int request) {
    if (screen != stack.peek() || screen.finishing) return;
    Alert prompt = new Alert(screen);
    java.util.function.Consumer<Boolean> answer = allow -> {
      prompt.dismiss();
      context.specialAccess(permission, allow);
      // Settings returns RESULT_CANCELED. The caller queries the updated access itself.
      if (request >= 0 && !compose.result(screen.activity, request, 0, null))
        vm.call(screen.activity, "onActivityResult", "(IILandroid/content/Intent;)V", request, 0, null);
    };
    if (!context.declared(permission)) { answer.accept(false); return; }
    boolean media = AndroidContext.MANAGE_MEDIA.equals(permission);
    askAccess(prompt, media ? "Allow media management?" : "Allow access to all files?",
        "Only on this simulated device.", answer);
  }

  private void askAccess(Alert prompt, String title, String message, java.util.function.Consumer<Boolean> answer) {
    prompt.title.text = title;
    prompt.title.bold = true;
    prompt.message.text = message;
    prompt.cancel = () -> answer.accept(false);
    for (boolean allow : new boolean[]{true, false}) {
      View option = prompt.line(32);
      option.text = allow ? "Allow" : "Don’t allow";
      option.bold = true;
      option.textColor = 0xff1559a3;
      option.gravity = 17;
      option.focusable = true;
      option.click = (Runnable) () -> answer.accept(allow);
    }
    prompt.show();
  }

  private void activate(View v) {
    if (v == null || !v.enabled) return;
    if (vm.hasMethod(v.peer, "performClick", "()Z")) vm.call(v.peer, "performClick", "()Z");
    else click(v);
  }

  private boolean click(View v) {
    if (v == null || !v.enabled) return false;
    if (v.edit && v.focusable) {
      stack.element().focus(v);
      ime = soft;
    }
    if (v.click == null) return false;
    if (v.click instanceof Runnable r) r.run();
    else vm.call(v.click, "onClick", "(Landroid/view/View;)V", v.peer);
    return true;
  }

  private record BackCallback(int priority, Object callback) {}

  private void back() {
    if (ime) {
      ime = false;
      return;
    }
    Screen s = stack.element();
    if (s.alert != null) {
      if (!s.alert.cancelable) return;
      if (s.alert.dialog != null) vm.call(s.alert.dialog, "cancel", "()V");
      else if (s.alert.cancel != null) s.alert.cancel.run();
      else s.alert.dismiss();
      return;
    }
    if (s.focus != null) {
      String signature = "(ILandroid/view/KeyEvent;)Z";
      vm.call(s.focus.peer, "onKeyPreIme", signature, 4, event(4, 0));
      if ((int) vm.call(s.focus.peer, "onKeyPreIme", signature, 4, event(4, 1)) != 0) return;
    }
    if (compose.back(s.activity)) return;
    if (!s.backCallbacks.isEmpty()) {
      vm.call(s.backCallbacks.get(s.backCallbacks.size() - 1).callback, "onBackInvoked", "()V");
      return;
    }
    if (manifest != null && manifest.platformBack(s.activity.type)) s.finish();
    else vm.call(s.activity, "onBackPressed", "()V");
  }

  private void navigate(int code, boolean shift) {
    Screen s = stack.element();
    var targets = s.decor.visible().stream().filter(v -> v.focusable && v.enabled).toList();
    if (targets.isEmpty()) return;
    View focus = s.focus;
    if (focus == null || code == 61) {
      int i = focus == null ? 0 : Math.floorMod(targets.indexOf(focus) + (shift ? -1 : 1), targets.size());
      s.focus(targets.get(i));
      return;
    }
    // Prefer a view in the same row/column over a slightly closer diagonal neighbour.
    long best = Long.MAX_VALUE;
    View next = focus;
    for (View v : targets) {
      long dx = v.x() - focus.x(), dy = v.y() - focus.y();
      boolean vertical = code == 19 || code == 20;
      long step = vertical ? dy : dx;
      long cross = vertical ? dx : dy;
      if ((code == 19 || code == 21) ? step >= 0 : step <= 0) continue;
      long score = step * step + 4 * cross * cross;
      if (score < best) {
        best = score;
        next = v;
      }
    }
    s.focus(next);
  }

  private String key(String arg) {
    String[] parts = arg.toUpperCase(Locale.ROOT).split("\\s+");
    int code = switch (parts[0]) {
      case "BACK" -> 4;
      case "DPAD_UP" -> 19;
      case "DPAD_DOWN" -> 20;
      case "DPAD_LEFT" -> 21;
      case "DPAD_RIGHT" -> 22;
      case "DPAD_CENTER" -> 23;
      case "TAB" -> 61;
      case "ENTER" -> 66;
      case "DEL" -> 67;
      default -> 0;
    };
    if (code == 0 || parts.length > 2 || parts.length == 2 && !"SHIFT".equals(parts[1])) return "error: unsupported key";
    if (code == 4) {
      back();
      return "ok";
    }
    View v = stack.element().focus;
    if (v != null && v.onKey != null) {
      boolean handled = false;
      for (int action = 0; action <= 1; action++) {
        handled |= (int) vm.call(v.onKey, "onKey", "(Landroid/view/View;ILandroid/view/KeyEvent;)Z",
                                 v.peer, code, event(code, action)) != 0;
      }
      if (handled) return "ok";
    }
    if (code == 23 || code == 66) activate(v);
    else if (code == 67) {
      if (v != null && v.edit && !v.text.isEmpty()) {
        v.change(v.text.substring(0, v.text.offsetByCodePoints(v.text.length(), -1)));
        dirty = true;
      }
    } else navigate(code, parts.length == 2);
    return "ok";
  }

  View activeRoot() {
    Screen s = stack.element();
    return s.alert == null ? compose.root(s.activity, s.decor) : s.alert.overlay;
  }

  String nodes() { return finished() ? "" : activeRoot().nodes(); }

  String command(String line) throws IOException {
    tick();
    if (finished()) return "error: no activity";
    Screen s = stack.element();
    int space = line.indexOf(' ');
    String verb = space < 0 ? line : line.substring(0, space);
    String arg = space < 0 ? "" : line.substring(space + 1);
    switch (verb) {
      case "activity" -> { return s.name(); }
      case "open" -> {
        java.net.URI uri;
        try { uri = java.net.URI.create(arg); }
        catch (IllegalArgumentException e) { return "error: invalid URI"; }
        if (manifest == null || !manifest.acceptsLink(s.activity.type, uri.getScheme()))
          return "error: no matching singleTop scheme on current activity";
        vm.call(s.activity, "onNewIntent", "(Landroid/content/Intent;)V", Extras.link(s.activity.type, uri));
      }
      case "stack" -> {
        StringJoiner result = new StringJoiner("; ");
        for (Screen entry : stack) result.add(entry.name() + (s == entry ? "=resumed" : entry.started ? "=paused" : "=stopped"));
        return result.toString();
      }
      case "nodes" -> {
        if (!arg.isEmpty() && !arg.equals("all")) return "error: usage: nodes [all]";
        return nodes();
      }
      case "shot" -> {
        if (arg.isBlank() || arg.startsWith("--")) return "error: usage: shot FILE.png";
        s.decor.shot(Path.of(arg), s.focus);
      }
      case "type" -> {
        if (s.focus == null || !s.focus.edit || !s.focus.enabled) return "error: no focused text field";
        s.focus.change(s.focus.text + arg);
        dirty = true;
      }
      case "pinch" -> {
        String[] xy = arg.split("\\s+");
        if (xy.length != 4 && xy.length != 5) return "error: usage: pinch CX CY FROM TO [MS]";
        try {
          int x = Integer.parseInt(xy[0]), y = Integer.parseInt(xy[1]);
          int from = Integer.parseInt(xy[2]), to = Integer.parseInt(xy[3]);
          if (from <= 0 || to <= 0 || xy.length == 5 && Integer.parseInt(xy[4]) < 0) return "error: invalid pinch";
          if (Touches.dispatch(vm, activeRoot().hit(x, y), x, y, x, y, from, to)) break;
          Object transform = activeRoot().transform(x, y);
          if (transform == null) return "error: no compatible gesture target";
          compose.call(transform, Interpreter.boxed((float) to / from),
              Compose.obj(Compose.PREFIX + "ui/geometry/Offset;", 0L), Interpreter.boxed(0f));
        } catch (NumberFormatException e) { return "error: invalid pinch arguments"; }
      }
      case "drag", "swipe" -> {
        String[] xy = arg.split("\\s+");
        if (xy.length != 4 && xy.length != 5) return "error: usage: " + verb + " X Y X2 Y2 [MS]";
        try {
          int x = Integer.parseInt(xy[0]), y = Integer.parseInt(xy[1]);
          int x2 = Integer.parseInt(xy[2]), y2 = Integer.parseInt(xy[3]);
          if (xy.length == 5 && Integer.parseInt(xy[4]) < 0) return "error: negative duration";
          if (Touches.dispatch(vm, activeRoot().hit(x, y), x, y, x2, y2, 0, 0)) break;
          if (!activeRoot().drag(x, y, x2, y2)) return "error: no compatible gesture target";
        } catch (NumberFormatException e) { return "error: invalid drag arguments"; }
      }
      case "tap" -> {
        String[] xy = arg.split("\\s+");
        if (xy.length != 2) return "error: usage: tap X Y";
        int x, y;
        try {
          x = Integer.parseInt(xy[0]);
          y = Integer.parseInt(xy[1]);
        } catch (NumberFormatException e) {
          return "error: usage: tap X Y";
        }
        View hit = activeRoot().hit(x, y);
        if (Touches.dispatch(vm, hit, x, y, x, y, 0, 0)) break;
        if (hit != null && hit.onDrag != null) hit.onDrag.accept(x - hit.left);
        else activate(hit);
      }
      case "tap-text" -> {
        if (arg.isBlank()) return "error: usage: tap-text TEXT";
        View target = activeRoot().match(arg);
        if (target == null) return "error: not found: " + arg;
        View hit = activeRoot().hit(target.x(), target.y());
        if (!Touches.dispatch(vm, hit, target.x(), target.y(), target.x(), target.y(), 0, 0)) activate(hit);
        return "tapped " + target.x() + "," + target.y();
      }
      case "back" -> back();
      case "recreate" -> s.recreate = true;
      case "key" -> { return key(arg); }
      case "logcat" -> {
        if (!arg.equals("on") && !arg.equals("off")) return "error: usage: logcat on|off";
        logs = arg.equals("on");
      }
      case "keyboard" -> {
        switch (arg) {
          case "soft on" -> soft = true;
          case "soft off" -> soft = ime = false;
          case "show" -> ime = soft && s.focus != null && s.focus.edit;
          case "hide" -> ime = false;
          case "status" -> {}
          default -> { return "error: usage: keyboard soft on|soft off|show|hide|status"; }
        }
        return "software keyboard " + (soft ? "on" : "off") + ", " + (ime ? "showing (" + height / 3 + " px)" : "hidden");
      }
      default -> { return "error: not supported by the art engine: " + verb; }
    }
    return "ok";
  }
}
