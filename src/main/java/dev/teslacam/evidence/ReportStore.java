package dev.teslacam.evidence;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.google.gson.Strictness;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

/** A draft belongs to its event directory, independently of any subsequent exports. */
final class ReportStore {
  static final String DIRECTORY = "report";
  static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT).serializeNulls().create();

  record Selection(List<String> photos, String revision) {}
  record Summary(String status, int count) {}
  record Report(Summary summary, Draft draft, List<String> invalid) {}
  record Draft(int schemaVersion, String draftId, String updatedAt, String eventTimestamp,
               String city, List<Photo> photos, Video video) {}
  record Video(String sha256, List<String> photoHashes, String street, String latitude, String longitude) {}
  record Photo(String file, String sha256, String recordingTime, String sourceFile, Double sourceOffsetSeconds) {
    boolean valid() {
      return file != null && file.matches("frame-[0-9]+\\.jpg") && isHash(sha256)
          && isTimestamp(recordingTime) && sourceFile != null && !sourceFile.isBlank()
          && sourceOffsetSeconds != null && Double.isFinite(sourceOffsetSeconds) && sourceOffsetSeconds >= 0;
    }
  }
  private record Manifest(String eventTimestamp, String city, List<Photo> screenshots, String clip,
                          String clipSha256, String street, String est_lat, String est_lon, String sourceEvent) {}

  // A conflict leaves the existing selection intact, even if the export has changed.
  static final class Conflict extends IOException {
    Conflict(String message) {
      super(message);
    }
  }

  private final Path event;
  private final Path directory;
  private final Path draftFile;

  ReportStore(Path event) {
    this.event = event;
    directory = event.resolve(DIRECTORY);
    draftFile = directory.resolve("draft.json");
  }

  static boolean hasDraft(Path event) {
    Path directory = event.resolve(DIRECTORY);
    return Files.isDirectory(directory, NOFOLLOW_LINKS) && Files.isRegularFile(directory.resolve("draft.json"), NOFOLLOW_LINKS);
  }

  Summary summary() {
    try {
      return read().summary();
    } catch (IOException e) {
      return new Summary("error", 0);
    }
  }

  Report read() throws IOException {
    Draft draft = loadDraft();
    if (draft == null) {
      return new Report(new Summary("unselected", 0), null, List.of());
    }
    List<String> invalid = new ArrayList<>();
    for (Photo photo : draft.photos()) {
      if (!verified(copyPath(photo.sha256()), photo.sha256())) {
        invalid.add(photo.sha256());
      }
    }
    int count = draft.photos().size();
    String status = invalid.isEmpty() ? (count == 3 ? "ready" : "draft") : "damaged";
    return new Report(new Summary(status, count), draft, invalid);
  }

  private Draft loadDraft() throws IOException {
    if (Files.notExists(directory, NOFOLLOW_LINKS)) return null;
    if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) throw new Conflict("Unsafe report directory.");
    if (Files.notExists(draftFile, NOFOLLOW_LINKS)) return null;
    Draft draft = readJson(draftFile, Draft.class);
    if ((draft.schemaVersion() != 1 && draft.schemaVersion() != 2)
        || draft.draftId() == null || draft.draftId().isBlank()
        || draft.updatedAt() == null || !isTimestamp(draft.eventTimestamp()) || draft.photos() == null
        || draft.photos().isEmpty() || draft.photos().size() > 3) {
      throw new Conflict("Invalid or unsupported report draft.");
    }
    if (draft.video() != null && (!isHash(draft.video().sha256()) || draft.video().photoHashes() == null)) {
      throw new Conflict("Invalid saved video metadata.");
    }
    var seen = new HashSet<String>();
    for (Photo photo : draft.photos()) {
      if (photo == null || !photo.valid() || !seen.add(photo.sha256())) {
        throw new Conflict("Invalid photo metadata in draft.json.");
      }
    }
    return draft;
  }

  Report save(Selection selection) throws IOException {
    if (selection == null || selection.photos() == null || selection.photos().size() > 3
        || selection.photos().stream().anyMatch(hash -> !isHash(hash))
        || new HashSet<>(selection.photos()).size() != selection.photos().size()) {
      throw new IllegalArgumentException("Select up to three distinct photo hashes.");
    }
    Draft previous = loadDraft();
    if (selection.revision() != null && !selection.revision().equals(previous == null ? "" : previous.updatedAt())) {
      throw new Conflict("This draft changed in another window. Reload to see the latest selection.");
    }
    if (selection.photos().isEmpty()) {
      if (previous != null) Files.delete(draftFile);
      if (previous != null && previous.video() != null) discard(videoPath(previous.video()));
    } else {
      savePhotos(selection.photos(), previous);
    }
    // Only remove copies referenced by the old draft, and only after committing the new one.
    if (previous != null) {
      for (Photo photo : previous.photos()) {
        if (!selection.photos().contains(photo.sha256())) discard(copyPath(photo.sha256()));
      }
    }
    return read();
  }

  private void savePhotos(List<String> hashes, Draft previous) throws IOException {
    // Keep verified copies even if the export and manifest have disappeared.
    List<Photo> photos = new ArrayList<>();
    List<String> needed = new ArrayList<>(hashes);
    if (previous != null) {
      for (Photo photo : previous.photos()) {
        String hash = photo.sha256();
        if (needed.contains(hash)) {
          // A repaired copy also retains the original recording metadata.
          photos.add(photo);
          if (verified(copyPath(hash), hash)) needed.remove(hash);
        }
      }
    }

    List<Photo> sources = new ArrayList<>();
    String timestamp = previous == null ? null : previous.eventTimestamp();
    String city = previous == null ? null : previous.city();
    if (!needed.isEmpty()) {
      Manifest manifest = readJson(event.resolve("manifest.json"), Manifest.class);
      if (!isTimestamp(manifest.eventTimestamp()) || manifest.screenshots() == null
          || (previous != null && !timestamp.equals(manifest.eventTimestamp()))) {
        throw new Conflict("The export does not match this event.");
      }
      if (previous == null) {
        timestamp = manifest.eventTimestamp();
        city = manifest.city();
      }
      for (String hash : needed) {
        Photo source = manifest.screenshots().stream()
            .filter(p -> p != null && hash.equals(p.sha256()) && p.valid()).findFirst()
            .orElseThrow(() -> new Conflict("Photo unavailable in this export. Reload and check the selection."));
        sources.add(source);
        if (photos.stream().noneMatch(p -> hash.equals(p.sha256()))) photos.add(source);
      }
    }

    photos.sort(Comparator.comparing(p -> LocalDateTime.parse(p.recordingTime())));
    String id = previous == null ? UUID.randomUUID().toString() : previous.draftId();
    Video old = previous == null ? null : previous.video();
    Video video = photos.size() == 3 ? matchingVideo(timestamp, photos, old) : old;
    commit(new Draft(2, id, Instant.now().toString(), timestamp, city, photos, video), sources);
    if (old != null && video != null && !old.sha256().equals(video.sha256())) discard(videoPath(old));
  }

  private Path videoPath(Video video) {
    return directory.resolve(video.sha256() + ".mp4");
  }

  private Video matchingVideo(String timestamp, List<Photo> photos, Video old) throws IOException {
    List<String> hashes = photos.stream().map(Photo::sha256).toList();
    if (old != null && old.photoHashes().containsAll(hashes) && verified(videoPath(old), old.sha256())) {
      return old;
    }
    if (!Files.isRegularFile(event.resolve("manifest.json"), NOFOLLOW_LINKS)) return old;
    Manifest m = readJson(event.resolve("manifest.json"), Manifest.class);
    if (!timestamp.equals(m.eventTimestamp()) || !isHash(m.clipSha256())
        || m.clip() == null || !m.clip().matches("event-front(-[0-9]+s)?\\.mp4")
        || m.screenshots() == null || !m.screenshots().containsAll(photos)) return old;
    Path source = event.resolve(m.clip());
    if (!Files.isRegularFile(source, NOFOLLOW_LINKS)) return old;
    Video video = videoMetadata(m, hashes);
    if (!verified(videoPath(video), video.sha256())) {
      if (!verified(source, video.sha256())) return old;
      if (Files.notExists(directory, NOFOLLOW_LINKS)) Files.createDirectory(directory);
      preserve(source, videoPath(video), video.sha256());
    }
    return video;
  }

  private Video videoMetadata(Manifest manifest, List<String> hashes) {
    Video exported = new Video(manifest.clipSha256(), hashes, manifest.street(), manifest.est_lat(), manifest.est_lon());
    if (manifest.est_lat() != null || manifest.sourceEvent() == null) return exported;
    // Older exports lack coordinates. Never follow an arbitrary path supplied by a manifest.
    String bucket = event.getParent().getFileName().toString();
    if (!bucket.equals("SavedClips") && !bucket.equals("SentryClips")) return exported;
    Path root = CliOptions.defaultTeslaCamFolder();
    Path source = root.resolve(bucket).resolve(event.getFileName());
    if (!source.toString().equals(manifest.sourceEvent())) return exported;
    try {
      Path metadata = source.resolve("event.json");
      if (!metadata.toRealPath().equals(root.toRealPath().resolve(root.relativize(metadata)))) return exported;
      EventMetadata original = EventMetadata.read(metadata);
      if (original.timestamp().equals(LocalDateTime.parse(manifest.eventTimestamp()))) {
        return new Video(manifest.clipSha256(), hashes, original.street(), original.latitude(), original.longitude());
      }
    } catch (IOException ignored) {
      // The original drive is optional.
    }
    return exported;
  }

  // Only an explicit prepare operation upgrades legacy drafts. Reads never change the evidence.
  Draft packageDraft(boolean prepare) throws IOException {
    Report report = read();
    if (!"ready".equals(report.summary().status())) throw new Conflict("Three verified photos required.");
    Draft draft = report.draft();
    Video video = draft.video();
    if (prepare) {
      video = matchingVideo(draft.eventTimestamp(), draft.photos(), video);
      if (video != null && !video.equals(draft.video())) {
        draft = new Draft(2, draft.draftId(), Instant.now().toString(), draft.eventTimestamp(),
            draft.city(), draft.photos(), video);
        writeDraft(draft);
      }
    }
    if (video == null || !video.photoHashes().containsAll(draft.photos().stream().map(Photo::sha256).toList())
        || !verified(videoPath(video), video.sha256())) {
      throw new Conflict("Choose three photos from one export with a matching video.");
    }
    return draft;
  }

  private void commit(Draft next, List<Photo> sources) throws IOException {
    if (Files.notExists(directory, NOFOLLOW_LINKS)) Files.createDirectory(directory);
    List<Path> created = new ArrayList<>();
    try {
      for (Photo source : sources) {
        Path copy = copyPath(source.sha256());
        boolean missing = Files.notExists(copy, NOFOLLOW_LINKS);
        preserve(event.resolve(source.file()), copy, source.sha256());
        if (missing) created.add(copy);
      }
      writeDraft(next);
    } catch (IOException | RuntimeException failure) {
      for (Path path : created) discard(path);
      throw failure;
    }
  }

  private void preserve(Path source, Path destination, String hash) throws IOException {
    if (!Files.isRegularFile(source, NOFOLLOW_LINKS)) throw new Conflict("Source media is missing.");
    Path temporary = Files.createTempFile(directory, "media-", ".tmp");
    try {
      Files.copy(source, temporary, REPLACE_EXISTING, NOFOLLOW_LINKS);
      if (!verified(temporary, hash)) throw new Conflict("Media differs from manifest.json. Re-export and retry.");
      Files.move(temporary, destination, ATOMIC_MOVE, REPLACE_EXISTING);
    } finally {
      discard(temporary);
    }
  }

  private void writeDraft(Draft draft) throws IOException {
    Path temporary = Files.createTempFile(directory, "draft-", ".tmp");
    try {
      Files.writeString(temporary, JSON.toJson(draft));
      Files.move(temporary, draftFile, ATOMIC_MOVE, REPLACE_EXISTING);
    } finally {
      discard(temporary);
    }
  }

  private Path copyPath(String hash) {
    return directory.resolve(hash + ".jpg");
  }

  private static boolean verified(Path file, String hash) throws IOException {
    return Files.isRegularFile(file, NOFOLLOW_LINKS) && EvidenceProcessor.sha256(file).equals(hash);
  }

  private static void discard(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (IOException e) {
      System.err.println("Could not remove unused report file: " + path);
    }
  }

  private static <T> T readJson(Path path, Class<T> type) throws IOException {
    if (Files.isRegularFile(path, NOFOLLOW_LINKS)) {
      try {
        T result = JSON.fromJson(Files.readString(path), type);
        if (result != null) return result;
      } catch (JsonParseException e) {
        throw new Conflict("Invalid " + path.getFileName() + ".");
      }
    }
    throw new Conflict("Missing or unreadable " + path.getFileName() + ".");
  }

  private static boolean isHash(String value) {
    return value != null && value.matches("[a-f0-9]{64}");
  }

  private static boolean isTimestamp(String value) {
    if (value == null) return false;
    try {
      LocalDateTime.parse(value);
      return true;
    } catch (DateTimeParseException e) {
      return false;
    }
  }
}
