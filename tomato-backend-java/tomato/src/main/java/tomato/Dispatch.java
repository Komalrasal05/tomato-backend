package tomato;

import java.util.*;

/** Offer creation, acceptance, expiry and the recovery sweep. Lock order: order, offer, rider. */
public final class Dispatch {
  private final App app;
  public Dispatch(App app) { this.app = app; }

  static void enqueue(Db.Tx tx, String kind, UUID ref, long delayMs) throws Exception {
    tx.exec("INSERT INTO jobs(kind,ref,run_at) VALUES (?,?,now() + ? * interval '1 millisecond')", kind, ref, delayMs);
  }

  /** Claims and runs one job in one transaction: a crash rolls both back and the job runs again. */
  public boolean runOneJob() {
    long[] claimed = {0};
    try {
      return app.db().tx(tx -> {
        var j = tx.one("SELECT id,kind,ref FROM jobs WHERE NOT failed AND run_at<=now() ORDER BY run_at,id LIMIT 1 FOR UPDATE SKIP LOCKED");
        if (j == null) return false;
        claimed[0] = j.num("id");
        switch (j.str("kind")) {
          case "dispatch" -> dispatch(tx, j.uuid("ref"));
          case "expire" -> expire(tx, j.uuid("ref"));
          default -> throw new IllegalStateException("Unknown job kind");
        }
        tx.exec("DELETE FROM jobs WHERE id=?", claimed[0]);
        return true;
      });
    } catch (Exception e) {
      if (claimed[0] == 0) throw e;
      Log.warn("job_failed", "job", claimed[0], "error", e.toString());
      app.db().tx(tx -> tx.exec("UPDATE jobs SET attempts=attempts+1, failed=attempts>=4, last_error=?, run_at=now() + (attempts+1) * interval '2 seconds' WHERE id=?",
          String.valueOf(e.getMessage()), claimed[0]));
      return true;
    }
  }

  private List<UUID> nearby(Db.Tx tx, double lat, double lng) throws Exception {
    try {
      var found = (List<?>) app.redis().cmd("GEOSEARCH", "riders:geo", "FROMLONLAT", String.valueOf(lng), String.valueOf(lat),
          "BYRADIUS", String.valueOf(app.cfg().radiusKm() * 1.01), "km", "ASC", "COUNT", "500");
      return found.stream().map(s -> UUID.fromString((String) s)).toList();
    } catch (java.io.IOException e) {
      Log.warn("geo_search_fallback", "error", e.getMessage());
      return tx.query("SELECT id FROM riders WHERE lat IS NOT NULL AND load<capacity").stream().map(r -> r.uuid("id")).toList();
    }
  }

  private record Candidate(UUID id, double score) {}

  void dispatch(Db.Tx tx, UUID orderId) throws Exception {
    var cfg = app.cfg();
    var o = Orders.load(tx, orderId, true);
    if (!o.str("status").equals("READY") || o.get("rider_id") != null) return;
    if (tx.one("SELECT 1 FROM offers WHERE order_id=? AND status='PENDING'", orderId) != null) return;
    var rest = tx.one("SELECT lat,lng FROM restaurants WHERE id=?", o.uuid("restaurant_id"));
    var ids = nearby(tx, rest.dbl("lat"), rest.dbl("lng"));
    var riders = tx.query("SELECT r.id, r.lat, r.lng, r.load, r.capacity FROM riders r WHERE r.id = ANY(?) "
            + "AND r.load < LEAST(r.capacity, ?) AND r.last_seen > clock_timestamp() - ? * interval '1 millisecond' "
            + "AND NOT EXISTS (SELECT 1 FROM offers f WHERE f.order_id=? AND f.rider_id=r.id AND f.created_at > clock_timestamp() - ? * interval '1 millisecond')",
        ids.toArray(new UUID[0]), cfg.maxBatch(), cfg.riderStaleMs(), orderId, cfg.reofferCooldownMs());
    double demand = 0;
    if (cfg.surgeWeight() > 0) {
      var waiting = tx.one("SELECT count(*) AS n FROM orders o JOIN restaurants s ON s.id=o.restaurant_id WHERE o.status='READY' "
          + "AND o.rider_id IS NULL AND abs(s.lat-?)<0.03 AND abs(s.lng-?)<0.03", rest.dbl("lat"), rest.dbl("lng"));
      demand = (double) waiting.num("n") / Math.max(1, riders.size());
    }
    var ranked = new ArrayList<Candidate>();
    for (var r : riders) {
      double km = Geo.km(r.dbl("lat"), r.dbl("lng"), rest.dbl("lat"), rest.dbl("lng"));
      if (km <= cfg.radiusKm()) ranked.add(new Candidate(r.uuid("id"), km + cfg.surgeWeight() * demand * r.num("load")));
    }
    ranked.sort(Comparator.comparingDouble(Candidate::score).thenComparing(Candidate::id));

    for (var c : ranked) {
      // Lock, then recheck: another order may have taken this rider's last slot.
      var locked = tx.one("SELECT load FROM riders WHERE id=? AND load < LEAST(capacity, ?) FOR NO KEY UPDATE", c.id(), cfg.maxBatch());
      if (locked == null || !compatible(tx, c.id(), o, rest)) continue;
      var offer = UUID.randomUUID();
      tx.exec("INSERT INTO offers(id,order_id,rider_id,status,expires_at) VALUES (?,?,?,'PENDING',clock_timestamp() + ? * interval '1 millisecond')",
          offer, orderId, c.id(), cfg.offerTtlMs());
      tx.exec("UPDATE riders SET load=load+1 WHERE id=?", c.id()); // pending offers reserve capacity
      tx.exec("UPDATE orders SET next_dispatch_at=NULL, dispatch_attempts=0 WHERE id=?", orderId);
      enqueue(tx, "expire", offer, cfg.offerTtlMs());
      Log.info("offer_created", "order", orderId, "rider", c.id(), "offer", offer);
      return;
    }
    // Nobody eligible: exponential backoff, capped. The sweeper re-enqueues when due.
    long delay = Math.min(cfg.retryMaxMs(), cfg.retryBaseMs() << Math.min(10, o.num("dispatch_attempts")));
    tx.exec("UPDATE orders SET dispatch_attempts=dispatch_attempts+1, next_dispatch_at=now() + ? * interval '1 millisecond' WHERE id=?", delay, orderId);
  }

