package tomato;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;

/** JSON plus strict input validation. */
public final class Json {
  public static final ObjectMapper M = new ObjectMapper()
      .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

  public static String write(Object o) {
    try { return M.writeValueAsString(o); } catch (Exception e) { throw new IllegalStateException(e); }
  }
  public static ObjectNode parse(byte[] b) {
    try {
      if (M.readTree(b) instanceof ObjectNode o) return o;
    } catch (Exception ignored) {}
    throw ApiError.invalid("Request body must be a JSON object.");
  }
  /** Key-order independent form, used to compare idempotent retries. */
  public static String canonical(JsonNode n) {
    try { return write(M.treeToValue(n, Object.class)); } catch (Exception e) { throw new IllegalStateException(e); }
  }
  public static String text(JsonNode o, String f, int max) {
    var v = o.get(f);
    if (v == null || !v.isTextual() || v.asText().isBlank() || v.asText().length() > max)
      throw ApiError.invalid(f + " must be a non-empty string of at most " + max + " characters.");
    return v.asText();
  }
  public static long integer(JsonNode o, String f, long min, long max) {
    var v = o.get(f);
    if (v == null || !v.isIntegralNumber() || !v.canConvertToLong() || v.asLong() < min || v.asLong() > max)
      throw ApiError.invalid(f + " must be an integer between " + min + " and " + max + ".");
    return v.asLong();
  }
  public static double coordinate(JsonNode o, String f, double limit) {
    var v = o == null ? null : o.get(f);
    if (v == null || !v.isNumber() || !Double.isFinite(v.asDouble()) || Math.abs(v.asDouble()) > limit)
      throw ApiError.invalid(f + " must be a number between -" + limit + " and " + limit + ".");
    return v.asDouble();
  }
  public static UUID uuid(String s) {
    if (s == null || !s.matches("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"))
      throw ApiError.invalid("Identifier must be a UUID.");
    return UUID.fromString(s);
  }
}
