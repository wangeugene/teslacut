package dev.teslacam.evidence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EvidenceProcessorTest {
  @TempDir Path temp;

  @Test
  void cutsAFifteenSecondClipAndOneJpegPerSecond() throws Exception {
    Path teslaCam = temp.resolve("TeslaCam");
    Path event = teslaCam.resolve("SavedClips").resolve("2026-03-25_14-20-38");
    Files.createDirectories(event);
    Files.writeString(
        event.resolve("event.json"),
        """
        {"timestamp":"2026-03-25T14:19:52","city":"Testville","reason":"user_interaction_honk","camera":"0"}
        """);
    writeClip(event.resolve("2026-03-25_14-19-26-front.mp4"), 60, "red");
    writeClip(event.resolve("2026-03-25_14-19-26-back.mp4"), 60, "blue");
    writeClip(event.resolve("2026-03-25_14-20-26-front.mp4"), 40, "green");

    Path sentry = teslaCam.resolve("SentryClips").resolve("2026-03-25_14-30-00");
    Files.createDirectories(sentry);
    Files.writeString(
        sentry.resolve("event.json"),
        """
        {"timestamp":"2026-03-25T14:29:30","reason":"sentry_aware_object_detection"}
        """);
    writeClip(sentry.resolve("2026-03-25_14-29-00-front.mp4"), 4, "yellow");

    Path recent = teslaCam.resolve("RecentClips");
    Files.createDirectories(recent);
    writeClip(recent.resolve("2026-03-25_15-00-00-front.mp4"), 4, "black");

    Path output = temp.resolve("evidence");
    int exit =
        TeslaCamEvidenceApp.run(
            new String[] {
              teslaCam.toString(), "--output", output.toString(), "--workers", "2"
            });
    assertEquals(0, exit);

    Path eventOut = output.resolve("SavedClips").resolve("2026-03-25_14-20-38");
    Path clip = eventOut.resolve("event-front.mp4");
    assertTrue(Files.isRegularFile(clip));
    Ffmpeg ffmpeg = new Ffmpeg("ffmpeg", "ffprobe", 1);
    double duration = ffmpeg.durationSeconds(clip);
    assertTrue(duration >= 14.5 && duration <= 15.6, "clip duration was " + duration);

    for (int i = 1; i <= 15; i++) {
      Path frame = eventOut.resolve(String.format("frame-%02d.jpg", i));
      assertTrue(Files.size(frame) > 100, frame + " was empty");
      byte[] header = Files.readAllBytes(frame);
      assertEquals((byte) 0xFF, header[0]);
      assertEquals((byte) 0xD8, header[1]);
    }
    String manifest = Files.readString(eventOut.resolve("manifest.json"));
    assertTrue(manifest.contains("2026-03-25T14:19:52"));
    assertTrue(manifest.contains("\"timestampOverlay\""));
    assertTrue(manifest.contains("\"clipSeconds\": 15"));
    assertTrue(manifest.contains("\"overlayText\": \"2026-03-25 14:19:45\""));
    assertTrue(manifest.contains("\"sourceFile\": \"2026-03-25_14-19-26-front.mp4\""));
    assertFalse(Files.exists(output.resolve("SentryClips")));
    assertTrue(jpegHasTimestampInTheTopLeft(eventOut.resolve("frame-01.jpg")));
  }

  @Test
  void skipsSentryClipsFolderWhenPassedDirectly() throws Exception {
    Path sentryRoot = temp.resolve("SentryClips");
    Path event = sentryRoot.resolve("2026-03-25_14-30-00");
    Files.createDirectories(event);
    Files.writeString(
        event.resolve("event.json"),
        """
        {"timestamp":"2026-03-25T14:29:30","reason":"sentry_aware_object_detection"}
        """);
    writeClip(event.resolve("2026-03-25_14-29-00-front.mp4"), 4, "yellow");

    TeslaCamScanner.ScanResult scan = new TeslaCamScanner().scan(sentryRoot);
    assertTrue(scan.events().isEmpty());
    assertEquals(1, scan.sentryClipMp4Count());
  }

  @Test
  void removesOldClipsAndJpegsBeforeANewExport() throws Exception {
    Path output = temp.resolve("evidence");
    Path stale = output.resolve("SavedClips").resolve("2026-01-01_00-00-00");
    Files.createDirectories(stale);
    Files.write(stale.resolve("event-front-10s.mp4"), new byte[] {1});
    Files.write(stale.resolve("frame-01.jpg"), new byte[] {2});
    Files.write(stale.resolve("frame-11.jpg"), new byte[] {3});
    Files.writeString(stale.resolve("manifest.json"), "{}");

    Path notes = output.resolve("notes");
    Files.createDirectories(notes);
    Files.writeString(notes.resolve("notes.txt"), "keep");
    Files.write(notes.resolve("frame-01.jpg"), new byte[] {4});

    Path sourceNamedClip = output.resolve("SavedClips").resolve("2026-03-25_14-19-26-front.mp4");
    Files.write(sourceNamedClip, new byte[] {5});

    assertEquals(5, EvidenceProcessor.clearExportedMedia(output));
    assertFalse(Files.exists(stale));
    assertFalse(Files.exists(notes.resolve("frame-01.jpg")));
    assertEquals("keep", Files.readString(notes.resolve("notes.txt")));
    assertTrue(Files.isRegularFile(sourceNamedClip));
    assertEquals(0, EvidenceProcessor.clearExportedMedia(temp.resolve("missing-output")));
  }

  @Test
  void spansTwoFrontClipsWhenTheEventSitsOnTheBoundary() throws Exception {
    Path event = temp.resolve("SentryClips").resolve("2026-03-25_14-21-00");
    Files.createDirectories(event);
    Files.writeString(
        event.resolve("event.json"),
        """
        {"timestamp":"2026-03-25T14:20:24","reason":"sentry_aware_object_detection"}
        """);
    writeClip(event.resolve("2026-03-25_14-19-26-front.mp4"), 60, "red");
    writeClip(event.resolve("2026-03-25_14-20-26-front.mp4"), 60, "green");

    Path output = temp.resolve("boundary-evidence");
    int exit =
        TeslaCamEvidenceApp.run(
            new String[] {event.toString(), "--output", output.toString(), "--workers", "1"});
    assertEquals(0, exit);

    Path eventOut = output.resolve("SentryClips").resolve("2026-03-25_14-21-00");
    Ffmpeg ffmpeg = new Ffmpeg("ffmpeg", "ffprobe", 1);
    double duration = ffmpeg.durationSeconds(eventOut.resolve("event-front.mp4"));
    assertTrue(duration >= 14.5 && duration <= 15.6, "boundary clip duration was " + duration);
    String manifest = Files.readString(eventOut.resolve("manifest.json"));
    assertTrue(manifest.contains("2026-03-25_14-19-26-front.mp4"));
    assertTrue(manifest.contains("2026-03-25_14-20-26-front.mp4"));
    assertTrue(manifest.contains("\"overlayText\": \"2026-03-25 14:20:17\""));
    assertTrue(manifest.contains("\"overlayText\": \"2026-03-25 14:20:31\""));
    assertTrue(manifest.contains("\"sourceFile\": \"2026-03-25_14-20-26-front.mp4\""));
    assertTrue(jpegHasTimestampInTheTopLeft(eventOut.resolve("frame-01.jpg")));
    assertTrue(jpegHasTimestampInTheTopLeft(eventOut.resolve("frame-15.jpg")));
  }

  private static boolean jpegHasTimestampInTheTopLeft(Path jpeg) throws Exception {
    var image = javax.imageio.ImageIO.read(jpeg.toFile());
    int topLight = countLuma(image, 0, Math.min(48, image.getHeight()), true);
    int bottomDark = countLuma(image, Math.max(0, image.getHeight() - 48), image.getHeight(), false);
    return topLight > 20 && bottomDark < 50;
  }

  private static int countLuma(java.awt.image.BufferedImage image, int y0, int y1, boolean light) {
    int count = 0;
    int x1 = Math.min(image.getWidth(), 280);
    for (int y = y0; y < y1; y++) {
      for (int x = 0; x < x1; x++) {
        int rgb = image.getRGB(x, y);
        int luma = (((rgb >> 16) & 0xff) + ((rgb >> 8) & 0xff) + (rgb & 0xff)) / 3;
        if (light ? luma > 200 : luma < 40) {
          count++;
        }
      }
    }
    return count;
  }

  private static void writeClip(Path output, int seconds, String color) throws Exception {
    List<String> command =
        List.of(
            "ffmpeg",
            "-hide_banner",
            "-loglevel",
            "error",
            "-y",
            "-f",
            "lavfi",
            "-i",
            "color=c=" + color + ":s=320x240:d=" + seconds + ":r=10",
            "-c:v",
            "libx264",
            "-pix_fmt",
            "yuv420p",
            output.toString());
    Process process = new ProcessBuilder(command).inheritIO().start();
    assertEquals(0, process.waitFor());
  }
}
