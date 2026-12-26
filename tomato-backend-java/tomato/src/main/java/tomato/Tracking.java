package tomato;

import com.sun.net.httpserver.HttpExchange;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** SSE tracking. Redis carries signals only; every event is rebuilt from PostgreSQL. */
public final class Tracking {
  private final App app;
  private final Map<UUID, Set<BlockingQueue<String>>> subscribers = new ConcurrentHashMap<>();
  final AtomicInteger connections = new AtomicInteger();
  private volatile boolean closed;

  public Tracking(App app) {
    this.app = app;
    app.redis().subscribe("events", msg -> {
      var p = msg.split("\\|", 2);
      for (var q : subscribers.getOrDefault(UUID.fromString(p[0]), Set.of())) q.offer(p[1]);
    });
  }

  /** Straight-line distance x 1.3 road factor at a configured speed. */
  static long travelSeconds(Config c, double km) { return Math.round(km * 1.3 / c.speedKmh() * 3600); }

  static Map<String, Object> snapshot(Config cfg, Db.Tx tx, Db.Row o) throws Exception {
    var m = new LinkedHashMap<String, Object>();
    var status = o.str("status");
    m.put("order_id", o.str("id"));
    m.put("status", status);
    m.put("rider_id", o.str("rider_id"));
    Map<String, Object> location = null;
    Long eta = null;
    boolean stale = false;
    if (o.get("rider_id") != null && !List.of("DELIVERED", "CANCELLED").contains(status)) {
      var r = tx.one("SELECT lat,lng,last_seen, last_seen < clock_timestamp() - ? * interval '1 millisecond' AS stale FROM riders WHERE id=?",
          cfg.riderStaleMs(), o.uuid("rider_id"));
      if (r.get("lat") != null) {
        stale = r.bool("stale");
        location = new LinkedHashMap<>();
        location.put("lat", r.dbl("lat"));
        location.put("lng", r.dbl("lng"));
        location.put("last_seen", Instant.ofEpochMilli(r.millis("last_seen")).toString());
        location.put("stale", stale);
        if (!stale) {
          if (status.equals("PICKED_UP")) {
            eta = travelSeconds(cfg, Geo.km(r.dbl("lat"), r.dbl("lng"), o.dbl("drop_lat"), o.dbl("drop_lng")));
          } else {
            var s = tx.one("SELECT lat,lng FROM restaurants WHERE id=?", o.uuid("restaurant_id"));
            long toPickup = travelSeconds(cfg, Geo.km(r.dbl("lat"), r.dbl("lng"), s.dbl("lat"), s.dbl("lng")));
            long prep = status.equals("ACCEPTED") ? Math.max(0, (o.millis("accepted_at") + cfg.prepMs() - System.currentTimeMillis()) / 1000) : 0;
            eta = Math.max(toPickup, prep) + travelSeconds(cfg, Geo.km(s.dbl("lat"), s.dbl("lng"), o.dbl("drop_lat"), o.dbl("drop_lng")));
          }
        }
      }
    }
    m.put("rider_location", location);
    m.put("rider_offline", stale);
    m.put("eta_seconds", eta);
    m.put("eta_basis", eta == null ? null : "estimate_straight_line_distance");
    return m;
  }

  public void stream(Auth.Principal p, UUID orderId, HttpExchange x) throws IOException {
    var queue = new LinkedBlockingQueue<String>(32);
    var set = subscribers.compute(orderId, (k, s) -> {
      if (s == null) s = ConcurrentHashMap.newKeySet();
      s.add(queue);
      return s;
    });
    connections.incrementAndGet();
    try {
      var state = read(p, orderId); // authorise before any headers are sent
      x.getResponseHeaders().set("Content-Type", "text/event-stream");
      x.getResponseHeaders().set("Cache-Control", "no-cache");
      x.sendResponseHeaders(200, 0);
      var out = x.getResponseBody();
      var last = state;
      send(out, "snapshot", state);
      while (!closed && !terminal(last)) {
        String signal;
        try { signal = queue.poll(5, TimeUnit.SECONDS); } catch (InterruptedException e) { break; }
        try { state = read(p, orderId); }
        catch (ApiError e) { if (e.status == 403) break; signal = null; state = last; }
        if (signal != null) send(out, signal, state);
        else if (!state.equals(last)) send(out, "snapshot", state); // covers missed Pub/Sub messages
        else { out.write(": heartbeat\n\n".getBytes(StandardCharsets.UTF_8)); out.flush(); }
        last = state;
      }
      if (terminal(last)) send(out, "end", last);
    } catch (IOException disconnected) {
      Log.info("sse_disconnected", "order", orderId);
    } finally {
      set.remove(queue);
      subscribers.computeIfPresent(orderId, (k, s) -> s.isEmpty() ? null : s);
      connections.decrementAndGet(); // the server closes the exchange, after writing any error
    }
  }

  private static boolean terminal(Map<String, Object> s) {
    return List.of("DELIVERED", "CANCELLED").contains(s.get("status"));
  }

  private Map<String, Object> read(Auth.Principal p, UUID id) {
    return app.db().tx(tx -> {
      var o = Orders.load(tx, id, false);
      Orders.authorizeRead(p, o);
      return snapshot(app.cfg(), tx, o);
    });
  }

  private static void send(OutputStream out, String event, Map<String, Object> data) throws IOException {
    var payload = new LinkedHashMap<>(data);
    payload.put("timestamp", Instant.now().toString());
    out.write(("event: " + event + "\ndata: " + Json.write(payload) + "\n\n").getBytes(StandardCharsets.UTF_8));
    out.flush();
  }

  void close() {
    closed = true;
    subscribers.values().forEach(s -> s.forEach(q -> q.offer("shutdown")));
  }
}
