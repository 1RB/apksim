package dev.apksim.art;

import java.awt.image.BufferedImage;
import java.nio.file.Path;

/** Pixel and timing checks against real APK bytecode using the framework clock. */
public final class GraphicsTest {
  private static long millis;

  private static Framework launch(String name) throws Exception {
    String fixture = name + "-fixture";
    var apk = Apk.read(Path.of("testapks", fixture, fixture + ".apk"));
    var manifest = apk.manifest();
    Vm vm = new Vm(apk.files(), manifest.packageName());
    Framework app = vm.framework;
    app.manifest = manifest;
    millis = 0;
    app.clock = () -> millis;
    app.application(manifest.application());
    app.launch(manifest.activity(null));
    return app;
  }

  private static void check(boolean result, String message) {
    if (!result) throw new AssertionError(message);
  }

  private static void pixel(BufferedImage image, int x, int y, int expected) {
    int actual = image.getRGB(x, y);
    if (actual != expected) throw new AssertionError(x + "," + y + " expected " +
        Integer.toHexString(expected) + ", got " + Integer.toHexString(actual));
  }

  private static BufferedImage open(Framework app, String address) throws Exception {
    String result = app.command("open " + address);
    check(result.equals("ok"), result);
    app.tick();
    return app.render();
  }

  private static void shadows() throws Exception {
    Framework app = launch("shadow");
    int backdrop = 0xffede4dc, dot = 0xff6a3de0;
    BufferedImage image = app.render();
    pixel(image, 20, 120, dot);
    pixel(image, 42, 242, backdrop);
    pixel(image, 250, 424, backdrop);
    for (int i = 0; i < 12; i++) pixel(image, 180 + 391 * (i % 2), 320 + 224 * (i / 2), -1);
    millis = 1000;
    app.tick();
    image = app.render();
    pixel(image, 20, 120, backdrop);
    pixel(image, 403, 120, dot);
    millis = 2000;
    app.tick();
    pixel(app.render(), 801, 120, dot);
    millis = 3000;
    app.tick();
    pixel(app.render(), 403, 120, dot);
    check(app.command("open other://go").startsWith("error:"), "unmatched link");
    String url = "shadowfixture://show?layer=true&shadow=";
    int path = open(app, url + "path").getRGB(250, 424);
    check((path & 255) < (backdrop & 255), "no blurred mask below card");
    pixel(open(app, url + "roundrect"), 250, 424, path);
    check(open(app, url + "elevation").getRGB(250, 424) != backdrop, "no elevation");
    pixel(open(app, url + "none"), 250, 424, backdrop);
  }

  private static void pictures() throws Exception {
    Framework app = launch("picture");
    BufferedImage image = app.render();
    pixel(image, 184, 520, -1);
    pixel(image, 320, 520, 0xffcc1414);
    String url = "picturefixture://go?do=";
    image = open(app, url + "t%69ck&n=2");
    pixel(image, 320, 520, 0xffcca414);
    millis += 16;
    app.tick();
    image = app.render();
    pixel(image, 248, 520, -1);
    check(image.getRGB(320, 520) != 0xffcc1414, "second frame did not post");
    int color = image.getRGB(320, 520);
    pixel(open(app, url + "scroll"), 248, 494, -1);
    pixel(open(app, url + "top"), 320, 520, color);
    check(open(app, url + "hide-self").getRGB(320, 520) != color, "texture not hidden");
    pixel(open(app, url + "show-self"), 320, 520, color);
    check(open(app, url + "away").getRGB(320, 520) != color, "texture still attached");
    pixel(open(app, url + "again"), 320, 520, color);
    pixel(open(app, url + "bitmap"), 128, 140, color);
    check(open(app, url + "no-bitmap").getRGB(128, 140) != color, "stale bitmap");
    open(app, url + "small");
    check(open(app, url + "tick").getRGB(360, 520) != color, "resized texture");
    image = open(app, url + "second");
    int second = image.getRGB(620, 520);
    check(open(app, url + "ticks").getRGB(620, 520) != second, "second texture did not post");
    open(app, url + "no-second");
    open(app, url + "dialog");
    check(app.nodes().contains("A window over the page"), "missing dialog");
    open(app, url + "no-dialog");
    check(!app.nodes().contains("A window over the page"), "stale dialog");
    app.command("keyboard soft on");
    open(app, url + "keyboard");
    check(app.imeInset() > 0, "hidden keyboard");
    open(app, url + "no-keyboard");
    check(app.imeInset() == 0, "visible keyboard");
    for (String step : new String[]{"tick-label", "tick-move", "tick-over", "header-over", "header-near",
        "header-back", "fade", "page-fade", "solid", "layer", "no-layer", "effect", "no-effect",
        "turn", "tilt", "straight", "grow", "transform", "no-transform", "not-small", "hide", "show"}) {
      open(app, url + step);
    }
    check(app.nodes().contains("01"), "missed label update");
  }

