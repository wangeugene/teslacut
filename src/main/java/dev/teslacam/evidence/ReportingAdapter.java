package dev.teslacam.evidence;

import static dev.teslacam.evidence.ReportStore.JSON;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** The private implementation only receives the data necessary for one approved operation. */
interface ReportingAdapter {
  record Info(String name, String ocr, String geocoder, Map<String,String> plates, Map<String,String> violations) {}
  Info info();
  JsonObject call(Map<String, ?> request) throws Exception;

  final class Mock implements ReportingAdapter {
    private final int delay;
    private int failOnce;

    Mock(int delay, int failOnce) {
      this.delay = delay;
      this.failOnce = failOnce;
    }

    public Info info() {
      return new Info("Mock Mode", "Simulated OCR", "Simulated map",
          Map.of("blue", "Blue", "green", "Green"),
          Map.of("lane", "Lane crossing", "signal", "Missing turn signal", "other", "Other"));
    }

    public JsonObject call(Map<String, ?> request) throws InterruptedException {
      String op = (String) request.get("op");
      Thread.sleep(op.equals("upload") ? delay : Math.min(450, delay));
      JsonObject result = new JsonObject();
      switch (op) {
        case "upload" -> {
          if ((int) request.get("number") == failOnce && (int) request.get("attempt") == 1) {
            failOnce = 0;
            result.addProperty("failed", true);
            return result;
          }
          result.addProperty("receipt", "mock-" + request.get("hash"));
        }
        case "ocr" -> {
          result.addProperty("plate", "DEMO-82361");
          result.addProperty("plateType", "blue");
        }
        case "geocode" -> result.addProperty("address", "Century Avenue · sample address");
        case "submit" -> result.addProperty("submitted", true);
        default -> throw new IllegalArgumentException();
      }
      return result;
    }
  }

  final class External implements ReportingAdapter {
    private final Path jar;
    private final Info info;

    External(Path jar) throws IOException {
      this.jar = jar.toRealPath();
      if (!Files.isRegularFile(this.jar)) throw new IOException("Invalid reporting adapter.");
      try {
        info = JSON.fromJson(call(Map.of("op", "info")), Info.class);
        if (info.name() == null || info.plates() == null || info.violations() == null) throw new IOException();
      } catch (Exception e) {
        throw new IOException("Could not start the private reporting adapter. Check its configuration.");
      }
    }

    public Info info() { return info; }

    public JsonObject call(Map<String, ?> request) throws Exception {
      String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
      Process process = new ProcessBuilder(java, "-jar", jar.toString())
          .redirectError(ProcessBuilder.Redirect.DISCARD).start();
      try {
        var output = CompletableFuture.supplyAsync(() -> {
          try (var in = process.getInputStream()) {
            return in.readNBytes(65537);
          } catch (IOException e) {
            return new byte[0];
          }
        });
        try (var in = process.getOutputStream()) {
          var input = JSON.toJsonTree(request).getAsJsonObject();
          if (info != null) input.addProperty("destination", info.name());
          in.write(JSON.toJson(input).getBytes(StandardCharsets.UTF_8));
        }
        if (!process.waitFor(5, TimeUnit.MINUTES) || process.exitValue() != 0) throw new IOException();
        byte[] bytes = output.get(5, TimeUnit.SECONDS);
        if (bytes.length > 65536) throw new IOException();
        return JSON.fromJson(new String(bytes, StandardCharsets.UTF_8), JsonObject.class);
      } finally {
        if (process.isAlive()) process.destroyForcibly();
      }
    }
  }
}
