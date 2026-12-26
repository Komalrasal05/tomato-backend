package tomato;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/** End-to-end tests over HTTP against real PostgreSQL and Redis. Short timeouts via env. */
public class IntegrationTest {
  static final HttpClient HTTP = HttpClient.newHttpClient();
  static final String SECRET = "whsec_aiopen_r2_test";
  static App app;
  static String base;
  static int passed, failed;

  record Res(int status, JsonNode json, String text) {}

  static Res call(String method, String path, String token, Object body, String... headers) throws Exception {
    var b = HttpRequest.newBuilder(URI.create(base + path)).method(method, body == null ? HttpRequest.BodyPublishers.noBody()
        : HttpRequest.BodyPublishers.ofString(body instanceof String s ? s : Json.write(body)));
    if (token != null) b.header("Authorization", "Bearer " + token);
    for (int i = 0; i < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
    var r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
    var t = r.body();
    return new Res(r.statusCode(), t.startsWith("{") ? Json.M.readTree(t) : null, t);
  }

  static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }
  static void eq(Object a, Object b, String what) { check(Objects.equals(a, b), what + ": expected " + b + " got " + a); }

  interface Test { void run() throws Exception; }
  static void test(String name, Test t) {
    try {
      app.db().tx(tx -> tx.exec("TRUNCATE jobs, payment_events, assignments, offers, status_history, idempotency_keys, orders, riders, restaurants, customers"));
      app.redis().cmd("FLUSHDB");
      t.run();
      invariants();
      passed++;
      System.out.println("PASS " + name);
    } catch (Throwable e) {
      failed++;
      System.out.println("FAIL " + name + " -> " + e);
    }
  }

  static long count(String sql) { return app.db().tx(tx -> tx.one(sql).num("n")); }

  static void invariants() {
    eq(count("SELECT count(*) n FROM riders r WHERE load>capacity OR load <> (SELECT count(*) FROM offers f WHERE f.rider_id=r.id AND status='PENDING') + (SELECT count(*) FROM assignments a WHERE a.rider_id=r.id AND active)"), 0L, "capacity accounting");
    eq(count("SELECT count(*) n FROM (SELECT order_id FROM assignments WHERE active GROUP BY order_id HAVING count(*)>1) x"), 0L, "single assignment");
  }

  static final Map<String, Object> HERE = Map.of("lat", 19.076, "lng", 72.8777);

  static JsonNode actors(int riders, int capacity) throws Exception {
    var r = call("POST", "/api/eval/actors", null, Map.of("riders", riders, "restaurants", 1, "customers", 2, "near", HERE, "rider_capacity", capacity));
    eq(r.status, 201, "eval actors");
    return r.json;
  }
  static String id(JsonNode actors, String kind, int i) { return actors.get(kind).get(i).get("id").asText(); }
  static String tok(JsonNode actors, String kind, int i) { return actors.get(kind).get(i).get("token").asText(); }

