package tomato;

import java.util.Map;

/** All settings come from environment variables and are validated at startup. */
public record Config(
    int port, String dbUrl, String dbUser, String dbPassword, int dbPool,
    String redisHost, int redisPort, String jwtSecret, String webhookSecret, long webhookToleranceS,
    boolean evalActors, double radiusKm, long offerTtlMs, long riderStaleMs, long tickMs,
    long reofferCooldownMs, long retryBaseMs, long retryMaxMs, double speedKmh, long prepMs,
    double batchPickupKm, double batchDropKm, int maxBatch, double surgeWeight,
    int rateLimit, int pingLimit, String anthropicKey, String llmModel) {

  public static Config from(Map<String, String> e) {
    var c = new Config(
        (int) num(e, "PORT", 3000), req(e, "DATABASE_URL"), req(e, "DATABASE_USER"), e.getOrDefault("DATABASE_PASSWORD", ""),
        (int) num(e, "DB_POOL", 20), e.getOrDefault("REDIS_HOST", "localhost"), (int) num(e, "REDIS_PORT", 6379),
        req(e, "JWT_SECRET"), req(e, "WEBHOOK_SECRET"), (long) num(e, "WEBHOOK_TOLERANCE_S", 300),
        "true".equalsIgnoreCase(e.get("ENABLE_EVAL_ACTORS")), num(e, "DISPATCH_RADIUS_KM", 5),
        (long) num(e, "OFFER_TTL_MS", 30_000), (long) num(e, "RIDER_STALE_MS", 60_000), (long) num(e, "WORKER_TICK_MS", 500),
        (long) num(e, "REOFFER_COOLDOWN_MS", 120_000), (long) num(e, "RETRY_BASE_MS", 2_000), (long) num(e, "RETRY_MAX_MS", 30_000),
        num(e, "SPEED_KMH", 20), (long) num(e, "PREP_MS", 900_000),
        num(e, "BATCH_PICKUP_KM", 2), num(e, "BATCH_DROP_KM", 4), (int) num(e, "MAX_BATCH", 2), num(e, "SURGE_WEIGHT", 0),
        (int) num(e, "RATE_LIMIT_PER_MIN", 1200), (int) num(e, "PING_LIMIT_PER_MIN", 240),
        e.getOrDefault("ANTHROPIC_API_KEY", ""), e.getOrDefault("LLM_MODEL", ""));
    if (c.jwtSecret.length() < 32) throw new IllegalStateException("JWT_SECRET must be at least 32 characters");
    if (c.offerTtlMs <= 0 || c.radiusKm <= 0 || c.speedKmh <= 0 || c.dbPool < 2 || c.tickMs <= 0)
      throw new IllegalStateException("Invalid numeric configuration");
    return c;
  }

  private static String req(Map<String, String> e, String k) {
    var v = e.get(k);
    if (v == null || v.isBlank()) throw new IllegalStateException("Missing environment variable " + k);
    return v;
  }

  private static double num(Map<String, String> e, String k, double d) {
    var v = e.get(k);
    if (v == null || v.isBlank()) return d;
    double n = Double.parseDouble(v);
    if (!Double.isFinite(n) || n < 0) throw new IllegalStateException("Invalid value for " + k);
    return n;
  }
}
