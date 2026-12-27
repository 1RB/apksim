package dev.apksim.art;

import java.awt.*;
import java.awt.geom.Path2D;

/** Vector primitives for common material icon and shape names. Drawn only for pixel output. */
final class ComposeDrawing {
  private static Path2D radial(int points, double depth, boolean rounded) {
    Path2D path = new Path2D.Double();
    int steps = rounded ? 144 : points * 2;
    for (int i = 0; i < steps; i++) {
      double angle = i * 2 * Math.PI / steps;
      double amount = rounded ? (1 - Math.cos(points * angle)) / 2 : i % 2;
      double r = 1 - depth * amount;
      double x = Math.sin(angle) * r, y = -Math.cos(angle) * r;
      if (i == 0) path.moveTo(x, y);
      else path.lineTo(x, y);
    }
    path.closePath();
    return path;
  }

  static void clip(Graphics2D g, View view) {
    int points = switch (view.shape) {
      case "Clover4Leaf", "Cookie4Sided" -> 4;
      case "Pentagon" -> 5;
      case "Flower" -> 8;
      case "Cookie9Sided" -> 9;
      case "Sunny" -> 12;
      default -> 0;
    };
    if (points == 0) return;
    var transform = java.awt.geom.AffineTransform.getTranslateInstance(view.x(), view.y());
    transform.scale(view.width / 2d, view.height / 2d);
    g.clip(transform.createTransformedShape(radial(points, view.shape.equals("Flower") ? .25 : .14, true)));
  }

  static void icon(Graphics2D canvas, View view) {
    Graphics2D g = (Graphics2D) canvas.create();
    try {
      g.setColor(new Color(view.textColor, true));
      g.translate(view.x(), view.y());
      g.scale(view.width / 24d, view.height / 24d);
      g.setStroke(new BasicStroke(2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
      switch (view.icon) {
        case "CircularProgressIndicator" -> g.drawArc(-10, -10, 20, 20, 90, -view.arc);
        case "DateRange" -> {
          g.drawRoundRect(-9, -8, 18, 17, 3, 3);
          g.drawLine(-9, -3, 9, -3);
          g.drawLine(-5, -10, -5, -6);
          g.drawLine(5, -10, 5, -6);
          for (int x = -6; x <= 4; x += 5) g.fillRect(x, 1, 3, 3);
        }
        case "Share" -> {
          g.drawLine(-7, 0, 7, -7);
          g.drawLine(-7, 0, 7, 7);
          g.fillOval(-10, -3, 6, 6);
          g.fillOval(4, -10, 6, 6);
          g.fillOval(4, 4, 6, 6);
        }
        case "Checkbox" -> g.drawRoundRect(-9, -9, 18, 18, 3, 3);
        case "MoreVert" -> {
          for (int y = -7; y <= 7; y += 7) g.fillOval(-2, y - 2, 4, 4);
        }
        case "Add" -> {
          g.drawLine(0,-8,0,8);
          g.drawLine(-8,0,8,0);
        }
        case "Clear", "Close" -> {
          g.drawLine(-6,-6,6,6);
          g.drawLine(-6,6,6,-6);
        }
        case "Check" -> {
          g.drawLine(-8,0,-3,5);
          g.drawLine(-3,5,8,-6);
        }
        case "Search" -> {
          g.drawOval(-9,-9,13,13);
          g.drawLine(3,3,9,9);
        }
        case "Info" -> {
          g.drawOval(-9,-9,18,18);
          g.drawLine(0,0,0,5);
          g.fillOval(-1,-5,3,3);
        }
        case "Home" -> {
          g.drawLine(-10,-1,0,-9);
          g.drawLine(0,-9,10,-1);
          g.drawRect(-7,-1,14,9);
          g.fillRect(-2,3,4,5);
        }
        case "KeyboardArrowRight" -> {
          g.drawLine(-3,-6,3,0);
          g.drawLine(3,0,-3,6);
        }
        case "ArrowBack" -> {
          g.drawLine(-8,0,9,0);
          g.drawLine(-8,0,-1,-7);
          g.drawLine(-8,0,-1,7);
        }
        case "Place" -> {
          g.drawArc(-8,-10,16,16,-30,240);
          g.drawLine(-7,2,0,10);
          g.drawLine(7,2,0,10);
          g.drawOval(-2,-4,4,4);
        }
        case "Favorite", "FavoriteBorder" -> {
          Path2D path = new Path2D.Double();
          path.moveTo(0,9);
          path.curveTo(-20,-4,-5,-14,0,-5);
          path.curveTo(5,-14,20,-4,0,9);
          if (view.icon.equals("Favorite")) g.fill(path);
          else g.draw(path);
        }
        case "Settings" -> {
          g.drawOval(-7,-7,14,14);
          g.drawOval(-3,-3,6,6);
          for (int i = 0; i < 8; i++) {
            g.drawLine(0,7,0,10);
            g.rotate(Math.PI / 4);
          }
        }
        case "Star" -> {
          g.scale(10,10);
          g.setStroke(new BasicStroke(.16f));
          g.draw(radial(5, .5, false));
        }
        case "Refresh" -> {
          g.drawArc(-8,-8,16,16,55,280);
          g.drawLine(6,-6,6,-10);
          g.drawLine(6,-6,2,-6);
        }
        case "Edit" -> {
          g.drawLine(-8,8,7,-7);
          g.drawLine(-6,9,8,-5);
          g.drawLine(4,-8,8,-4);
        }
        default -> {
          // An unknown vector still has its accessible description and a visible fallback glyph.
          g.drawRoundRect(-8,-8,16,16,5,5);
        }
      }
    } finally { g.dispose(); }
  }
}
