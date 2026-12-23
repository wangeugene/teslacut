package dev.teslacam.evidence;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoField;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

record EventMetadata(LocalDateTime timestamp, String reason, String city) {
  private static final Pattern FIELD = Pattern.compile("\"([^\"]+)\"\\s*:\\s*\"([^\"]*)\"");
  private static final DateTimeFormatter TIMESTAMP =
      new DateTimeFormatterBuilder()
          .appendPattern("yyyy-MM-dd'T'HH:mm:ss")
          .optionalStart()
          .appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true)
          .optionalEnd()
          .toFormatter();

  static EventMetadata read(Path eventJson) throws IOException {
    String json = Files.readString(eventJson, StandardCharsets.UTF_8);
    String timestamp = null;
    String reason = "";
    String city = "";
    Matcher matcher = FIELD.matcher(json);
    while (matcher.find()) {
      switch (matcher.group(1)) {
        case "timestamp" -> timestamp = matcher.group(2);
        case "reason" -> reason = matcher.group(2);
        case "city" -> city = matcher.group(2);
        default -> {
          // Other Tesla fields are left in the original event.json.
        }
      }
    }
    if (timestamp == null || timestamp.isBlank()) {
      throw new IOException("event.json has no timestamp: " + eventJson);
    }
    try {
      return new EventMetadata(LocalDateTime.parse(timestamp, TIMESTAMP), reason, city);
    } catch (RuntimeException e) {
      throw new IOException("Could not parse event timestamp '" + timestamp + "' in " + eventJson, e);
    }
  }
}
