package dev.teslacam.evidence;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

final class WindowPlanner {
  static final Duration HALF_WINDOW = Duration.ofSeconds(5);
  static final double MIN_USABLE_SECONDS = 1.0;

  record ClipPiece(TimedFrontClip clip, double offsetSeconds, double durationSeconds) {}

  record PlannedWindow(
      LocalDateTime requestedStart,
      LocalDateTime requestedEnd,
      LocalDateTime actualStart,
      LocalDateTime actualEnd,
      List<ClipPiece> pieces) {
    double durationSeconds() {
      return pieces.stream().mapToDouble(ClipPiece::durationSeconds).sum();
    }
  }

  PlannedWindow plan(LocalDateTime eventTime, List<TimedFrontClip> clips) {
    if (clips.isEmpty()) {
      throw new IllegalArgumentException("No front-camera clips were found for this event.");
    }
    List<TimedFrontClip> ordered = new ArrayList<>(clips);
    ordered.sort(Comparator.comparing(TimedFrontClip::start).thenComparing(clip -> clip.path().toString()));

    TimedFrontClip host = findHost(eventTime, ordered);
    LocalDateTime coverageStart = host.start();
    LocalDateTime coverageEnd = host.end();

    int hostIndex = ordered.indexOf(host);
    for (int i = hostIndex - 1; i >= 0; i--) {
      TimedFrontClip previous = ordered.get(i);
      if (previous.end().isBefore(coverageStart.minusSeconds(1))) {
        break;
      }
      if (previous.start().isBefore(coverageStart)) {
        coverageStart = previous.start();
      }
      if (previous.end().isAfter(coverageEnd)) {
        coverageEnd = previous.end();
      }
    }
    for (int i = hostIndex + 1; i < ordered.size(); i++) {
      TimedFrontClip next = ordered.get(i);
      if (next.start().isAfter(coverageEnd.plusSeconds(1))) {
        break;
      }
      if (next.end().isAfter(coverageEnd)) {
        coverageEnd = next.end();
      }
      if (next.start().isBefore(coverageStart)) {
        coverageStart = next.start();
      }
    }

    LocalDateTime requestedStart = eventTime.minus(HALF_WINDOW);
    LocalDateTime requestedEnd = eventTime.plus(HALF_WINDOW);
    LocalDateTime actualStart = requestedStart.isBefore(coverageStart) ? coverageStart : requestedStart;
    LocalDateTime actualEnd = requestedEnd.isAfter(coverageEnd) ? coverageEnd : requestedEnd;
    if (!actualEnd.isAfter(actualStart)) {
      throw new IllegalArgumentException("The Jump To Event timestamp is outside the recorded front-camera footage.");
    }

    List<ClipPiece> pieces = cutPieces(ordered, actualStart, actualEnd);
    double duration = pieces.stream().mapToDouble(ClipPiece::durationSeconds).sum();
    if (duration < MIN_USABLE_SECONDS) {
      throw new IllegalArgumentException(
          "Only " + duration + " seconds of front-camera footage surround the event.");
    }
    return new PlannedWindow(requestedStart, requestedEnd, actualStart, actualEnd, List.copyOf(pieces));
  }

  private static TimedFrontClip findHost(LocalDateTime eventTime, List<TimedFrontClip> ordered) {
    for (TimedFrontClip clip : ordered) {
      if (clip.covers(eventTime)) {
        return clip;
      }
    }
    TimedFrontClip last = ordered.getLast();
    if (!eventTime.isBefore(last.start()) && !eventTime.isAfter(last.end())) {
      return last;
    }
    TimedFrontClip nearest = ordered.getFirst();
    long best = Math.abs(Duration.between(eventTime, nearest.start()).toMillis());
    for (TimedFrontClip clip : ordered) {
      long distance = Math.abs(Duration.between(eventTime, clip.start()).toMillis());
      if (!eventTime.isBefore(clip.start()) && eventTime.isBefore(clip.end().plusSeconds(1))) {
        return clip;
      }
      if (distance < best) {
        best = distance;
        nearest = clip;
      }
    }
    throw new IllegalArgumentException(
        "No front-camera clip covers the Jump To Event timestamp " + eventTime + ". Nearest clip starts at "
            + nearest.start() + ".");
  }

  private static List<ClipPiece> cutPieces(
      List<TimedFrontClip> ordered, LocalDateTime windowStart, LocalDateTime windowEnd) {
    List<ClipPiece> pieces = new ArrayList<>();
    LocalDateTime cursor = windowStart;
    for (TimedFrontClip clip : ordered) {
      if (!clip.end().isAfter(cursor) || !clip.start().isBefore(windowEnd)) {
        continue;
      }
      LocalDateTime pieceStart = cursor.isAfter(clip.start()) ? cursor : clip.start();
      if (pieceStart.isBefore(clip.start())) {
        pieceStart = clip.start();
      }
      LocalDateTime pieceEnd = clip.end().isBefore(windowEnd) ? clip.end() : windowEnd;
      if (!pieceEnd.isAfter(pieceStart)) {
        continue;
      }
      double offset = secondsBetween(clip.start(), pieceStart);
      double duration = secondsBetween(pieceStart, pieceEnd);
      pieces.add(new ClipPiece(clip, offset, duration));
      cursor = pieceEnd;
      if (!cursor.isBefore(windowEnd)) {
        break;
      }
    }
    if (pieces.isEmpty()) {
      throw new IllegalArgumentException("Could not map the 10-second evidence window onto the front-camera clips.");
    }
    return pieces;
  }

  static double secondsBetween(LocalDateTime start, LocalDateTime end) {
    return Duration.between(start, end).toNanos() / 1_000_000_000d;
  }
}
