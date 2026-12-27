package dev.apksim.art;

import dev.apksim.art.Vm.Obj;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.imageio.ImageIO;

/**
 * State attached to a guest View, including the bounds shared by input, accessibility and screenshots.
 * Sizes are device pixels. LinearLayout shares spare space according to weight, FrameLayout stacks children.
 */
final class View {
  record Params(int width, int height, float weight) {}

  final Obj peer;
  final Object context;
  final String role;
  final boolean edit, button;
  boolean linear, compose, bold, tagsAsIds;
  final List<View> children = new ArrayList<>();
  View parent;
  static final class TextState {
    Object transform, keyListener, typeface, editableFactory, editorListener;
    String clock12, clock24, zone;
    boolean autoSize;
    List<Object> watchers;
    Vm vm;
    Object[] compound;
    Object filters;
    int compoundPadding, alignment;
    int inputType, paintFlags = 1, linkColor = 0xff1565c0;
  }
  private TextState textState;
  TextState textState() {
    if (textState == null) {
      textState = new TextState();
      textState.inputType = edit ? 1 : 0;
    }
    return textState;
  }
  Vm customOrder;
  boolean nestedScrolling, scrollContainer;
  int autofill, scrollIndicators;
  boolean autoHandwriting = true;
  Object longClick;
  boolean longClickable;
  Object click, onTouch, onKey, onFocus, dragListener, tag;
  Map<Integer, Object> tags;
  int systemUi;
  int accessibility, layoutDirection;
  boolean fitsSystemWindows;
  boolean keyboardCluster, blocksFocus, selected, activated, pressed, focusInTouch;
  int minimumHeight, minimumWidth;
  int descendantFocusability = 0x20000, overScrollMode;
  boolean saveFromParent = true, pendingInsets;
  String transitionName;
  boolean horizontalBar, verticalBar, fillViewport, clipPadding = true, saveEnabled = true;
  Object hierarchyListener, insetsListener, insetsAnimation, accessibilityDelegate;
  boolean skipDraw, noClip;
  GuestGraphics.Layer layer;
  Obj scaleType, imageMatrix, imageTint;
  Obj pointerIcon, layoutParams, backgroundDrawable, foregroundDrawable, image;

  int hintColor = 0xff808080;
  Obj imageFilter;
  String text = "", hint = "", description = "";
  boolean vertical, focusable, enabled = true, password, dropdown;
  int visibility, id = -1, background, gravity, textSize = 28, textColor = 0xff202124;
  int left, top, width, height;
  int padLeft, padRight, padTop, padBottom;
  boolean spaceBetween;
  String semanticText = "";
  int sizeW = -2, sizeH = -2, gap, dx, dy, align, radius;
  float weight, rotation;
  int arc, maxLines = Integer.MAX_VALUE;
  boolean allCaps, ellipsizeEnd;
  Shader shader;
  String icon = "", testTag = "", shape = "";
  Object focusKey;
  java.util.function.Consumer<String> onInput;
  java.util.function.IntConsumer onDrag, onScroll;
  int scrollX, scrollY;
  Object onTransform;
  ComposeLayout.Collapse scrollConnection;

  void params(Obj obj) {
    layoutParams = obj;
    Params base = (Params) obj.data;
    sizeW = base.width;
    sizeH = base.height;
    weight = base.weight;
    dx = dy = 0;
    if (obj.fields != null) {
      if (obj.fields.get("weight") instanceof Integer bits) weight = Float.intBitsToFloat(bits);
      sizeW = (int) obj.fields.getOrDefault("width", sizeW);
      sizeH = (int) obj.fields.getOrDefault("height", sizeH);
      align = (int) obj.fields.getOrDefault("gravity", 0);
      dx = (int) obj.fields.getOrDefault("leftMargin", 0);
      dy = (int) obj.fields.getOrDefault("topMargin", 0);
    }
  }

  void change(String value) {
    String previous = text;
    Object[] listeners = textState == null || textState.watchers == null ? null : textState.watchers.toArray();
    if (listeners != null) for (Object listener : listeners)
      textState.vm.call(listener, "beforeTextChanged", "(Ljava/lang/CharSequence;III)V", previous, 0, previous.length(), value.length());
    text = value;
    if (listeners != null) {
      for (Object listener : listeners)
        textState.vm.call(listener, "onTextChanged", "(Ljava/lang/CharSequence;III)V", value, 0, previous.length(), value.length());
      for (Object listener : listeners)
        textState.vm.call(listener, "afterTextChanged", "(Landroid/text/Editable;)V", value);
    }
    if (onInput != null) onInput.accept(value);
  }

