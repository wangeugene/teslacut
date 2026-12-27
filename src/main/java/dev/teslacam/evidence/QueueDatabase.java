package dev.teslacam.evidence;

import static dev.teslacam.evidence.ReportStore.JSON;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/** One SQLite row per report. Each transaction checkpoints an entire transition, including receipts. */
final class QueueDatabase implements AutoCloseable {
  private final Connection connection;

  QueueDatabase(Path file) throws IOException {
    Files.createDirectories(file.getParent());
    try {
      connection = DriverManager.getConnection("jdbc:sqlite:" + file);
      try (var statement = connection.createStatement()) {
        statement.execute("PRAGMA busy_timeout=500");
        statement.execute("PRAGMA locking_mode=EXCLUSIVE");
        statement.execute("CREATE TABLE IF NOT EXISTS jobs(id TEXT PRIMARY KEY, state TEXT NOT NULL)");
        statement.execute("BEGIN EXCLUSIVE");
        statement.execute("COMMIT");
      } catch (SQLException e) {
        connection.close();
        throw e;
      }
    } catch (SQLException e) {
      throw new IOException("Cannot open upload queue. Close any other manager for this folder.", e);
    }
  }

  List<UploadManager.Job> load() throws IOException {
    List<UploadManager.Job> result = new ArrayList<>();
    try (var query = connection.createStatement(); var rows = query.executeQuery("SELECT state FROM jobs")) {
      while (rows.next()) result.add(JSON.fromJson(rows.getString(1), UploadManager.Job.class));
      return result;
    } catch (SQLException e) {
      throw new IOException("Could not read the upload queue.", e);
    }
  }

  void save(Collection<UploadManager.Job> jobs) throws IOException {
    try (var update = connection.prepareStatement("INSERT OR REPLACE INTO jobs(id,state) VALUES(?,?)")) {
      connection.setAutoCommit(false);
      try {
        for (var job : jobs) {
          update.setString(1, job.id);
          update.setString(2, JSON.toJson(job));
          update.addBatch();
        }
        update.executeBatch();
        connection.commit();
      } catch (SQLException e) {
        connection.rollback();
        throw e;
      } finally {
        connection.setAutoCommit(true);
      }
    } catch (SQLException e) {
      throw new IOException("Could not save the upload queue.", e);
    }
  }

  public void close() throws IOException {
    try {
      connection.close();
    } catch (SQLException e) {
      throw new IOException(e);
    }
  }
}
