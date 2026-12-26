package tomato;

import java.sql.*;
import java.util.*;
import java.util.concurrent.*;

/** Small JDBC pool and transaction helper. */
public final class Db implements AutoCloseable {
  public static final class Row extends HashMap<String, Object> {
    public UUID uuid(String k) { return (UUID) get(k); }
    public String str(String k) { return get(k) == null ? null : get(k).toString(); }
    public long num(String k) { return ((Number) get(k)).longValue(); }
    public double dbl(String k) { return ((Number) get(k)).doubleValue(); }
    public boolean bool(String k) { return Boolean.TRUE.equals(get(k)); }
    public Long millis(String k) { return get(k) == null ? null : ((Timestamp) get(k)).getTime(); }
  }

  public static final class Tx {
    private final Connection c;
    private final List<Runnable> after = new ArrayList<>();
    private Tx(Connection c) { this.c = c; }
    public void afterCommit(Runnable r) { after.add(r); }

    private PreparedStatement prepare(String sql, Object... p) throws SQLException {
      var s = c.prepareStatement(sql);
      for (int i = 0; i < p.length; i++) s.setObject(i + 1, p[i]);
      return s;
    }
    public List<Row> query(String sql, Object... p) throws SQLException {
      try (var s = prepare(sql, p); var rs = s.executeQuery()) {
        var out = new ArrayList<Row>();
        var md = rs.getMetaData();
        while (rs.next()) {
          var row = new Row();
          for (int i = 1; i <= md.getColumnCount(); i++) row.put(md.getColumnLabel(i), rs.getObject(i));
          out.add(row);
        }
        return out;
      }
    }
    public Row one(String sql, Object... p) throws SQLException {
      var r = query(sql, p);
      return r.isEmpty() ? null : r.get(0);
    }
    public int exec(String sql, Object... p) throws SQLException {
      try (var s = prepare(sql, p)) { return s.executeUpdate(); }
    }
  }

  @FunctionalInterface public interface Work<T> { T run(Tx tx) throws Exception; }

  private final Config cfg;
  private final BlockingQueue<Connection> idle = new LinkedBlockingQueue<>();
  private final Semaphore permits;

  public Db(Config cfg) { this.cfg = cfg; this.permits = new Semaphore(cfg.dbPool(), true); }

  public <T> T tx(Work<T> work) {
    for (int attempt = 1; ; attempt++) {
      try { return once(work); }
      catch (SQLException e) {
        var state = e.getSQLState();
        if (attempt < 4 && ("40001".equals(state) || "40P01".equals(state))) continue;
        if (state != null && state.startsWith("08")) throw new ApiError(503, "DATABASE_UNAVAILABLE", "Database is unavailable.");
        throw new IllegalStateException(e);
      } catch (RuntimeException e) { throw e; }
      catch (Exception e) { throw new IllegalStateException(e); }
    }
  }

  private <T> T once(Work<T> work) throws Exception {
    if (!permits.tryAcquire(5, TimeUnit.SECONDS)) throw new ApiError(503, "DATABASE_BUSY", "No database connection available.");
    Connection c = null;
    boolean healthy = false;
    try {
      c = idle.poll();
      if (c != null && !c.isValid(1)) { c.close(); c = null; }
      if (c == null) c = DriverManager.getConnection(cfg.dbUrl(), cfg.dbUser(), cfg.dbPassword());
      c.setAutoCommit(false);
      var tx = new Tx(c);
      T result;
      try { result = work.run(tx); c.commit(); healthy = true; }
      catch (Exception e) { c.rollback(); healthy = true; throw e; }
      for (var r : tx.after) {
        try { r.run(); } catch (Exception e) { Log.warn("after_commit_failed", "error", e.getMessage()); }
      }
      return result;
    } finally {
      if (c != null) { if (healthy) idle.offer(c); else try { c.close(); } catch (SQLException ignored) {} }
      permits.release();
    }
  }

  @Override public void close() {
    for (var c : idle) try { c.close(); } catch (SQLException ignored) {}
  }
}
