package dev.teslacam.evidence;

import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;

record TimedFrontClip(Path path, LocalDateTime start, double durationSeconds) {
  LocalDateTime end() {
    long nanos = Math.round(durationSeconds * 1_000_000_000d);
    return start.plus(Duration.ofNanos(Math.max(nanos, 0)));
  }

  boolean covers(LocalDateTime instant) {
    return !instant.isBefore(start) && instant.isBefore(end());
  }
}