  boolean layoutRequested = true;
  int measuredWidth, measuredHeight;
  Measurements callbacks;

  View(Obj peer, String owner, Object context) {
    this.peer = peer;
    this.context = context;
    peer.data = this;
    role = owner.substring(owner.lastIndexOf('/') + 1, owner.length() - 1);
    linear = role.equals("LinearLayout") || role.equals("Column") || role.equals("Row");
    vertical = role.equals("Column");
    edit = role.equals("EditText") || role.equals("AutoCompleteTextView");
    button = role.equals("Button");
    focusable = edit || button;
    if (button) gravity = 17;
  }

  void add(View child, Params size) {
    if (child.parent != null) throw new IllegalStateException("View already has a parent");
    for (View v = this; v != null; v = v.parent) {
      if (child == v) throw new IllegalArgumentException("View cannot contain itself");
    }
    child.parent = this;
    child.sizeW = size == null ? (vertical || !linear ? -1 : -2) : size.width;
    child.sizeH = size == null ? (linear ? -2 : -1) : size.height;
    child.weight = size == null ? 0 : size.weight;
    children.add(child);
  }

  View tagged(Object wanted) {
    if (wanted == null) return null;
    if (wanted.equals(tag)) return this;
    for (View child : children) {
      View found = child.tagged(wanted);
      if (found != null) return found;
    }
    return null;
  }

  void tag(int key, Object value) {
    if (tags == null) tags = new HashMap<>();
    if (value == null) tags.remove(key);
    else tags.put(key, value);
  }

  View find(int wanted) {
    if (id == wanted && wanted != -1) return this;
    for (View child : children) {
      View found = child.find(wanted);
      if (found != null) return found;
    }
    return null;
  }

  // Approximate advances for control-only sessions. Do not initialize desktop fonts until rendering.
  int textWidth(String s) {
    float units = 0;
    for (int i = 0; i < s.length(); i++) {
      char ch = s.charAt(i);
      if (" iljtr.,!':;".indexOf(ch) >= 0) units += .37f;
      else if ("wmMW".indexOf(ch) >= 0 || ch > 0x2fff) units += .99f;
      else units += Character.isUpperCase(ch) ? .76f : .63f;
    }
    return Math.round((bold ? 1.1f : 1f) * units * textSize) + 4;
  }

  // Use the same line breaks during measurement and painting, including before fonts are loaded.
  private List<String> wrapText(String s, int room) {
    List<String> lines = new ArrayList<>();
    if (room <= 0) return lines;
    int start = 0, split = -1, width = 0;
    for (int i = 0; i < s.length() && lines.size() < Math.min(2048, maxLines);) {
      int cp = s.codePointAt(i), next = i + Character.charCount(cp);
      if (cp == '\n') {
        lines.add(s.substring(start, i));
        start = i = next;
        split = -1;
        width = 0;
        continue;
      }
      int advance = textWidth(s.substring(i, next)) - 4;
      if (i != start && width + advance > room) {
        int end = split > start ? split : i;
        lines.add(s.substring(start, end));
        while (end < s.length() && s.charAt(end) == ' ') end++;
        start = i = end;
        split = -1;
        width = 0;
        continue;
      }
      if (cp == ' ') split = i;
      width += advance;
      i = next;
    }
    if (start < s.length() && lines.size() < Math.min(2048, maxLines)) lines.add(s.substring(start));
    return lines;
  }

  void measure(int availableWidth) {
    measureChild(availableWidth, 0);
  }

  private void measureChild(int width, int height) {
    int spec = Measurements.child(height, 0, sizeH);
    if (callbacks == null || !callbacks.measure) measureDefault(width, spec);
    else Measurements.measure(this, Measurements.child(Measurements.EXACT | width, 0, sizeW), spec);
  }

  private int rule(String key) {
    return layoutParams == null || layoutParams.fields == null ? 0 : (int) layoutParams.fields.getOrDefault(key, 0);
  }

  private int siblingHeight(int id) {
    if (id != 0) {
      for (View c : children) if (c.id == id && c.visibility != 8)
        return c.measuredHeight + c.rule("topMargin") + c.rule("bottomMargin");
    }
    return 0;
  }

