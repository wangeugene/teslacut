package dev.teslacam.evidence;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** Lists evidence parent folders and the event folders inside them. */
final class EvidenceCatalog {
  record Event(String id, String path, String name, String clip, List<String> frames, ReportStore.Summary report) {}

  record Bucket(String name, List<Event> events) {}

  private EvidenceCatalog() {}

  static List<Bucket> scan(Path root) throws IOException {
    Map<Path, List<Event>> groups = new LinkedHashMap<>();
    groups.put(root, new ArrayList<>()); // Loose events appear before the named buckets.
    for (Path directory : eventDirectories(root)) {
      groups.computeIfAbsent(directory.getParent(), unused -> new ArrayList<>()).add(event(root, directory));
    }
    List<Bucket> buckets = new ArrayList<>();
    groups.forEach((parent, events) -> {
      if (!events.isEmpty()) {
        String name = parent.getFileName() == null ? "Events" : parent.getFileName().toString();
        buckets.add(new Bucket(name, List.copyOf(events)));
      }
    });
    return buckets;
  }

  // Report routes only use directories discovered here, never a path supplied by the client.
  static List<Path> eventDirectories(Path root) throws IOException {
    if (!Files.isDirectory(root)) {
      throw new IOException("Evidence folder does not exist: " + root);
    }
    List<Path> events = new ArrayList<>();
    for (Path child : listDirectories(root)) {
      if (isEvent(child)) {
        events.add(child);
      } else {
        for (Path eventDir : listDirectories(child)) {
          if (isEvent(eventDir)) {
            events.add(eventDir);
          }
        }
      }
    }
    return events;
  }

  static String eventId(Path root, Path directory) {
    return Base64.getUrlEncoder().withoutPadding()
        .encodeToString(relative(root, directory).getBytes(StandardCharsets.UTF_8));
  }

  private static Event event(Path root, Path eventDir) throws IOException {
    Path clipPath = findClip(eventDir);
    String clip = clipPath == null ? null : relative(root, clipPath);
    List<String> frames;
    try (Stream<Path> listing = Files.list(eventDir)) {
      frames = listing
          .filter(path -> Files.isRegularFile(path, NOFOLLOW_LINKS) && isFrame(path.getFileName().toString()))
          .sorted(Comparator.comparing(path -> path.getFileName().toString()))
          .map(path -> relative(root, path))
          .toList();
    }
    return new Event(eventId(root, eventDir), relative(root, eventDir), eventDir.getFileName().toString(),
        clip, frames, new ReportStore(eventDir).summary());
  }

  private static boolean isEvent(Path directory) {
    if (Files.isRegularFile(directory.resolve("manifest.json"), NOFOLLOW_LINKS)
        || ReportStore.hasDraft(directory) || findClip(directory) != null) {
      return true;
    }
    try (Stream<Path> listing = Files.list(directory)) {
      return listing.anyMatch(path -> Files.isRegularFile(path, NOFOLLOW_LINKS) && isFrame(path.getFileName().toString()));
    } catch (IOException e) {
      return false;
    }
  }

  private static Path findClip(Path eventDir) {
    Path current = eventDir.resolve(EvidenceProcessor.CLIP_FILENAME);
    if (Files.isRegularFile(current, NOFOLLOW_LINKS)) {
      return current;
    }
    Path legacy = eventDir.resolve("event-front-10s.mp4");
    if (Files.isRegularFile(legacy, NOFOLLOW_LINKS)) {
      return legacy;
    }
    try (Stream<Path> listing = Files.list(eventDir)) {
      return listing
          .filter(path -> Files.isRegularFile(path, NOFOLLOW_LINKS))
          .filter(path -> {
            String name = path.getFileName().toString();
            return name.startsWith("event-front") && name.endsWith(".mp4");
          })
          .findFirst()
          .orElse(null);
    } catch (IOException e) {
      return null;
    }
  }

  private static boolean isFrame(String name) {
    return name.startsWith("frame-") && name.endsWith(".jpg");
  }

  private static List<Path> listDirectories(Path directory) throws IOException {
    try (Stream<Path> listing = Files.list(directory)) {
      return listing
          .filter(path -> Files.isDirectory(path, NOFOLLOW_LINKS))
          .filter(path -> !path.getFileName().toString().startsWith("."))
          .sorted(Comparator.comparing(path -> path.getFileName().toString()))
          .toList();
    }
  }

  static String relative(Path root, Path file) {
    return root.relativize(file).toString().replace(java.io.File.separatorChar, '/');
  }
}