  /** Batching: nearby pickup and drop-off, and nothing already on board. */
  private boolean compatible(Db.Tx tx, UUID rider, Db.Row order, Db.Row rest) throws Exception {
    var active = tx.query("SELECT o.status,o.drop_lat,o.drop_lng,r.lat,r.lng FROM orders o JOIN restaurants r ON r.id=o.restaurant_id "
        + "WHERE o.id IN (SELECT order_id FROM assignments WHERE rider_id=? AND active UNION SELECT order_id FROM offers WHERE rider_id=? AND status='PENDING')", rider, rider);
    for (var a : active) {
      if (a.str("status").equals("PICKED_UP")) return false;
      if (Geo.km(a.dbl("lat"), a.dbl("lng"), rest.dbl("lat"), rest.dbl("lng")) > app.cfg().batchPickupKm()) return false;
      if (Geo.km(a.dbl("drop_lat"), a.dbl("drop_lng"), order.dbl("drop_lat"), order.dbl("drop_lng")) > app.cfg().batchDropKm()) return false;
    }
    return true;
  }

  public Map<String, Object> accept(Auth.Principal p, UUID riderId, UUID offerId) {
    if (!p.is("rider") || !p.id().equals(riderId)) throw ApiError.forbidden();
    return app.db().tx(tx -> {
      var ref = tx.one("SELECT order_id,rider_id FROM offers WHERE id=?", offerId);
      if (ref == null) throw ApiError.notFound("Offer");
      if (!ref.uuid("rider_id").equals(riderId)) throw ApiError.forbidden();
      var orderId = ref.uuid("order_id");
      var o = Orders.load(tx, orderId, true);
      var f = tx.one("SELECT status, expires_at <= clock_timestamp() AS expired FROM offers WHERE id=?", offerId);
      var ok = Map.<String, Object>of("offer_id", offerId.toString(), "order_id", orderId.toString(), "status", "ACCEPTED");
      if (f.str("status").equals("ACCEPTED")) return ok; // repeat: consumes nothing
      if (f.str("status").equals("EXPIRED") || f.bool("expired")) throw ApiError.conflict("OFFER_EXPIRED", "The offer has expired.");
      if (!f.str("status").equals("PENDING") || !o.str("status").equals("READY") || o.get("rider_id") != null)
        throw ApiError.conflict("OFFER_NOT_ACTIONABLE", "The offer is no longer available.");
      var fresh = tx.one("SELECT last_seen > clock_timestamp() - ? * interval '1 millisecond' AS ok FROM riders WHERE id=?", app.cfg().riderStaleMs(), riderId);
      if (!fresh.bool("ok")) throw ApiError.conflict("RIDER_OFFLINE", "Send a location ping before accepting.");
      tx.exec("UPDATE offers SET status='ACCEPTED' WHERE id=?", offerId);
      tx.exec("INSERT INTO assignments(order_id,rider_id,offer_id) VALUES (?,?,?)", orderId, riderId, offerId);
      tx.exec("UPDATE orders SET rider_id=? WHERE id=?", riderId, orderId); // load unchanged: reservation becomes assignment
      app.signal(tx, orderId, "assignment");
      return ok;
    });
  }

