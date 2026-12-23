package dev.teslacam.evidence;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;

/** Asks whether to export clips or open the browser, then collects the folder paths. */
final class InteractiveMenu {
  private InteractiveMenu() {}

  static String[] prompt(BufferedReader in, PrintStream out) throws IOException {
    out.println(
        """
        TeslaCam Evidence

          1  Export clips from a TeslaCam folder
          2  Browse exported clips
          q  Quit
        """);
    while (true) {
      String choice = ask(in, out, "Choose", "1");
      if (choice == null) {
        return null;
      }
      switch (choice) {
        case "1" -> {
          return exportArgs(in, out);
        }
        case "2" -> {
          return browseArgs(in, out);
        }
        case "q", "Q" -> {
          return null;
        }
        default -> out.println("Enter 1, 2, or q.");
      }
    }
  }

  private static String[] exportArgs(BufferedReader in, PrintStream out) throws IOException {
    String input = askRequired(in, out, "TeslaCam folder");
    if (input == null) {
      return null;
    }
    String output = ask(in, out, "Output folder", "teslacam-evidence");
    if (output == null) {
      return null;
    }
    String seconds = ask(in, out, "Clip length in seconds", Integer.toString(WindowPlanner.DEFAULT_CLIP_SECONDS));
    if (seconds == null) {
      return null;
    }
    while (!seconds.chars().allMatch(Character::isDigit) || Integer.parseInt(seconds) < 1) {
      out.println("Clip length must be a whole number of seconds, at least 1.");
      seconds = ask(in, out, "Clip length in seconds", Integer.toString(WindowPlanner.DEFAULT_CLIP_SECONDS));
      if (seconds == null) {
        return null;
      }
    }
    String workers = ask(in, out, "Workers", Integer.toString(CliOptions.defaultWorkers()));
    if (workers == null) {
      return null;
    }
    while (!workers.chars().allMatch(Character::isDigit) || Integer.parseInt(workers) < 1) {
      out.println("Workers must be a whole number, at least 1.");
      workers = ask(in, out, "Workers", Integer.toString(CliOptions.defaultWorkers()));
      if (workers == null) {
        return null;
      }
    }
    return new String[] {input, "--output", output, "--seconds", seconds, "--workers", workers};
  }

  private static String[] browseArgs(BufferedReader in, PrintStream out) throws IOException {
    String folder = ask(in, out, "Evidence folder", "teslacam-evidence");
    if (folder == null) {
      return null;
    }
    return new String[] {"browse", folder};
  }

  private static String askRequired(BufferedReader in, PrintStream out, String label) throws IOException {
    while (true) {
      String value = ask(in, out, label, "");
      if (value == null) {
        return null;
      }
      if (!value.isBlank()) {
        return value;
      }
      out.println(label + " is required.");
    }
  }

  private static String ask(BufferedReader in, PrintStream out, String label, String fallback) throws IOException {
    if (fallback == null || fallback.isEmpty()) {
      out.print(label + ": ");
    } else {
      out.print(label + " [" + fallback + "]: ");
    }
    out.flush();
    String line = in.readLine();
    if (line == null) {
      return null;
    }
    String cleaned = cleanPath(line);
    return cleaned.isEmpty() ? fallback : cleaned;
  }

  static String cleanPath(String raw) {
    String value = raw.trim();
    if (value.length() >= 2) {
      char first = value.charAt(0);
      char last = value.charAt(value.length() - 1);
      if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
        value = value.substring(1, value.length() - 1);
      }
    }
    return value.replace("\\ ", " ");
  }
}
