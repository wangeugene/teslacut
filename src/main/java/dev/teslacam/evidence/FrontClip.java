package dev.teslacam.evidence;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Optional;

record FrontClip(Path path, LocalDateTime start) {
  private static final DateTimeFormatter SECONDS = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss");
  private static final DateTimeFormatter MINUTES = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm");

  static Optional<FrontClip> parse(Path path) {
    String name = path.getFileName().toString();
    if (!name.toLowerCase(Locale.ROOT).endsWith("-front.mp4")) {
      return Optional.empty();
    }
    String stamp = name.substring(0, name.length() - "-front.mp4".length());
    try {
      LocalDateTime start =
          stamp.length() == 16 ? LocalDateTime.parse(stamp, MINUTES) : LocalDateTime.parse(stamp, SECONDS);
      return Optional.of(new FrontClip(path, start));
    } catch (DateTimeParseException e) {
      return Optional.empty();
    }
  }
}