  /** Safe to run any number of times. */
  void expire(Db.Tx tx, UUID offerId) throws Exception {
    var ref = tx.one("SELECT order_id,rider_id FROM offers WHERE id=?", offerId);
    if (ref == null) return;
    Orders.load(tx, ref.uuid("order_id"), true);
    var f = tx.one("SELECT status, expires_at <= clock_timestamp() AS due FROM offers WHERE id=?", offerId);
    if (!f.str("status").equals("PENDING")) return;
    if (!f.bool("due")) { enqueue(tx, "expire", offerId, 200); return; }
    tx.exec("UPDATE offers SET status='EXPIRED' WHERE id=?", offerId);
    tx.exec("UPDATE riders SET load=load-1 WHERE id=?", ref.uuid("rider_id"));
    enqueue(tx, "dispatch", ref.uuid("order_id"), 0);
  }

  /** Recovery: offline riders, lost GEO data, and orders still waiting. */
  public void sweep() throws Exception {
    var stale = app.cfg().riderStaleMs();
    // Orders whose offered or assigned (not yet picked up) rider went silent.
    var orphans = app.db().tx(tx -> tx.query(
        "SELECT o.id FROM orders o WHERE o.status IN ('ACCEPTED','READY') AND EXISTS (SELECT 1 FROM riders r WHERE "
            + "r.last_seen < clock_timestamp() - ? * interval '1 millisecond' AND (r.id=o.rider_id OR r.id IN "
            + "(SELECT rider_id FROM offers WHERE order_id=o.id AND status='PENDING')))", stale));
    for (var row : orphans) {
      var id = row.uuid("id");
      app.db().tx(tx -> {
        var o = Orders.load(tx, id, true);
        if (!List.of("ACCEPTED", "READY").contains(o.str("status"))) return null;
        var rider = tx.one("SELECT r.last_seen < clock_timestamp() - ? * interval '1 millisecond' AS stale FROM riders r WHERE r.id = COALESCE(?::uuid, "
            + "(SELECT rider_id FROM offers WHERE order_id=? AND status='PENDING'))", stale, o.uuid("rider_id"), id);
        if (rider == null || !rider.bool("stale")) return null;
        Orders.release(tx, id);
        tx.exec("UPDATE orders SET rider_id=NULL, next_dispatch_at=now() WHERE id=?", id);
        app.signal(tx, id, "assignment");
        return null;
      });
    }
    // Safety net: an overdue offer whose expiry job failed permanently or was lost.
    app.db().tx(tx -> tx.exec("INSERT INTO jobs(kind,ref) SELECT 'expire', f.id FROM offers f WHERE f.status='PENDING' "
        + "AND f.expires_at < clock_timestamp() - interval '5 seconds' "
        + "AND NOT EXISTS (SELECT 1 FROM jobs j WHERE j.ref=f.id AND j.kind='expire' AND NOT j.failed)"));
    app.db().tx(tx -> tx.exec("INSERT INTO jobs(kind,ref) SELECT 'dispatch', o.id FROM orders o WHERE o.status='READY' AND o.rider_id IS NULL "
        + "AND (o.next_dispatch_at IS NULL OR o.next_dispatch_at<=now()) "
        + "AND NOT EXISTS (SELECT 1 FROM offers f WHERE f.order_id=o.id AND f.status='PENDING') "
        + "AND NOT EXISTS (SELECT 1 FROM jobs j WHERE j.ref=o.id AND j.kind='dispatch') ORDER BY o.ready_at LIMIT 500"));
    // Rebuild Redis GEO from PostgreSQL (covers a Redis restart) and drop stale members.
    var riders = app.db().tx(tx -> tx.query("SELECT id,lat,lng, last_seen > clock_timestamp() - ? * interval '1 millisecond' AS fresh FROM riders WHERE lat IS NOT NULL AND last_seen > now() - interval '1 day'", stale));
    for (var r : riders) {
      if (r.bool("fresh")) app.redis().cmd("GEOADD", "riders:geo", String.valueOf(r.dbl("lng")), String.valueOf(r.dbl("lat")), r.str("id"));
      else app.redis().cmd("ZREM", "riders:geo", r.str("id"));
    }
  }
}
