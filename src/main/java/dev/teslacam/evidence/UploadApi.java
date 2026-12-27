package dev.teslacam.evidence;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

final class UploadApi {
  private static final Pattern ACTION =
      Pattern.compile("/api/(reports|uploads)/([A-Za-z0-9_-]+)/(details|ocr|geocode|submit|retry)");
  private final String session = UUID.randomUUID().toString();
  private final UploadManager manager;

  UploadApi(UploadManager manager) {
    this.manager = manager;
  }

  void handle(HttpExchange exchange, String path) throws IOException {
    if ("GET".equals(exchange.getRequestMethod())) {
      switch (path) {
        case "/api/uploads/config" -> EvidenceBrowser.sendJson(exchange,
            Map.of("enabled", manager != null, "session", session));
        case "/api/reports" -> EvidenceBrowser.sendJson(exchange,
            manager == null ? Map.of("reports", java.util.List.of()) : manager.snapshot());
        case "/api/uploads/events" -> {
          if (manager != null) stream(exchange);
          else EvidenceBrowser.sendText(exchange, 404, "Manager disabled.");
        }
        default -> EvidenceBrowser.sendText(exchange, 404, "Unknown route.");
      }
      return;
    }
    var headers = exchange.getRequestHeaders();
    if (manager == null || !"POST".equals(exchange.getRequestMethod())
        || !session.equals(headers.getFirst("X-TeslaCut-Session"))
        || !("http://" + headers.getFirst("Host")).equals(headers.getFirst("Origin"))
        || !"application/json".equalsIgnoreCase(headers.getFirst("Content-Type"))) {
      EvidenceBrowser.sendText(exchange, 403, "Open the manager locally and refresh the page.");
      return;
    }
    byte[] body = exchange.getRequestBody().readNBytes(131073);
    if (body.length > 131072) {
      EvidenceBrowser.sendText(exchange, 413, "Too many reports.");
      return;
    }
    var command = ReportStore.JSON.fromJson(new String(body, StandardCharsets.UTF_8), UploadManager.Command.class);
    if (command == null) throw new IllegalArgumentException();
    switch (path) {
      case "/api/uploads/prepare" -> manager.refresh(true);
      case "/api/uploads/pause" -> manager.pause(true);
      case "/api/uploads/resume" -> manager.pause(false);
      case "/api/uploads/queue" -> manager.queue(command, false);
      case "/api/uploads/retry" -> manager.queue(command, true);
      default -> {
        var route = ACTION.matcher(path);
        if (!route.matches()) {
          EvidenceBrowser.sendText(exchange, 404, "Unknown route.");
          return;
        }
        EvidenceBrowser.sendJson(exchange, manager.action(route.group(3), route.group(2), command));
        return;
      }
    }
    EvidenceBrowser.sendJson(exchange, manager.snapshot());
  }

  private void stream(HttpExchange exchange) throws IOException {
    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
    exchange.getResponseHeaders().set("Cache-Control", "no-store");
    exchange.sendResponseHeaders(200, 0);
    try (var out = exchange.getResponseBody()) {
      long version = -1;
      while (true) {
        long next = manager.awaitVersion(version);
        if (next < 0) break;
        String event = next == version ? ": heartbeat" : "data: " + next;
        out.write((event + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
        version = next;
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (IOException disconnected) {
      // The browser left the page.
    }
  }
}