  void measureDefault(int availableWidth, int availableHeight) {
    int w = 0, h = 0;
    int limit = Math.max(1, (sizeW > 0 ? sizeW : availableWidth) - padLeft - padRight);
    if (image != null && image.data instanceof Drawables d) {
      w = Math.max(0, d.width);
      h = Math.max(0, d.height);
    } else if (compose && (role.equals("TextView") || edit || button)) {
      w = textWidth(text.isEmpty() ? hint : text);
      int lines = edit ? 1 : Math.min(16, 1 + (w - 1) / limit);
      h = Math.round(textSize * 1.35f) * lines;
    } else if (role.equals("TextView") || role.equals("TextClock") || role.equals("Chronometer") || edit || button) {
      w = Math.max(button ? 128 : 0, Math.max(text.length(), hint.length()) * textSize * 3 / 5 + 32);
      h = Math.max(button || edit ? 96 : 56, textSize + 16);
      if (!edit && !button && maxLines > 1 && !ellipsizeEnd && limit > 24) {
        String value = text.isEmpty() ? hint : label();
        if (textWidth(value) > limit - 24 || value.indexOf('\n') >= 0) {
          w = limit;
          int lines = wrapText(value, limit - 24).size();
          h = Math.max(h, Math.round(textSize * 1.35f) * lines + 16);
        }
      }
    }
    // A weighted row measures nonweighted siblings first so text wraps in the remaining space.
    float weights = 0;
    boolean relative = role.equals("RelativeLayout");
    int spare = limit;
    if (compose && linear && !vertical) {
      for (View c : children) {
        if (c.visibility == 8) continue;
        if (c.weight > 0) weights += c.weight;
        else {
          c.measureChild(limit, availableHeight);
          spare -= c.measuredWidth;
        }
      }
      spare -= gap * Math.max(0, children.size() - 1);
    }
    for (View c : children) {
      if (c.visibility == 8) continue;
      if (relative && (c.rule("above") != 0 || c.rule("below") != 0)) continue;
      if (!(compose && linear && !vertical)) c.measureChild(limit, availableHeight);
      else if (c.weight > 0) c.measure(Math.max(1, Math.round(spare * c.weight / weights)));
      if (compose && sizeW == -2 && (c.sizeW == -1 || linear && !vertical && c.weight > 0)) sizeW = -1;
      if (compose && sizeH == -2 && (c.sizeH == -1 || linear && vertical && c.weight > 0)) sizeH = -1;
      if (linear && vertical && h > 0) h += gap;
      if (linear && !vertical && w > 0) w += gap;
      w = linear && !vertical ? w + c.measuredWidth : Math.max(w, c.measuredWidth + (c.layoutParams == null ? 0 : c.dx));
      h = linear && vertical ? h + c.measuredHeight : Math.max(h, c.measuredHeight + (c.layoutParams == null ? 0 : c.dy));
    }
    if (relative) for (View c : children) {
      if (c.visibility == 8 || c.rule("above") == 0 && c.rule("below") == 0) continue;
      int reserved = siblingHeight(c.rule("above")) + siblingHeight(c.rule("below"));
      c.measureChild(limit, Measurements.child(availableHeight, reserved, -1));
      w = Math.max(w, c.measuredWidth + c.dx);
      h = Math.max(h, c.measuredHeight + c.dy + reserved);
    }
    measuredWidth = sizeW < 0 ? Math.max(minimumWidth, w + padLeft + padRight) : sizeW;
    measuredHeight = sizeH < 0 ? Math.max(minimumHeight, h + padTop + padBottom) : sizeH;
  }

  void layout(int w, int h) {
    measureDefault(w, Measurements.EXACT | h);
    place(0, 0, w, h);
  }

