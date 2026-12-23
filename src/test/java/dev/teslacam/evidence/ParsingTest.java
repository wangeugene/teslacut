package dev.teslacam.evidence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ParsingTest {
  @TempDir Path temp;

  @Test
  void readsJumpToEventTimestampFromEventJson() throws Exception {
    Path eventJson = temp.resolve("event.json");
    Files.writeString(
        eventJson,
        """
        {
            "timestamp": "2026-03-25T14:19:52",
            "city": "Chirignago",
            "reason": "sentry_aware_object_detection",
            "camera": "0"
        }
        """);

    EventMetadata metadata = EventMetadata.read(eventJson);
    assertEquals(LocalDateTime.parse("2026-03-25T14:19:52"), metadata.timestamp());
    assertEquals("sentry_aware_object_detection", metadata.reason());
    assertEquals("Chirignago", metadata.city());
  }

  @Test
  void defaultsTeslaCamFolderAndStillAcceptsAnotherPath() {
    Path home = Path.of(System.getProperty("user.home"));
    CliOptions defaults = CliOptions.parse(new String[0]);
    assertEquals(home.resolve("LocalFiles/TeslaCam"), defaults.input());

    CliOptions custom = CliOptions.parse(new String[] {"~/elsewhere/TeslaCam"});
    assertEquals(home.resolve("elsewhere/TeslaCam"), custom.input());

    CliOptions absolute = CliOptions.parse(new String[] {"/Volumes/USB/TeslaCam", "--output", "~/evidence"});
    assertEquals(Path.of("/Volumes/USB/TeslaCam"), absolute.input());
    assertEquals(home.resolve("evidence"), absolute.output());
  }

  @Test
  void parsesCurrentAndOlderFrontClipNames() {
    assertEquals(
        LocalDateTime.parse("2026-03-25T14:19:26"),
        FrontClip.parse(Path.of("2026-03-25_14-19-26-front.mp4")).orElseThrow().start());
    assertEquals(
        LocalDateTime.parse("2019-01-02T08:05:00"),
        FrontClip.parse(Path.of("2019-01-02_08-05-front.mp4")).orElseThrow().start());
    assertTrue(FrontClip.parse(Path.of("2026-03-25_14-19-26-back.mp4")).isEmpty());
  }
}
