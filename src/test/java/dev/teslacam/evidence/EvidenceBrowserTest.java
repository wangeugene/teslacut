package dev.teslacam.evidence;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EvidenceBrowserTest {
  @TempDir Path temp;

  @Test
  void listsParentFoldersThenEventFolders() throws Exception {
    writeEvent(temp.resolve("SavedClips").resolve("2026-12-21_15-52-38"), new byte[] {0, 1, 2, 3});
    writeEvent(temp.resolve("SentryClips").resolve("2026-12-17_19-57-47"), new byte[] {9});
    Files.createDirectories(temp.resolve("RecentClips"));

    List<EvidenceCatalog.Bucket> buckets = EvidenceCatalog.scan(temp);

    assertEquals(List.of("SavedClips", "SentryClips"), buckets.stream().map(EvidenceCatalog.Bucket::name).toList());
    EvidenceCatalog.Event saved = buckets.getFirst().events().getFirst();
    assertEquals("2026-12-21_15-52-38", saved.name());
    assertEquals("SavedClips/2026-12-21_15-52-38/event-front-10s.mp4", saved.clip());
    assertEquals(
        List.of(
            "SavedClips/2026-12-21_15-52-38/frame-01.jpg",
            "SavedClips/2026-12-21_15-52-38/frame-02.jpg"),
        saved.frames());
  }

  @Test
  void servesTheCatalogAndRefusesPathsOutsideTheFolder() throws Exception {
    Path event = temp.resolve("SavedClips").resolve("2026-12-21_15-52-38");
    writeEvent(event, new byte[] {0, 1, 2, 3});
    Path secret = temp.getParent().resolve("evidence-browser-secret.txt");
    Files.writeString(secret, "secret");
    try {
      assertThrows(IOException.class, () -> EvidenceBrowser.resolveInside(temp, "../" + secret.getFileName()));

      EvidenceBrowser browser = EvidenceBrowser.start(temp, 0);
      try {
        HttpClient client = HttpClient.newHttpClient();
        String base = "http://127.0.0.1:" + browser.port();
        HttpResponse<String> page =
            client.send(HttpRequest.newBuilder(URI.create(base + "/")).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, page.statusCode());
        assertTrue(page.body().contains("Parent folders"));
        assertTrue(page.body().contains("screenshotMatchingEvent"));
        assertTrue(page.body().contains("event-match"));

        HttpResponse<String> catalog =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/api/catalog")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, catalog.statusCode());
        assertTrue(catalog.body().contains("SavedClips"));
        assertTrue(catalog.body().contains("2026-12-21_15-52-38"));

        HttpResponse<byte[]> clip =
            client.send(
                HttpRequest.newBuilder(
                        URI.create(base + "/media/SavedClips/2026-12-21_15-52-38/event-front-10s.mp4"))
                    .header("Range", "bytes=1-2")
                    .GET()
                    .build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(206, clip.statusCode());
        assertEquals("bytes 1-2/4", clip.headers().firstValue("Content-Range").orElseThrow());
        assertArrayEquals(new byte[] {1, 2}, clip.body());

        HttpResponse<String> escaped =
            client.send(
                HttpRequest.newBuilder(URI.create(base + "/media/%2e%2e/" + secret.getFileName())).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(403, escaped.statusCode());
      } finally {
        browser.close();
      }
    } finally {
      Files.deleteIfExists(secret);
    }
  }

  @Test
  void browseHelpDoesNotNeedFfmpeg() {
    ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    PrintStream original = System.out;
    System.setOut(new PrintStream(buffer));
    try {
      assertEquals(0, TeslaCamEvidenceApp.run(new String[] {"browse", "--help"}));
    } finally {
      System.setOut(original);
    }
    assertTrue(buffer.toString().contains("parent folder"));
  }

  private static void writeEvent(Path event, byte[] clip) throws IOException {
    Files.createDirectories(event);
    Files.writeString(event.resolve("manifest.json"), "{}");
    Files.write(event.resolve("event-front-10s.mp4"), clip);
    Files.write(event.resolve("frame-02.jpg"), new byte[] {2});
    Files.write(event.resolve("frame-01.jpg"), new byte[] {1});
  }
}
