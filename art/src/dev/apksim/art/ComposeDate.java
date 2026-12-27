package dev.apksim.art;

import java.time.*;
import java.time.format.*;
import java.time.temporal.WeekFields;
import java.util.Locale;

/** Material date pickers store the UTC midnight of the selected day, independent of the host zone. */
final class ComposeDate {
  private LocalDate selected;
  private YearMonth month;
  private final int first, last;
  private final Object selectable;
  private final Compose c;

  private static LocalDate date(Object millis) {
    return millis == null ? null : Instant.ofEpochMilli((long) Interpreter.identity(millis)).atZone(ZoneOffset.UTC).toLocalDate();
  }

  ComposeDate(Compose c, Object[] a) {
    this.c = c;
    selected = date(a[0]);
    LocalDate shown = date(a[1]);
    if (shown == null) shown = selected == null ? LocalDate.now(ZoneOffset.UTC) : selected;
    first = a[2] == null ? 1900 : (int) c.vm.call(a[2], "getFirst", "()I");
    last = a[2] == null ? 2100 : (int) c.vm.call(a[2], "getLast", "()I");
    selectable = a[4];
    month = YearMonth.from(shown);
  }

  private static long millis(LocalDate date) { return date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(); }
  Object selected() { return selected == null ? null : Interpreter.boxed(millis(selected)); }

  private View label(String title, int width, int height) {
    View v = c.add("TextView", null);
    v.text = title;
    v.gravity = 17;
    v.sizeH = height;
    if (width == 0) v.weight = 1;
    v.sizeW = width;
    return v;
  }

  private void arrow(int delta) {
    View v = label(delta < 0 ? "‹" : "›", 84, 84);
    v.textSize = 52;
    v.description = delta < 0 ? "Previous month" : "Next month";
    YearMonth next = month.plusMonths(delta);
    v.enabled = next.getYear() >= first && next.getYear() <= last;
    if (v.enabled) v.click = (Runnable) () -> { month = next; c.invalidate(); };
  }

  private void day(LocalDate date) {
    if (!YearMonth.from(date).equals(month)) {
      label("", 0, 80);
      return;
    }
    View v = label(Integer.toString(date.getDayOfMonth()), 0, 80);
    v.description = date.toString();
    v.enabled = date.getYear() >= first && date.getYear() <= last &&
        (selectable == null || (int) c.vm.call(selectable, "isSelectableYear", "(I)Z", date.getYear()) != 0
         && (int) c.vm.call(selectable, "isSelectableDate", "(J)Z", millis(date)) != 0);
    if (date.equals(selected)) {
      v.radius = 40;
      v.background = 0xff6750a4;
      v.textColor = 0xffffffff;
    }
    if (v.enabled) v.click = (Runnable) () -> { selected = date; c.invalidate(); };
    else v.textColor = 0xff999999;
  }

  void render(Object modifier) {
    Locale locale = c.vm.resources.locale();
    DayOfWeek week = WeekFields.of(locale).getFirstDayOfWeek();
    View picker = c.add("Column", modifier);
    picker.sizeW = -1;
    c.in(picker, () -> {
      View header = c.add("Row", null);
      header.sizeW = -1;
      c.in(header, () -> {
        arrow(-1);
        label(month.format(DateTimeFormatter.ofPattern("MMMM uuuu", locale)), 0, 84).textSize = 36;
        arrow(1);
      });
      View weekdays = c.add("Row", null);
      weekdays.sizeW = -1;
      c.in(weekdays, () -> {
        for (int i = 0; i < 7; i++) label(week.plus(i).getDisplayName(TextStyle.NARROW_STANDALONE, locale), 0, 68);
      });
      LocalDate start = month.atDay(1).with(java.time.temporal.TemporalAdjusters.previousOrSame(week));
      for (int i = 0; i < 6; i++) {
        LocalDate row = start.plusWeeks(i);
        View days = c.add("Row", null);
        days.sizeW = -1;
        c.in(days, () -> { for (int j = 0; j < 7; j++) day(row.plusDays(j)); });
      }
    });
  }
}
