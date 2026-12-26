package tomato;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** Minimal RESP client: pooled commands plus one reconnecting subscriber. */
public final class Redis implements AutoCloseable {
  private static final class Conn implements AutoCloseable {
    final Socket s = new Socket();
    final InputStream in;
    final OutputStream out;
    Conn(String host, int port, int readTimeoutMs) throws IOException {
      s.connect(new InetSocketAddress(host, port), 1000);
      s.setSoTimeout(readTimeoutMs);
      in = new BufferedInputStream(s.getInputStream());
      out = new BufferedOutputStream(s.getOutputStream());
    }
    void send(String... args) throws IOException {
      out.write(("*" + args.length + "\r\n").getBytes(StandardCharsets.UTF_8));
      for (var a : args) {
        var b = a.getBytes(StandardCharsets.UTF_8);
        out.write(("$" + b.length + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(b);
        out.write('\r'); out.write('\n');
      }
      out.flush();
    }
    private String line() throws IOException {
      var b = new ByteArrayOutputStream();
      for (int c; (c = in.read()) != '\r'; ) {
        if (c < 0) throw new EOFException();
        b.write(c);
      }
      in.read();
      return b.toString(StandardCharsets.UTF_8);
    }
    Object read() throws IOException {
      int type = in.read();
      if (type < 0) throw new EOFException();
      var l = line();
      switch (type) {
        case '+': return l;
        case ':': return Long.parseLong(l);
        case '-': throw new IOException("Redis: " + l);
        case '$': {
          int n = Integer.parseInt(l);
          if (n < 0) return null;
          var b = in.readNBytes(n);
          in.readNBytes(2);
          return new String(b, StandardCharsets.UTF_8);
        }
        default: {
          int n = Integer.parseInt(l);
          var list = new ArrayList<>();
          for (int i = 0; i < n; i++) list.add(read());
          return list;
        }
      }
    }
    @Override public void close() { try { s.close(); } catch (IOException ignored) {} }
  }

  private final String host;
  private final int port;
  private final BlockingQueue<Conn> idle = new ArrayBlockingQueue<>(16);
  private volatile boolean closed;
  private volatile Conn subscription;

  public Redis(Config c) { host = c.redisHost(); port = c.redisPort(); }

  public Object cmd(String... args) throws IOException {
    var c = idle.poll();
    if (c != null) {
      try { return run(c, args); } catch (IOException stale) { /* retry once on a fresh socket */ }
    }
    return run(new Conn(host, port, 2000), args);
  }

  private Object run(Conn c, String... args) throws IOException {
    try {
      c.send(args);
      var r = c.read();
      if (!idle.offer(c)) c.close();
      return r;
    } catch (IOException e) { c.close(); throw e; }
  }

  public void subscribe(String channel, Consumer<String> handler) {
    Thread.ofVirtual().start(() -> {
      while (!closed) {
        try (var c = new Conn(host, port, 0)) {
          subscription = c;
          c.send("SUBSCRIBE", channel);
          while (!closed) {
            if (c.read() instanceof List<?> m && "message".equals(m.get(0))) handler.accept((String) m.get(2));
          }
        } catch (Exception e) {
          if (closed) return;
          Log.warn("redis_subscriber_reconnect", "error", e.getMessage());
          try { Thread.sleep(1000); } catch (InterruptedException ie) { return; }
        }
      }
    });
  }

  @Override public void close() {
    closed = true;
    if (subscription != null) subscription.close();
    idle.forEach(Conn::close);
  }
}