  static String order(JsonNode a) throws Exception {
    var r = call("POST", "/api/orders", tok(a, "customers", 0),
        Map.of("restaurant_id", id(a, "restaurants", 0), "total", 499, "delivery", HERE), "Idempotency-Key", UUID.randomUUID().toString());
    eq(r.status, 201, "create " + r.text);
    return r.json.get("id").asText();
  }
  static Res webhook(String eventId, String order, long amount, long t, String secret) throws Exception {
    var body = Json.write(Map.of("id", eventId, "type", "payment.succeeded", "data", Map.of("order_id", order, "amount", amount)));
    return call("POST", "/api/payments/webhook", null, body, "X-Signature", Payments.sign(secret, t, body.getBytes("UTF-8")));
  }
  static Res pay(String order) throws Exception { return webhook("evt_" + UUID.randomUUID(), order, 499, System.currentTimeMillis() / 1000, SECRET); }
  static Res status(String order, String token, String to) throws Exception {
    return call("POST", "/api/orders/" + order + "/status", token, Map.of("status", to));
  }
  static String ready(JsonNode a) throws Exception {
    var o = order(a);
    eq(pay(o).status, 200, "pay");
    eq(status(o, tok(a, "restaurants", 0), "ACCEPTED").status, 200, "accept");
    eq(status(o, tok(a, "restaurants", 0), "READY").status, 200, "ready");
    return o;
  }
  static Res ping(JsonNode a, int i, double lat, double lng) throws Exception {
    return call("POST", "/api/riders/" + id(a, "riders", i) + "/location", tok(a, "riders", i), Map.of("lat", lat, "lng", lng));
  }
  static JsonNode offers(JsonNode a, int i) throws Exception {
    return call("GET", "/api/riders/" + id(a, "riders", i) + "/offers", tok(a, "riders", i), null).json.get("offers");
  }
  static Res accept(JsonNode a, int i, String offer) throws Exception {
    return call("POST", "/api/riders/" + id(a, "riders", i) + "/offers/" + offer + "/accept", tok(a, "riders", i), null);
  }
  /** Waits until some rider holds an offer; returns {riderIndex, offerId}. */
  static Object[] awaitOffer(JsonNode a, String order, int exclude) throws Exception {
    for (long end = System.currentTimeMillis() + 8000; System.currentTimeMillis() < end; Thread.sleep(100))
      for (int i = 0; i < a.get("riders").size(); i++) {
        if (i == exclude) continue;
        for (var f : offers(a, i)) if (f.get("order_id").asText().equals(order)) return new Object[] {i, f.get("offer_id").asText()};
      }
    throw new AssertionError("no offer for order");
  }

  static <T> List<T> parallel(int n, Callable<T> c) throws Exception {
    try (var ex = Executors.newVirtualThreadPerTaskExecutor()) {
      var start = new CountDownLatch(1);
      var fs = new ArrayList<Future<T>>();
      for (int i = 0; i < n; i++) fs.add(ex.submit(() -> { start.await(); return c.call(); }));
      start.countDown();
      var out = new ArrayList<T>();
      for (var f : fs) out.add(f.get(30, TimeUnit.SECONDS));
      return out;
    }
  }

