package tomato;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;

/** Order creation, state machine, cancellation and capacity release. */
public final class Orders {
  private final App app;
  public Orders(App app) { this.app = app; }

  public record Created(Map<String, Object> order, boolean replayed) {}

  public Created create(Auth.Principal p, String key, ObjectNode body) {
    if (!p.is("customer") && !p.is("admin")) throw ApiError.forbidden();
    if (key == null || key.isBlank() || key.length() > 200)
      throw ApiError.invalid("Idempotency-Key header (1-200 characters) is required.");
    UUID customer = p.is("customer") ? p.id() : Json.uuid(Json.text(body, "customer_id", 36));
    if (p.is("customer") && body.has("customer_id") && !body.get("customer_id").asText().equals(p.id().toString()))
      throw ApiError.forbidden();
    UUID restaurant = Json.uuid(Json.text(body, "restaurant_id", 36));
    var drop = body.get("delivery");
    double lat = Json.coordinate(drop, "lat", 90), lng = Json.coordinate(drop, "lng", 180);
    var items = body.get("items");
    Long sum = null;
    if (items != null) {
      if (!items.isArray() || items.isEmpty() || items.size() > 100) throw ApiError.invalid("items must have 1-100 entries.");
      long s = 0;
      for (var i : items) {
        if (!(i instanceof ObjectNode item)) throw ApiError.invalid("Each item must be an object.");
        Json.text(item, "name", 200);
        s += Json.integer(item, "quantity", 1, 100) * Json.integer(item, "unit_price", 1, 10_000_000);
      }
      sum = s;
    }
    long total = body.has("total") ? Json.integer(body, "total", 1, 100_000_000_000L) : sum == null ? 0 : sum;
    if (total <= 0) throw ApiError.invalid("Provide total or items.");
    if (sum != null && sum != total) throw ApiError.invalid("total does not match the sum of items.");
    var hash = Auth.sha256(Json.canonical(body));
    long amount = total;

    return app.db().tx(tx -> {
      var id = UUID.randomUUID();
      // A concurrent insert of the same key blocks here until the first transaction finishes.
      if (tx.exec("INSERT INTO idempotency_keys VALUES (?,?,?,?) ON CONFLICT DO NOTHING", customer, key, hash, id) == 0) {
        var prior = tx.one("SELECT body_hash, order_id FROM idempotency_keys WHERE customer_id=? AND key=?", customer, key);
        if (!prior.str("body_hash").equals(hash))
          throw ApiError.conflict("IDEMPOTENCY_KEY_REUSED", "This key was used with a different payload.");
        return new Created(view(load(tx, prior.uuid("order_id"), false)), true);
      }
      if (tx.one("SELECT 1 FROM customers WHERE id=?", customer) == null) throw ApiError.notFound("Customer");
      if (tx.one("SELECT 1 FROM restaurants WHERE id=?", restaurant) == null) throw ApiError.notFound("Restaurant");
      tx.exec("INSERT INTO orders(id,customer_id,restaurant_id,status,total,drop_lat,drop_lng,items) VALUES (?,?,?,'PLACED',?,?,?,?::jsonb)",
          id, customer, restaurant, amount, lat, lng, items == null ? "[]" : Json.write(items));
      history(tx, id, null, "PLACED", p);
      return new Created(view(load(tx, id, false)), false);
    });
  }

  static Db.Row load(Db.Tx tx, UUID id, boolean lock) throws Exception {
    var o = tx.one("SELECT * FROM orders WHERE id=?" + (lock ? " FOR NO KEY UPDATE" : ""), id);
    if (o == null) throw ApiError.notFound("Order");
    return o;
  }

  /** Ownership rule shared by read, tracking and support. */
  static void authorizeRead(Auth.Principal p, Db.Row o) {
    boolean ok = switch (p.role()) {
      case "admin" -> true;
      case "customer" -> p.id().equals(o.uuid("customer_id"));
      case "restaurant" -> p.id().equals(o.uuid("restaurant_id"));
      default -> p.id().equals(o.uuid("rider_id"));
    };
    if (!ok) throw ApiError.forbidden();
  }

  static Map<String, Object> view(Db.Row o) {
    var m = new LinkedHashMap<String, Object>();
    m.put("id", o.str("id"));
    m.put("status", o.str("status"));
    m.put("total", o.num("total"));
    m.put("paid", o.get("paid_at") != null);
    m.put("customer_id", o.str("customer_id"));
    m.put("restaurant_id", o.str("restaurant_id"));
    m.put("rider_id", o.str("rider_id"));
    m.put("delivery", Map.of("lat", o.dbl("drop_lat"), "lng", o.dbl("drop_lng")));
    return m;
  }

