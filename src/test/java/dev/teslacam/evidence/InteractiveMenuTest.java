package dev.teslacam.evidence;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import org.junit.jupiter.api.Test;

class InteractiveMenuTest {
  @Test
  void exportUsesTypedFoldersAndTheWorkerDefault() throws Exception {
    String[] args =
        prompt(
            """
            1
            "/Users/me/Tesla Cam"
            teslacam-evidence


            """);
    assertEquals("/Users/me/Tesla Cam", args[0]);
    assertArrayEquals(
        new String[] {
          "/Users/me/Tesla Cam",
          "--output",
          "teslacam-evidence",
          "--seconds",
          "15",
          "--workers",
          Integer.toString(CliOptions.defaultWorkers())
        },
        args);
  }

  @Test
  void exportUsesTheTeslaCamFolderDefault() throws Exception {
    String[] args =
        prompt(
            """
            1

            teslacam-evidence


            """);
    assertEquals(CliOptions.DEFAULT_TESLACAM_FOLDER, args[0]);
  }

  @Test
  void browseUsesTheEvidenceFolderDefault() throws Exception {
    assertArrayEquals(new String[] {"browse", "teslacam-evidence"}, prompt("2\n\n"));
  }

  @Test
  void quitReturnsNoCommand() throws Exception {
    assertNull(prompt("q\n"));
  }

  private static String[] prompt(String input) throws Exception {
    PrintStream out = new PrintStream(new ByteArrayOutputStream());
    return InteractiveMenu.prompt(new BufferedReader(new StringReader(input)), out);
  }
}
