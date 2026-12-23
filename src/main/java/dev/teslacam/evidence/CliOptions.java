package dev.teslacam.evidence;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

record CliOptions(
    Path input,
    Path output,
    int workers,
    int clipSeconds,
    int ffmpegThreads,
    String ffmpeg,
    String ffprobe,
    boolean dryRun,
    boolean help) {

  static CliOptions parse(String[] args) {
    Path input = null;
    Path output = Path.of("teslacam-evidence");
    int workers = defaultWorkers();
    int clipSeconds = WindowPlanner.DEFAULT_CLIP_SECONDS;
    Integer ffmpegThreads = null;
    String ffmpeg = "ffmpeg";
    String ffprobe = "ffprobe";
    boolean dryRun = false;
    boolean help = false;

    List<String> positional = new ArrayList<>();
    for (int i = 0; i < args.length; i++) {
      String arg = args[i];
      switch (arg) {
        case "-h", "--help" -> help = true;
        case "--dry-run" -> dryRun = true;
        case "-o", "--output" -> output = Path.of(requireValue(args, ++i, arg));
        case "-w", "--workers" -> workers = parsePositive(requireValue(args, ++i, arg), arg);
        case "--seconds" -> clipSeconds = parsePositive(requireValue(args, ++i, arg), arg);
        case "--ffmpeg-threads" -> ffmpegThreads = parsePositive(requireValue(args, ++i, arg), arg);
        case "--ffmpeg" -> ffmpeg = requireValue(args, ++i, arg);
        case "--ffprobe" -> ffprobe = requireValue(args, ++i, arg);
        default -> {
          if (arg.startsWith("-")) {
            throw new UsageException("Unknown option: " + arg);
          }
          positional.add(arg);
        }
      }
    }

    if (positional.size() > 1) {
      throw new UsageException("Pass at most one TeslaCam folder, SavedClips/SentryClips folder, or event folder.");
    }
    input = positional.isEmpty() ? defaultTeslaCamFolder() : expandHome(positional.getFirst());
    output = expandHome(output.toString());
    int threads = ffmpegThreads != null ? ffmpegThreads : (workers > 1 ? 2 : 0);
    return new CliOptions(input, output, workers, clipSeconds, threads, ffmpeg, ffprobe, dryRun, help);
  }

  /** Built-in footage location. Press Enter in the menu, or pass another folder, to override it. */
  static final String DEFAULT_TESLACAM_FOLDER = "~/LocalFiles/TeslaCam/";

  static Path defaultTeslaCamFolder() {
    return expandHome(DEFAULT_TESLACAM_FOLDER);
  }

  /** Resolves a leading {@code ~} against the current user home each time the path is used. */
  static Path expandHome(String raw) {
    String value = raw.trim();
    String home = System.getProperty("user.home");
    if (value.equals("~") || value.equals("~/")) {
      return Path.of(home);
    }
    if (value.startsWith("~/")) {
      String rest = value.substring(2);
      return rest.isEmpty() ? Path.of(home) : Path.of(home).resolve(rest);
    }
    return Path.of(value);
  }

  static int defaultWorkers() {
    return Math.max(1, Runtime.getRuntime().availableProcessors());
  }

  static String usage() {
    return """
        Usage:
          teslacam-evidence
          teslacam-evidence [TeslaCam-folder] [options]
          teslacam-evidence browse <evidence-folder> [--port N]

        With no arguments, the app asks whether to export clips or browse them.
        The TeslaCam folder defaults to ~/LocalFiles/TeslaCam/. Pass another folder,
        or type one at the prompt, to use a different location.

        Cut a front-camera clip around each Jump To Event timestamp,
        burn the recording time into the clip and JPEGs, and write one screenshot per second.
        browse opens a column view of an evidence folder: parent folder, then event folder.

        Options:
          -o, --output DIR         Output folder (default: teslacam-evidence)
          -w, --workers N          Concurrent events (default: CPU count)
          --seconds N              Clip length in seconds, centered on the event (default: 15)
          --ffmpeg-threads N       Threads per ffmpeg process (default: 2 when workers > 1)
          --ffmpeg PATH            ffmpeg executable (default: ffmpeg)
          --ffprobe PATH           ffprobe executable (default: ffprobe)
          --dry-run                Scan and list events without cutting video
          -h, --help               Show this help
        """;
  }

  private static String requireValue(String[] args, int index, String option) {
    if (index >= args.length) {
      throw new UsageException("Missing value for " + option);
    }
    return args[index];
  }

  private static int parsePositive(String raw, String option) {
    try {
      int value = Integer.parseInt(raw);
      if (value < 1) {
        throw new UsageException(option + " must be at least 1");
      }
      return value;
    } catch (NumberFormatException e) {
      throw new UsageException(option + " must be an integer");
    }
  }

  static final class UsageException extends RuntimeException {
    UsageException(String message) {
      super(message);
    }
  }
}
