package dev.teslacam.evidence;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoField;
import com.google.gson.JsonParseException;

record EventMetadata(LocalDateTime timestamp, String reason, String city, String street,
                     String latitude, String longitude) {
  private record Source(String timestamp, String reason, String city, String street, String est_lat, String est_lon) {}
  private static final DateTimeFormatter TIMESTAMP =
      new DateTimeFormatterBuilder()
          .appendPattern("yyyy-MM-dd'T'HH:mm:ss")
          .optionalStart()
          .appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true)
          .optionalEnd()
          .toFormatter();

  static EventMetadata read(Path eventJson) throws IOException {
    String json = Files.readString(eventJson, StandardCharsets.UTF_8);
    Source data;
    try {
      data = ReportStore.JSON.fromJson(json, Source.class);
    } catch (JsonParseException e) {
      throw new IOException("Invalid event.json", e);
    }
    String timestamp = data == null ? null : data.timestamp();
    if (timestamp == null || timestamp.isBlank()) {
      throw new IOException("event.json has no timestamp: " + eventJson);
    }
    try {
      return new EventMetadata(LocalDateTime.parse(timestamp, TIMESTAMP), data.reason(), data.city(),
          data.street(), data.est_lat(), data.est_lon());
    } catch (RuntimeException e) {
      throw new IOException("Could not parse event timestamp '" + timestamp + "' in " + eventJson, e);
    }
  }
}
