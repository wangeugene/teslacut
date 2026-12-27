package dev.teslacam.evidence;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

final class EvidenceProcessor {
  static final String CLIP_FILENAME = "event-front.mp4";

  record EventResult(Path eventDirectory, Path outputDirectory, boolean success, String message) {}

  private record Screenshot(Path path, double atSeconds, RecordingClock.FrameTime frameTime) {}

  private final Ffmpeg ffmpeg;
  private final Path outputRoot;
  private final int clipSeconds;

  EvidenceProcessor(Ffmpeg ffmpeg, Path outputRoot, int clipSeconds) {
    this.ffmpeg = ffmpeg;
    this.outputRoot = outputRoot;
    this.clipSeconds = clipSeconds;
  }

  /** One screenshot per second of footage that was actually exported. */
  static int screenshotCount(double exportedSeconds) {
    return Math.max(1, (int) Math.round(exportedSeconds));
  }

  /**
   * Deletes previously generated clips and JPEGs under the export folder before a new run writes
   * replacements. An event folder that contains only those files and its manifest is removed, so a
   * clip that is no longer in the source does not stay behind. Other files are left in place.
   */
  static int clearExportedMedia(Path outputRoot) throws IOException {
    if (!Files.isDirectory(outputRoot)) {
      return 0;
    }
    class Cleanup extends SimpleFileVisitor<Path> {
      int removed;

      @Override
      public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
        if (!directory.equals(outputRoot) && directory.getFileName().toString().equals(ReportStore.DIRECTORY)) {
          return FileVisitResult.SKIP_SUBTREE;
        }
        return FileVisitResult.CONTINUE;
      }

      @Override
      public FileVisitResult postVisitDirectory(Path directory, IOException failure) throws IOException {
        if (failure != null) throw failure;
        removed += clearGeneratedFiles(directory);
        if (!directory.equals(outputRoot) && isEmptyDirectory(directory)) Files.deleteIfExists(directory);
        return FileVisitResult.CONTINUE;
      }
    }
    Cleanup cleanup = new Cleanup();
    Files.walkFileTree(outputRoot, cleanup);
    return cleanup.removed;
  }

  EventResult process(TeslaCamScanner.EventFolder event) {
    Path outputDirectory = outputRoot.resolve(event.bucket()).resolve(event.directory().getFileName());
    try {
      EventMetadata metadata = EventMetadata.read(event.directory().resolve("event.json"));
      List<TimedFrontClip> clips = loadFrontClips(event.directory());
      WindowPlanner.PlannedWindow window = new WindowPlanner(clipSeconds).plan(metadata.timestamp(), clips);

      Files.createDirectories(outputDirectory);
      clearPreviousExport(outputDirectory);
      Path clip = outputDirectory.resolve(CLIP_FILENAME);
      ffmpeg.cutClip(window, clip);

      double clipDuration = ffmpeg.durationSeconds(clip);
      int screenshotCount = screenshotCount(window.durationSeconds());
      List<Screenshot> screenshots = new ArrayList<>();
      for (int i = 0; i < screenshotCount; i++) {
        double at = clipDuration * (i + 0.5) / screenshotCount;
        double seek = Math.min(at, Math.max(0, clipDuration - 0.05));
        Path screenshot = outputDirectory.resolve(String.format(Locale.ROOT, "frame-%02d.jpg", i + 1));
        ffmpeg.writeScreenshot(clip, seek, screenshot);
        screenshots.add(new Screenshot(screenshot, seek, RecordingClock.at(window, seek)));
      }

      writeManifest(outputDirectory, event, metadata, window, clip, screenshots, clipDuration);
      String note =
          window.durationSeconds() + 0.05 < clipSeconds
              ? String.format(Locale.ROOT, "ok, %.1fs available around the event", window.durationSeconds())
              : "ok";
      return new EventResult(event.directory(), outputDirectory, true, note);
    } catch (Exception e) {
      return new EventResult(event.directory(), outputDirectory, false, e.getMessage());
    }
  }

  private static void clearPreviousExport(Path outputDirectory) throws IOException {
    clearGeneratedFiles(outputDirectory);
  }

  private static int clearGeneratedFiles(Path directory) throws IOException {
    List<Path> files = new ArrayList<>();
    try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
      for (Path path : stream) {
        if (Files.isRegularFile(path)) {
          files.add(path);
        }
      }
    }
    boolean onlyExportArtifacts = files.stream().allMatch(path -> isExportArtifact(path.getFileName().toString()));
    int removed = 0;
    for (Path path : files) {
      String name = path.getFileName().toString();
      boolean clipOrJpeg = isGeneratedClip(name) || isGeneratedJpeg(name);
      boolean staleManifest = onlyExportArtifacts && name.equals("manifest.json");
      if (clipOrJpeg || staleManifest) {
        Files.deleteIfExists(path);
        removed++;
      }
    }
    return removed;
  }

  private static boolean isEmptyDirectory(Path directory) throws IOException {
    try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
      return !stream.iterator().hasNext();
    }
  }

  private static boolean isExportArtifact(String name) {
    return isGeneratedClip(name) || isGeneratedJpeg(name) || name.equals("manifest.json");
  }

  private static boolean isGeneratedClip(String name) {
    return name.startsWith("event-front") && name.endsWith(".mp4");
  }

  private static boolean isGeneratedJpeg(String name) {
    return name.startsWith("frame-") && name.endsWith(".jpg");
  }

  private List<TimedFrontClip> loadFrontClips(Path eventDirectory) throws IOException {
    List<TimedFrontClip> clips = new ArrayList<>();
    try (DirectoryStream<Path> stream = Files.newDirectoryStream(eventDirectory, "*-front.mp4")) {
      for (Path path : stream) {
        FrontClip parsed =
            FrontClip.parse(path)
                .orElseThrow(() -> new IOException("Unrecognized front clip name: " + path.getFileName()));
        clips.add(new TimedFrontClip(path, parsed.start(), ffmpeg.durationSeconds(path)));
      }
    }
    if (clips.isEmpty()) {
      throw new IOException("No *-front.mp4 files in " + eventDirectory);
    }
    return clips;
  }

  private void writeManifest(
      Path outputDirectory,
      TeslaCamScanner.EventFolder event,
      EventMetadata metadata,
      WindowPlanner.PlannedWindow window,
      Path clip,
      List<Screenshot> screenshots,
      double clipDuration)
      throws IOException {
    StringBuilder json = new StringBuilder();
    json.append("{\n");
    json.append("  \"sourceEvent\": ").append(quote(event.directory().toString())).append(",\n");
    json.append("  \"bucket\": ").append(quote(event.bucket())).append(",\n");
    json.append("  \"eventTimestamp\": ").append(quote(metadata.timestamp().toString())).append(",\n");
    json.append("  \"reason\": ").append(quote(metadata.reason())).append(",\n");
    json.append("  \"city\": ").append(quote(metadata.city())).append(",\n");
    json.append("  \"street\": ").append(quote(metadata.street())).append(",\n");
    json.append("  \"est_lat\": ").append(quote(metadata.latitude())).append(",\n");
    json.append("  \"est_lon\": ").append(quote(metadata.longitude())).append(",\n");
    json.append("  \"windowStart\": ").append(quote(window.actualStart().toString())).append(",\n");
    json.append("  \"windowEnd\": ").append(quote(window.actualEnd().toString())).append(",\n");
    json.append("  \"clipSeconds\": ").append(clipSeconds).append(",\n");
    json.append("  \"clipDurationSeconds\": ").append(String.format(Locale.ROOT, "%.3f", clipDuration)).append(",\n");
    json.append("  \"clip\": ").append(quote(clip.getFileName().toString())).append(",\n");
    json.append("  \"clipSha256\": ").append(quote(sha256(clip))).append(",\n");
    json.append("  \"timestampOverlay\": {\n");
    json.append("    \"format\": ").append(quote(RecordingClock.OVERLAY_FORMAT_NAME)).append(",\n");
    json.append("    \"source\": ")
        .append(quote("original clip filename start time plus elapsed playback in that segment"))
        .append("\n");
    json.append("  },\n");
    json.append("  \"pieces\": [\n");
    for (int i = 0; i < window.pieces().size(); i++) {
      WindowPlanner.ClipPiece piece = window.pieces().get(i);
      json.append("    {\n");
      json.append("      \"file\": ").append(quote(piece.clip().path().getFileName().toString())).append(",\n");
      json.append("      \"segmentStart\": ").append(quote(piece.clip().start().toString())).append(",\n");
      json.append("      \"offsetSeconds\": ").append(String.format(Locale.ROOT, "%.3f", piece.offsetSeconds())).append(",\n");
      json.append("      \"durationSeconds\": ")
          .append(String.format(Locale.ROOT, "%.3f", piece.durationSeconds()))
          .append(",\n");
      json.append("      \"recordingStart\": ")
          .append(quote(RecordingClock.pieceWallStart(piece).toString()))
          .append("\n");
      json.append("    }");
      json.append(i + 1 == window.pieces().size() ? "\n" : ",\n");
    }
    json.append("  ],\n");
    json.append("  \"screenshots\": [\n");
    for (int i = 0; i < screenshots.size(); i++) {
      Screenshot screenshot = screenshots.get(i);
      RecordingClock.FrameTime frameTime = screenshot.frameTime();
      json.append("    {\n");
      json.append("      \"file\": ").append(quote(screenshot.path().getFileName().toString())).append(",\n");
      json.append("      \"sha256\": ").append(quote(sha256(screenshot.path()))).append(",\n");
      json.append("      \"atSeconds\": ").append(String.format(Locale.ROOT, "%.3f", screenshot.atSeconds())).append(",\n");
      json.append("      \"recordingTime\": ").append(quote(frameTime.recordingTime().toString())).append(",\n");
      json.append("      \"overlayText\": ").append(quote(frameTime.overlayText())).append(",\n");
      json.append("      \"sourceFile\": ").append(quote(frameTime.sourceFile())).append(",\n");
      json.append("      \"sourceOffsetSeconds\": ")
          .append(String.format(Locale.ROOT, "%.3f", frameTime.sourceOffsetSeconds()))
          .append("\n");
      json.append("    }");
      json.append(i + 1 == screenshots.size() ? "\n" : ",\n");
    }
    json.append("  ]\n");
    json.append("}\n");
    Files.writeString(outputDirectory.resolve("manifest.json"), json.toString(), StandardCharsets.UTF_8);
  }

  private static String quote(String value) {
    return ReportStore.JSON.toJson(value == null ? "" : value);
  }

  static String sha256(Path path) throws IOException {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      try (var input = Files.newInputStream(path)) {
        byte[] buffer = new byte[65536];
        int n;
        while ((n = input.read(buffer)) != -1) digest.update(buffer, 0, n);
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new IOException("SHA-256 is unavailable", e);
    }
  }
}
