package dev.teslacam.evidence;

import static dev.teslacam.evidence.ReportStore.JSON;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.teslacam.evidence.ReportStore.Conflict;
import dev.teslacam.evidence.ReportStore.Draft;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** All transitions run under the manager lock. No network operation holds that lock. */
final class UploadManager implements AutoCloseable {
  record Fields(int reference, String plate, String plateType, String address, String latitude,
                String longitude, String violation, String description) {
    boolean complete(ReportingAdapter.Info info, boolean mock) {
      return !plate.isBlank() && !address.isBlank() && info.plates().containsKey(plateType)
          && info.violations().containsKey(violation) && (mock || coordinates());
    }

    boolean coordinates() {
      try {
        return Math.abs(Double.parseDouble(latitude)) <= 90 && Math.abs(Double.parseDouble(longitude)) <= 180;
      } catch (NumberFormatException e) {
        return false;
      }
    }

    void validate() throws Conflict {
      if (reference < 0 || reference > 2 || plate == null || plateType == null || address == null
          || latitude == null || longitude == null || violation == null || description == null) {
        throw new Conflict("Check the report fields.");
      }
    }
  }

  record Target(String id, String revision) {}
  record Command(List<Target> reports, boolean approved, Fields fields) {}

  static final class Resource {
    String hash;
    String status = "pending";
    int attempts;
    JsonElement receipt;
    Resource(String hash) { this.hash = hash; }
  }

  static final class Job {
    String id;
    String path;
    Draft draft;
    String revision;
    Fields fields;
    List<Resource> files = new ArrayList<>();
    long position;
    String submission = "open";
    String error = "";

    boolean locked() {
      return position > 0 || !submission.equals("open");
    }

    boolean uploaded() {
      return files.size() == 4 && files.stream().allMatch(f -> f.status.equals("uploaded") && f.receipt != null);
    }

    int next() {
      for (int i = 0; i < files.size(); i++) if (!files.get(i).status.equals("uploaded")) return i;
      return -1;
    }

    void bind(Draft next) {
      var hashes = new ArrayList<>(next.photos().stream().map(ReportStore.Photo::sha256).toList());
      hashes.add(next.video().sha256());
      List<Resource> previous = files;
      files = hashes.stream().map(hash -> previous.stream().filter(file -> file.hash.equals(hash))
          .findFirst().orElseGet(() -> new Resource(hash))).toList();
      if (draft != null && draft.draftId().equals(next.draftId())) {
        String referenceHash = draft.photos().get(fields.reference()).sha256();
        int index = hashes.subList(0,3).indexOf(referenceHash);
        fields = new Fields(index == -1 ? 1 : index, index == -1 ? "" : fields.plate(),
            index == -1 ? "" : fields.plateType(), fields.address(), fields.latitude(),
            fields.longitude(), fields.violation(), fields.description());
      } else {
        fields = new Fields(1, "", "", clean(next.city()) + clean(next.video().street()),
            clean(next.video().latitude()), clean(next.video().longitude()), "", "");
      }
      draft = next;
      position = 0;
      error = "";
    }

    private static String clean(String value) { return Objects.toString(value, ""); }
  }

  private final Path root;
  private final QueueDatabase db;
  private final ReportingAdapter adapter;
  private final boolean mock;
  private final Map<String, Job> jobs = new HashMap<>();
  private final Map<String, Job> visible = new LinkedHashMap<>();
  private final Map<String,String> unavailable = new LinkedHashMap<>();
  private final Thread worker;
  private boolean paused, stopped, broken;
  private long sequence, version;

  UploadManager(Path root, Path file, ReportingAdapter adapter) throws IOException {
    this.root = root;
    this.adapter = adapter;
    this.mock = adapter instanceof ReportingAdapter.Mock;
    db = new QueueDatabase(file);
    try {
      for (Job job : db.load()) {
        jobs.put(job.id, job);
        sequence = Math.max(sequence, job.position);
        if (job.position > 0) paused = true;
        if (job.submission.equals("submitting")) {
          job.submission = "unknown";
          job.error = "Submission interrupted. Verify the outcome before taking further action.";
          changed(List.of(job));
        }
        for (Resource fileState : job.files) {
          if (fileState.status.equals("uploading")) {
            fileState.status = mock ? "pending" : "unknown";
            if (!mock) {
              job.position = 0;
              job.error = "Upload interrupted. Check its outcome before retrying.";
            }
            changed(List.of(job));
          }
        }
      }
      refresh(false);
    } catch (IOException | RuntimeException e) {
      db.close();
      throw e;
    }
    worker = Thread.ofPlatform().daemon().name("report-uploads").start(this::work);
  }

