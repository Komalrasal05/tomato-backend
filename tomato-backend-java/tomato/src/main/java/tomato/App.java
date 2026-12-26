package tomato;

import java.util.UUID;

/** Shared dependencies. */
public record App(Config cfg, Db db, Redis redis, Auth auth) implements AutoCloseable {
  public static App create(Config c) {
    return new App(c, new Db(c), new Redis(c), new Auth(c.jwtSecret()));
  }
  /** Tracking signals are sent only after commit; subscribers re-read PostgreSQL. */
  public void signal(Db.Tx tx, UUID orderId, String type) {
    tx.afterCommit(() -> {
      try { redis.cmd("PUBLISH", "events", orderId + "|" + type); }
      catch (Exception e) { Log.warn("publish_failed", "error", e.getMessage()); }
    });
  }
  @Override public void close() { redis.close(); db.close(); }
}
