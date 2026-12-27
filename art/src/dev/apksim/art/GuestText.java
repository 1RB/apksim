package dev.apksim.art;

import dev.apksim.art.Vm.Obj;
import java.util.IdentityHashMap;

/** Editable text, selections and composing spans used by view input connections. */
final class GuestText implements CharSequence {
  static final String BUILDER = "Landroid/text/SpannableStringBuilder;";
  static final String INPUT = "Landroid/view/inputmethod/BaseInputConnection;";
  static final String SELECTION = "Landroid/text/Selection;";
  record Lines(Obj paint, java.util.List<Float> widths) {
    static Lines measure(CharSequence content, Obj paint, int width) {
      var ink = (GuestCanvas.Ink) paint.data;
      var font = new java.awt.Font(java.awt.Font.SANS_SERIF, java.awt.Font.PLAIN, 1).deriveFont(ink.textSize);
      var metrics = new java.awt.font.FontRenderContext(null, ink.aa, true);
      var widths = new java.util.ArrayList<Float>();
      for (String paragraph : content.toString().split("\\n", -1)) {
        if (paragraph.isEmpty()) { widths.add(0f); continue; }
        var text = new java.text.AttributedString(paragraph);
        text.addAttribute(java.awt.font.TextAttribute.FONT, font);
        var breaker = new java.awt.font.LineBreakMeasurer(text.getIterator(), metrics);
        while (breaker.getPosition() < paragraph.length())
          widths.add(breaker.nextLayout(Math.max(1, width)).getAdvance());
      }
      return new Lines(paint, widths);
    }
  }

  private static final Object COMPOSING = new Object();
  private final StringBuilder text = new StringBuilder();
  private final IdentityHashMap<Object, Span> spans = new IdentityHashMap<>();
  private int start = -1, end = -1;
  private record Span(int start, int end, int flags) {}

  @Override public String toString() { return text.toString(); }
  public int length() { return text.length(); }
  public char charAt(int i) { return text.charAt(i); }
  public CharSequence subSequence(int i, int j) { return text.substring(i, j); }

  private static int move(int i, int from, int to, int length) {
    return i < from ? i : i <= to ? from + length : i + length - (to - from);
  }

  private void replace(int from, int to, String value) {
    text.replace(from, to, value);
    int n = value.length();
    start = move(start, from, to, n);
    end = move(end, from, to, n);
    spans.replaceAll((key, span) -> new Span(move(span.start, from, to, n), move(span.end, from, to, n), span.flags));
  }

  static Object invoke(String owner, Obj self, String method, Object[] a) {
    if (owner.equals(BUILDER) && method.startsWith("<init>(")) {
      GuestText value = new GuestText();
      if (a.length == 1) value.text.append(a[0]);
      if (a.length == 3) value.text.append(a[0].toString(), (int) a[1], (int) a[2]);
      self.data = value;
      return null;
    }
    if (owner.equals(INPUT) && method.equals("<init>(Landroid/view/View;Z)V")) {
      self.data = a[0];
      return null;
    }
    Object item = self == null && a.length != 0 ? a[0] : self;
    GuestText value = item instanceof Obj o && o.data instanceof GuestText t ? t : null;
    if (method.equals("getSelectionStart(Ljava/lang/CharSequence;)I")) return value == null ? -1 : value.start;
    if (method.equals("getSelectionEnd(Ljava/lang/CharSequence;)I")) return value == null ? -1 : value.end;
    if (value == null) throw new UnsupportedOperationException(owner + "." + method);
    switch (method) {
      case "getComposingSpanStart(Landroid/text/Spannable;)I", "getComposingSpanEnd(Landroid/text/Spannable;)I" -> {
        Span span = value.spans.get(COMPOSING);
        return span == null ? -1 : method.startsWith("getComposingSpanStart") ? span.start : span.end;
      }
      case "setComposingSpans(Landroid/text/Spannable;)V", "setComposingSpans(Landroid/text/Spannable;II)V" -> {
        int from = a.length == 1 ? 0 : (int) a[1];
        int to = a.length == 1 ? value.length() : (int) a[2];
        java.util.Objects.checkFromToIndex(from, to, value.length());
        value.spans.replaceAll((key, span) -> span.start >= to || span.end <= from ? span :
            new Span(span.start, span.end, (span.flags & ~0x33) | 0x121));
        value.spans.put(COMPOSING, new Span(from, to, 0x121));
      }
      case "removeComposingSpans(Landroid/text/Spannable;)V" -> value.spans.entrySet().removeIf(e -> (e.getValue().flags & 256) != 0);
      case "setSelection(Landroid/text/Spannable;I)V", "setSelection(Landroid/text/Spannable;II)V" -> {
        value.start = (int) a[1];
        value.end = (int) a[a.length - 1];
      }
      case "removeSelection(Landroid/text/Spannable;)V" -> value.start = value.end = -1;
      case "length()I" -> { return value.length(); }
      case "charAt(I)C" -> { return (int) value.charAt((int) a[0]); }
      case "subSequence(II)Ljava/lang/CharSequence;" -> { return value.subSequence((int) a[0], (int) a[1]); }
      case "toString()Ljava/lang/String;" -> { return value.toString(); }
      case "clear()V" -> value.replace(0, value.length(), "");
      case "setSpan(Ljava/lang/Object;III)V" -> value.spans.put(a[0], new Span((int) a[1], (int) a[2], (int) a[3]));
      case "removeSpan(Ljava/lang/Object;)V" -> value.spans.remove(a[0]);
      case "getSpanStart(Ljava/lang/Object;)I", "getSpanEnd(Ljava/lang/Object;)I", "getSpanFlags(Ljava/lang/Object;)I" -> {
        Span span = value.spans.get(a[0]);
        if (method.startsWith("getSpanFlags")) return span == null ? 0 : span.flags;
        return span == null ? -1 : method.startsWith("getSpanStart") ? span.start : span.end;
      }
      case "append(C)" + BUILDER -> { value.text.append((char) (int) a[0]); return self; }
      case "append(Ljava/lang/CharSequence;)" + BUILDER -> { value.text.append(a[0]); return self; }
      case "replace(IILjava/lang/CharSequence;)" + BUILDER, "replace(IILjava/lang/CharSequence;II)" + BUILDER -> {
        String input = a[2].toString();
        value.replace((int) a[0], (int) a[1], a.length == 3 ? input : input.substring((int) a[3], (int) a[4]));
        return self;
      }
      case "insert(ILjava/lang/CharSequence;)" + BUILDER -> {
        value.replace((int) a[0], (int) a[0], a[1].toString());
        return self;
      }
      case "delete(II)" + BUILDER -> { value.replace((int) a[0], (int) a[1], ""); return self; }
      default -> throw new UnsupportedOperationException(owner + "." + method);
    }
    return null;
  }
}
