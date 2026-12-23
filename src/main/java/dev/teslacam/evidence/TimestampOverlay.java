package dev.teslacam.evidence;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/** Builds the ffmpeg drawtext chain that burns recording time into exported frames. */
final class TimestampOverlay {
  private static final List<String> FONT_CANDIDATES =
      List.of(
          "/usr/share/fonts/truetype/dejavu/DejaVuSansMono-Bold.ttf",
          "/usr/share/fonts/truetype/liberation/LiberationMono-Bold.ttf",
          "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf",
          "/usr/share/fonts/truetype/liberation/LiberationSans-Bold.ttf",
          "/System/Library/Fonts/Supplemental/Courier New Bold.ttf",
          "/System/Library/Fonts/Supplemental/Arial Bold.ttf",
          "/Library/Fonts/Arial Bold.ttf",
          "/System/Library/Fonts/Menlo.ttc",
          "C:\\Windows\\Fonts\\consolab.ttf",
          "C:\\Windows\\Fonts\\arialbd.ttf",
          "C:\\Windows\\Fonts\\courbd.ttf");

  private TimestampOverlay() {}

  static String videoFilter(WindowPlanner.PlannedWindow window) {
    List<WindowPlanner.ClipPiece> pieces = window.pieces();
    if (pieces.isEmpty()) {
      throw new IllegalArgumentException("Cannot overlay timestamps on an empty window.");
    }
    String font = fontOption();
    StringBuilder filter = new StringBuilder();
    double cursor = 0;
    for (int i = 0; i < pieces.size(); i++) {
      WindowPlanner.ClipPiece piece = pieces.get(i);
      double start = cursor;
      double end = cursor + piece.durationSeconds();
      if (i > 0) {
        filter.append(',');
      }
      filter.append(drawtext(font, piece, start, end, i == 0, i == pieces.size() - 1));
      cursor = end;
    }
    return filter.toString();
  }

  static String findFontFile() {
    for (String candidate : FONT_CANDIDATES) {
      if (Files.isRegularFile(Path.of(candidate))) {
        return candidate;
      }
    }
    return null;
  }

  private static String drawtext(
      String font,
      WindowPlanner.ClipPiece piece,
      double exportedStart,
      double exportedEnd,
      boolean first,
      boolean last) {
    double offset = RecordingClock.gmtimeOffsetSeconds(piece, exportedStart);
    String text =
        "%{pts\\:gmtime\\:"
            + formatOffset(offset)
            + "\\:%Y-%m-%d %H\\\\\\:%M\\\\\\:%S}";
    StringBuilder draw = new StringBuilder();
    draw.append("drawtext=").append(font);
    draw.append(":text='").append(text).append("'");
    draw.append(":fontsize='max(18\\,h/18)'");
    draw.append(":fontcolor=white");
    draw.append(":borderw=2");
    draw.append(":bordercolor=black");
    draw.append(":box=1");
    draw.append(":boxcolor=black@0.65");
    draw.append(":boxborderw=8");
    draw.append(":x=16");
    draw.append(":y=h-th-16");
    String enable = enableExpression(exportedStart, exportedEnd, first, last);
    if (enable != null) {
      draw.append(":enable='").append(enable).append("'");
    }
    return draw.toString();
  }

  private static String enableExpression(double start, double end, boolean first, boolean last) {
    if (first && last) {
      return null;
    }
    if (first) {
      return "lt(t," + formatOffset(end) + ")";
    }
    if (last) {
      return "gte(t," + formatOffset(start) + ")";
    }
    return "gte(t," + formatOffset(start) + ")*lt(t," + formatOffset(end) + ")";
  }

  private static String fontOption() {
    String fontFile = findFontFile();
    if (fontFile == null) {
      return "font=Sans";
    }
    return "fontfile=" + escapeFilterPath(fontFile);
  }

  static String escapeFilterPath(String path) {
    return path.replace("\\", "\\\\").replace(":", "\\:").replace("'", "\\'");
  }

  private static String formatOffset(double seconds) {
    return String.format(Locale.ROOT, "%.3f", seconds);
  }
}
