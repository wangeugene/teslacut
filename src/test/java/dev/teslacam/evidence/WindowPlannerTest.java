package dev.teslacam.evidence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;

class WindowPlannerTest {
  private final WindowPlanner planner = new WindowPlanner(10);

  @Test
  void defaultClipIsFifteenSecondsCenteredOnTheEvent() {
    TimedFrontClip clip = clip("2026-03-25_14-19-26-front.mp4", "2026-03-25T14:19:26", 60);
    WindowPlanner.PlannedWindow window =
        new WindowPlanner().plan(LocalDateTime.parse("2026-03-25T14:19:52"), List.of(clip));

    assertEquals(15, new WindowPlanner().clipSeconds());
    assertEquals(15.0, window.durationSeconds(), 0.001);
    assertEquals(15, EvidenceProcessor.screenshotCount(window.durationSeconds()));
    assertEquals(5, EvidenceProcessor.screenshotCount(4.6));
    assertEquals(1, EvidenceProcessor.screenshotCount(0.2));
    assertEquals(LocalDateTime.parse("2026-03-25T14:19:44.500"), window.actualStart());
    assertEquals(LocalDateTime.parse("2026-03-25T14:19:59.500"), window.actualEnd());
  }

  @Test
  void centersTenSecondsOnTheEventInsideOneClip() {
    TimedFrontClip clip = clip("2026-03-25_14-19-26-front.mp4", "2026-03-25T14:19:26", 60);
    WindowPlanner.PlannedWindow window = planner.plan(LocalDateTime.parse("2026-03-25T14:19:52"), List.of(clip));

    assertEquals(1, window.pieces().size());
    assertEquals(21.0, window.pieces().getFirst().offsetSeconds(), 0.001);
    assertEquals(10.0, window.durationSeconds(), 0.001);
    assertEquals(LocalDateTime.parse("2026-03-25T14:19:47"), window.actualStart());
    assertEquals(LocalDateTime.parse("2026-03-25T14:19:57"), window.actualEnd());
  }

  @Test
  void spansAdjacentFrontClipsWhenTheEventIsNearABoundary() {
    TimedFrontClip first = clip("2026-03-25_14-19-26-front.mp4", "2026-03-25T14:19:26", 60);
    TimedFrontClip second = clip("2026-03-25_14-20-26-front.mp4", "2026-03-25T14:20:26", 60);
    WindowPlanner.PlannedWindow window = planner.plan(LocalDateTime.parse("2026-03-25T14:20:24"), List.of(first, second));

    assertEquals(2, window.pieces().size());
    assertEquals(53.0, window.pieces().get(0).offsetSeconds(), 0.001);
    assertEquals(7.0, window.pieces().get(0).durationSeconds(), 0.001);
    assertEquals(0.0, window.pieces().get(1).offsetSeconds(), 0.001);
    assertEquals(3.0, window.pieces().get(1).durationSeconds(), 0.001);
    assertEquals(10.0, window.durationSeconds(), 0.001);
  }

  @Test
  void clampsTheWindowWhenTheEventIsNearTheStartOfTheRecording() {
    TimedFrontClip clip = clip("2026-03-25_14-19-26-front.mp4", "2026-03-25T14:19:26", 60);
    WindowPlanner.PlannedWindow window = planner.plan(LocalDateTime.parse("2026-03-25T14:19:28"), List.of(clip));

    assertEquals(LocalDateTime.parse("2026-03-25T14:19:26"), window.actualStart());
    assertEquals(LocalDateTime.parse("2026-03-25T14:19:33"), window.actualEnd());
    assertTrue(window.durationSeconds() < 10);
    assertEquals(7.0, window.durationSeconds(), 0.001);
  }

  @Test
  void skipsTheOverlappingLeadInOfTheNextTeslaClip() {
    TimedFrontClip first = clip("2026-03-25_14-19-26-front.mp4", "2026-03-25T14:19:26", 56.2);
    TimedFrontClip second = clip("2026-03-25_14-20-15-front.mp4", "2026-03-25T14:20:15", 60);
    WindowPlanner.PlannedWindow window = planner.plan(LocalDateTime.parse("2026-03-25T14:20:20"), List.of(first, second));

    assertEquals(10.0, window.durationSeconds(), 0.05);
    assertEquals(2, window.pieces().size());
    assertEquals("2026-03-25_14-19-26-front.mp4", window.pieces().get(0).clip().path().getFileName().toString());
    assertEquals("2026-03-25_14-20-15-front.mp4", window.pieces().get(1).clip().path().getFileName().toString());
    assertEquals(7.2, window.pieces().get(1).offsetSeconds(), 0.05);
  }

  @Test
  void rejectsAnEventWithNoFrontFootage() {
    assertThrows(IllegalArgumentException.class, () -> planner.plan(LocalDateTime.parse("2026-03-25T14:19:52"), List.of()));
  }

  private static TimedFrontClip clip(String name, String start, double duration) {
    return new TimedFrontClip(Path.of(name), LocalDateTime.parse(start), duration);
  }
}
