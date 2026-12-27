package dev.teslacam.evidence;

import static dev.teslacam.evidence.ReportStore.JSON;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReportTest {
  @TempDir Path temp;
  private final HttpClient client = HttpClient.newHttpClient();
  private EvidenceBrowser browser;
  private Path root;
  private Path event;
  private Path report;
  private List<String> hashes;
  private String route;

  @BeforeEach
  void setUp() throws Exception {
    root = temp.resolve("evidence");
    event = root.resolve("SavedClips/2026-03-25_14-20-38");
    report = event.resolve("report");
    hashes = export(event, "original");
    browser = EvidenceBrowser.start(root, 0);
    route = "/api/events/" + firstEvent().get("id").getAsString() + "/report";
  }

  @AfterEach
  void tearDown() {
    if (browser != null) browser.close();
    client.close();
  }

  @Test
  void savesChronologicallyAndKeepsIndependentDraftsAcrossRestarts() throws Exception {
    String original = Files.readString(event.resolve("manifest.json"));
    Path other = root.resolve("SentryClips").resolve(event.getFileName());
    List<String> otherHashes = export(other, "other");
    String otherRoute = "/api/events/" + EvidenceCatalog.eventId(root, other) + "/report";
    assertNotEquals(route, otherRoute);
    assertEquals("unselected", read().summary().status());
    assertFalse(Files.exists(report));

    var first = save(hashes.get(2));
    assertEquals(new ReportStore.Summary("draft", 1), first.summary());
    assertEquals(0, ready().size());
    assertEquals(200, put(otherRoute, selection(otherHashes.getFirst())).statusCode());
    var result = save(hashes.get(2), hashes.get(0), hashes.get(1));
    assertEquals(new ReportStore.Summary("ready", 3), result.summary());
    assertEquals(first.draft().draftId(), result.draft().draftId());
    assertEquals("Test City", result.draft().city());
    assertEquals("2026-03-25T14:19:52", result.draft().eventTimestamp());
    assertEquals(hashes.subList(0, 3), result.draft().photos().stream().map(ReportStore.Photo::sha256).toList());
    for (ReportStore.Photo photo : result.draft().photos()) {
      assertArrayEquals(Files.readAllBytes(event.resolve(photo.file())), Files.readAllBytes(copy(photo.sha256())));
      assertEquals("sample-front.mp4", photo.sourceFile());
    }
    assertEquals(original, Files.readString(event.resolve("manifest.json")));
    browser.close();
    browser = EvidenceBrowser.start(root, 0);
    assertEquals(result, read());
    assertEquals("ready", firstEvent().getAsJsonObject("report").get("status").getAsString());
    assertEquals(1, ready().size());
    assertEquals(result.draft(), JSON.fromJson(ready().get(0).getAsJsonObject().get("draft"), ReportStore.Draft.class));
    assertEquals(1, get(otherRoute).getAsJsonObject("summary").get("count").getAsInt());

    save(hashes.get(1), hashes.get(2), hashes.get(3));
    assertFalse(Files.exists(copy(hashes.get(0))));
    assertTrue(Files.exists(copy(hashes.get(3))));
    assertEquals("unselected", save().summary().status());
    assertFalse(Files.exists(report.resolve("draft.json")));
    for (String hash : hashes) assertFalse(Files.exists(copy(hash)));
    assertEquals(0, ready().size());
  }

  @Test
  void survivesCleanupAndCanCombineOldCopiesWithNewFramesOfTheSameName() throws Exception {
    var before = save(hashes.get(0), hashes.get(1), hashes.get(2));
    Files.writeString(report.resolve("frame-keep.jpg"), "unrelated");
    EvidenceProcessor.clearExportedMedia(root);
    assertFalse(Files.exists(event.resolve("manifest.json")));
    assertTrue(Files.exists(report.resolve("frame-keep.jpg")));
    assertTrue(firstEvent().getAsJsonArray("frames").isEmpty());
    assertEquals(before, read());
    assertEquals(1, ready().size());

    assertEquals(2, save(hashes.get(1), hashes.get(2)).summary().count());
    var regenerated = export(event, "changed");
    var after = save(hashes.get(1), hashes.get(2), regenerated.get(0));
    assertEquals("ready", after.summary().status());
    assertEquals(before.draft().draftId(), after.draft().draftId());
    assertEquals("original1", Files.readString(copy(hashes.get(1))));
    assertEquals("changed0", Files.readString(copy(regenerated.get(0))));
    assertFalse(Files.exists(copy(hashes.get(0))));
  }

  @Test
  void damagedCopiesAreExcludedUntilRestoredAndMalformedDraftsAreNeverOverwritten() throws Exception {
    String[] selected = hashes.subList(0, 3).toArray(String[]::new);
    save(selected);
    Files.delete(copy(selected[0]));
    Files.writeString(copy(selected[1]), "corrupted");
    assertEquals(List.of(selected[0], selected[1]), read().invalid());
    assertEquals("damaged", firstEvent().getAsJsonObject("report").get("status").getAsString());
    assertEquals(0, ready().size());
    assertEquals("ready", save(selected).summary().status());

    Files.writeString(report.resolve("draft.json"), "broken");
    assertEquals("error", firstEvent().getAsJsonObject("report").get("status").getAsString());
    assertEquals(0, ready().size());
    assertEquals(409, put(route, selection()).statusCode());
    assertEquals("broken", Files.readString(report.resolve("draft.json")));
  }

  @Test
  void failedWritesKeepPreviousDraftAndDoNotLeakNewFiles() throws Exception {
    var before = save(hashes.get(0));
    assertEquals(400, put(route, selection(hashes.toArray(String[]::new))).statusCode());
    assertEquals(400, put(route, selection(hashes.get(1), hashes.get(1))).statusCode());
    assertEquals(400, put(route, selection("../../frame-01.jpg")).statusCode());
    assertEquals(400, put(route, "{").statusCode());
    assertEquals(400, put(route, "{}").statusCode());
    assertEquals(413, put(route, " ".repeat(5000)).statusCode());
    assertEquals(404, put("/api/events/unknown/report", selection()).statusCode());
    assertEquals(409, put(route, JSON.toJson(new ReportStore.Selection(List.of(), "stale"))).statusCode());
    assertEquals(409, put(route, selection("a".repeat(64))).statusCode());
    Files.writeString(event.resolve("frame-03.jpg"), "no longer matches");
    assertEquals(409, put(route, selection(hashes.get(1), hashes.get(2))).statusCode());
    assertEquals(before, read());
    try (var files = Files.list(report)) {
      assertEquals(2, files.count());
    }
  }

  @Test
  void refusesForeignOriginsAndSymbolicLinks() throws Exception {
    var request = HttpRequest.newBuilder(url(route)).header("Content-Type", "application/json")
        .header("Origin", "https://example.com")
        .PUT(HttpRequest.BodyPublishers.ofString(selection(hashes.getFirst()))).build();
    assertEquals(403, client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
    assertFalse(Files.exists(report));

    Path external = Files.createDirectory(temp.resolve("outside"));
    Files.createSymbolicLink(report, external);
    assertEquals(409, put(route, selection(hashes.getFirst())).statusCode());
    assertFalse(Files.exists(external.resolve("draft.json")));
    Files.delete(report);
    Path frame = event.resolve("frame-01.jpg");
    Files.createSymbolicLink(frame, Files.move(frame, external.resolve("frame-01.jpg")));
    assertEquals(409, put(route, selection(hashes.getFirst())).statusCode());
    assertFalse(Files.exists(report.resolve("draft.json")));
  }

  @Test
  void browsingABucketDirectlyUsesTheSameDraftAndCorrectMediaPaths() throws Exception {
    var before = save(hashes.get(0));
    browser.close();
    browser = EvidenceBrowser.start(event.getParent(), 0);
    JsonObject loose = firstEvent();
    assertEquals(event.getFileName().toString(), loose.get("path").getAsString());
    route = "/api/events/" + loose.get("id").getAsString() + "/report";
    assertEquals(before, read());
    var response = client.send(HttpRequest.newBuilder(url("/media/" + loose.get("path").getAsString()
        + "/report/" + hashes.get(0) + ".jpg")).build(), HttpResponse.BodyHandlers.ofString());
    assertEquals("original0", response.body());
  }

  private List<String> export(Path directory, String prefix) throws IOException {
    Files.createDirectories(directory);
    List<ReportStore.Photo> photos = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      String file = "frame-0" + (i + 1) + ".jpg";
      Path frame = Files.writeString(directory.resolve(file), prefix + i);
      photos.add(new ReportStore.Photo(file, EvidenceProcessor.sha256(frame),
          "2026-03-25T14:19:5" + i + ".250", "sample-front.mp4", 9.25 + i));
    }
    Files.writeString(directory.resolve("manifest.json"), JSON.toJson(Map.of(
        "city", "Test City", "eventTimestamp", "2026-03-25T14:19:52", "screenshots", photos)));
    return photos.stream().map(ReportStore.Photo::sha256).toList();
  }

  private URI url(String path) {
    return URI.create("http://127.0.0.1:" + browser.port() + path);
  }

  private JsonObject get(String path) throws Exception {
    var response = client.send(HttpRequest.newBuilder(url(path)).GET().build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode(), response.body());
    return JsonParser.parseString(response.body()).getAsJsonObject();
  }

  private JsonObject firstEvent() throws Exception {
    return get("/api/catalog").getAsJsonArray("buckets").get(0).getAsJsonObject()
        .getAsJsonArray("events").get(0).getAsJsonObject();
  }

  private JsonArray ready() throws Exception {
    return get("/api/reports?status=ready").getAsJsonArray("reports");
  }

  private HttpResponse<String> put(String path, String body) throws Exception {
    var request = HttpRequest.newBuilder(url(path)).header("Content-Type", "application/json")
        .PUT(HttpRequest.BodyPublishers.ofString(body)).build();
    return client.send(request, HttpResponse.BodyHandlers.ofString());
  }

  private String selection(String... photos) {
    return JSON.toJson(Map.of("photos", photos));
  }

  private ReportStore.Report read() throws Exception {
    return JSON.fromJson(get(route), ReportStore.Report.class);
  }

  private ReportStore.Report save(String... photos) throws Exception {
    var response = put(route, selection(photos));
    assertEquals(200, response.statusCode(), response.body());
    return JSON.fromJson(response.body(), ReportStore.Report.class);
  }

  private Path copy(String hash) {
    return report.resolve(hash + ".jpg");
  }
}