  public Map<String, Object> get(Auth.Principal p, UUID id) {
    return app.db().tx(tx -> {
      var o = load(tx, id, false);
      authorizeRead(p, o);
      var v = view(o);
      var history = tx.query("SELECT from_status,to_status,actor_role,actor_id,at::text AS at FROM status_history WHERE order_id=? ORDER BY id", id);
      v.put("history", history);
      return v;
    });
  }

  private static void history(Db.Tx tx, UUID id, String from, String to, Auth.Principal p) throws Exception {
    tx.exec("INSERT INTO status_history(order_id,from_status,to_status,actor_role,actor_id) VALUES (?,?,?,?,?)",
        id, from, to, p.role(), p.id().toString());
  }

  /** Releases the pending offer or active assignment. Caller must hold the order lock. */
  static void release(Db.Tx tx, UUID orderId) throws Exception {
    for (var r : tx.query("UPDATE offers SET status='CANCELLED' WHERE order_id=? AND status='PENDING' RETURNING rider_id", orderId))
      tx.exec("UPDATE riders SET load=load-1 WHERE id=?", r.uuid("rider_id"));
    for (var r : tx.query("UPDATE assignments SET active=false, released_at=now() WHERE order_id=? AND active RETURNING rider_id", orderId))
      tx.exec("UPDATE riders SET load=load-1 WHERE id=?", r.uuid("rider_id"));
  }

  public Map<String, Object> changeStatus(Auth.Principal p, UUID id, ObjectNode body) {
    var to = Json.text(body, "status", 20);
    if (!List.of("ACCEPTED", "READY", "PICKED_UP", "DELIVERED", "CANCELLED").contains(to))
      throw ApiError.invalid("Unsupported status.");
    return app.db().tx(tx -> {
      var o = load(tx, id, true);
      var from = o.str("status");
      boolean ownRestaurant = p.is("restaurant") && p.id().equals(o.uuid("restaurant_id"));
      boolean ownRider = p.is("rider") && p.id().equals(o.uuid("rider_id"));
      boolean ownCustomer = p.is("customer") && p.id().equals(o.uuid("customer_id"));
      boolean allowed = switch (to) {
        case "ACCEPTED", "READY" -> ownRestaurant || p.is("admin");
        case "PICKED_UP", "DELIVERED" -> ownRider;
        default -> ownCustomer || ownRestaurant || p.is("admin");
      };
      if ((to.equals("PICKED_UP") || to.equals("DELIVERED")) && p.is("rider") && o.get("rider_id") == null)
        throw ApiError.conflict("NO_RIDER_ASSIGNED", "No rider is assigned to this order.");
      if (!allowed) throw ApiError.forbidden();
      if (from.equals(to)) return view(o); // repeated request: no side effects
      boolean valid = switch (to) {
        case "ACCEPTED" -> from.equals("PLACED");
        case "READY" -> from.equals("ACCEPTED");
        case "PICKED_UP" -> from.equals("READY");
        case "DELIVERED" -> from.equals("PICKED_UP");
        default -> !from.equals("DELIVERED") && (p.is("admin")
            || (ownCustomer && from.equals("PLACED")) || (ownRestaurant && !from.equals("PICKED_UP")));
      };
      if (!valid) throw ApiError.conflict("INVALID_TRANSITION", "The requested status transition is not allowed.");
      if (to.equals("ACCEPTED") && o.get("paid_at") == null)
        throw ApiError.conflict("PAYMENT_REQUIRED", "The order has not been paid.");
      if (to.equals("PICKED_UP") && o.get("rider_id") == null)
        throw ApiError.conflict("NO_RIDER_ASSIGNED", "No rider is assigned to this order.");

      tx.exec("UPDATE orders SET status=? WHERE id=?", to, id);
      history(tx, id, from, to, p);
      switch (to) {
        case "ACCEPTED" -> tx.exec("UPDATE orders SET accepted_at=now() WHERE id=?", id);
        case "READY" -> {
          tx.exec("UPDATE orders SET ready_at=now(), next_dispatch_at=now() WHERE id=?", id);
          Dispatch.enqueue(tx, "dispatch", id, 0); // outbox: same commit as the state change
        }
        case "PICKED_UP" -> {
          var r = tx.one("SELECT lat,lng FROM riders WHERE id=?", o.uuid("rider_id"));
          Integer eta = r.get("lat") == null ? null : (int) Tracking.travelSeconds(app.cfg(),
              Geo.km(r.dbl("lat"), r.dbl("lng"), o.dbl("drop_lat"), o.dbl("drop_lng")));
          tx.exec("UPDATE orders SET picked_up_at=now(), eta_at_pickup_s=?::int WHERE id=?", eta, id);
        }
        default -> release(tx, id); // DELIVERED or CANCELLED
      }
      app.signal(tx, id, "status");
      return view(load(tx, id, false));
    });
  }
}