  private void changed(Collection<Job> batch) throws IOException {
    for (Job job : batch) job.revision = UUID.randomUUID().toString();
    try {
      db.save(batch);
    } catch (IOException e) {
      broken = true;
      throw e;
    } finally {
      signal();
    }
  }

  private synchronized void signal() {
    version++;
    notifyAll();
  }

  synchronized long awaitVersion(long since) throws InterruptedException {
    if (since == version && !stopped) wait(12000);
    return stopped ? -1 : version;
  }

  synchronized void refresh(boolean prepare) throws IOException {
    visible.clear();
    unavailable.clear();
    for (Path dir : EvidenceCatalog.eventDirectories(root)) {
      if (ReportStore.hasDraft(dir)) updateEvent(dir, prepare);
    }
    for (Job job : jobs.values()) {
      if (job.position > 0 && !visible.containsKey(job.id)
          && job.files.stream().noneMatch(f -> f.status.equals("uploading"))) {
        job.position = 0;
        changed(List.of(job));
      }
    }
    signal();
  }

  private void updateEvent(Path dir, boolean prepare) throws IOException {
    String id = EvidenceCatalog.eventId(root, dir);
    visible.remove(id);
    unavailable.remove(id);
    String path = EvidenceCatalog.relative(root, dir);
    Draft draft;
    try {
      var store = new ReportStore(dir);
      if (!"ready".equals(store.summary().status())) return;
      draft = store.packageDraft(prepare);
    } catch (IOException e) {
      unavailable.put(id, path);
      return;
    }
    Job job = jobs.computeIfAbsent(id, unused -> new Job());
    if (!draft.equals(job.draft)) {
      if (job.locked()) {
        unavailable.put(id, path);
        return;
      }
      job.id = id;
      job.path = path;
      job.bind(draft);
      changed(List.of(job));
    }
    visible.put(id, job);
  }

  synchronized ReportStore.Report select(Path event, ReportStore.Selection selection) throws IOException {
    Job job = jobs.get(EvidenceCatalog.eventId(root, event));
    if (job != null && job.locked()) throw new Conflict("Queued or submitted reports cannot be edited.");
    var result = new ReportStore(event).save(selection);
    updateEvent(event, false);
    signal();
    return result;
  }

  synchronized Object snapshot() {
    List<JsonObject> rows = new ArrayList<>();
    for (Job job : visible.values()) {
      JsonObject row = JSON.toJsonTree(job).getAsJsonObject();
      for (var resource : row.getAsJsonArray("files")) resource.getAsJsonObject().remove("receipt");
      row.addProperty("complete", job.fields.complete(adapter.info(), mock));
      rows.add(row);
    }
    return Map.of("reports", rows, "unavailable", List.copyOf(unavailable.values()), "paused", paused,
        "mock", mock, "info", adapter.info(), "broken", broken, "version", version);
  }

  private void check(boolean condition, String message) throws Conflict {
    if (!condition) throw new Conflict(message);
  }

  private void verify(Job job) throws IOException {
    Path dir = root.resolve(job.path);
    check(dir.toRealPath().equals(root.toRealPath().resolve(job.path)), "Evidence directory moved.");
    check(job.draft.equals(new ReportStore(dir).packageDraft(false)), "Evidence changed. Refresh the manager.");
  }

  private Job current(Target target) throws IOException {
    check(!broken && !stopped, "Queue unavailable.");
    Job job = target == null ? null : visible.get(target.id());
    check(job != null && job.revision.equals(target.revision()), "Report changed. Refresh and review it again.");
    check(!job.locked(), "This report is already queued, submitted or awaiting verification.");
    verify(job);
    return job;
  }

  synchronized void pause(boolean value) throws Conflict {
    check(!broken && !stopped, "Queue unavailable.");
    paused = value;
    signal();
  }

  synchronized void queue(Command command, boolean retry) throws IOException {
    check(command.approved() && command.reports() != null && !command.reports().isEmpty(), "Approve uploads first.");
    List<Job> batch = new ArrayList<>();
    for (Target target : command.reports()) {
      Job job = current(target);
      int next = job.next();
      check(!batch.contains(job) && next >= 0, "Nothing to upload.");
      boolean needsRetry = job.files.stream().anyMatch(file ->
          file.status.equals("failed") || file.status.equals("unknown"));
      check(retry == needsRetry,
          "Check upload status before retrying.");
      batch.add(job);
    }
    for (Job job : batch) {
      for (Resource file : job.files) {
        if (!file.status.equals("uploaded")) file.status = "pending";
      }
      job.position = ++sequence;
      job.error = "";
    }
    changed(batch);
  }

