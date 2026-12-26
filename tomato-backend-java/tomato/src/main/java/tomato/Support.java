package tomato;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.function.Supplier;

/**
 * Support with read-only tools bound to one authorised order. The model only chooses which tools to call;
 * the answer text is rendered from tool results, so it cannot invent order facts.
 */
public final class Support {
  private final App app;
  private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
  private static final Map<String, String> TOOLS = new LinkedHashMap<>();
  static {
    TOOLS.put("get_order_state", "Order status, payment state and whether the restaurant accepted it");
    TOOLS.put("get_assignment", "Whether a rider has been assigned");
    TOOLS.put("get_rider_location", "Latest known rider location");
    TOOLS.put("get_eta", "Estimated time of arrival");
    TOOLS.put("get_delay_info", "Why the order may be late, with evidence");
  }

  public Support(App app) { this.app = app; }

  public Map<String, Object> ask(Auth.Principal p, UUID orderId, String question) {
    // One consistent, authorised view of the order.
    var data = app.db().tx(tx -> {
      var o = Orders.load(tx, orderId, false);
      Orders.authorizeRead(p, o);
      var snap = Tracking.snapshot(app.cfg(), tx, o);
      var tools = new LinkedHashMap<String, Supplier<Map<String, Object>>>();
      var state = new LinkedHashMap<String, Object>();
      state.put("status", o.str("status"));
      state.put("paid", o.get("paid_at") != null);
      state.put("restaurant_accepted", o.get("accepted_at") != null);
      var assignment = new LinkedHashMap<String, Object>();
      assignment.put("rider_id", o.str("rider_id"));
      var location = new LinkedHashMap<String, Object>();
      location.put("location", snap.get("rider_location"));
      var eta = new LinkedHashMap<String, Object>();
      eta.put("eta_seconds", snap.get("eta_seconds"));
      eta.put("eta_basis", snap.get("eta_basis"));
      var delay = delay(o, snap);
      tools.put("get_order_state", () -> state);
      tools.put("get_assignment", () -> assignment);
      tools.put("get_rider_location", () -> location);
      tools.put("get_eta", () -> eta);
      tools.put("get_delay_info", () -> delay);
      return tools;
    });

    var chosen = chooseWithModel(question);
    boolean usedModel = !chosen.isEmpty();
    if (!usedModel) chosen = chooseByKeywords(question);
    chosen.add("get_order_state");

    var evidence = new LinkedHashMap<String, Object>();
    var answer = new StringBuilder();
    for (var name : TOOLS.keySet()) {
      if (!chosen.contains(name)) continue;
      var r = data.get(name).get();
      evidence.put(name, r);
      answer.append(render(name, r)).append(' ');
    }
    return Map.of("answer", answer.toString().trim(), "mode", usedModel ? "llm_tool_selection" : "fallback", "evidence", evidence);
  }

  private Map<String, Object> delay(Db.Row o, Map<String, Object> snap) {
    var cfg = app.cfg();
    long now = System.currentTimeMillis();
    var m = new LinkedHashMap<String, Object>();
    var status = o.str("status");
    String category = "NONE";
    if (status.equals("ACCEPTED") && now - o.millis("accepted_at") > cfg.prepMs()) {
      category = "RESTAURANT_PREPARATION_DELAY";
      m.put("seconds_since_accepted", (now - o.millis("accepted_at")) / 1000);
    } else if (status.equals("READY") && o.get("rider_id") == null && now - o.millis("ready_at") > 60_000) {
      category = "WAITING_FOR_RIDER";
      m.put("seconds_since_ready", (now - o.millis("ready_at")) / 1000);
    } else if (Boolean.TRUE.equals(snap.get("rider_offline"))) {
      category = "RIDER_LOCATION_STALE";
    } else if (status.equals("PICKED_UP") && o.get("eta_at_pickup_s") == null) {
      category = "INSUFFICIENT_DATA";
    } else if (status.equals("PICKED_UP") && now - o.millis("picked_up_at") > o.num("eta_at_pickup_s") * 1000 + 120_000) {
      category = "DELIVERY_OVERDUE";
      m.put("estimated_seconds_at_pickup", o.num("eta_at_pickup_s"));
      m.put("seconds_since_pickup", (now - o.millis("picked_up_at")) / 1000);
    } else if (status.equals("PLACED")) {
      category = "INSUFFICIENT_DATA";
    }
    m.put("category", category);
    return m;
  }