  public static void main(String[] args) throws Exception {
    var env = new HashMap<>(System.getenv());
    env.putAll(Map.of("JWT_SECRET", "test-secret-test-secret-test-secret-1", "WEBHOOK_SECRET", SECRET,
        "ENABLE_EVAL_ACTORS", "true", "OFFER_TTL_MS", "1500", "RIDER_STALE_MS", "6000", "WORKER_TICK_MS", "100",
        "RETRY_BASE_MS", "200", "RETRY_MAX_MS", "500", "PING_LIMIT_PER_MIN", "1000", "RATE_LIMIT_PER_MIN", "100000"));
    app = App.create(Config.from(env));
    Migrate.run(app.db(), Path.of("db"));
    var server = new Server(app, 0);
    base = "http://localhost:" + server.port();
    var workers = List.of(new Worker(app), new Worker(app)); // two workers compete on purpose

    test("lifecycle, permissions, capacity release", () -> {
      var a = actors(1, 1);
      var o = order(a);
      var rest = tok(a, "restaurants", 0);
      eq(status(o, rest, "ACCEPTED").json.at("/error/code").asText(), "PAYMENT_REQUIRED", "unpaid");
      eq(status(o, rest, "READY").status, 409, "ready before accept");
      pay(o);
      status(o, rest, "ACCEPTED");
      status(o, rest, "READY");
      var f = awaitOffer(a, o, -1);
      eq(accept(a, 0, (String) f[1]).status, 200, "accept");
      eq(accept(a, 0, (String) f[1]).status, 200, "repeat accept");
      eq(call("GET", "/api/orders/" + o, tok(a, "customers", 1), null).status, 403, "other customer");
      eq(status(o, tok(a, "riders", 0), "PICKED_UP").status, 200, "pickup");
      eq(status(o, tok(a, "riders", 0), "PICKED_UP").status, 200, "repeat pickup");
      eq(status(o, tok(a, "riders", 0), "DELIVERED").status, 200, "deliver");
      eq(status(o, rest, "CANCELLED").status, 409, "terminal");
      eq(count("SELECT sum(load) n FROM riders"), 0L, "released");
      eq(count("SELECT count(*) n FROM status_history"), 5L, "history without duplicates");
    });

    test("idempotent creation, including simultaneous requests", () -> {
      var a = actors(0, 1);
      var body = Map.of("restaurant_id", id(a, "restaurants", 0), "total", 499, "delivery", HERE);
      var rs = parallel(8, () -> call("POST", "/api/orders", tok(a, "customers", 0), body, "Idempotency-Key", "k1"));
      eq(rs.stream().map(r -> r.json.path("id").asText()).distinct().count(), 1L, "same order");
      eq(count("SELECT count(*) n FROM orders"), 1L, "one row");
      var other = Map.of("restaurant_id", id(a, "restaurants", 0), "total", 500, "delivery", HERE);
      eq(call("POST", "/api/orders", tok(a, "customers", 0), other, "Idempotency-Key", "k1").status, 409, "conflict");
      eq(call("POST", "/api/orders", tok(a, "customers", 0), body).status, 400, "missing key");
    });

    test("webhook signature, amount, duplicates, cancelled order", () -> {
      var a = actors(0, 1);
      var o = order(a);
      long now = System.currentTimeMillis() / 1000;
      eq(webhook("e1", o, 499, now, "wrong").status, 401, "bad signature");
      eq(webhook("e1", o, 499, now - 3600, SECRET).status, 401, "old");
      eq(webhook("e1", o, 1, now, SECRET).status, 422, "amount");
      eq(webhook("e1", UUID.randomUUID().toString(), 499, now, SECRET).status, 404, "unknown order");
      eq(call("POST", "/api/payments/webhook", null, "{}").status, 401, "no signature");
      var rs = parallel(8, () -> webhook("e2", o, 499, now, SECRET));
      eq(rs.stream().filter(r -> r.status == 200 && !r.json.get("duplicate").asBoolean()).count(), 1L, "processed once");
      var c = order(a);
      status(c, tok(a, "customers", 0), "CANCELLED");
      eq(pay(c).json.get("outcome").asText(), "ignored_cancelled_refund_required", "cancelled");
    });

    test("nearest rider, expiry and reassignment, expired accept", () -> {
      var a = actors(2, 1);
      ping(a, 0, 19.0761, 72.8777);
      ping(a, 1, 19.090, 72.8777);
      var o = ready(a);
      var first = awaitOffer(a, o, -1);
      eq(first[0], 0, "nearest first");
      var second = awaitOffer(a, o, 0);
      eq(second[0], 1, "next rider");
      eq(accept(a, 0, (String) first[1]).json.at("/error/code").asText(), "OFFER_EXPIRED", "expired");
      eq(accept(a, 0, (String) second[1]).status, 403, "other rider's offer");
      eq(accept(a, 1, (String) second[1]).status, 200, "accept");
    });

    test("no riders, then a rider returns; silent rider goes offline", () -> {
      var a = actors(1, 1);
      app.db().tx(tx -> tx.exec("UPDATE riders SET last_seen = now() - interval '1 hour'"));
      var o = ready(a);
      Thread.sleep(800);
      eq(count("SELECT count(*) n FROM offers"), 0L, "stale rider skipped");
      ping(a, 0, 19.076, 72.8777);
      var f = awaitOffer(a, o, -1);
      eq(accept(a, 0, (String) f[1]).status, 200, "accept");
      Thread.sleep(7000);
      eq(count("SELECT count(*) n FROM orders WHERE rider_id IS NOT NULL"), 0L, "offline rider released");
    });

    test("capacity: concurrent dispatch and accept never overbooks", () -> {
      var a = actors(1, 2);
      for (int i = 0; i < 5; i++) ready(a);
      for (long end = System.currentTimeMillis() + 5000; offers(a, 0).size() < 2 && System.currentTimeMillis() < end; ) Thread.sleep(50);
      var ids = new ConcurrentLinkedQueue<String>();
      offers(a, 0).forEach(f -> ids.add(f.get("offer_id").asText()));
      eq(ids.size(), 2, "two reservations");
      parallel(2, () -> accept(a, 0, ids.poll()));
      eq(count("SELECT count(*) n FROM assignments WHERE active"), 2L, "two assignments");
      eq(count("SELECT max(load) n FROM riders"), 2L, "at capacity");
    });

    test("repeated acceptance and duplicate dispatch jobs", () -> {
      var a = actors(3, 2);
      var o = ready(a);
      app.db().tx(tx -> { for (int i = 0; i < 20; i++) Dispatch.enqueue(tx, "dispatch", UUID.fromString(o), 0); return null; });
      var f = awaitOffer(a, o, -1);
      eq(count("SELECT count(*) n FROM offers WHERE status='PENDING'"), 1L, "one active offer");
      var rs = parallel(10, () -> accept(a, (int) f[0], (String) f[1]));
      check(rs.stream().allMatch(r -> r.status == 200), "all succeed");
      eq(count("SELECT sum(load) n FROM riders"), 1L, "one slot");
    });

    test("cancel racing with accept", () -> {
      for (int i = 0; i < 10; i++) {
        var a = actors(1, 1);
        var o = ready(a);
        var f = awaitOffer(a, o, -1);
        var turn = new java.util.concurrent.atomic.AtomicInteger();
        parallel(2, () -> turn.getAndIncrement() == 0 ? accept(a, 0, (String) f[1]) : status(o, tok(a, "restaurants", 0), "CANCELLED"));
        eq(count("SELECT count(*) n FROM assignments WHERE active"), 0L, "nothing left assigned");
        invariants();
        app.db().tx(tx -> tx.exec("UPDATE riders SET last_seen = now() - interval '1 hour'"));
      }
    });

    test("SSE snapshot, location, status events; AI fallback; eval shapes", () -> {
      var a = actors(1, 1);
      var o = ready(a);
      var f = awaitOffer(a, o, -1);
      var res = HTTP.send(HttpRequest.newBuilder(URI.create(base + "/api/orders/" + o + "/track"))
          .header("Authorization", "Bearer " + tok(a, "customers", 0)).build(), HttpResponse.BodyHandlers.ofInputStream());
      eq(res.statusCode(), 200, "sse");
      var events = new ConcurrentLinkedQueue<String>();
      var reader = Thread.ofVirtual().start(() -> new BufferedReader(new InputStreamReader(res.body())).lines()
          .filter(l -> l.startsWith("event: ")).forEach(l -> events.add(l.substring(7))));
      Thread.sleep(300);
      accept(a, 0, (String) f[1]);
      Thread.sleep(300);
      ping(a, 0, 19.077, 72.878);
      Thread.sleep(300);
      var ans = call("POST", "/api/support/ask", tok(a, "customers", 0), Map.of("order_id", o, "question", "Where is my order?"));
      eq(ans.json.get("mode").asText(), "fallback", "fallback");
      check(ans.json.at("/evidence/get_eta/eta_seconds").isNumber(), "eta " + ans.text);
      eq(call("POST", "/api/support/ask", tok(a, "customers", 1), Map.of("order_id", o, "question", "hi")).status, 403, "private");
      status(o, tok(a, "riders", 0), "PICKED_UP");
      status(o, tok(a, "riders", 0), "DELIVERED");
      reader.join(8000);
      check(events.containsAll(List.of("snapshot", "assignment", "location", "status", "end")), "events " + events);
      eq(call("GET", "/docs", null, null).status, 200, "docs");
    });

    test("tracking errors and lost Redis GEO data", () -> {
      var a = actors(1, 1);
      var o = order(a);
      var denied = call("GET", "/api/orders/" + o + "/track", tok(a, "customers", 1), null);
      eq(denied.status, 403, "sse forbidden");
      eq(denied.json.at("/error/code").asText(), "FORBIDDEN", "sse error body");
      app.redis().cmd("DEL", "riders:geo"); // as after a Redis restart without persistence
      var r = ready(a);
      awaitOffer(a, r, -1);
    });

    workers.forEach(Worker::close);
    server.close();
    app.close();
    System.out.println(passed + " passed, " + failed + " failed");
    System.exit(failed == 0 ? 0 : 1);
  }
}
