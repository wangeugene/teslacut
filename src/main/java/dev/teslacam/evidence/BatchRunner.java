package dev.teslacam.evidence;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

final class BatchRunner {
  record BatchReport(int succeeded, int failed, double elapsedSeconds) {}

  private final Ffmpeg ffmpeg;
  private final CliOptions options;

  BatchRunner(Ffmpeg ffmpeg, CliOptions options) {
    this.ffmpeg = ffmpeg;
    this.options = options;
  }

  BatchReport run(List<TeslaCamScanner.EventFolder> events) throws Exception {
    int removed = EvidenceProcessor.clearExportedMedia(options.output());
    if (removed > 0) {
      System.out.printf(
          Locale.ROOT,
          "Removed %d previous export file%s from %s%n",
          removed,
          removed == 1 ? "" : "s",
          options.output().toAbsolutePath());
    }
    Files.createDirectories(options.output());
    EvidenceProcessor processor = new EvidenceProcessor(ffmpeg, options.output(), options.clipSeconds());
    Semaphore slots = new Semaphore(options.workers());
    AtomicInteger completed = new AtomicInteger();
    Instant started = Instant.now();
    int succeeded = 0;
    int failed = 0;

    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<EvidenceProcessor.EventResult>> futures = new ArrayList<>();
      for (TeslaCamScanner.EventFolder event : events) {
        futures.add(
            executor.submit(
                () -> {
                  slots.acquire();
                  try {
                    return processor.process(event);
                  } finally {
                    slots.release();
                  }
                }));
      }

      for (Future<EvidenceProcessor.EventResult> future : futures) {
        EvidenceProcessor.EventResult result = await(future);
        int done = completed.incrementAndGet();
        if (result.success()) {
          succeeded++;
          System.out.printf(
              Locale.ROOT,
              "[%d/%d] %s %s%n",
              done,
              events.size(),
              result.eventDirectory().getFileName(),
              result.message());
        } else {
          failed++;
          System.out.printf(
              Locale.ROOT,
              "[%d/%d] %s failed: %s%n",
              done,
              events.size(),
              result.eventDirectory().getFileName(),
              result.message());
        }
      }
    }

    double elapsed = Duration.between(started, Instant.now()).toMillis() / 1000d;
    return new BatchReport(succeeded, failed, elapsed);
  }

  private static EvidenceProcessor.EventResult await(Future<EvidenceProcessor.EventResult> future)
      throws InterruptedException {
    try {
      return future.get();
    } catch (ExecutionException e) {
      Throwable cause = e.getCause() == null ? e : e.getCause();
      return new EvidenceProcessor.EventResult(Path.of("unknown"), Path.of("unknown"), false, cause.getMessage());
    }
  }
}
