package tomato;

import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.util.*;

public final class Main {
  public static void main(String[] args) throws Exception {
    var mode = args.length > 0 ? args[0] : "api";
    var env = System.getenv();
    if (mode.equals("pay")) { pay(env, args); return; }
    var app = App.create(Config.from(env));
    switch (mode) {
      case "migrate" -> { Migrate.run(app.db(), Path.of("db")); app.close(); }
      case "token" -> {
        var role = args[1];
        var id = args.length > 2 ? Json.uuid(args[2]) : UUID.randomUUID();
        System.out.println(app.auth().issue(role, id));
        app.close();
      }
      case "api" -> {
        System.setProperty("sun.net.httpserver.nodelay", "true");
        var server = new Server(app, app.cfg().port());
        Log.info("api_started", "port", server.port());
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { server.close(); app.close(); }));
      }
      case "worker" -> {
        var worker = new Worker(app);
        Log.info("worker_started");
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { worker.close(); app.close(); }));
      }
      default -> throw new IllegalArgumentException("Use: api | worker | migrate | token <role> [uuid] | pay <orderId> <amount>");
    }
  }

  /** Mock payment provider: sends one signed payment.succeeded event. */
  private static void pay(Map<String, String> env, String[] args) throws Exception {
    var body = Json.write(Map.of("id", "evt_" + UUID.randomUUID(), "type", "payment.succeeded",
        "data", Map.of("order_id", args[1], "amount", Long.parseLong(args[2]))));
    var sig = Payments.sign(env.get("WEBHOOK_SECRET"), System.currentTimeMillis() / 1000, body.getBytes("UTF-8"));
    var res = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
            URI.create(env.getOrDefault("BASE_URL", "http://localhost:3000") + "/api/payments/webhook"))
        .header("X-Signature", sig).POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    System.out.println(res.statusCode() + " " + res.body());
  }
}
