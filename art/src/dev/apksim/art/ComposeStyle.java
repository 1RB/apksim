package dev.apksim.art;

import static dev.apksim.art.Compose.*;
import java.util.Arrays;
import java.util.List;

/** Material's packed sRGB colors and the theme inherited by nested content calls. */
final class ComposeStyle {
  private static final List<String> COLORS = Arrays.asList(("""
      Primary OnPrimary PrimaryContainer OnPrimaryContainer InversePrimary Secondary OnSecondary
      SecondaryContainer OnSecondaryContainer Tertiary OnTertiary TertiaryContainer OnTertiaryContainer
      Background OnBackground Surface OnSurface SurfaceVariant OnSurfaceVariant SurfaceTint InverseSurface
      InverseOnSurface Error OnError ErrorContainer OnErrorContainer Outline OutlineVariant Scrim
      SurfaceBright SurfaceContainer SurfaceContainerHigh SurfaceContainerHighest SurfaceContainerLow
      SurfaceContainerLowest SurfaceDim PrimaryFixed PrimaryFixedDim OnPrimaryFixed OnPrimaryFixedVariant
      SecondaryFixed SecondaryFixedDim OnSecondaryFixed OnSecondaryFixedVariant TertiaryFixed
      TertiaryFixedDim OnTertiaryFixed OnTertiaryFixedVariant""").split("\\s+"));

  // Packed sRGB in the same order as ColorScheme. Only allocated on the default-theme path.
  private static Vm.Obj defaultScheme(String type) {
    int[] colors = {
        0x6750a4, 0xffffff, 0xeaddff, 0x21005d, 0xd0bcff, 0x625b71, 0xffffff, 0xe8def8,
        0x1d192b, 0x7d5260, 0xffffff, 0xffd8e4, 0x31111d, 0xfffbfe, 0x1c1b1f, 0xfffbfe,
        0x1c1b1f, 0xe7e0ec, 0x49454f, 0x6750a4, 0x313033, 0xf4eff4, 0xb3261e, 0xffffff,
        0xf9dedc, 0x410e0b, 0x79747e, 0xcac4d0, 0x000000, 0xfff8ff, 0xf3edf7, 0xece6f0,
        0xe6e0e9, 0xf7f2fa, 0xffffff, 0xded8e1, 0xeaddff, 0xd0bcff, 0x21005d, 0x4f378b,
        0xe8def8, 0xccc2dc, 0x1d192b, 0x4a4458, 0xffd8e4, 0xefb8c8, 0x31111d, 0x633b48
    };
    Object[] packed = new Object[colors.length];
    for (int i = 0; i < colors.length; i++) packed[i] = (0xff000000L | colors[i]) << 32;
    return obj(type, packed);
  }

  static boolean handles(String owner) {
    return owner.startsWith(PREFIX + "material") || owner.startsWith(PREFIX + "foundation/shape/")
        || owner.startsWith(PREFIX + "ui/graphics/Color") || owner.startsWith(PREFIX + "ui/text/");
  }

  static Object invoke(Compose c, String owner, String name, String ret, Object receiver, Object[] a) {
    if (owner.endsWith("/SnackbarHostState;")) {
      if (name.equals("<init>")) return null;
      if (name.equals("showSnackbar")) {
        ((Vm.Obj) a[0]).data = a[1];
        c.invalidate();
        return null;
      }
    }
    if (name.startsWith("get")) {
      String key = name.substring(3);
      if (owner.endsWith("/ColorScheme;")) {
        int index = COLORS.indexOf(key);
        if (index >= 0 && data(receiver) instanceof Object[] values && index < values.length) return values[index];
      }
      if (owner.contains("/material/icons/") || owner.endsWith("/MaterialShapes$Companion;")
          || owner.endsWith("/Typography;") || owner.endsWith("/Shapes;")) return obj(ret, key);
    }
    return switch (name) {
      case "rememberDatePickerState" -> c.remember(() -> obj(ret, new ComposeDate(c, a)));
      case "getSelectedDateMillis" -> ((ComposeDate) data(receiver)).selected();
      case "Color" -> ((Number) a[0]).longValue() << 32;
      case "getTransparent" -> 0L;
      case "lightColorScheme", "darkColorScheme" -> obj(ret, a);
      case "MaterialTheme", "MaterialExpressiveTheme" -> {
        Object before = c.scheme;
        if (a[0] != null) c.scheme = a[0];
        try { c.content(a[a.length - 4]); }
        finally { c.scheme = before; }
        yield null;
      }
      case "getColorScheme" -> {
        if (c.scheme == null) c.scheme = defaultScheme(ret);
        yield c.scheme;
      }
      case "getTypography", "getMotionScheme", "getShapes", "expressive", "fastSpatialSpec", "slowSpatialSpec",
           "connectedLeadingButtonShapes", "connectedMiddleButtonShapes", "connectedTrailingButtonShapes",
           "vibrantFloatingToolbarColors", "shapesFor" -> obj(ret, name);
      case "exitUntilCollapsedScrollBehavior" -> c.remember(() -> obj(ret, new ComposeLayout.Collapse()));
      case "getNestedScrollConnection" -> obj(ret, data(receiver));
      case "textStyleFor" -> obj(ret, "TitleMedium");
      case "contentPaddingFor" -> c.padding(40, 16, 40, 16);
      case "getMediumContainerHeight" -> Float.floatToIntBits(56f);
      case "getCenter" -> 1;
      case "colors" -> obj(ret, a[4]);
      case "segmentedColors", "cardColors" -> obj(ret, a[0]);
      case "segmentedShapes" -> obj(ret, new int[]{(int) a[0], (int) a[1]});
      case "getConnectedSpaceBetween", "getSegmentedGap" -> Float.floatToIntBits(2f);
      case "getIconSize" -> Float.floatToIntBits(18f);
      case "getSearch" -> 3;
      case "getClip" -> 1;
      case "getEllipsis" -> 2;
      case "getCircleShape" -> obj(ret, "Circle");
      case "RoundedCornerShape" -> obj(ret, Math.round(2f * Float.intBitsToFloat((int) a[0])));
      case "toShape" -> obj(ret, data(a[0]));
      default -> throw new UnsupportedOperationException(owner + "." + name);
    };
  }
}