  private Path media(Job job, int index) {
    return root.resolve(job.path).resolve(ReportStore.DIRECTORY)
        .resolve(job.files.get(index).hash + (index == 3 ? ".mp4" : ".jpg"));
  }

  private void work() {
    try {
      while (true) {
        Job job;
        int index;
        Resource file;
        synchronized (this) {
          while (true) {
            if (stopped || broken) return;
            job = visible.values().stream().filter(j -> j.position > 0)
                .min(Comparator.comparingLong(j -> j.position)).orElse(null);
            if (!paused && job != null) break;
            wait();
          }
          index = job.next();
          file = job.files.get(index);
          file.attempts++;
          file.status = "uploading";
          changed(List.of(job));
        }
        String error = "";
        JsonElement receipt = null;
        boolean started = false;
        boolean unknown = false;
        try {
          verify(job);
          started = true;
          var result = adapter.call(Map.of("op", "upload", "file", media(job, index).toString(),
              "hash", file.hash, "number", index + 1, "attempt", file.attempts));
          if (result.has("failed")) {
            error = mock ? "Simulated failure. Retry to continue." : "Upload rejected. Check adapter configuration.";
          } else {
            receipt = result.get("receipt");
            if (receipt == null || receipt.isJsonNull()) throw new IOException();
          }
        } catch (Exception failure) {
          receipt = null;
          unknown = started;
          error = started ? "Upload outcome unknown. Verify before retrying." : "Evidence changed or missing.";
        }
        synchronized (this) {
          if (stopped) return;
          file.receipt = receipt;
          file.status = receipt != null ? "uploaded" : unknown ? "unknown" : "failed";
          job.error = error;
          if (receipt == null || job.uploaded() || !visible.containsKey(job.id)) job.position = 0;
          changed(List.of(job));
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (IOException e) {
      System.err.println("Upload queue stopped. Check the database.");
    }
  }

  Object action(String op, String id, Command command) throws IOException {
    check(command.reports() != null && command.reports().size() == 1 && command.reports().getFirst() != null
        && id.equals(command.reports().getFirst().id()), "Select one report.");
    Target target = command.reports().getFirst();
    if (op.equals("retry")) {
      queue(command, true);
      return snapshot();
    }
    Job job;
    Map<String, ?> request;
    synchronized (this) {
      job = current(target);
      Fields fields = command.fields();
      if (op.equals("details")) {
        check(fields != null, "Missing report fields.");
        fields.validate();
        job.fields = fields;
        changed(List.of(job));
        return snapshot();
      }
      check(command.approved(), "Confirmation required.");
      if (op.equals("submit")) {
        check(Objects.equals(fields, job.fields), "Review the saved details before submitting.");
        check(job.uploaded() && job.fields.complete(adapter.info(), mock), "Complete all uploads and report details first.");
        job.submission = "submitting";
        job.error = "";
        changed(List.of(job));
        request = Map.of("op", op, "fields", job.fields,
            "time", job.draft.photos().get(job.fields.reference()).recordingTime(),
            "receipts", job.files.stream().map(f -> f.receipt).toList());
      } else {
        check(fields != null, "Missing lookup input.");
        fields.validate();
        if (op.equals("ocr")) {
          int i = fields.reference();
          request = Map.of("op", op, "file", media(job, i).toString(), "hash", job.files.get(i).hash);
        } else {
          check(op.equals("geocode") && (mock || fields.coordinates()), "Check the latitude and longitude.");
          request = Map.of("op", op, "latitude", fields.latitude(), "longitude", fields.longitude());
        }
      }
    }
    JsonObject response;
    try {
      response = adapter.call(request);
      if (response == null) throw new IOException();
    } catch (Exception e) {
      response = new JsonObject();
    }
    synchronized (this) {
      check(!stopped, "Manager stopped.");
      if (!op.equals("submit")) {
        current(target);
        JsonObject safe = new JsonObject();
        for (String key : List.of("plate", "plateType", "address")) {
          if (response.has(key) && response.get(key).isJsonPrimitive()) safe.add(key, response.get(key));
        }
        check(!safe.isEmpty(), "Lookup failed. Check the provider settings or enter details manually.");
        return safe;
      }
      if (response.has("submitted") && response.get("submitted").getAsBoolean()) {
        job.submission = "submitted";
      } else if (response.has("failed")) {
        job.submission = "open";
        job.error = "Submission rejected. Verify settings and review the report.";
      } else {
        job.submission = "unknown";
        job.error = "Submission outcome unknown. Check the destination before taking further action.";
      }
      changed(List.of(job));
      return snapshot();
    }
  }

  public synchronized void close() throws IOException {
    stopped = true;
    signal();
    worker.interrupt();
    db.close();
  }
}
