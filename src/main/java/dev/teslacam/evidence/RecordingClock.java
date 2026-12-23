package dev.teslacam.evidence;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/**
 * Maps a moment in an exported evidence clip back to the wall-clock time of the
 * original TeslaCam segment. The segment start comes from the source filename;
 * elapsed playback inside that segment is added on top.
 */
final class RecordingClock {
  static final DateTimeFormatter OVERLAY_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  static final String OVERLAY_FORMAT_NAME = "yyyy-MM-dd HH:mm:ss";

  record FrameTime(
      LocalDateTime recordingTime, String sourceFile, double sourceOffsetSeconds, int pieceIndex) {
    String overlayText() {
      return OVERLAY_FORMAT.format(recordingTime);
    }
  }

  private RecordingClock() {}

  static FrameTime at(WindowPlanner.PlannedWindow window, double exportedSeconds) {
    List<WindowPlanner.ClipPiece> pieces = window.pieces();
    if (pieces.isEmpty()) {
      throw new IllegalArgumentException("The planned window has no source pieces.");
    }
    double t = Math.max(0, exportedSeconds);
    double cursor = 0;
    for (int i = 0; i < pieces.size(); i++) {
      WindowPlanner.ClipPiece piece = pieces.get(i);
      double pieceEnd = cursor + piece.durationSeconds();
      boolean last = i == pieces.size() - 1;
      if (t < pieceEnd - 1e-9 || last) {
        double within = t - cursor;
        if (within < 0) {
          within = 0;
        }
        if (within > piece.durationSeconds()) {
          within = piece.durationSeconds();
        }
        double sourceOffset = piece.offsetSeconds() + within;
        return new FrameTime(
            plusSeconds(piece.clip().start(), sourceOffset),
            piece.clip().path().getFileName().toString(),
            sourceOffset,
            i);
      }
      cursor = pieceEnd;
    }
    throw new IllegalStateException("Could not map exported time " + exportedSeconds + " onto the source clips.");
  }

  static double exportedStartSeconds(WindowPlanner.PlannedWindow window, int pieceIndex) {
    double start = 0;
    for (int i = 0; i < pieceIndex; i++) {
      start += window.pieces().get(i).durationSeconds();
    }
    return start;
  }

  static LocalDateTime pieceWallStart(WindowPlanner.ClipPiece piece) {
    return plusSeconds(piece.clip().start(), piece.offsetSeconds());
  }

  /**
   * Offset passed to ffmpeg {@code gmtime}. TeslaCam timestamps are naive local
   * times, so they are treated as UTC to avoid shifting the digits through the
   * machine timezone.
   */
  static double gmtimeOffsetSeconds(WindowPlanner.ClipPiece piece, double exportedStartSeconds) {
    return naiveUtcEpochSeconds(pieceWallStart(piece)) - exportedStartSeconds;
  }

  static double naiveUtcEpochSeconds(LocalDateTime time) {
    return time.toEpochSecond(ZoneOffset.UTC) + time.getNano() / 1_000_000_000d;
  }

  static LocalDateTime plusSeconds(LocalDateTime start, double seconds) {
    long nanos = Math.round(seconds * 1_000_000_000d);
    return start.plus(Duration.ofNanos(nanos));
  }

  static String formatSeconds(double seconds) {
    return String.format(Locale.ROOT, "%.3f", seconds);
  }
}