  void place(int x, int y, int w, int h) {
    if (textState != null && textState.autoSize && w > padLeft + padRight && h > padTop + padBottom) {
      int low = 24, high = Math.min(224, h - padTop - padBottom);
      String value = text.isEmpty() ? hint : text;
      while (low < high) {
        textSize = (low + high + 1) / 2;
        if (textWidth(value) <= w - padLeft - padRight && textSize * 1.35f <= h - padTop - padBottom)
          low = textSize;
        else high = textSize - 1;
      }
      textSize = low;
    }
    layoutRequested = false;
    int oldWidth = width, oldHeight = height;
    int oldLeft = localLeft, oldTop = localTop;
    localLeft = parent == null ? x : x - parent.left + parent.scrollX;
    localTop = parent == null ? y : y - parent.top + parent.scrollY;
    boolean changed = w != oldWidth || h != oldHeight || left != x || top != y;
    left = x;
    top = y;
    width = w;
    height = h;
    if (callbacks != null) {
      if (callbacks.resize && (w != oldWidth || h != oldHeight))
        callbacks.vm.call(peer, "onSizeChanged", "(IIII)V", w, h, oldWidth, oldHeight);
      if (callbacks.layout) {
        int l = parent == null ? x : x - parent.left + parent.scrollX;
        int t = parent == null ? y : y - parent.top + parent.scrollY;
        callbacks.vm.call(peer, "onLayout", "(ZIIII)V", changed ? 1 : 0, l, t, l + w, t + h);
      }
    }
    if (callbacks == null || !callbacks.layout) placeChildren();
    if (layoutListeners != null && (oldLeft != localLeft || oldTop != localTop || w != oldWidth || h != oldHeight))
      for (LayoutListener listener : List.copyOf(layoutListeners))
        listener.vm.call(listener.peer, "onLayoutChange", "(Landroid/view/View;IIIIIIII)V", peer,
            localLeft, localTop, localLeft + w, localTop + h, oldLeft, oldTop, oldLeft + oldWidth, oldTop + oldHeight);
  }

  void placeChildren() {
    int x = left, y = top, w = width, h = height;
    x += padLeft - scrollX;
    y += padTop - scrollY;
    w = Math.max(0, w - padLeft - padRight);
    h = Math.max(0, h - padTop - padBottom);
    int spare = vertical ? h : w;
    float total = 0;
    if (linear) {
      int index = 0;
      for (View c : children) {
        if (c.visibility == 8) continue;
        if (index++ > 0) spare -= gap;
        if (!(c.compose && c.weight > 0)) spare -= vertical ? c.measuredHeight : c.measuredWidth;
        total += c.weight;
      }
    }
    int spacing = gap;
    if (total == 0 && linear && spare > 0) {
      if (spaceBetween && children.size() > 1) spacing += spare / (children.size() - 1);
      if (vertical && (gravity & 112) == 16) y += spare / 2;
      if (!vertical && (gravity & 7) == 1) x += spare / 2;
    }
    for (View c : children) {
      if (c.visibility == 8) continue;
      int cw = c.sizeW == -1 ? w : c.measuredWidth;
      int ch = c.sizeH == -1 ? h : c.measuredHeight;
      if (linear && c.weight > 0 && total > 0) {
        int delta = Math.round(spare * c.weight / total);
        if (vertical) ch = Math.max(0, (c.compose ? 0 : ch) + delta);
        else cw = Math.max(0, (c.compose ? 0 : cw) + delta);
        spare -= delta;
        total -= c.weight;
      }
      if (c.compose) {
        cw = Math.min(cw, w);
        ch = Math.min(ch, h);
      }
      int alignment = c.align != 0 ? c.align : gravity;
      int dx = c.dx, dy = c.dy;
      if (role.equals("RelativeLayout")) {
        int top = siblingHeight(c.rule("below")), bottom = siblingHeight(c.rule("above"));
        if (c.sizeH == -1) ch = Math.max(0, h - top - bottom - c.dy - c.rule("bottomMargin"));
        if (c.rule("centerInParent") != 0 || c.rule("centerHorizontal") != 0) dx = (w - cw) / 2;
        else if (c.rule("alignParentEnd") != 0 || c.rule("alignParentRight") != 0)
          dx = w - cw - c.rule("rightMargin");
        if (c.rule("centerInParent") != 0 || c.rule("centerVertical") != 0) dy = (h - ch) / 2;
        else if (c.rule("alignParentBottom") != 0 || bottom > 0) dy = h - bottom - ch - c.rule("bottomMargin");
        else dy += top;
        int start = c.dx, end = w - c.rule("rightMargin");
        boolean fromStart = false, fromEnd = false;
        for (View sibling : children) {
          if (sibling == c || sibling.visibility == 8 || sibling.id <= 0) continue;
          int id = sibling.id;
          int sx = sibling.rule("alignParentRight") != 0 || sibling.rule("alignParentEnd") != 0
              ? w - sibling.measuredWidth - sibling.rule("rightMargin") : sibling.dx;
          int sy = sibling.rule("alignParentBottom") != 0 ? h - sibling.measuredHeight - sibling.rule("bottomMargin") : sibling.dy;
          if (id == c.rule("alignLeft") || id == c.rule("rightOf")) {
            start += sx;
            if (id == c.rule("rightOf")) start += sibling.measuredWidth + sibling.rule("rightMargin");
            fromStart = true;
          }
          if (id == c.rule("alignRight") || id == c.rule("leftOf")) {
            end = sx - c.rule("rightMargin");
            end += id == c.rule("alignRight") ? sibling.measuredWidth : -sibling.rule("leftMargin");
            fromEnd = true;
          }
          if (id == c.rule("alignTop")) dy = sy;
          if (id == c.rule("alignBottom")) dy = sy + sibling.measuredHeight - ch;
        }
        if (fromStart || fromEnd) {
          int available = Math.max(0, end - start);
          if (fromStart && fromEnd || c.sizeW == -1) cw = available;
          else if (c.sizeW == -2) cw = Math.min(cw, available);
          dx = fromStart ? start : end - cw;
        }
      }
      if (vertical || !linear && c.compose) dx += switch (alignment & 7) {
        case 1 -> (w - cw) / 2;
        case 5 -> w - cw;
        default -> 0;
      };
      if (!vertical || !linear && c.compose) dy += switch (alignment & 112) {
        case 16 -> (h - ch) / 2;
        case 80 -> h - ch;
        default -> 0;
      };
      c.place(x + dx, y + dy, cw, ch);
      if (linear) {
        if (vertical) y += ch + spacing;
        else x += cw + spacing;
      }
    }
  }

