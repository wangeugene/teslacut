package dev.teslacam.evidence;

import java.nio.file.Path;
import java.util.Locale;

public final class TeslaCamEvidenceApp {
  private TeslaCamEvidenceApp() {}

  public static void main(String[] args) {
    int exit = run(args);
    if (exit != 0) {
      System.exit(exit);
    }
  }

  static int run(String[] args) {
    try {
      if (args.length == 0) {
        if (System.console() == null) {
          System.err.print(CliOptions.usage());
          return 2;
        }
        String[] chosen =
            InteractiveMenu.prompt(
                new java.io.BufferedReader(new java.io.InputStreamReader(System.in)), System.out);
        if (chosen == null) {
          return 0;
        }
        return run(chosen);
      }
      if (args.length > 0 && "browse".equals(args[0])) {
        String[] browseArgs = java.util.Arrays.copyOfRange(args, 1, args.length);
        return EvidenceBrowser.run(browseArgs);
      }
      CliOptions options = CliOptions.parse(args);
      if (options.help()) {
        System.out.print(CliOptions.usage());
        return 0;
      }

      Ffmpeg ffmpeg = new Ffmpeg(options.ffmpeg(), options.ffprobe(), options.ffmpegThreads());
      ffmpeg.requireAvailable();

      TeslaCamScanner.ScanResult scan = new TeslaCamScanner().scan(options.input());
      printScan(scan, options);

      if (scan.events().isEmpty()) {
        System.err.println("No SavedClips event folders with event.json were found.");
        System.err.println("Jump To Event needs that timestamp. SentryClips is skipped, and RecentClips is the rolling drive buffer with no event marker.");
        return 2;
      }

      if (options.dryRun()) {
        for (TeslaCamScanner.EventFolder event : scan.events()) {
          System.out.printf(Locale.ROOT, "would process %s%n", event.directory());
        }
        return 0;
      }

      BatchRunner.BatchReport report = new BatchRunner(ffmpeg, options).run(scan.events());
      System.out.printf(
          Locale.ROOT,
          "%nDone. %d succeeded, %d failed, %d worker%s, %.1f s.%n",
          report.succeeded(),
          report.failed(),
          options.workers(),
          options.workers() == 1 ? "" : "s",
          report.elapsedSeconds());
      System.out.println("Evidence written to " + options.output().toAbsolutePath());
      return report.failed() == 0 ? 0 : 1;
    } catch (CliOptions.UsageException e) {
      System.err.println(e.getMessage());
      System.err.print(CliOptions.usage());
      return 2;
    } catch (Exception e) {
      System.err.println(e.getMessage());
      return 1;
    }
  }

  private static void printScan(TeslaCamScanner.ScanResult scan, CliOptions options) {
    System.out.printf(Locale.ROOT, "Input: %s%n", options.input().toAbsolutePath());
    System.out.printf(Locale.ROOT, "Clip length: %d seconds, with one screenshot per exported second%n", options.clipSeconds());
    System.out.printf(Locale.ROOT, "MP4 files found: %d%n", scan.mp4Count());
    System.out.printf(Locale.ROOT, "Event folders with Jump To Event metadata: %d%n", scan.events().size());
    if (scan.sentryClipMp4Count() > 0) {
      System.out.printf(
          Locale.ROOT,
          "SentryClips MP4 files skipped: %d%n",
          scan.sentryClipMp4Count());
    }
    if (scan.recentClipMp4Count() > 0) {
      System.out.printf(
          Locale.ROOT,
          "RecentClips MP4 files skipped: %d (rolling buffer, no event.json)%n",
          scan.recentClipMp4Count());
    }
    if (!scan.skippedEventFolders().isEmpty()) {
      System.out.printf(
          Locale.ROOT,
          "Event-like folders skipped because event.json is missing: %d%n",
          scan.skippedEventFolders().size());
    }
    System.out.printf(
        Locale.ROOT,
        "Concurrency: %d event tasks, at most %d ffmpeg jobs at once%n",
        scan.events().size(),
        options.workers());
  }
}
