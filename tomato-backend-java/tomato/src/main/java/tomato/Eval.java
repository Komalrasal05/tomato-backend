package tomato;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/** Creates persisted actors for automated evaluation. Gated by ENABLE_EVAL_ACTORS. */
public final class Eval {
  private final App app;
  private final Riders riders;
  public Eval(App app, Riders riders) { this.app = app; this.riders = riders; }

  public Map<String, Object> create(ObjectNode b) {
    if (!app.cfg().evalActors()) throw ApiError.notFound("Route");
    int nr = (int) Json.integer(b, "riders", 0, 500), ns = (int) Json.integer(b, "restaurants", 0, 100),
        nc = (int) Json.integer(b, "customers", 0, 1000), cap = (int) Json.integer(b, "rider_capacity", 1, 10);
    var near = b.get("near");
    double lat = Json.coordinate(near, "lat", 85), lng = Json.coordinate(near, "lng", 179);
    var rnd = ThreadLocalRandom.current();
    return app.db().tx(tx -> {
      var rs = new ArrayList<Map<String, Object>>();
      var ss = new ArrayList<Map<String, Object>>();
      var cs = new ArrayList<Map<String, Object>>();
      for (int i = 0; i < nr; i++) {
        var id = UUID.randomUUID();
        double a = lat + rnd.nextDouble(-0.002, 0.002), o = lng + rnd.nextDouble(-0.002, 0.002);
        tx.exec("INSERT INTO riders(id,capacity,lat,lng,last_seen) VALUES (?,?,?,?,clock_timestamp())", id, cap, a, o);
        tx.afterCommit(() -> riders.index(id, a, o));
        rs.add(Map.of("id", id.toString(), "token", app.auth().issue("rider", id), "capacity", cap));
      }
      for (int i = 0; i < ns; i++) {
        var id = UUID.randomUUID();
        tx.exec("INSERT INTO restaurants VALUES (?,?,?)", id, lat, lng);
        ss.add(Map.of("id", id.toString(), "token", app.auth().issue("restaurant", id)));
      }
      for (int i = 0; i < nc; i++) {
        var id = UUID.randomUUID();
        tx.exec("INSERT INTO customers(id) VALUES (?)", id);
        cs.add(Map.of("id", id.toString(), "token", app.auth().issue("customer", id)));
      }
      return Map.of("riders", rs, "restaurants", ss, "customers", cs);
    });
  }
}
