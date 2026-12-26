package tomato;

import com.sun.net.httpserver.*;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.Executors;

/** Routing, authentication, rate limiting, error format, health and metrics. */
public final class Server implements AutoCloseable {
  private final App app;
  private final Orders orders;
  private final Payments payments;
  private final Riders riders;
  private final Dispatch dispatch;
  private final Tracking tracking;
  private final Support support;
  private final Eval eval;
  private final HttpServer http;

  public Server(App app, int port) throws IOException {
    this.app = app;
    orders = new Orders(app);
    payments = new Payments(app);
    riders = new Riders(app);
    dispatch = new Dispatch(app);
    tracking = new Tracking(app);
    support = new Support(app);
    eval = new Eval(app, riders);
    http = HttpServer.create(new InetSocketAddress(port), 1024);
    http.createContext("/", this::handle);
    http.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    http.start();
  }

  public int port() { return http.getAddress().getPort(); }

  private record Reply(int status, Object body, String type) {}
  private static Reply json(int status, Object body) { return new Reply(status, body, "application/json"); }

  private void handle(HttpExchange x) throws IOException {
    var requestId = UUID.randomUUID().toString();
    x.getResponseHeaders().set("X-Request-Id", requestId);
    long start = System.nanoTime();
    var path = x.getRequestURI().getPath();
    int status = 500;
    try {
      var s = path.substring(1).split("/");
      if (x.getRequestMethod().equals("GET") && s.length == 4 && s[0].equals("api") && s[1].equals("orders") && s[3].equals("track")) {
        var p = principal(x);
        limit(x, "api", p.id().toString(), app.cfg().rateLimit());
        status = 200;
        tracking.stream(p, Json.uuid(s[2]), x);
        return;
      }
      var reply = route(x, x.getRequestMethod() + " " + path);
      status = reply.status();
      write(x, reply);
    } catch (ApiError e) {
      status = e.status;
      error(x, requestId, e.status, e.code, e.getMessage());
    } catch (Exception e) {
      Log.warn("request_error", "request_id", requestId, "error", e.toString());
      error(x, requestId, 500, "INTERNAL_ERROR", "An unexpected error occurred.");
    } finally {
      Log.info("request", "request_id", requestId, "method", x.getRequestMethod(), "path", path,
          "status", status, "ms", (System.nanoTime() - start) / 1_000_000);
      x.close();
    }
  }

  private Reply route(HttpExchange x, String r) throws Exception {
    var s = x.getRequestURI().getPath().substring(1).split("/");
    var id = "([^/]+)";
    if (r.equals("GET /healthz")) return json(200, Map.of("status", "ok"));
    if (r.equals("GET /readyz")) return ready();
    if (r.equals("GET /docs")) return new Reply(200, resource("/docs.html"), "text/html; charset=utf-8");
    if (r.equals("GET /openapi.yaml")) return new Reply(200, resource("/openapi.yaml"), "application/yaml");
    var ip = x.getRemoteAddress().getAddress().getHostAddress();
    if (r.equals("POST /api/payments/webhook")) {
      limit(x, "webhook", ip, app.cfg().rateLimit() * 5);
      return json(200, payments.handle(x.getRequestHeaders().getFirst("X-Signature"), body(x)));
    }
    if (r.equals("POST /api/eval/actors")) {
      limit(x, "eval", ip, app.cfg().rateLimit());
      return json(201, eval.create(Json.parse(body(x))));
    }
    var p = principal(x);
    if (r.matches("POST /api/riders/" + id + "/location")) {
      limit(x, "ping", p.id().toString(), app.cfg().pingLimit());
      return json(200, riders.ping(p, Json.uuid(s[2]), Json.parse(body(x))));
    }
    limit(x, "api", p.id().toString(), app.cfg().rateLimit());
    if (r.equals("POST /api/orders")) {
      var c = orders.create(p, x.getRequestHeaders().getFirst("Idempotency-Key"), Json.parse(body(x)));
      if (c.replayed()) x.getResponseHeaders().set("Idempotent-Replayed", "true");
      return json(201, c.order());
    }
    if (r.matches("GET /api/orders/" + id)) return json(200, orders.get(p, Json.uuid(s[2])));
    if (r.matches("POST /api/orders/" + id + "/status"))
      return json(200, orders.changeStatus(p, Json.uuid(s[2]), Json.parse(body(x))));
    if (r.matches("GET /api/riders/" + id + "/offers")) return json(200, riders.offers(p, Json.uuid(s[2])));
    if (r.matches("POST /api/riders/" + id + "/offers/" + id + "/accept"))
      return json(200, dispatch.accept(p, Json.uuid(s[2]), Json.uuid(s[4])));
    if (r.equals("POST /api/support/ask")) {
      var b = Json.parse(body(x));
      return json(200, support.ask(p, Json.uuid(Json.text(b, "order_id", 36)), Json.text(b, "question", 500)));
    }
    if (r.equals("GET /metrics") || s[0].equals("api") && s.length > 1 && s[1].equals("admin")) {
      if (!p.is("admin")) throw ApiError.forbidden();
      if (r.equals("GET /metrics")) return new Reply(200, metrics(), "text/plain");
      if (r.equals("GET /api/admin/jobs/failed"))
        return json(200, Map.of("jobs", app.db().tx(tx -> tx.query("SELECT id,kind,ref::text AS ref,attempts,last_error FROM jobs WHERE failed ORDER BY id LIMIT 100"))));
      if (r.matches("POST /api/admin/jobs/\\d{1,18}/retry")) {
        long job = Long.parseLong(s[3]);
        if (app.db().tx(tx -> tx.exec("UPDATE jobs SET failed=false, attempts=0, run_at=now() WHERE id=? AND failed", job)) == 0)
          throw ApiError.notFound("Failed job");
        return json(200, Map.of("retried", true));
      }
    }
    throw ApiError.notFound("Route");
  }

