package dev.teslacam.evidence;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.awt.Desktop;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Serves a Finder-style column browser for an evidence folder. The first column is the parent
 * folder (SavedClips, SentryClips). The second is the event folder. The preview shows that
 * event's clip and screenshots.
 */
final class EvidenceBrowser {
  private final Path root;
  private final HttpServer server;
  private final byte[] page;

  private EvidenceBrowser(Path root, HttpServer server, byte[] page) {
    this.root = root;
    this.server = server;
    this.page = page;
  }

  static int run(String[] args) {
    Path folder = null;
    int port = 4173;
    boolean open = true;
    for (int i = 0; i < args.length; i++) {
      String arg = args[i];
      switch (arg) {
        case "-h", "--help" -> {
          System.out.print(usage());
          return 0;
        }
        case "--port" -> port = parsePort(requireValue(args, ++i, arg));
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
      browser = start(folder, port);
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
    Path root = folder.toAbsolutePath().normalize();
    if (!Files.isDirectory(root)) {
      throw new IOException("Evidence folder does not exist: " + root);
    }
    byte[] page = loadPage();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
    EvidenceBrowser browser = new EvidenceBrowser(root, server, page);
    server.createContext("/", browser::handle);
    server.start();
    return browser;
  }

  int port() {
    return server.getAddress().getPort();
  }

  void close() {
    server.stop(0);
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
      String path = exchange.getRequestURI().getPath();
      if ("GET".equals(exchange.getRequestMethod()) && ("/".equals(path) || "/index.html".equals(path))) {
        sendBytes(exchange, 200, "text/html; charset=utf-8", page, null);
        return;
      }
      if ("GET".equals(exchange.getRequestMethod()) && "/api/catalog".equals(path)) {
        byte[] json = EvidenceCatalog.toJson(EvidenceCatalog.scan(root)).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        sendBytes(exchange, 200, "application/json; charset=utf-8", json, "no-store");
        return;
      }
      if ("GET".equals(exchange.getRequestMethod()) && path.startsWith("/media/")) {
        sendMedia(exchange, path.substring("/media/".length()));
        return;
      }
      sendText(exchange, 404, "Not found");
    } catch (IOException e) {
      sendText(exchange, 404, e.getMessage() == null ? "Not found" : e.getMessage());
    }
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

  private static void sendText(HttpExchange exchange, int status, String message) throws IOException {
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
          -h, --help   Show this help
        """;
  }
}
