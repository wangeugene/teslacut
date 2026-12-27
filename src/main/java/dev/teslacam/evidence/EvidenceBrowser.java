package dev.teslacam.evidence;

import com.google.gson.JsonParseException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.awt.Desktop;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Serves a Finder-style column browser for an evidence folder. The first column is the parent
 * folder (SavedClips, SentryClips). The second is the event folder. The preview shows that
 * event's clip and screenshots.
 */
final class EvidenceBrowser {
  private static final Pattern REPORT_ROUTE = Pattern.compile("/api/events/([A-Za-z0-9_-]+)/report");
  private static final int MAX_SELECTION_BYTES = 4096;
  private record ReadyReport(String eventId, String path, ReportStore.Draft draft) {}

  private final Path root;
  private final HttpServer server;
  private final byte[] page;
  private final UploadManager manager;
  private final UploadApi uploads;
  private final java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();

  private EvidenceBrowser(Path root, HttpServer server, byte[] page, UploadManager manager) {
    this.root = root;
    this.server = server;
    this.page = page;
    this.manager = manager;
    this.uploads = new UploadApi(manager);
  }

  static int run(String[] args) {
    Path folder = null;
    int port = 4173;
    boolean open = true;
    boolean mock = false;
    int fail = 0;
    for (int i = 0; i < args.length; i++) {
      String arg = args[i];
      switch (arg) {
        case "-h", "--help" -> {
          System.out.print(usage());
          return 0;
        }
        case "--port" -> port = parsePort(requireValue(args, ++i, arg));
        case "--mock-reporting" -> mock = true;
        case "--mock-fail-once" -> {
          fail = parsePort(requireValue(args, ++i, arg));
          if (fail < 1 || fail > 4) throw new CliOptions.UsageException("Choose resource 1 to 4.");
        }
        case "--no-open" -> open = false;
        default -> {
          if (arg.startsWith("-")) {
            throw new CliOptions.UsageException("Unknown option: " + arg);
          }
          if (folder != null) {
            throw new CliOptions.UsageException("Pass one evidence folder to browse.");
          }
          folder = Path.of(arg);
        }
      }
    }
    if (folder == null) {
      throw new CliOptions.UsageException("Pass the evidence folder to browse.");
    }

    EvidenceBrowser browser;
    try {
      if (fail > 0 && !mock) throw new CliOptions.UsageException("Use --mock-fail-once with --mock-reporting.");
      String jar = System.getenv("TESLACUT_REPORTING_ADAPTER");
      ReportingAdapter adapter = mock ? new ReportingAdapter.Mock(1400, fail)
          : jar == null || jar.isBlank() ? null : new ReportingAdapter.External(Path.of(jar));
      Path state = Path.of(System.getProperty("user.home"), ".teslacut");
      if (adapter != null && !Files.exists(state)) {
        Files.createDirectories(state, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
            java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
      }
      String scope = folder.toRealPath() + (adapter == null || mock ? "" : "\n" + adapter.info().name());
      String key = java.util.UUID.nameUUIDFromBytes(scope.getBytes(StandardCharsets.UTF_8)).toString();
      browser = start(folder, port, adapter, state.resolve((mock ? "mock-" : "live-") + key + ".sqlite"));
      if (adapter != null) System.out.println(mock ? "Mock Mode · no external requests" : "Private reporting enabled");
    } catch (IOException e) {
      System.err.println(e.getMessage());
      return 1;
    }
    String url = "http://127.0.0.1:" + browser.port() + "/";
    System.out.println("Browsing " + browser.root.toAbsolutePath());
    System.out.println(url);
    System.out.println("Ctrl+C to stop.");
    if (open) {
      open(url);
    }
    try {
      Thread.currentThread().join();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } finally {
      browser.close();
    }
    return 0;
  }

  static EvidenceBrowser start(Path folder, int port) throws IOException {
    return start(folder, port, null, null);
  }

  static EvidenceBrowser start(Path folder, int port, ReportingAdapter adapter, Path database) throws IOException {
    Path root = folder.toAbsolutePath().normalize();
    if (!Files.isDirectory(root)) {
      throw new IOException("Evidence folder does not exist: " + root);
    }
    byte[] page = loadPage();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
    UploadManager manager = null;
    try {
      if (adapter != null) {
        Files.createDirectories(database.getParent());
        if (database.getParent().toRealPath().startsWith(root.toRealPath())) {
          throw new IOException("Choose an evidence folder separate from the queue database.");
        }
        manager = new UploadManager(root, database, adapter);
      }
    } catch (IOException failure) {
      server.stop(0);
      throw failure;
    }
    EvidenceBrowser browser = new EvidenceBrowser(root, server, page, manager);
    server.setExecutor(browser.executor);
    server.createContext("/", browser::handle);
    server.start();
    return browser;
  }

  int port() {
    return server.getAddress().getPort();
  }

  void close() {
    server.stop(0);
    executor.shutdownNow();
    if (manager != null) {
      try {
        manager.close();
      } catch (IOException e) {
        System.err.println("Unable to close the upload manager.");
      }
    }
  }

  static Path resolveInside(Path root, String requestPath) throws IOException {
    String raw = requestPath.startsWith("/") ? requestPath.substring(1) : requestPath;
    if (raw.isBlank()) {
      throw new IOException("Missing file path.");
    }
    Path rootReal = root.toRealPath();
    Path candidate = rootReal.resolve(raw).normalize();
    if (!candidate.startsWith(rootReal)) {
      throw new IOException("Path escapes the evidence folder.");
    }
    if (!Files.isRegularFile(candidate)) {
      throw new IOException("File not found.");
    }
    Path real = candidate.toRealPath();
    if (!real.startsWith(rootReal)) {
      throw new IOException("Path escapes the evidence folder.");
    }
    return real;
  }

  private void handle(HttpExchange exchange) throws IOException {
    try {
      String host = exchange.getRequestHeaders().getFirst("Host");
      String suffix = port() == 80 ? "" : ":" + port();
      if (!("127.0.0.1" + suffix).equals(host) && !("localhost" + suffix).equalsIgnoreCase(host)) {
        sendText(exchange, 403, "Local access only.");
        return;
      }
      String path = exchange.getRequestURI().getPath();
      exchange.getResponseHeaders().set("X-Frame-Options", "DENY");
      exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
      if ("GET".equals(exchange.getRequestMethod()) && (path.equals("/manager.css") || path.equals("/manager.js"))) {
        try (var input = EvidenceBrowser.class.getResourceAsStream(path)) {
          sendBytes(exchange, 200, path.endsWith("css") ? "text/css" : "text/javascript", input.readAllBytes(), "no-store");
        }
        return;
      }
      if (path.startsWith("/api/uploads/") || path.startsWith("/api/reports/")
          || (path.equals("/api/reports") && exchange.getRequestURI().getQuery() == null)) {
        uploads.handle(exchange, path);
        return;
      }
      if ("GET".equals(exchange.getRequestMethod()) && ("/".equals(path) || "/index.html".equals(path))) {
        sendBytes(exchange, 200, "text/html; charset=utf-8", page, null);
        return;
      }
      if ("GET".equals(exchange.getRequestMethod()) && "/api/catalog".equals(path)) {
        sendJson(exchange, Map.of("buckets", EvidenceCatalog.scan(root)));
        return;
      }
      if ("GET".equals(exchange.getRequestMethod()) && "/api/reports".equals(path)) {
        if (!"status=ready".equals(exchange.getRequestURI().getQuery())) {
          sendText(exchange, 400, "Use /api/reports?status=ready");
          return;
        }
        sendReadyReports(exchange);
        return;
      }
      var route = REPORT_ROUTE.matcher(path);
      if (route.matches()) {
        handleReport(exchange, route.group(1));
        return;
      }
      if ("GET".equals(exchange.getRequestMethod()) && path.startsWith("/media/")) {
        sendMedia(exchange, path.substring("/media/".length()));
        return;
      }
      sendText(exchange, 404, "Not found");
    } catch (ReportStore.Conflict e) {
      sendText(exchange, 409, e.getMessage());
    } catch (JsonParseException | IllegalArgumentException e) {
      sendText(exchange, 400, "Invalid request. Check the selected photos and report fields.");
    } catch (IOException e) {
      System.err.println("Evidence browser: " + e.getMessage());
      sendText(exchange, 500, "Could not access the evidence files. Check disk space and permissions.");
    }
  }

  private void sendReadyReports(HttpExchange exchange) throws IOException {
    var ready = new ArrayList<ReadyReport>();
    for (Path directory : EvidenceCatalog.eventDirectories(root)) {
      if (!ReportStore.hasDraft(directory)) continue;
      try {
        var report = new ReportStore(directory).read();
        if ("ready".equals(report.summary().status())) {
          ready.add(new ReadyReport(EvidenceCatalog.eventId(root, directory),
              EvidenceCatalog.relative(root, directory), report.draft()));
        }
      } catch (IOException e) {
        System.err.println("Skipping unreadable report in " + directory + ": " + e.getMessage());
      }
    }
    sendJson(exchange, Map.of("reports", ready));
  }

  private void handleReport(HttpExchange exchange, String id) throws IOException {
    Path event = EvidenceCatalog.eventDirectories(root).stream()
        .filter(path -> EvidenceCatalog.eventId(root, path).equals(id)).findFirst().orElse(null);
    if (event == null) {
      sendText(exchange, 404, "Event not found. Reload the catalog.");
      return;
    }
    ReportStore store = new ReportStore(event);
    switch (exchange.getRequestMethod()) {
      case "GET" -> sendJson(exchange, store.read());
      case "PUT" -> {
        var headers = exchange.getRequestHeaders();
        String origin = headers.getFirst("Origin");
        if (origin != null && !origin.equals("http://" + headers.getFirst("Host"))) {
          sendText(exchange, 403, "Cross-origin writes are disabled.");
          return;
        }
        String type = headers.getFirst("Content-Type");
        if (type == null || !"application/json".equalsIgnoreCase(type.split(";", 2)[0].trim())) {
          sendText(exchange, 415, "Expected application/json.");
          return;
        }
        byte[] bytes = exchange.getRequestBody().readNBytes(MAX_SELECTION_BYTES + 1);
        if (bytes.length > MAX_SELECTION_BYTES) {
          sendText(exchange, 413, "Photo selection too large.");
          return;
        }
        var selection = ReportStore.JSON.fromJson(new String(bytes, StandardCharsets.UTF_8), ReportStore.Selection.class);
        synchronized (root) {
          sendJson(exchange, manager == null ? store.save(selection) : manager.select(event, selection));
        }
      }
      default -> sendText(exchange, 405, "Use GET or PUT.");
    }
  }

  static void sendJson(HttpExchange exchange, Object value) throws IOException {
    byte[] json = ReportStore.JSON.toJson(value).getBytes(StandardCharsets.UTF_8);
    sendBytes(exchange, 200, "application/json; charset=utf-8", json, "no-store");
  }

  private void sendMedia(HttpExchange exchange, String relative) throws IOException {
    Path file;
    try {
      file = resolveInside(root, relative);
    } catch (IOException e) {
      sendText(exchange, e.getMessage() != null && e.getMessage().contains("escapes") ? 403 : 404, e.getMessage());
      return;
    }
    long size = Files.size(file);
    String type = contentType(file);
    exchange.getResponseHeaders().set("Cache-Control", "no-store");
    String range = exchange.getRequestHeaders().getFirst("Range");
    exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
    exchange.getResponseHeaders().set("Content-Type", type);
    if (range == null || !range.startsWith("bytes=") || range.contains(",")) {
      exchange.sendResponseHeaders(200, size);
      try (OutputStream out = exchange.getResponseBody()) {
        Files.copy(file, out);
      }
      return;
    }
    long start;
    long end;
    try {
      String spec = range.substring("bytes=".length()).trim();
      if (spec.startsWith("-")) {
        long suffix = Long.parseLong(spec.substring(1));
        if (suffix <= 0) {
          throw new NumberFormatException(spec);
        }
        start = Math.max(0, size - suffix);
        end = size - 1;
      } else {
        String[] parts = spec.split("-", 2);
        start = Long.parseLong(parts[0]);
        end = parts.length < 2 || parts[1].isBlank() ? size - 1 : Long.parseLong(parts[1]);
      }
    } catch (NumberFormatException e) {
      sendRangeNotSatisfiable(exchange, size);
      return;
    }
    if (start < 0 || start >= size || end < start) {
      sendRangeNotSatisfiable(exchange, size);
      return;
    }
    end = Math.min(end, size - 1);
    long length = end - start + 1;
    exchange.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + end + "/" + size);
    exchange.sendResponseHeaders(206, length);
    try (OutputStream out = exchange.getResponseBody()) {
      copyRange(file, start, length, out);
    }
  }