  private static void relativeBounds() {
    Vm vm = new Vm(java.util.List.of(), "toolbar");
    var context = vm.allocate("Landroid/content/Context;");
    var parent = vm.allocate("Landroid/widget/RelativeLayout;");
    vm.call(parent, "<init>", "(Landroid/content/Context;)V", context);
    View row = (View) parent.data;
    // The trailing anchor is declared after the constrained child in binary XML.
    for (int i = 1; i <= 3; i++) {
      var child = vm.allocate("Landroid/view/View;");
      vm.call(child, "<init>", "(Landroid/content/Context;)V", context);
      vm.call(child, "setId", "(I)V", i);
      var attrs = new Layouts.Attributes();
      attrs.items.add(new Layouts.Attr("", "layout_width", 0, new Resources.Value(16, i == 2 ? -1 : i * 24), null));
      if (i == 2) {
        attrs.items.add(new Layouts.Attr("", "layout_toEndOf", 0, new Resources.Value(1, 1), null));
        attrs.items.add(new Layouts.Attr("", "layout_toStartOf", 0, new Resources.Value(1, 3), null));
      }
      if (i == 3) attrs.items.add(new Layouts.Attr("", "layout_alignParentEnd", 0, new Resources.Value(18, -1), null));
      var xml = vm.allocate("Landroid/util/AttributeSet;");
      xml.data = attrs;
      vm.call(parent, "addView", "(Landroid/view/View;Landroid/view/ViewGroup$LayoutParams;)V",
          child, Layouts.generate(vm, row, xml));
    }
    row.layout(300, 64);
    View field = row.children.get(1);
    check(field.left == 24 && field.width == 204 && row.children.get(2).left == 228,
        "field overlaps toolbar " + field.left + "/" + field.width);
  }

  private static void surfaces() throws Exception {
    Vm vm = new Vm(java.util.List.of(), "surface");
    var peer = vm.allocate(GuestSurface.VIEW);
    vm.call(peer, "<init>", "(Landroid/content/Context;)V", vm.allocate("Landroid/content/Context;"));
    View view = (View) peer.data;
    Object holder = vm.call(peer, "getHolder", "()Landroid/view/SurfaceHolder;");
    var surface = (Vm.Obj) vm.call(holder, "getSurface", "()Landroid/view/Surface;");
    GuestSurface buffer = (GuestSurface) surface.data;
    check(!buffer.valid(), "Surface valid before attach");
    view.attached = true;
    view.layout(2, 2);
    vm.framework.graphics.afterLayout(view);
    check(buffer.valid() && buffer.width() == 2 && buffer.height() == 2, "Surface size");
    int[] argb = {0xffff0000, 0xff0000ff, 0, 0xff00ff00, 0xffffffff, 0};
    Thread worker = new Thread(() -> buffer.post(argb, 2, 2, 3));
    worker.start();
    worker.join();
    java.util.Arrays.fill(argb, 0);
    BufferedImage image = view.render(null);
    pixel(image, 0, 0, 0xffff0000);
    pixel(image, 0, 1, 0xff00ff00);
    pixel(image, 1, 1, 0xffffffff);
    view.layout(4, 4);
    vm.framework.graphics.afterLayout(view);
    check(buffer.width() == 4 && buffer.height() == 4, "Surface resize");
    buffer.post(new int[4], 2, 2, 2);
    buffer.detach();
    check(vm.call(surface, "isValid", "()Z").equals(0), "stale Surface after detach");
  }

  public static void main(String[] args) throws Exception {
    relativeBounds();
    surfaces();
    shadows();
    pictures();
    System.out.println("ART software graphics checks passed");
  }
}