  private Auth.Principal principal(HttpExchange x) {
    return app.auth().verify(x.getRequestHeaders().getFirst("Authorization"));
  }

  /** Fixed one-minute window in Redis. Fails open if Redis is down. */
  private void limit(HttpExchange x, String group, String who, int max) {
    long now = System.currentTimeMillis() / 1000, count;
    try {
      var key = "rl:" + group + ":" + who + ":" + now / 60;
      count = (Long) app.redis().cmd("INCR", key);
      if (count == 1) app.redis().cmd("EXPIRE", key, "120");
    } catch (IOException e) { return; }
    if (count > max) {
      x.getResponseHeaders().set("Retry-After", String.valueOf(60 - now % 60));
      throw new ApiError(429, "RATE_LIMITED", "Too many requests.");
    }
  }

  private static byte[] body(HttpExchange x) throws IOException {
    var b = x.getRequestBody().readNBytes(65_537);
    if (b.length > 65_536) throw new ApiError(413, "PAYLOAD_TOO_LARGE", "Request body is too large.");
    return b;
  }

  private static String resource(String name) throws IOException {
    try (var in = Server.class.getResourceAsStream(name)) { return new String(in.readAllBytes(), "UTF-8"); }
  }

  private Reply ready() {
    try {
      app.db().tx(tx -> tx.one("SELECT 1"));
      app.redis().cmd("PING");
      return json(200, Map.of("status", "ready"));
    } catch (Exception e) { return json(503, Map.of("status", "not_ready")); }
  }

  private String metrics() {
    return app.db().tx(tx -> {
      var m = tx.one("SELECT "
          + "(SELECT count(*) FROM orders WHERE status='READY' AND rider_id IS NULL) AS pending_ready_orders,"
          + "(SELECT count(*) FROM offers WHERE status='EXPIRED') AS offer_expirations_total,"
          + "(SELECT count(*) FROM riders WHERE last_seen > clock_timestamp() - " + app.cfg().riderStaleMs() + " * interval '1 millisecond') AS active_riders,"
          + "(SELECT COALESCE(avg(extract(epoch FROM f.first - o.ready_at)),0) FROM orders o JOIN (SELECT order_id, min(created_at) AS first FROM offers GROUP BY order_id) f ON f.order_id=o.id) AS dispatch_latency_seconds_avg,"
          + "(SELECT count(*) FROM riders r WHERE r.load > r.capacity OR r.load <> (SELECT count(*) FROM offers f WHERE f.rider_id=r.id AND f.status='PENDING') + (SELECT count(*) FROM assignments a WHERE a.rider_id=r.id AND a.active)) AS capacity_violations,"
          + "(SELECT count(*) FROM jobs WHERE failed) AS failed_jobs");
      var out = new StringBuilder();
      new TreeMap<>(m).forEach((k, v) -> out.append("tomato_").append(k).append(' ').append(v).append('\n'));
      out.append("tomato_sse_connections ").append(tracking.connections.get()).append('\n');
      return out.toString();
    });
  }

  private static void write(HttpExchange x, Reply r) throws IOException {
    var bytes = (r.body() instanceof String s ? s : Json.write(r.body())).getBytes("UTF-8");
    x.getResponseHeaders().set("Content-Type", r.type());
    x.sendResponseHeaders(r.status(), bytes.length);
    x.getResponseBody().write(bytes);
  }

  private static void error(HttpExchange x, String requestId, int status, String code, String message) {
    try { write(x, json(status, Map.of("error", Map.of("code", code, "message", message, "request_id", requestId)))); }
    catch (IOException ignored) {}
  }

  @Override public void close() {
    tracking.close();
    http.stop(2);
  }
}