  private static void sendRangeNotSatisfiable(HttpExchange exchange, long size) throws IOException {
    exchange.getResponseHeaders().set("Content-Range", "bytes */" + size);
    exchange.sendResponseHeaders(416, -1);
    exchange.close();
  }

  private static void copyRange(Path file, long start, long length, OutputStream out) throws IOException {
    try (InputStream in = Files.newInputStream(file)) {
      long skipped = 0;
      while (skipped < start) {
        long n = in.skip(start - skipped);
        if (n <= 0) {
          if (in.read() < 0) {
            return;
          }
          n = 1;
        }
        skipped += n;
      }
      byte[] buffer = new byte[8192];
      long remaining = length;
      while (remaining > 0) {
        int read = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
        if (read < 0) {
          return;
        }
        out.write(buffer, 0, read);
        remaining -= read;
      }
    }
  }

  private static void sendBytes(HttpExchange exchange, int status, String type, byte[] body, String cacheControl)
      throws IOException {
    exchange.getResponseHeaders().set("Content-Type", type);
    if (cacheControl != null) {
      exchange.getResponseHeaders().set("Cache-Control", cacheControl);
    }
    exchange.sendResponseHeaders(status, body.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(body);
    }
  }

  static void sendText(HttpExchange exchange, int status, String message) throws IOException {
    byte[] body = (message == null ? "" : message).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    sendBytes(exchange, status, "text/plain; charset=utf-8", body, "no-store");
  }

