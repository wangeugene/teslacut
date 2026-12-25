package dev.teslacam.evidence;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

final class TeslaCamScanner {
  record EventFolder(Path directory, String bucket) {}

  record ScanResult(
      List<EventFolder> events,
      List<Path> skippedEventFolders,
      int mp4Count,
      int sentryClipMp4Count,
      int recentClipMp4Count) {}

  ScanResult scan(Path input) throws IOException {
    Path root = input.toAbsolutePath().normalize();
    if (!Files.isDirectory(root)) {
      throw new IOException("Not a folder: " + root);
    }

    List<EventFolder> events = new ArrayList<>();
    List<Path> skipped = new ArrayList<>();
    int sentry;

    if (looksLikeEventFolder(root)) {
      classify(root, bucketName(root), events, skipped);
      sentry = 0;
    } else if (isSentryClipsFolder(root)) {
      sentry = countMp4(root);
    } else {
      collectBucket(root.resolve("SavedClips"), "SavedClips", events, skipped);
      sentry = countMp4(root.resolve("SentryClips"));
      if (events.isEmpty() && skipped.isEmpty()) {
        collectBucket(root, bucketName(root), events, skipped);
      }
    }

    events.sort(Comparator.comparing(event -> event.directory().getFileName().toString()));
    int recent = countMp4(root.resolve("RecentClips"));
    int mp4 = countMp4(root);
    return new ScanResult(List.copyOf(events), List.copyOf(skipped), mp4, sentry, recent);
  }

  private static void collectBucket(
      Path bucket, String bucketName, List<EventFolder> events, List<Path> skipped) throws IOException {
    if (!Files.isDirectory(bucket)) {
      return;
    }
    try (DirectoryStream<Path> stream = Files.newDirectoryStream(bucket)) {
      for (Path child : stream) {
        if (Files.isDirectory(child) && looksLikeEventFolder(child)) {
          classify(child, bucketName, events, skipped);
        }
      }
    }
  }

  private static void classify(
      Path directory, String bucket, List<EventFolder> events, List<Path> skipped) {
    if (Files.isRegularFile(directory.resolve("event.json"))) {
      events.add(new EventFolder(directory, bucket));
    } else {
      skipped.add(directory);
    }
  }

  static boolean looksLikeEventFolder(Path directory) throws IOException {
    if (Files.isRegularFile(directory.resolve("event.json"))) {
      return true;
    }
    try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory, "*-front.mp4")) {
      return stream.iterator().hasNext();
    }
  }

  private static boolean isSentryClipsFolder(Path directory) {
    Path fileName = directory.getFileName();
    return fileName != null && fileName.toString().equals("SentryClips");
  }

  private static String bucketName(Path directory) {
    Path parent = directory.getParent();
    if (parent != null && parent.getFileName() != null) {
      String name = parent.getFileName().toString();
      if (name.equals("SavedClips") || name.equals("SentryClips")) {
        return name;
      }
    }
    Path fileName = directory.getFileName();
    return fileName == null ? "events" : fileName.toString();
  }

  static int countMp4(Path root) throws IOException {
    if (!Files.isDirectory(root)) {
      return 0;
    }
    try (var walk = Files.walk(root)) {
      return (int) walk.filter(Files::isRegularFile)
          .filter(path -> path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".mp4"))
          .count();
    }
  }
}
