package dev.teslacam.evidence;

import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import javax.imageio.ImageIO;

/**
 * Burns the recording clock into exported frames.
 *
 * <p>Homebrew's ffmpeg 9 formula is built without libfreetype, so the {@code drawtext} filter is
 * missing. The clock is painted here and composited with the {@code overlay} filter instead.
 */
final class TimestampOverlay {
  record Span(double startSeconds, double endSeconds, String text) {}

  static final class Prepared implements AutoCloseable {
    private final Path directory;
    private final Path concatFile;

    private Prepared(Path directory, Path concatFile) {
      this.directory = directory;
      this.concatFile = concatFile;
    }

    Path concatFile() {
      return concatFile;
    }

    @Override
    public void close() {
      if (!Files.exists(directory)) {
        return;
      }
      try (var walk = Files.walk(directory)) {
        walk.sorted(Comparator.reverseOrder())
            .forEach(
                path -> {
                  try {
                    Files.deleteIfExists(path);
                  } catch (IOException ignored) {
                    // A leftover overlay frame should not hide the ffmpeg result.
                  }
                });
      } catch (IOException ignored) {
        // Same as above: cleanup is best-effort.
      }
    }
  }

  private TimestampOverlay() {}

  static List<Span> spans(WindowPlanner.PlannedWindow window) {
    List<WindowPlanner.ClipPiece> pieces = window.pieces();
    if (pieces.isEmpty()) {
      throw new IllegalArgumentException("Cannot overlay timestamps on an empty window.");
    }
    List<Span> spans = new ArrayList<>();
    double cursor = 0;
    for (WindowPlanner.ClipPiece piece : pieces) {
      double pieceStart = cursor;
      double pieceEnd = cursor + piece.durationSeconds();
      LocalDateTime wallStart = RecordingClock.pieceWallStart(piece);
      double time = pieceStart;
      int guard = 0;
      while (time < pieceEnd - 1e-6) {
        if (++guard > 100_000) {
          throw new IllegalStateException("Overlay span did not advance.");
        }
        LocalDateTime wall = RecordingClock.plusSeconds(wallStart, time - pieceStart);
        double wallEpoch = RecordingClock.naiveUtcEpochSeconds(wall);
        double untilNextSecond = Math.floor(wallEpoch) + 1.0 - wallEpoch;
        // An exact second boundary belongs to the second that is just starting.
        if (untilNextSecond < 1e-6) {
          untilNextSecond = 1.0;
        }
        double end = Math.min(pieceEnd, time + untilNextSecond);
        if (end <= time + 1e-9) {
          end = pieceEnd;
        }
        spans.add(new Span(time, end, RecordingClock.OVERLAY_FORMAT.format(wall)));
        time = end;
      }
      cursor = pieceEnd;
    }
    return spans;
  }

  static Prepared prepare(WindowPlanner.PlannedWindow window, int width, int height) throws IOException {
    if (width <= 0 || height <= 0) {
      throw new IOException("Cannot overlay timestamps on a " + width + "x" + height + " frame.");
    }
    List<Span> spans = spans(window);
    Path directory = Files.createTempDirectory("teslacut-overlay-");
    Path concatFile = directory.resolve("overlay.ffconcat");
    StringBuilder script = new StringBuilder("ffconcat version 1.0\n");
    Path lastFrame = null;
    for (int i = 0; i < spans.size(); i++) {
      Span span = spans.get(i);
      Path frame = directory.resolve(String.format(Locale.ROOT, "frame-%04d.png", i));
      ImageIO.write(render(span.text(), width, height), "PNG", frame.toFile());
      script.append(fileLine(frame));
      script.append(String.format(Locale.ROOT, "duration %.6f%n", span.endSeconds() - span.startSeconds()));
      lastFrame = frame;
    }
    // concat demuxer applies duration to the following file boundary, so the last frame is repeated.
    if (lastFrame != null) {
      script.append(fileLine(lastFrame));
    }
    Files.writeString(concatFile, script.toString(), StandardCharsets.UTF_8);
    return new Prepared(directory, concatFile);
  }

  private static String fileLine(Path frame) {
    String path = frame.toAbsolutePath().toString().replace("'", "'\\''");
    return "file '" + path + "'\n";
  }

  private static BufferedImage render(String text, int width, int height) {
    BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
    Graphics2D graphics = image.createGraphics();
    try {
      graphics.setComposite(AlphaComposite.Clear);
      graphics.fillRect(0, 0, width, height);
      graphics.setComposite(AlphaComposite.SrcOver);
      graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
      graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

      int fontSize = Math.max(18, height / 18);
      graphics.setFont(new Font(Font.SANS_SERIF, Font.BOLD, fontSize));
      FontMetrics metrics = graphics.getFontMetrics();
      int x = 16;
      int baseline = 16 + metrics.getAscent();
      // A one-pixel stroke keeps the white digits readable without a filled background.
      graphics.setColor(Color.BLACK);
      for (int dx = -1; dx <= 1; dx++) {
        for (int dy = -1; dy <= 1; dy++) {
          if (dx != 0 || dy != 0) {
            graphics.drawString(text, x + dx, baseline + dy);
          }
        }
      }
      graphics.setColor(Color.WHITE);
      graphics.drawString(text, x, baseline);
      return image;
    } finally {
      graphics.dispose();
    }
  }
}