  private static String contentType(Path file) {
    String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
    if (name.endsWith(".mp4")) {
      return "video/mp4";
    }
    if (name.endsWith(".jpg") || name.endsWith(".jpeg")) {
      return "image/jpeg";
    }
    if (name.endsWith(".json")) {
      return "application/json";
    }
    return "application/octet-stream";
  }

  private static byte[] loadPage() throws IOException {
    try (InputStream in = EvidenceBrowser.class.getResourceAsStream("/evidence-browser.html")) {
      if (in == null) {
        throw new IOException("Browser page is missing from the application.");
      }
      return in.readAllBytes();
    }
  }

  private static void open(String url) {
    if (!Desktop.isDesktopSupported()) {
      return;
    }
    try {
      Desktop.getDesktop().browse(URI.create(url));
    } catch (Exception e) {
      System.err.println("Open this URL manually: " + url);
    }
  }

  private static String requireValue(String[] args, int index, String option) {
    if (index >= args.length) {
      throw new CliOptions.UsageException("Missing value for " + option);
    }
    return args[index];
  }

  private static int parsePort(String raw) {
    try {
      int port = Integer.parseInt(raw);
      if (port < 0 || port > 65535) {
        throw new CliOptions.UsageException("--port must be from 0 to 65535");
      }
      return port;
    } catch (NumberFormatException e) {
      throw new CliOptions.UsageException("--port must be an integer");
    }
  }

  static String usage() {
    return """
        Usage: teslacam-evidence browse <evidence-folder> [--port N] [--no-open]

        Open a Finder-style column browser for an exported evidence folder.
        The first column is the parent folder (SavedClips, SentryClips).
        The second column is the event folder. The preview plays that clip
        and shows its screenshots.

          --port N     Local port (default: 4173, 0 picks a free port)
          --no-open    Do not open a browser window
          --mock-reporting      Enable the local upload simulator
          --mock-fail-once N    Fail the first attempt at file N (1–4) in mock mode
          -h, --help   Show this help
        """;
  }
}