  Object transform(int x, int y) {
    if (visibility != 0 || x < left || x >= left + width || y < top || y >= top + height) return null;
    for (int i = children.size() - 1; i >= 0; --i) {
      Object transform = children.get(i).transform(x, y);
      if (transform != null) return transform;
    }
    return onTransform;
  }

  boolean drag(int x, int y, int endX, int endY) {
    if (visibility != 0 || x < left || x >= left + width || y < top || y >= top + height) return false;
    for (int i = children.size() - 1; i >= 0; --i) {
      if (children.get(i).drag(x, y, endX, endY)) return true;
    }
    if (onDrag != null && Math.abs(endX - x) >= Math.abs(endY - y)) {
      onDrag.accept(endX - left);
      return true;
    }
    if (onScroll == null || endY == y) return false;
    onScroll.accept(y - endY);
    return true;
  }

  List<Object> attachListeners;
  record LayoutListener(Vm vm, Object peer) {}
  List<LayoutListener> layoutListeners;
  private int localLeft, localTop;
  boolean attached;
  Boolean clickableOverride;
  Object tooltip;
  boolean clickable() {
    if (clickableOverride != null) return clickableOverride;
    return click != null || onTouch != null || button || edit || onDrag != null;
  }

  View hit(int x, int y) {
    if (visibility != 0 || x < left || x >= left + width || y < top || y >= top + height) return null;
    for (int i = children.size() - 1; i >= 0; --i) {
      View hit = children.get(i).hit(x, y);
      if (hit != null) return hit;
    }
    return clickable() ? this : null;
  }

  List<View> visible() {
    List<View> views = new ArrayList<>();
    visit(views);
    return views;
  }

  private void visit(List<View> views) {
    if (visibility != 0) return;
    views.add(this);
    for (View child : children) child.visit(views);
  }

  int x() { return left + width / 2; }
  int y() { return top + height / 2; }

  View match(String query) {
    View line = null, hint = null;
    for (View v : visible()) {
      if (v.width <= 0 || v.height <= 0 || v.compose && !v.inViewport()) continue;
      if (v.label().trim().equalsIgnoreCase(query) || v.description.trim().equalsIgnoreCase(query)) return v;
      if (line == null && (hasLine(v.label(), query) || hasLine(v.description, query))) line = v;
      if (hint == null && v.hint.trim().equalsIgnoreCase(query)) hint = v;
    }
    return line != null ? line : hint;
  }

  private static boolean hasLine(String text, String query) {
    return text.indexOf('\n') >= 0 && text.lines().anyMatch(line -> line.trim().equalsIgnoreCase(query));
  }

