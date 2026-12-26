package tomato;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

/** Location ingestion. Only the latest location is stored; no row per ping. */
public final class Riders {
  private final App app;
  public Riders(App app) { this.app = app; }

  public Map<String, Object> ping(Auth.Principal p, UUID riderId, ObjectNode body) {
    if (!p.is("rider") || !p.id().equals(riderId)) throw ApiError.forbidden();
    double lat = Json.coordinate(body, "lat", 85.05), lng = Json.coordinate(body, "lng", 180); // Redis GEO latitude limit
    Timestamp device = null;
    if (body.hasNonNull("device_ts")) {
      try {
        var i = Instant.parse(body.get("device_ts").asText());
        if (i.isAfter(Instant.now().plusSeconds(60))) throw ApiError.invalid("device_ts is in the future.");
        device = Timestamp.from(i);
      } catch (java.time.format.DateTimeParseException e) { throw ApiError.invalid("device_ts must be ISO-8601."); }
    }
    var ts = device;
    boolean[] cameOnline = {false};
    Map<String, Object> result = app.db().tx(tx -> {
      var r = tx.one("SELECT device_ts, last_seen IS NULL OR last_seen < clock_timestamp() - ? * interval '1 millisecond' AS stale FROM riders WHERE id=? FOR NO KEY UPDATE",
          app.cfg().riderStaleMs(), riderId);
      if (r == null) throw ApiError.notFound("Rider");
      if (ts != null && r.get("device_ts") != null && !ts.after((Timestamp) r.get("device_ts")))
        return Map.<String, Object>of("accepted", false, "reason", "OUT_OF_ORDER");
      tx.exec("UPDATE riders SET lat=?, lng=?, device_ts=COALESCE(?::timestamptz, device_ts), last_seen=clock_timestamp() WHERE id=?",
          lat, lng, ts, riderId);
      cameOnline[0] = r.bool("stale");
      for (var o : tx.query("SELECT id FROM orders WHERE rider_id=? AND status IN ('ACCEPTED','READY','PICKED_UP')", riderId))
        app.signal(tx, o.uuid("id"), "location");
      tx.afterCommit(() -> index(riderId, lat, lng));
      return Map.<String, Object>of("accepted", true);
    });
    if (cameOnline[0]) // separate transaction: keeps the order -> rider lock ordering
      app.db().tx(tx -> tx.exec("UPDATE orders SET next_dispatch_at=now() WHERE status='READY' AND rider_id IS NULL"));
    return result;
  }

  public void index(UUID id, double lat, double lng) {
    try { app.redis().cmd("GEOADD", "riders:geo", String.valueOf(lng), String.valueOf(lat), id.toString()); }
    catch (Exception e) { Log.warn("geo_index_failed", "error", e.getMessage()); }
  }

  public Map<String, Object> offers(Auth.Principal p, UUID riderId) {
    if (!(p.is("admin") || (p.is("rider") && p.id().equals(riderId)))) throw ApiError.forbidden();
    return app.db().tx(tx -> Map.of("offers", tx.query(
        "SELECT f.id::text AS offer_id, f.order_id::text AS order_id FROM offers f JOIN orders o ON o.id=f.order_id "
            + "WHERE f.rider_id=? AND f.status='PENDING' AND f.expires_at > clock_timestamp() AND o.status='READY' AND o.rider_id IS NULL ORDER BY f.created_at", riderId)));
  }
}
