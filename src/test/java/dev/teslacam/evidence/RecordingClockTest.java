package dev.teslacam.evidence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;

class RecordingClockTest {
  private final WindowPlanner planner = new WindowPlanner(10);

  @Test
  void addsElapsedPlaybackToTheFilenameStart() {
    TimedFrontClip clip = clip("2026-03-25_14-19-26-front.mp4", "2026-03-25T14:19:26", 60);
    WindowPlanner.PlannedWindow window = planner.plan(LocalDateTime.parse("2026-03-25T14:19:52"), List.of(clip));

    RecordingClock.FrameTime start = RecordingClock.at(window, 0);
    assertEquals(LocalDateTime.parse("2026-03-25T14:19:47"), start.recordingTime());
    assertEquals("2026-03-25_14-19-26-front.mp4", start.sourceFile());
    assertEquals(21.0, start.sourceOffsetSeconds(), 0.001);
    assertEquals("2026-03-25 14:19:47", start.overlayText());

    RecordingClock.FrameTime mid = RecordingClock.at(window, 0.5);
    assertEquals(LocalDateTime.parse("2026-03-25T14:19:47.500"), mid.recordingTime());
    assertEquals(21.5, mid.sourceOffsetSeconds(), 0.001);
  }

  @Test
  void followsTheSourceSegmentAfterAFileBoundary() {
    TimedFrontClip first = clip("2026-03-25_14-19-26-front.mp4", "2026-03-25T14:19:26", 60);
    TimedFrontClip second = clip("2026-03-25_14-20-26-front.mp4", "2026-03-25T14:20:26", 60);
    WindowPlanner.PlannedWindow window = planner.plan(LocalDateTime.parse("2026-03-25T14:20:24"), List.of(first, second));

    RecordingClock.FrameTime before = RecordingClock.at(window, 6.5);
    assertEquals("2026-03-25_14-19-26-front.mp4", before.sourceFile());
    assertEquals(LocalDateTime.parse("2026-03-25T14:20:25.500"), before.recordingTime());
    assertEquals(59.5, before.sourceOffsetSeconds(), 0.001);

    RecordingClock.FrameTime after = RecordingClock.at(window, 7.5);
    assertEquals("2026-03-25_14-20-26-front.mp4", after.sourceFile());
    assertEquals(LocalDateTime.parse("2026-03-25T14:20:26.500"), after.recordingTime());
    assertEquals(0.5, after.sourceOffsetSeconds(), 0.001);
    assertEquals("2026-03-25 14:20:26", after.overlayText());
  }

  @Test
  void usesTheLaterFilenameWhenTeslaSegmentsOverlap() {
    TimedFrontClip first = clip("2026-03-25_14-19-26-front.mp4", "2026-03-25T14:19:26", 56.2);
    TimedFrontClip second = clip("2026-03-25_14-20-15-front.mp4", "2026-03-25T14:20:15", 60);
    WindowPlanner.PlannedWindow window = planner.plan(LocalDateTime.parse("2026-03-25T14:20:20"), List.of(first, second));

    double firstDuration = window.pieces().getFirst().durationSeconds();
    RecordingClock.FrameTime fromSecond = RecordingClock.at(window, firstDuration + 0.2);
    assertEquals("2026-03-25_14-20-15-front.mp4", fromSecond.sourceFile());
    assertEquals(
        second.start().plusNanos(Math.round((window.pieces().get(1).offsetSeconds() + 0.2) * 1_000_000_000d)),
        fromSecond.recordingTime());
  }

  @Test
  void buildsAGmtimeOffsetFromTheNaiveFilenameTime() {
    TimedFrontClip clip = clip("2026-03-25_14-19-26-front.mp4", "2026-03-25T14:19:26", 60);
    WindowPlanner.PlannedWindow window = planner.plan(LocalDateTime.parse("2026-03-25T14:19:52"), List.of(clip));
    double offset = RecordingClock.gmtimeOffsetSeconds(window.pieces().getFirst(), 0);
    assertEquals(RecordingClock.naiveUtcEpochSeconds(LocalDateTime.parse("2026-03-25T14:19:47")), offset, 0.001);
  }

  @Test
  void overlaySpansSwitchSourceAtTheConcatBoundary() {
    TimedFrontClip first = clip("2026-03-25_14-19-26-front.mp4", "2026-03-25T14:19:26", 60);
    TimedFrontClip second = clip("2026-03-25_14-20-26-front.mp4", "2026-03-25T14:20:26", 60);
    WindowPlanner.PlannedWindow window = planner.plan(LocalDateTime.parse("2026-03-25T14:20:24"), List.of(first, second));

    List<TimestampOverlay.Span> spans = TimestampOverlay.spans(window);
    TimestampOverlay.Span beforeBoundary =
        spans.stream().filter(span -> Math.abs(span.endSeconds() - 7.0) < 0.001).findFirst().orElseThrow();
    TimestampOverlay.Span afterBoundary =
        spans.stream().filter(span -> Math.abs(span.startSeconds() - 7.0) < 0.001).findFirst().orElseThrow();
    assertEquals("2026-03-25 14:20:25", beforeBoundary.text());
    assertEquals("2026-03-25 14:20:26", afterBoundary.text());
  }

  private static TimedFrontClip clip(String name, String start, double duration) {
    return new TimedFrontClip(Path.of(name), LocalDateTime.parse(start), duration);
  }
}
