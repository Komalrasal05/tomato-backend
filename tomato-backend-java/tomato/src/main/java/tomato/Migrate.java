package tomato;

import java.nio.file.*;
import java.util.Comparator;

/** Applies db/V*.sql once each, under an advisory lock. */
public final class Migrate {
  public static void run(Db db, Path dir) throws Exception {
    try (var files = Files.list(dir)) {
      var sorted = files.filter(f -> f.toString().endsWith(".sql"))
          .sorted(Comparator.comparingInt((Path f) -> Integer.parseInt(f.getFileName().toString().substring(1).split("__")[0]))).toList();
      db.tx(tx -> {
        tx.query("SELECT pg_advisory_xact_lock(727274)::text");
        tx.exec("CREATE TABLE IF NOT EXISTS schema_migrations(name text PRIMARY KEY)");
        for (var f : sorted) {
          var name = f.getFileName().toString();
          if (tx.exec("INSERT INTO schema_migrations VALUES (?) ON CONFLICT DO NOTHING", name) == 1) {
            tx.exec(Files.readString(f));
            Log.info("migrated", "file", name);
          }
        }
        return null;
      });
    }
  }
}
