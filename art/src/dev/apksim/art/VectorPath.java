package dev.apksim.art;

import java.awt.geom.Path2D;
import java.util.regex.*;

/** Parse VectorDrawable pathData, whose command syntax follows SVG. */
final class VectorPath {
  private static final Pattern NUMBER = Pattern.compile("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?");
  private final String data;
  private final Matcher number;
  private int pos;

  private VectorPath(String data) {
    this.data = data;
    number = NUMBER.matcher(data);
  }

  private boolean more() {
    while (pos < data.length() && (data.charAt(pos) == ',' || Character.isWhitespace(data.charAt(pos)))) pos++;
    return pos < data.length();
  }

  private double next() {
    if (!more() || !number.region(pos, data.length()).lookingAt()) throw new IllegalArgumentException("bad vector coordinate");
    pos = number.end();
    double n = Double.parseDouble(number.group());
    if (!Double.isFinite(n)) throw new IllegalArgumentException("invalid vector coordinate");
    return n;
  }

  // SVG endpoint-to-center conversion in the unit ellipse's coordinate system.
  private static void arc(Path2D out, double x, double y, double rx, double ry, double angle,
                          boolean large, boolean sweep, double endX, double endY) {
    if (x == endX && y == endY) return;
    if (rx == 0 || ry == 0) { out.lineTo(endX, endY); return; }
    rx = Math.abs(rx);
    ry = Math.abs(ry);
    double theta = Math.toRadians(angle % 360), cos = Math.cos(theta), sin = Math.sin(theta);
    double dx = (x - endX) / 2, dy = (y - endY) / 2;
    double u = (cos * dx + sin * dy) / rx, v = (-sin * dx + cos * dy) / ry;
    double scale = Math.max(1, Math.hypot(u, v));
    rx *= scale;
    ry *= scale;
    u /= scale;
    v /= scale;
    double k = (large == sweep ? -1 : 1) * Math.sqrt(Math.max(0, 1 / (u*u + v*v) - 1));
    double ox = k * v, oy = -k * u;
    double cx = (x + endX) / 2 + cos * rx * ox - sin * ry * oy;
    double cy = (y + endY) / 2 + sin * rx * ox + cos * ry * oy;
    double start = Math.atan2(v - oy, u - ox);
    double delta = Math.atan2(-v - oy, -u - ox) - start;
    if (sweep && delta < 0) delta += 2 * Math.PI;
    if (!sweep && delta > 0) delta -= 2 * Math.PI;
    var transform = java.awt.geom.AffineTransform.getTranslateInstance(cx, cy);
    transform.rotate(theta);
    transform.scale(rx, ry);
    var ellipse = new java.awt.geom.Arc2D.Double(-1, -1, 2, 2, -Math.toDegrees(start), -Math.toDegrees(delta),
        java.awt.geom.Arc2D.OPEN);
    out.append(ellipse.getPathIterator(transform), true);
  }

  static Path2D parse(String data) {
    VectorPath p = new VectorPath(data);
    Path2D.Double result = new Path2D.Double();
    char command = 0, prev = 0;
    double x = 0, y = 0, startX = 0, startY = 0, cx = 0, cy = 0;
    int limit = 65536;
    while (p.more()) {
      if (--limit < 0) throw new IllegalArgumentException("vector path too large");
      char c = data.charAt(p.pos);
      if (Character.isLetter(c)) { command = c; p.pos++; }
      double dx = Character.isLowerCase(command) ? x : 0, dy = Character.isLowerCase(command) ? y : 0;
      char current = Character.toUpperCase(command);
      switch (current) {
        case 'M' -> {
          result.moveTo(startX = x = dx + p.next(), startY = y = dy + p.next());
          command = command == 'm' ? 'l' : 'L';
        }
        case 'A' -> {
          double rx = p.next(), ry = p.next(), angle = p.next();
          boolean large = p.next() != 0, sweep = p.next() != 0;
          double endX = dx + p.next(), endY = dy + p.next();
          arc(result, x, y, rx, ry, angle, large, sweep, endX, endY);
          x = endX;
          y = endY;
        }
        case 'L' -> result.lineTo(x = dx + p.next(), y = dy + p.next());
        case 'H' -> result.lineTo(x = dx + p.next(), y);
        case 'V' -> result.lineTo(x, y = dy + p.next());
        case 'Z' -> { result.closePath(); x = startX; y = startY; command = 0; }
        case 'C', 'S' -> {
          boolean reflect = prev == 'C' || prev == 'S';
          double ax = current == 'C' ? dx + p.next() : reflect ? 2*x - cx : x;
          double ay = current == 'C' ? dy + p.next() : reflect ? 2*y - cy : y;
          result.curveTo(ax, ay, cx = dx + p.next(), cy = dy + p.next(), x = dx + p.next(), y = dy + p.next());
        }
        case 'Q', 'T' -> {
          boolean reflect = prev == 'Q' || prev == 'T';
          cx = current == 'Q' ? dx + p.next() : reflect ? 2*x - cx : x;
          cy = current == 'Q' ? dy + p.next() : reflect ? 2*y - cy : y;
          result.quadTo(cx, cy, x = dx + p.next(), y = dy + p.next());
        }
        default -> throw new UnsupportedOperationException("vector path command " + command);
      }
      prev = current;
    }
    return result;
  }
}
