package tomato;

public final class Worker implements AutoCloseable {
  private final Dispatch dispatch;
  private final long tick;
  private volatile boolean running = true;
  private final Thread thread;

  public Worker(App app) {
    dispatch = new Dispatch(app);
    tick = app.cfg().tickMs();
    thread = new Thread(this::loop, "worker");
    thread.start();
  }

  private void loop() {
    long nextSweep = 0;
    while (running) {
      try {
        if (System.currentTimeMillis() >= nextSweep) {
          nextSweep = System.currentTimeMillis() + tick * 2;
          try { dispatch.sweep(); } catch (Exception e) { Log.warn("sweep_failed", "error", e.toString()); }
        }
        for (int i = 0; i < 200 && running && dispatch.runOneJob(); i++) { }
      } catch (Exception e) { Log.warn("worker_error", "error", e.toString()); }
      try { Thread.sleep(Math.min(tick, 200)); } catch (InterruptedException e) { return; }
    }
  }

  @Override public void close() {
    running = false;
    try { thread.join(10_000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
  }
}
