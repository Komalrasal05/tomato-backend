package tomato;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** HS256 JWTs and HMAC helpers. */
public final class Auth {
  public record Principal(String role, UUID id) {
    boolean is(String r) { return role.equals(r); }
  }
  private static final Base64.Encoder ENC = Base64.getUrlEncoder().withoutPadding();
  private static final String HEADER = ENC.encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
  private final String secret;

  public Auth(String secret) { this.secret = secret; }

  public static byte[] hmac(String secret, byte[]... parts) {
    try {
      var m = Mac.getInstance("HmacSHA256");
      m.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
      for (var p : parts) m.update(p);
      return m.doFinal();
    } catch (Exception e) { throw new IllegalStateException(e); }
  }

  public static String sha256(String s) {
    try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))); }
    catch (Exception e) { throw new IllegalStateException(e); }
  }

  public String issue(String role, UUID id) {
    var claims = Json.write(Map.of("sub", id.toString(), "role", role, "exp", System.currentTimeMillis() / 1000 + 86_400));
    var body = HEADER + "." + ENC.encodeToString(claims.getBytes(StandardCharsets.UTF_8));
    return body + "." + ENC.encodeToString(hmac(secret, body.getBytes(StandardCharsets.UTF_8)));
  }

  public Principal verify(String authorization) {
    var fail = new ApiError(401, "UNAUTHENTICATED", "A valid Bearer token is required.");
    if (authorization == null || !authorization.startsWith("Bearer ")) throw fail;
    var p = authorization.substring(7).split("\\.");
    if (p.length != 3 || !p[0].equals(HEADER)) throw fail;
    try {
      var expected = hmac(secret, (p[0] + "." + p[1]).getBytes(StandardCharsets.UTF_8));
      if (!MessageDigest.isEqual(expected, Base64.getUrlDecoder().decode(p[2]))) throw fail;
      var c = Json.parse(Base64.getUrlDecoder().decode(p[1]));
      var role = c.path("role").asText();
      if (c.path("exp").asLong() < System.currentTimeMillis() / 1000
          || !Set.of("customer", "restaurant", "rider", "admin").contains(role)) throw fail;
      return new Principal(role, UUID.fromString(c.path("sub").asText()));
    } catch (IllegalArgumentException e) { throw fail; }
  }
}
