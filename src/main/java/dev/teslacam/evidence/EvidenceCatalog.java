package dev.teslacam.evidence;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/** Lists evidence parent folders and the event folders inside them. */
final class EvidenceCatalog {
  record Event(String name, String clip, List<String> frames) {}

  record Bucket(String name, List<Event> events) {}

  private EvidenceCatalog() {}

  static List<Bucket> scan(Path root) throws IOException {
    if (!Files.isDirectory(root)) {
      throw new IOException("Evidence folder does not exist: " + root);
    }
    List<Bucket> buckets = new ArrayList<>();
    List<Path> looseEvents = new ArrayList<>();
    for (Path child : listDirectories(root)) {
      if (isEvent(child)) {
        looseEvents.add(child);
        continue;
      }
      List<Event> events = new ArrayList<>();
      for (Path eventDir : listDirectories(child)) {
        if (isEvent(eventDir)) {
          events.add(event(root, eventDir));
        }
      }
      if (!events.isEmpty()) {
        buckets.add(new Bucket(child.getFileName().toString(), events));
      }
    }
    buckets.sort(Comparator.comparing(Bucket::name));
    if (!looseEvents.isEmpty()) {
      String name = root.getFileName() == null ? "Events" : root.getFileName().toString();
      List<Event> events = looseEvents.stream().map(path -> event(root, path)).toList();
      buckets.add(0, new Bucket(name, events));
    }
    return buckets;
  }

  static String toJson(List<Bucket> buckets) {
    StringBuilder json = new StringBuilder();
    json.append("{\"buckets\":[");
    for (int i = 0; i < buckets.size(); i++) {
      if (i > 0) {
        json.append(',');
      }
      Bucket bucket = buckets.get(i);
      json.append("{\"name\":").append(quote(bucket.name())).append(",\"events\":[");
      for (int j = 0; j < bucket.events().size(); j++) {
        if (j > 0) {
          json.append(',');
        }
        Event event = bucket.events().get(j);
        json.append("{\"name\":").append(quote(event.name()));
        json.append(",\"clip\":");
        json.append(event.clip() == null ? "null" : quote(event.clip()));
        json.append(",\"frames\":[");
        for (int k = 0; k < event.frames().size(); k++) {
          if (k > 0) {
            json.append(',');
          }
          json.append(quote(event.frames().get(k)));
        }
        json.append("]}");
      }
      json.append("]}");
    }
    json.append("]}");
    return json.toString();
  }

  private static Event event(Path root, Path eventDir) {
    String clip = null;
    Path clipPath = findClip(eventDir);
    if (clipPath != null) {
      clip = relative(root, clipPath);
    }
    List<String> frames = new ArrayList<>();
    try (Stream<Path> listing = Files.list(eventDir)) {
      listing
          .filter(path -> Files.isRegularFile(path) && isFrame(path.getFileName().toString()))
          .sorted(Comparator.comparing(path -> path.getFileName().toString()))
          .forEach(path -> frames.add(relative(root, path)));
    } catch (IOException e) {
      throw new IllegalStateException("Could not list " + eventDir, e);
    }
    return new Event(eventDir.getFileName().toString(), clip, List.copyOf(frames));
  }

  private static boolean isEvent(Path directory) {
    if (Files.isRegularFile(directory.resolve("manifest.json"))) {
      return true;
    }
    if (findClip(directory) != null) {
      return true;
    }
    try (Stream<Path> listing = Files.list(directory)) {
      return listing.anyMatch(path -> Files.isRegularFile(path) && isFrame(path.getFileName().toString()));
    } catch (IOException e) {
      return false;
    }
  }

  private static Path findClip(Path eventDir) {
    Path current = eventDir.resolve(EvidenceProcessor.CLIP_FILENAME);
    if (Files.isRegularFile(current)) {
      return current;
    }
    Path legacy = eventDir.resolve("event-front-10s.mp4");
    if (Files.isRegularFile(legacy)) {
      return legacy;
    }
    try (Stream<Path> listing = Files.list(eventDir)) {
      return listing
          .filter(path -> Files.isRegularFile(path))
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
          .filter(Files::isDirectory)
          .filter(path -> !path.getFileName().toString().startsWith("."))
          .sorted(Comparator.comparing(path -> path.getFileName().toString()))
          .toList();
    }
  }

  private static String relative(Path root, Path file) {
    return root.relativize(file).toString().replace('\\', '/');
  }

  private static String quote(String value) {
    StringBuilder escaped = new StringBuilder(value.length() + 2);
    escaped.append('"');
    for (int i = 0; i < value.length(); i++) {
      char ch = value.charAt(i);
      switch (ch) {
        case '\\', '"' -> escaped.append('\\').append(ch);
        case '\n' -> escaped.append("\\n");
        case '\r' -> escaped.append("\\r");
        case '\t' -> escaped.append("\\t");
        default -> {
          if (ch < 0x20) {
            escaped.append(String.format("\\u%04x", (int) ch));
          } else {
            escaped.append(ch);
          }
        }
      }
    }
    escaped.append('"');
    return escaped.toString();
  }
}
