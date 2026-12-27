package dev.teslacam.evidence;

import static dev.teslacam.evidence.ReportStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import dev.teslacam.evidence.UploadManager.Command;
import dev.teslacam.evidence.UploadManager.Fields;
import dev.teslacam.evidence.UploadManager.Job;
import dev.teslacam.evidence.UploadManager.Target;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class UploadManagerTest {
  @TempDir Path temp;
  Path root, database;
  final List<Map<String,?>> calls = new CopyOnWriteArrayList<>();
  final Fields fields = new Fields(0, "TEST", "blue", "Street", "31", "121", "lane", "test");

  @BeforeEach void setup() {
    root = temp.resolve("evidence");
    database = temp.resolve("state/jobs.db");
  }

  private Path event(int number) throws IOException {
    Path event = Files.createDirectories(root.resolve("SavedClips/event-" + number));
    Path video = Files.writeString(event.resolve("event-front.mp4"), "video-" + number);
    List<ReportStore.Photo> photos = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      String name = "frame-0" + (i+1) + ".jpg";
      Path file = Files.writeString(event.resolve(name), "photo-" + number + "-" + i);
      photos.add(new ReportStore.Photo(name,EvidenceProcessor.sha256(file),
          "2026-03-25T14:19:5" + i + ".250", "front.mp4", 9.25 + i));
    }
    Files.writeString(event.resolve("manifest.json"), JSON.toJson(Map.of("clip","event-front.mp4",
        "clipSha256",EvidenceProcessor.sha256(video), "eventTimestamp","2026-03-25T14:19:52",
        "city","Sample", "street","Street", "est_lat","31", "est_lon","121", "screenshots",photos)));
    new ReportStore(event).save(new ReportStore.Selection(
        List.of(photos.get(3).sha256(), photos.get(1).sha256(), photos.get(2).sha256()),""));
    return event;
  }

  private ReportingAdapter recorder() {
    return new ReportingAdapter() {
      public Info info() { return new ReportingAdapter.Mock(0,0).info(); }
      public JsonObject call(Map<String,?> request) throws Exception {
        calls.add(request);
        return new ReportingAdapter.Mock(1,0).call(request);
      }
    };
  }

  private List<Job> rows(UploadManager manager) {
    var reports = JSON.toJsonTree(manager.snapshot()).getAsJsonObject().get("reports");
    return List.of(JSON.fromJson(reports,Job[].class));
  }

  private Target target(Job job) { return new Target(job.id,job.revision); }
  private Command action(Job job) { return new Command(List.of(target(job)),true,fields); }
  private Command all(UploadManager manager) {
    return new Command(rows(manager).stream().map(this::target).toList(),true,null);
  }

  private void until(BooleanSupplier condition) throws InterruptedException {
    long end = System.nanoTime()+10_000_000_000L;
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > end) fail("Timed out waiting for the queue");
      Thread.sleep(10);
    }
  }

  @Test void strictOrderingManualApprovalAndNoDuplicateSubmission() throws Exception {
    for (int i=0;i<10;i++) event(i);
    try (var manager = new UploadManager(root,database,recorder())) {
      var initial = rows(manager);
      assertEquals(10,initial.size());
      Job first = initial.getFirst();
      assertEquals(1,first.fields.reference());
      assertEquals("SampleStreet", first.fields.address());
      var denied = new Command(List.of(target(first)),false,fields);
      assertThrows(ReportStore.Conflict.class, () -> manager.queue(denied,false));
      assertThrows(ReportStore.Conflict.class, () -> manager.action("ocr",first.id,denied));
      assertThrows(ReportStore.Conflict.class, () -> manager.action("submit",first.id,action(first)));
      assertTrue(calls.isEmpty());
      manager.queue(all(manager),false);
      until(() -> rows(manager).stream().allMatch(row -> row.position == 0));
      assertEquals(40,calls.size());
      for (int i=0;i<40;i++) {
        assertEquals("upload",calls.get(i).get("op"));
        assertEquals(1+i%4,calls.get(i).get("number"));
        assertEquals(initial.get(i/4).files.get(i%4).hash,calls.get(i).get("hash"));
      }
      assertFalse(JSON.toJson(manager.snapshot()).contains("receipt"));
      assertThrows(ReportStore.Conflict.class, () -> manager.action("details",first.id,action(first)));
      manager.action("details",first.id,action(rows(manager).getFirst()));
      var submission = action(rows(manager).getFirst());
      manager.action("submit",first.id,submission);
      assertEquals("submit",calls.getLast().get("op"));
      assertEquals("2026-03-25T14:19:51.250",calls.getLast().get("time"));
      assertThrows(ReportStore.Conflict.class, () -> manager.action("submit",first.id,submission));
      assertEquals(41,calls.size());
    }
    try (var manager = new UploadManager(root,database,recorder())) {
      assertEquals("submitted",rows(manager).getFirst().submission);
      assertEquals(41,calls.size());
    }
  }

  @Test void failedPhotoResumesWithoutRepeatingSuccessfulOnes() throws Exception {
    event(1);
    event(2);
    try (var manager = new UploadManager(root,database,new ReportingAdapter.Mock(1,3))) {
      manager.queue(all(manager),false);
      until(() -> rows(manager).getLast().position == 0);
      Job first = rows(manager).getFirst();
      assertEquals("failed",first.files.get(2).status);
      assertEquals(0,first.files.get(3).attempts);
      assertEquals("uploaded",rows(manager).getLast().files.get(3).status);
      manager.action("retry",first.id,action(first));
      until(() -> rows(manager).getFirst().position == 0);
      assertEquals(List.of(1,1,2,1),rows(manager).getFirst().files.stream().map(f -> f.attempts).toList());
    }
  }

  @Test void restartPausedQueueAndInvalidateOnlyReplacedMedia() throws Exception {
    Path event = event(1);
    try (var manager = new UploadManager(root,database,recorder())) {
      manager.pause(true);
      manager.queue(all(manager),false);
      assertThrows(ReportStore.Conflict.class, () -> manager.select(event,new ReportStore.Selection(List.of(),null)));
      assertTrue(calls.isEmpty());
    }
    try (var manager = new UploadManager(root,database,recorder())) {
      assertTrue(JSON.toJsonTree(manager.snapshot()).getAsJsonObject().get("paused").getAsBoolean());
      assertTrue(calls.isEmpty());
      manager.pause(false);
      until(() -> rows(manager).getFirst().position == 0);
      Job job = rows(manager).getFirst();
      assertEquals(4,calls.size());
      String newPhoto = EvidenceProcessor.sha256(event.resolve("frame-01.jpg"));
      manager.select(event,new ReportStore.Selection(List.of(newPhoto,job.files.get(0).hash,job.files.get(1).hash),null));
      assertEquals(List.of("pending","uploaded","uploaded","uploaded"),
          rows(manager).getFirst().files.stream().map(f -> f.status).toList());
    }
  }

  @Test void legacyUpgradePreservesExactVideoAndRejectsDamagedCopies() throws Exception {
    Path event = event(1);
    Path draft = event.resolve("report/draft.json");
    JsonObject legacy = JSON.fromJson(Files.readString(draft),JsonObject.class);
    Path video = event.resolve("report/" + legacy.getAsJsonObject("video").get("sha256").getAsString()+".mp4");
    Files.delete(video);
    legacy.remove("video");
    legacy.addProperty("schemaVersion",1);
    Files.writeString(draft,JSON.toJson(legacy));
    try (var manager = new UploadManager(root,database,recorder())) {
      assertTrue(rows(manager).isEmpty());
      manager.refresh(true);
      assertEquals(1,rows(manager).size());
      EvidenceProcessor.clearExportedMedia(root);
      assertEquals("video-1", Files.readString(video));
      manager.refresh(true);
      assertEquals(1,rows(manager).size());
      Files.writeString(video,"changed");
      assertThrows(ReportStore.Conflict.class, () -> manager.queue(all(manager),false));
      manager.refresh(true);
      assertTrue(rows(manager).isEmpty());
      assertTrue(calls.isEmpty());
    }
  }

  @Test void legacyLocationComesOnlyFromTheMatchingOriginalEvent() throws Exception {
    String home = System.getProperty("user.home");
    try {
      System.setProperty("user.home", temp.toString());
      Path event = event(1);
      Path original = Files.createDirectories(CliOptions.defaultTeslaCamFolder().resolve("SavedClips/event-1"));
      Path info = original.resolve("event.json");
      String metadata = """
          {"timestamp":"2026-03-25T14:19:52","street":"Oak","est_lat":31.25,"est_lon":"121.5"}
          """;
      Files.writeString(info, metadata);
      Path manifest = event.resolve("manifest.json");
      JsonObject json = JSON.fromJson(Files.readString(manifest),JsonObject.class);
      for (String key : List.of("street","est_lat","est_lon")) json.remove(key);
      json.addProperty("sourceEvent",original.toString());
      Files.writeString(manifest,JSON.toJson(json));
      Path draft = event.resolve("report/draft.json");
      JsonObject legacy = JSON.fromJson(Files.readString(draft),JsonObject.class);
      legacy.remove("video");
      Files.writeString(draft,JSON.toJson(legacy));
      var store = new ReportStore(event);
      var video = store.packageDraft(true).video();
      assertEquals("Oak",video.street());
      assertEquals("31.25",video.latitude());
      assertEquals("121.5",video.longitude());
      Files.writeString(draft,JSON.toJson(legacy));
      Files.writeString(info,metadata.replace("14:19:52","14:19:51"));
      assertNull(store.packageDraft(true).video().street());
    } finally {
      System.setProperty("user.home", home);
    }
  }

  @Test void interruptedUploadRequiresExplicitRecovery() throws Exception {
    event(1);
    try (var manager = new UploadManager(root,database,new ReportingAdapter.Mock(60000,0))) {
      manager.queue(all(manager),false);
      until(() -> rows(manager).getFirst().files.getFirst().status.equals("uploading"));
    }
    try (var manager = new UploadManager(root,database,new ReportingAdapter.Mock(1,0))) {
      assertEquals("pending",rows(manager).getFirst().files.getFirst().status);
      assertTrue(JSON.toJsonTree(manager.snapshot()).getAsJsonObject().get("paused").getAsBoolean());
      manager.pause(false);
      until(() -> rows(manager).getFirst().position == 0);
      assertEquals("uploaded",rows(manager).getFirst().files.getLast().status);
    }
  }

  @Test void uncertainSubmissionDoesNotRepeatEvenAfterRestart() throws Exception {
    event(1);
    ReportingAdapter ambiguous = new ReportingAdapter() {
      public Info info() { return recorder().info(); }
      public JsonObject call(Map<String,?> request) throws Exception {
        if ("submit".equals(request.get("op"))) throw new IOException();
        return recorder().call(request);
      }
    };
    try (var manager = new UploadManager(root,database,ambiguous)) {
      manager.queue(all(manager),false);
      until(() -> rows(manager).getFirst().position == 0);
      Job first = rows(manager).getFirst();
      manager.action("details",first.id,action(first));
      manager.action("submit",first.id,action(rows(manager).getFirst()));
    }
    try (var manager = new UploadManager(root,database,ambiguous)) {
      Job first = rows(manager).getFirst();
      assertEquals("unknown",first.submission);
      assertThrows(ReportStore.Conflict.class, () -> manager.action("submit",first.id,action(first)));
    }
  }
}
