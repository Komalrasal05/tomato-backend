package tomato;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Signed webhook verification, idempotent processing, and the mock provider's signer. */
public final class Payments {
  private final App app;
  public Payments(App app) { this.app = app; }

  public static String sign(String secret, long t, byte[] body) {
    return "t=" + t + ",v1=" + HexFormat.of().formatHex(Auth.hmac(secret, (t + ".").getBytes(StandardCharsets.UTF_8), body));
  }

  void verify(String header, byte[] raw) {
    var bad = new ApiError(401, "INVALID_SIGNATURE", "Missing or invalid X-Signature.");
    var m = header == null ? null : java.util.regex.Pattern.compile("t=(\\d{1,12}),v1=([0-9a-fA-F]{64})").matcher(header);
    if (m == null || !m.matches()) throw bad;
    var expected = Auth.hmac(app.cfg().webhookSecret(), (m.group(1) + ".").getBytes(StandardCharsets.UTF_8), raw);
    if (!MessageDigest.isEqual(expected, HexFormat.of().parseHex(m.group(2)))) throw bad;
    if (Math.abs(System.currentTimeMillis() / 1000 - Long.parseLong(m.group(1))) > app.cfg().webhookToleranceS())
      throw new ApiError(401, "STALE_SIGNATURE", "Signature timestamp is outside the tolerance.");
  }

  public Map<String, Object> handle(String signature, byte[] raw) {
    verify(signature, raw);
    var body = Json.parse(raw);
    var eventId = Json.text(body, "id", 200);
    var type = Json.text(body, "type", 100);
    if (!(body.get("data") instanceof com.fasterxml.jackson.databind.node.ObjectNode data))
      throw ApiError.invalid("data must be an object.");
    boolean success = type.equals("payment.succeeded");
    UUID orderId = success ? Json.uuid(Json.text(data, "order_id", 36)) : null;
    long amount = success ? Json.integer(data, "amount", 1, 100_000_000_000L) : 0;
    var hash = Auth.sha256(Json.canonical(body));

    return app.db().tx(tx -> {
      // Claims the event id; concurrent duplicates wait here. A rollback frees the id for redelivery.
      if (tx.exec("INSERT INTO payment_events(id,type,body_hash,order_id,outcome) VALUES (?,?,?,?::uuid,'processing') ON CONFLICT DO NOTHING",
          eventId, type, hash, orderId) == 0) {
        var prior = tx.one("SELECT body_hash,outcome FROM payment_events WHERE id=?", eventId);
        if (!prior.str("body_hash").equals(hash))
          throw ApiError.conflict("EVENT_ID_REUSED", "Event id was already used with a different payload.");
        return Map.<String, Object>of("received", true, "duplicate", true, "outcome", prior.str("outcome"));
      }
      String outcome = "ignored_unsupported_type";
      if (success) {
        var o = Orders.load(tx, orderId, true);
        if (o.num("total") != amount) throw new ApiError(422, "AMOUNT_MISMATCH", "Paid amount does not match the order total.");
        if (o.str("status").equals("CANCELLED")) outcome = "ignored_cancelled_refund_required";
        else if (o.get("paid_at") != null) outcome = "ignored_already_paid";
        else {
          tx.exec("UPDATE orders SET paid_at=now() WHERE id=?", orderId);
          app.signal(tx, orderId, "status");
          outcome = "paid";
        }
      }
      tx.exec("UPDATE payment_events SET outcome=? WHERE id=?", outcome, eventId);
      return Map.<String, Object>of("received", true, "duplicate", false, "outcome", outcome);
    });
  }
}