  // Keep the text of a password out of nodes and screenshots.
  private String label() {
    return password && !text.isEmpty() ? "•••" : semanticText.isEmpty() ? text : semanticText;
  }

  private boolean inViewport() {
    for (View p = parent; p != null; p = p.parent) {
      if (p.onScroll != null && (top + height <= p.top || top >= p.top + p.height)) return false;
    }
    return true;
  }

  String nodes() {
    StringBuilder b = new StringBuilder();
    for (View v : visible()) {
      if (v.text.isEmpty() && v.semanticText.isEmpty() && v.description.isEmpty() && v.hint.isEmpty() && !v.clickable() && v.onScroll == null && v.testTag.isEmpty()) continue;
      b.append('[').append(v.left).append(',').append(v.top).append(',')
          .append(v.left + v.width).append(',').append(v.top + v.height).append("] ");
      if (v.edit) b.append(v.password ? "password-field " : "field ");
      if (v.clickable()) b.append("clickable ");
      if (v.width <= 0 || v.height <= 0 || v.left >= width || v.top >= height || v.compose && !v.inViewport()) b.append("offscreen ");
      attr(b, "text", v.label());
      attr(b, "hint", v.hint);
      attr(b, "desc", v.description);
      attr(b, "role", v.role);
      attr(b, v.tagsAsIds ? "id" : "tag", v.testTag);
      if (v.onScroll != null) attr(b, "actions", "scroll");
      else if (v.clickable() && v.enabled) attr(b, "actions", v.edit ? "click,set-text" : "click");
      b.append("; ");
    }
    return b.toString();
  }

  private static void attr(StringBuilder b, String key, String value) {
    if (value.isEmpty()) return;
    String escaped = value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
    b.append(key).append("=\"").append(escaped).append("\" ");
  }

  BufferedImage render(View focus) {
    // A control-only session needs no pixels, and retains no framebuffer between snapshots.
    BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
    Graphics2D g = image.createGraphics();
    try {
      g.setColor(Color.WHITE);
      g.fillRect(0, 0, width, height);
      g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
      draw(g, focus);
      return image;
    } finally {
      g.dispose();
    }
  }

  void shot(Path path, View focus) throws IOException {
    BufferedImage image = render(focus);
    try {
      Files.createDirectories(path.toAbsolutePath().getParent());
      try (var file = Files.newOutputStream(path);
           var out = new javax.imageio.stream.MemoryCacheImageOutputStream(file)) {
        if (!ImageIO.write(image, "png", out)) throw new IOException("No PNG writer");
      }
    } finally {
      image.flush();
    }
  }

