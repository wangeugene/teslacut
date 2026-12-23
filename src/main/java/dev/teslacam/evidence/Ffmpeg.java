package dev.teslacam.evidence;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

final class Ffmpeg {
  private final String ffmpeg;
  private final String ffprobe;
  private final int threads;

  Ffmpeg(String ffmpeg, String ffprobe, int threads) {
    this.ffmpeg = ffmpeg;
    this.ffprobe = ffprobe;
    this.threads = threads;
  }

  void requireAvailable() throws IOException {
    run(List.of(ffmpeg, "-version"), 20);
    run(List.of(ffprobe, "-version"), 20);
  }

  double durationSeconds(Path media) throws IOException {
    String output =
        run(
            List.of(
                ffprobe,
                "-v",
                "error",
                "-show_entries",
                "format=duration",
                "-of",
                "default=noprint_wrappers=1:nokey=1",
                media.toString()),
            30);
    try {
      return Double.parseDouble(output.trim());
    } catch (NumberFormatException e) {
      throw new IOException("ffprobe did not return a duration for " + media + ": " + output.trim(), e);
    }
  }

  void cutClip(WindowPlanner.PlannedWindow window, Path output) throws IOException {
    Files.createDirectories(output.getParent());
    List<String> command = new ArrayList<>();
    command.add(ffmpeg);
    command.add("-hide_banner");
    command.add("-loglevel");
    command.add("error");
    command.add("-y");
    if (threads > 0) {
      command.add("-threads");
      command.add(Integer.toString(threads));
    }

    List<WindowPlanner.ClipPiece> pieces = window.pieces();
    for (WindowPlanner.ClipPiece piece : pieces) {
      command.add("-ss");
      command.add(formatSeconds(piece.offsetSeconds()));
      command.add("-t");
      command.add(formatSeconds(piece.durationSeconds()));
      command.add("-i");
      command.add(piece.clip().path().toString());
    }

    if (pieces.size() == 1) {
      command.add("-an");
      command.add("-c:v");
      command.add("libx264");
      command.add("-preset");
      command.add("veryfast");
      command.add("-crf");
      command.add("18");
      command.add("-pix_fmt");
      command.add("yuv420p");
      command.add("-movflags");
      command.add("+faststart");
    } else {
      StringBuilder filter = new StringBuilder();
      for (int i = 0; i < pieces.size(); i++) {
        filter.append('[').append(i).append(":v]");
      }
      filter.append("concat=n=").append(pieces.size()).append(":v=1:a=0[v]");
      command.add("-filter_complex");
      command.add(filter.toString());
      command.add("-map");
      command.add("[v]");
      command.add("-an");
      command.add("-c:v");
      command.add("libx264");
      command.add("-preset");
      command.add("veryfast");
      command.add("-crf");
      command.add("18");
      command.add("-pix_fmt");
      command.add("yuv420p");
      command.add("-movflags");
      command.add("+faststart");
    }
    command.add(output.toString());
    run(command, 120);
    if (!Files.isRegularFile(output) || Files.size(output) == 0) {
      throw new IOException("ffmpeg did not write " + output);
    }
  }

  void writeScreenshot(Path clip, double atSeconds, Path output) throws IOException {
    Files.createDirectories(output.getParent());
    List<String> command = new ArrayList<>();
    command.add(ffmpeg);
    command.add("-hide_banner");
    command.add("-loglevel");
    command.add("error");
    command.add("-y");
    command.add("-ss");
    command.add(formatSeconds(atSeconds));
    command.add("-i");
    command.add(clip.toString());
    command.add("-frames:v");
    command.add("1");
    command.add("-q:v");
    command.add("2");
    command.add(output.toString());
    run(command, 60);
    if (!Files.isRegularFile(output) || Files.size(output) == 0) {
      throw new IOException("ffmpeg did not write " + output);
    }
  }

  private String run(List<String> command, int timeoutSeconds) throws IOException {
    ProcessBuilder builder = new ProcessBuilder(command);
    builder.redirectErrorStream(true);
    Process process = builder.start();
    String output;
    try (var stream = process.getInputStream()) {
      output = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
    }
    boolean finished;
    try {
      finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      process.destroyForcibly();
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted while running " + command.getFirst(), e);
    }
    if (!finished) {
      process.destroyForcibly();
      throw new IOException(command.getFirst() + " timed out after " + timeoutSeconds + " seconds");
    }
    if (process.exitValue() != 0) {
      throw new IOException(command.getFirst() + " failed (" + process.exitValue() + "): " + output.trim());
    }
    return output;
  }

  static String formatSeconds(double seconds) {
    return String.format(Locale.ROOT, "%.3f", Math.max(0, seconds));
  }
}