  private static String render(String tool, Map<String, Object> r) {
    return switch (tool) {
      case "get_order_state" -> "Your order is " + r.get("status") + "; payment is "
          + (Boolean.TRUE.equals(r.get("paid")) ? "confirmed" : "not confirmed") + "; the restaurant "
          + (Boolean.TRUE.equals(r.get("restaurant_accepted")) ? "has accepted it." : "has not accepted it.");
      case "get_assignment" -> r.get("rider_id") == null ? "No rider is assigned." : "A rider is assigned.";
      case "get_rider_location" -> r.get("location") instanceof Map<?, ?> l
          ? "Rider last reported at " + l.get("lat") + ", " + l.get("lng") + " (" + l.get("last_seen") + ")"
              + (Boolean.TRUE.equals(l.get("stale")) ? ", which is stale." : ".")
          : "Rider location is not available.";
      case "get_eta" -> r.get("eta_seconds") == null ? "I don't have enough information for an arrival time."
          : "Estimated arrival in about " + Math.max(1, Math.round((Long) r.get("eta_seconds") / 60.0)) + " minutes (distance-based estimate).";
      default -> switch ((String) r.get("category")) {
        case "RESTAURANT_PREPARATION_DELAY" -> "Restaurant preparation is taking longer than expected.";
        case "WAITING_FOR_RIDER" -> "The order is ready and waiting for a rider.";
        case "RIDER_LOCATION_STALE" -> "The rider's location has not updated recently.";
        case "DELIVERY_OVERDUE" -> "Delivery is taking longer than estimated.";
        case "INSUFFICIENT_DATA" -> "There is not enough data to determine a delay reason.";
        default -> "No delay is recorded.";
      };
    };
  }

  private static Set<String> chooseByKeywords(String q) {
    var s = q.toLowerCase(Locale.ROOT);
    var out = new HashSet<String>();
    if (s.contains("where")) out.addAll(List.of("get_assignment", "get_rider_location", "get_eta"));
    if (s.matches("(?s).*\\b(late|delay|delayed|why)\\b.*")) out.addAll(List.of("get_delay_info", "get_eta"));
    if (s.matches("(?s).*\\b(rider|driver|assigned)\\b.*")) out.add("get_assignment");
    if (s.matches("(?s).*\\b(when|arrive|eta|long)\\b.*")) out.add("get_eta");
    if (s.matches("(?s).*\\b(restaurant|accepted|status|paid|payment)\\b.*")) out.add("get_order_state");
    if (out.isEmpty()) out.addAll(TOOLS.keySet()); // ambiguous: report everything known
    return out;
  }

  private Set<String> chooseWithModel(String question) {
    var out = new HashSet<String>();
    var cfg = app.cfg();
    if (cfg.anthropicKey().isBlank() || cfg.llmModel().isBlank()) return out;
    try {
      var tools = TOOLS.entrySet().stream().map(e -> Map.of("name", e.getKey(), "description", e.getValue(),
          "input_schema", Map.of("type", "object", "properties", Map.of()))).toList();
      var body = Map.of("model", cfg.llmModel(), "max_tokens", 500, "tools", tools, "tool_choice", Map.of("type", "any"),
          "system", "Call every tool needed to answer the delivery question about the current order.",
          "messages", List.of(Map.of("role", "user", "content", question)));
      var res = http.send(HttpRequest.newBuilder(URI.create("https://api.anthropic.com/v1/messages"))
          .timeout(Duration.ofSeconds(8)).header("x-api-key", cfg.anthropicKey()).header("anthropic-version", "2023-06-01")
          .header("content-type", "application/json").POST(HttpRequest.BodyPublishers.ofString(Json.write(body))).build(),
          HttpResponse.BodyHandlers.ofString());
      if (res.statusCode() != 200) throw new IllegalStateException("status " + res.statusCode());
      for (var block : Json.M.readTree(res.body()).path("content"))
        if (block.path("type").asText().equals("tool_use") && TOOLS.containsKey(block.path("name").asText()))
          out.add(block.path("name").asText());
    } catch (Exception e) {
      Log.warn("llm_unavailable", "error", e.getMessage());
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
    }
    return out;
  }
}