  void draw(Graphics2D parentGraphics, View focus) {
    if (visibility != 0 || width == 0 || height == 0) return;
    Graphics2D g = (Graphics2D) parentGraphics.create();
    try {
      if (layer != null) layer.prepare(g);
      if (rotation != 0) g.rotate(Math.toRadians(rotation), x(), y());
      if (parent == null || !parent.noClip) g.clipRect(left, top, width, height);
      if (!shape.isEmpty()) ComposeDrawing.clip(g, this);
      if (radius > 0) g.clip(new java.awt.geom.RoundRectangle2D.Float(left, top, width, height, radius * 2, radius * 2));
      if (backgroundDrawable != null && backgroundDrawable.data instanceof Drawables d) {
        d.render(backgroundDrawable, g, left, top, width, height, focus);
      } else if (background != 0) {
        g.setColor(new Color(background, true));
        g.fillRect(left, top, width, height);
      } else if (button) {
        g.setColor(new Color(0xe1e7fa));
        g.fillRoundRect(left + 6, top + 6, width - 12, height - 12, 48, 48);
      }
      if (image != null && image.data instanceof Drawables d) {
        int w = width - padLeft - padRight, h = height - padTop - padBottom;
        float scale = d.width <= 0 || d.height <= 0 ? 0 : Math.min((float) w / d.width, (float) h / d.height);
        int dw = scale == 0 ? w : Math.round(d.width * scale), dh = scale == 0 ? h : Math.round(d.height * scale);
        if (imageMatrix != null && scaleType != null && "MATRIX".equals(scaleType.data)) {
          Graphics2D copy = (Graphics2D) g.create();
          try {
            copy.translate(left + padLeft, top + padTop);
            copy.transform((java.awt.geom.AffineTransform) imageMatrix.data);
            d.render(image, copy, 0, 0, d.width > 0 ? d.width : w, d.height > 0 ? d.height : h, focus);
          } finally { copy.dispose(); }
        } else d.render(image, g, left + padLeft + (w - dw) / 2, top + padTop + (h - dh) / 2, dw, dh, focus);
      }
      if (shader != null) shader.paint(g, left, top, width, height);
      if (!icon.isEmpty()) ComposeDrawing.icon(g, this);
      if (edit && !compose) {
        g.setColor(new Color(focus == this ? 0x2847aa : 0x84868a));
        g.fillRect(left + 12, top + height - 4, width - 24, 3);
      }
      if (!text.isEmpty() || !hint.isEmpty()) {
        g.setFont(new Font(Font.SANS_SERIF, button || bold ? Font.BOLD : Font.PLAIN, textSize));
        g.setColor(!enabled ? Color.GRAY : new Color(text.isEmpty() ? hintColor : textColor, true));
        String s = text.isEmpty() ? hint : label();
        if (allCaps) s = s.toUpperCase(java.util.Locale.ROOT);
        var fm = g.getFontMetrics();
        int room = width - padLeft - padRight - (compose ? 0 : 24);
        if (maxLines <= 0) s = "";
        else if (ellipsizeEnd && fm.stringWidth(s) > room) {
          int i = 0;
          for (int end = 0; end < s.length();) {
            end += Character.charCount(s.codePointAt(end));
            if (fm.stringWidth(s.substring(0, end) + "…") > room) break;
            i = end;
          }
          s = s.substring(0, i) + "…";
        }
        int x = (gravity & 7) == 1 ? x() - fm.stringWidth(s) / 2 : left + padLeft + (compose ? 0 : 12);
        int y = (gravity & 112) == 16 || edit || compose ? y() + (padTop - padBottom + fm.getAscent() - fm.getDescent()) / 2
                                            : top + padTop + fm.getAscent() + 6;
        int lineWidth = width - padLeft - padRight;
        if (!compose && !edit && !button && maxLines > 1 && !ellipsizeEnd && room > 0
            && (textWidth(s) > room || s.indexOf('\n') >= 0)) {
          int lineHeight = Math.round(textSize * 1.35f);
          y = top + padTop + Math.min(fm.getAscent(), textSize) + 6;
          for (String line : wrapText(s, room)) {
            if (y > top + height) break;
            int lineX = (gravity & 7) == 1 ? x() - fm.stringWidth(line) / 2 : left + padLeft + 12;
            g.drawString(line, lineX, y);
            y += lineHeight;
          }
        } else if (compose && !edit && fm.stringWidth(s) > lineWidth && s.indexOf(' ') > 0) {
          int start = 0;
          // Linux fallback fonts may have a line box substantially taller than
          // the em. Keep drawing in step with the line height used in measure().
          int lineHeight = Math.min(fm.getHeight(), Math.round(textSize * 1.35f));
          y = top + padTop + Math.min(fm.getAscent(), textSize);
          int remaining = maxLines;
          while (start < s.length() && y <= top + height && remaining-- > 0) {
            int split = s.length();
            while (split > start && fm.stringWidth(s.substring(start, split)) > lineWidth) {
              int candidate = s.lastIndexOf(' ', split - 1);
              if (candidate <= start) break;
              split = candidate;
            }
            g.drawString(s.substring(start, split), x, y);
            start = split + 1;
            y += lineHeight;
          }
        } else {
          g.drawString(s, x, y);
          if (textState != null && (textState.paintFlags & 8) != 0)
            g.fillRect(x, y + 2, fm.stringWidth(s), Math.max(1, textSize / 16));
          if (textState != null && (textState.paintFlags & 16) != 0)
            g.fillRect(x, y - fm.getAscent() / 3, fm.stringWidth(s), Math.max(1, textSize / 16));
        }
      }
      if (layer != null) layer.content(g, focus);
      if (layer == null || !layer.group) {
        for (int i = 0, count = children.size(); i < count; i++) {
          int index = customOrder == null ? i : (int) customOrder.call(peer, "getChildDrawingOrder", "(II)I", count, i);
          children.get(index).draw(g, focus);
        }
      }
      if (foregroundDrawable != null && foregroundDrawable.data instanceof Drawables d)
        d.render(foregroundDrawable, g, left, top, width, height, focus);
    } finally {
      g.dispose();
    }
  }
}
