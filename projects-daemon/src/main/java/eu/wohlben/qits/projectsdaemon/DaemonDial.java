package eu.wohlben.qits.projectsdaemon;

import io.vertx.core.http.WebSocketClientOptions;
import io.vertx.core.http.WebSocketConnectOptions;
import java.net.URI;
import java.util.Optional;

/**
 * How this daemon dials qits, shared by the two dials it makes: the control socket ({@link
 * ControlSocket}) and every tunnel dial-back ({@link DaemonStreamTunnel}). Both go to the same
 * authority — the dial-back's is taken from the control-socket url — so they must agree on the
 * scheme, the port and the credential, and having one place say so is what keeps them agreeing.
 *
 * <p><b>{@code wss} is TLS.</b> A runner-placed project container (a front desk) reaches qits only
 * through the public edge ({@code wss://projects.qits.<domain>/…}), which serves a publicly trusted
 * certificate; a {@code ws} url is the plain in-network dial a platform-hosted container has always
 * made. Copied from qits-workspace-daemon (qits-625), which settled this first. The port defaults
 * to the scheme's own, 443 or 80, when the url names none. SNI needs nothing here: with {@code ssl} on,
 * Vert.x hands the connect host to the TLS engine as the peer host and the JDK engine sends it as
 * the server name. The certificate is checked against the JVM's (or the native image's) default
 * trust store and against that host ({@link #clientOptions}).
 */
final class DaemonDial {

  private DaemonDial() {}

  /**
   * The largest text message either dial takes, 16 MiB: the read limit qits-projects sets on its
   * own end of the control socket, and the runner toolkit's (qits-3371). Vert.x's default is 256
   * KiB, and a message over it was dropped without a word (qits-3566).
   *
   * <p>The frame size stays at Vert.x's 64 KiB default on purpose: the client splits what it sends
   * by that setting, and a larger value would send frames a host with the default refuses.
   */
  static final int MAX_MESSAGE_BYTES = 16 * 1024 * 1024;

  /**
   * A client for either dial: host verification on, the default trust store, and {@link
   * #MAX_MESSAGE_BYTES}.
   */
  static WebSocketClientOptions clientOptions() {
    return new WebSocketClientOptions().setVerifyHost(true).setMaxMessageSize(MAX_MESSAGE_BYTES);
  }

  /** Whether {@code uri} is to be dialled over TLS — its scheme is {@code wss}. */
  static boolean tls(URI uri) {
    return "wss".equalsIgnoreCase(uri.getScheme());
  }

  /** The url's own port, else the scheme's default: 443 for {@code wss}, 80 for {@code ws}. */
  static int port(URI uri) {
    return uri.getPort() != -1 ? uri.getPort() : tls(uri) ? 443 : 80;
  }

  /**
   * Connect options for {@code uri}, carrying {@code authorization} (a whole header value, e.g.
   * {@code Bearer …}) when one is present.
   */
  static WebSocketConnectOptions connectOptions(URI uri, Optional<String> authorization) {
    WebSocketConnectOptions options =
        new WebSocketConnectOptions()
            .setHost(uri.getHost())
            .setPort(port(uri))
            .setSsl(tls(uri))
            .setURI(uri.getRawPath());
    authorization.ifPresent(value -> options.addHeader("Authorization", value));
    return options;
  }
}
