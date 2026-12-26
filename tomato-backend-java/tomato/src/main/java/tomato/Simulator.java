package tomato;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Drives the public API with moving riders. Seeded: behaviour choices are reproducible; timing is not. */
public final class Simulator {
  static final HttpClient HTTP = HttpClient.newHttpClient();
  static String base, secret;
  static final double LAT = 19.076, LNG = 72.8777;
  static final AtomicInteger delivered = new AtomicInteger(), assigned = new AtomicInteger(), ignored = new AtomicInteger(),
      failures = new AtomicInteger(), violations = new AtomicInteger();
  static final Map<String, Long> readyAt = new ConcurrentHashMap<>(), latency = new ConcurrentHashMap<>();
  static final Map<String, String> restaurantOf = new ConcurrentHashMap<>();
  static volatile boolean done;

  static JsonNode call(String method, String path, String token, Object body, String... headers) throws Exception {
    var text = body == null ? "" : body instanceof String s ? s : Json.write(body);
    var b = HttpRequest.newBuilder(URI.create(base + path)).method(method, HttpRequest.BodyPublishers.ofString(text));
    if (token != null) b.header("Authorization", "Bearer " + token);
    for (int i = 0; i < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
    var r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
    if (r.statusCode() >= 400) throw new IllegalStateException(method + " " + path + " " + r.statusCode() + " " + r.body());
    return r.body().startsWith("{") ? Json.M.readTree(r.body()) : Json.M.getNodeFactory().textNode(r.body());
  }

  public static void main(String[] args) throws Exception {
    var opt = new HashMap<String, String>();
    for (int i = 0; i + 1 < args.length; i += 2) opt.put(args[i], args[i + 1]);
    int orders = Integer.parseInt(opt.getOrDefault("--orders", "200")), riders = Integer.parseInt(opt.getOrDefault("--riders", "100"));
    long seed = Long.parseLong(opt.getOrDefault("--seed", "42")), pingMs = Long.parseLong(opt.getOrDefault("--ping-ms", "5000"));
    long stepMs = Long.parseLong(opt.getOrDefault("--step-ms", "5000")), timeoutS = Long.parseLong(opt.getOrDefault("--timeout-s", "900"));
    double ignore = Double.parseDouble(opt.getOrDefault("--ignore", "0.1")), offline = Double.parseDouble(opt.getOrDefault("--offline", "0.05"));
    base = System.getenv().getOrDefault("BASE_URL", "http://localhost:3000");
    secret = Objects.requireNonNull(System.getenv("WEBHOOK_SECRET"), "set WEBHOOK_SECRET");
    var jwt = System.getenv("JWT_SECRET");
    var admin = jwt == null ? null : new Auth(jwt).issue("admin", UUID.randomUUID());
    long expiredBefore = metric(admin, "offer_expirations_total");

    var a = call("POST", "/api/eval/actors", null, Map.of("riders", riders, "restaurants", 10, "customers", 50,
        "near", Map.of("lat", LAT, "lng", LNG), "rider_capacity", 2));
    for (var r : a.get("restaurants")) restaurantOf.put(r.get("id").asText(), r.get("token").asText());

    var pool = Executors.newVirtualThreadPerTaskExecutor();
    int i = 0;
    for (var r : a.get("riders")) {
      var rnd = new Random(seed * 1000 + i++);
      if (rnd.nextDouble() >= offline) pool.submit(() -> rider(r, rnd, pingMs, stepMs, ignore));
    }
    var rnd = new Random(seed);
    for (int n = 0; n < orders; n++) {
      var c = a.get("customers").get(n % 50);
      var rest = a.get("restaurants").get(rnd.nextInt(10));
      var drop = Map.of("lat", LAT + (rnd.nextDouble() - .5) / 50, "lng", LNG + (rnd.nextDouble() - .5) / 50);
      try {
        var o = call("POST", "/api/orders", c.get("token").asText(), Map.of("restaurant_id", rest.get("id").asText(), "total", 499, "delivery", drop),
            "Idempotency-Key", "sim-" + n + "-" + UUID.randomUUID()).get("id").asText();
        var body = Json.write(Map.of("id", "evt_" + UUID.randomUUID(), "type", "payment.succeeded", "data", Map.of("order_id", o, "amount", 499)));
        call("POST", "/api/payments/webhook", null, body, "X-Signature", Payments.sign(secret, System.currentTimeMillis() / 1000, body.getBytes("UTF-8")));
        var token = rest.get("token").asText();
        call("POST", "/api/orders/" + o + "/status", token, Map.of("status", "ACCEPTED"));
        readyAt.put(o, System.currentTimeMillis());
        call("POST", "/api/orders/" + o + "/status", token, Map.of("status", "READY"));
      } catch (Exception e) { fail(e); }
      Thread.sleep(stepMs / 50);
    }
    for (long end = System.currentTimeMillis() + timeoutS * 1000; delivered.get() < orders && System.currentTimeMillis() < end; )
      Thread.sleep(500);
    done = true;
    pool.shutdownNow();
    pool.awaitTermination(10, TimeUnit.SECONDS);

    var l = latency.values().stream().sorted().toList();
    System.out.printf("orders=%d delivered=%d assignments=%d ignored_offers=%d expired_offers=%d failures=%d%n",
        orders, delivered.get(), assigned.get(), ignored.get(), metric(admin, "offer_expirations_total") - expiredBefore, failures.get());
    if (!l.isEmpty()) System.out.printf("ready_to_offer_seen_ms p50=%d p95=%d max=%d%n", l.get(l.size() / 2), l.get((int) (l.size() * .95)), l.get(l.size() - 1));
    System.out.println("capacity_violations client=" + violations.get() + " server=" + (admin == null ? "set JWT_SECRET" : metric(admin, "capacity_violations")));
    System.exit(violations.get() == 0 && delivered.get() == orders ? 0 : 1);
  }

  static long metric(String admin, String name) throws Exception {
    if (admin == null) return 0;
    for (var line : call("GET", "/metrics", admin, null).asText().split("\n"))
      if (line.startsWith("tomato_" + name + " ")) return (long) Double.parseDouble(line.split(" ")[1]);
    return 0;
  }

  static void fail(Exception e) {
    if (done || e instanceof InterruptedException) return;
    if (failures.incrementAndGet() <= 5) System.out.println("failure: " + e.getMessage());
  }

  static void rider(JsonNode r, Random rnd, long pingMs, long stepMs, double ignore) {
    var id = r.get("id").asText();
    var token = r.get("token").asText();
    double lat = LAT, lng = LNG;
    long nextPing = System.currentTimeMillis() + rnd.nextLong(pingMs);
    var seen = new HashSet<String>();
    var active = new LinkedHashMap<String, long[]>(); // order -> {stage, next action time}
    while (!done) {
      try {
        long now = System.currentTimeMillis();
        if (now >= nextPing) {
          nextPing = now + pingMs;
          lat += (rnd.nextDouble() - .5) / 2000;
          lng += (rnd.nextDouble() - .5) / 2000;
          call("POST", "/api/riders/" + id + "/location", token, Map.of("lat", lat, "lng", lng));
        }
        for (var f : call("GET", "/api/riders/" + id + "/offers", token, null).get("offers")) {
          var offer = f.get("offer_id").asText();
          var order = f.get("order_id").asText();
          if (!seen.add(offer)) continue;
          if (readyAt.containsKey(order)) latency.putIfAbsent(order, now - readyAt.get(order));
          if (rnd.nextDouble() < ignore) { ignored.incrementAndGet(); continue; }
          try {
            call("POST", "/api/riders/" + id + "/offers/" + offer + "/accept", token, null);
            assigned.incrementAndGet();
            active.put(order, new long[] {0, now + stepMs});
            if (active.size() > 2) violations.incrementAndGet();
          } catch (IllegalStateException e) { if (!e.getMessage().contains(" 409 ")) fail(e); }
        }
        for (var it = active.entrySet().iterator(); it.hasNext(); ) {
          var e = it.next();
          var s = e.getValue();
          if (now < s[1]) continue;
          call("POST", "/api/orders/" + e.getKey() + "/status", token, Map.of("status", s[0] == 0 ? "PICKED_UP" : "DELIVERED"));
          if (s[0] == 0) { s[0] = 1; s[1] = now + stepMs; }
          else { it.remove(); delivered.incrementAndGet(); }
        }
        Thread.sleep(Math.min(1000, pingMs));
      } catch (InterruptedException e) { return; }
      catch (Exception e) { fail(e); }
    }
  }
}
