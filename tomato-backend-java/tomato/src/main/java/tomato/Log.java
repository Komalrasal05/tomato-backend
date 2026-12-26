package tomato;

import java.time.Instant;
import java.util.LinkedHashMap;

/** One JSON object per line. */
public final class Log {
  public static void info(String event, Object... kv) { write("info", event, kv); }
  public static void warn(String event, Object... kv) { write("warn", event, kv); }
  private static void write(String level, String event, Object... kv) {
    var m = new LinkedHashMap<String, Object>();
    m.put("ts", Instant.now().toString());
    m.put("level", level);
    m.put("event", event);
    for (int i = 0; i + 1 < kv.length; i += 2) m.put(String.valueOf(kv[i]), String.valueOf(kv[i + 1]));
    System.out.println(Json.write(m));
  }
}
