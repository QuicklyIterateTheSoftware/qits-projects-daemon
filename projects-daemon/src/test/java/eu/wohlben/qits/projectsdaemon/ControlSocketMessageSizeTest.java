package eu.wohlben.qits.projectsdaemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.projectsdaemon.protocol.DaemonCodec;
import eu.wohlben.qits.projectsdaemon.protocol.SessionCredentials;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.ServerWebSocket;
import io.vertx.core.json.JsonObject;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Large messages from qits-projects (qits-3566, after the runner's qits-3371). Vert.x's default
 * client takes at most 256 KiB, dropped a larger message, kept the connection and logged only at
 * DEBUG. A real local server stands in for the host, splitting its messages into frames as Vert.x
 * does, and sends a {@code sessionCredentials} frame whose token is as large as the message should
 * be: the daemon's credential store holding it is the proof the message arrived whole.
 *
 * <p>Driven through {@link ControlSocket#dialHome()}, which leaves out the provisioning, hooks and
 * tunnel {@code start()} also wires.
 */
class ControlSocketMessageSizeTest {

  private Vertx vertx;
  private Context ctx;
  private ControlSocket daemon;
  private final List<ServerWebSocket> sessions = new CopyOnWriteArrayList<>();
  private final List<String> warnings = new CopyOnWriteArrayList<>();
  private final Handler warningLines =
      new Handler() {
        @Override
        public void publish(LogRecord record) {
          String line = formatted(record);
          if (record.getLevel().intValue() >= Level.WARNING.intValue()
              && line.contains("failed to receive")) {
            warnings.add(line);
          }
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
      };

  @BeforeEach
  void dial() throws Exception {
    java.util.logging.Logger.getLogger(ControlSocket.class.getName()).addHandler(warningLines);
    vertx = Vertx.vertx();
    ctx = vertx.getOrCreateContext();
    HttpServer host = vertx.createHttpServer().webSocketHandler(sessions::add);
    await(host.listen(0, "127.0.0.1"));

    daemon = new ControlSocket();
    daemon.vertx = vertx;
    daemon.url = Optional.of("ws://127.0.0.1:" + host.actualPort() + "/projects/daemon/qits-3566");
    daemon.token = Optional.empty();
    daemon.buildVersionConfig = Optional.empty();
    daemon.buildTimeConfig = Optional.empty();
    daemon.maxBackoffMs = 100;
    daemon.sessionCredentials.openWindow(Duration.ZERO);
    ctx.runOnContext(v -> daemon.dialHome());
    awaitTrue(() -> sessions.size() == 1);
  }

  @AfterEach
  void tearDown() throws Exception {
    java.util.logging.Logger.getLogger(ControlSocket.class.getName()).removeHandler(warningLines);
    await(vertx.close());
  }

  @Test
  void messagesOf300KbAnd2MbArriveIntactOnTheSameConnection() throws Exception {
    String mid = "a".repeat(300 * 1024);
    String big = "b".repeat(2 * 1024 * 1024);

    send(sessions.get(0), "mid", mid);
    awaitTrue(() -> token("mid").equals(mid));
    send(sessions.get(0), "big", big);
    awaitTrue(() -> token("big").equals(big));
    assertEquals(1, sessions.size(), "the connection was kept");
    assertEquals(List.of(), warnings);
  }

  @Test
  void aMessageOverTheLimitIsWarnedAndTheSocketReconnectsAndKeepsWorking() throws Exception {
    String tooBig = "c".repeat(DaemonDial.MAX_MESSAGE_BYTES);

    send(sessions.get(0), "tooBig", tooBig);

    awaitTrue(() -> sessions.size() == 2);
    awaitTrue(() -> sessions.get(0).isClosed());
    assertEquals(1, warnings.size(), warnings::toString);
    String line = warnings.get(0);
    assertTrue(line.contains("the message limit is " + DaemonDial.MAX_MESSAGE_BYTES), line);
    assertTrue(line.contains("closing it to reconnect"), line);

    send(sessions.get(1), "small", "small");
    awaitTrue(() -> token("small").equals("small"));
    assertEquals("", token("tooBig"));
  }

  /** The token the daemon holds for {@code key}, or empty. */
  private String token(String key) {
    return daemon.sessionCredentials.find(key).map(SessionCredentials.Credential::token).orElse("");
  }

  /**
   * A {@code sessionCredentials} frame naming only {@code key}, as large as its token. A write cut
   * short is fine.
   */
  private static void send(ServerWebSocket session, String key, String token) throws Exception {
    SessionCredentials frame =
        new SessionCredentials(List.of(new SessionCredentials.Credential(key, token, "subject")));
    String json = new JsonObject(DaemonCodec.encode(frame)).encode();
    session
        .writeTextMessage(json)
        .otherwiseEmpty()
        .toCompletionStage()
        .toCompletableFuture()
        .get(10, TimeUnit.SECONDS);
  }

  private static String formatted(LogRecord record) {
    return record instanceof org.jboss.logmanager.ExtLogRecord ext
        ? ext.getFormattedMessage()
        : record.getMessage();
  }

  private static void awaitTrue(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
    while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }
    assertTrue(condition.getAsBoolean(), "the condition never held");
  }

  private static <T> T await(Future<T> future) throws Exception {
    return future.toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
  }
}
