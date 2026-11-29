package eu.wohlben.qits.projectsdaemon;

import eu.wohlben.qits.agents.AgentDefaults;
import eu.wohlben.qits.agents.AgentLaunchRequest;
import eu.wohlben.qits.agents.AgentLaunchService;
import eu.wohlben.qits.agents.AgentNotSignedInException;
import eu.wohlben.qits.agents.AgentSessionQueryService;
import eu.wohlben.qits.agents.AgentType;
import eu.wohlben.qits.agents.HarnessCapabilities;
import eu.wohlben.qits.commands.CheckoutUnavailableException;
import eu.wohlben.qits.commands.CommandNotFoundException;
import eu.wohlben.qits.commands.CommandRegistry;
import eu.wohlben.qits.commands.CommandService;
import eu.wohlben.qits.commands.CommandStatus;
import eu.wohlben.qits.commands.InvalidCommandRequestException;
import eu.wohlben.qits.commands.LogChannel;
import eu.wohlben.qits.commands.LogSeverity;
import eu.wohlben.qits.projectsdaemon.protocol.NamedAgents;
import eu.wohlben.qits.projectsdaemon.protocol.SessionCredentials;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.json.JsonObject;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Function;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The daemon's API over the container it owns: the commands surface (list, launch, log, terminate)
 * and the coding-agent surface (launch, available harnesses, session lineage), plus the two
 * interactive websockets {@link CommandSockets} serves.
 *
 * <pre>
 *   GET  /commands[?status=]           the command list
 *   POST /commands                     launch a declared action
 *   GET  /commands/actions             what this container declares
 *   GET  /commands/{id}                one command
 *   GET  /commands/{id}/log            its captured output
 *   POST /commands/{id}/terminate      end it
 *   GET  /agents/available             the harnesses, and the default
 *   POST /agents                       launch a coding agent
 *   POST /agents/sign-in               open a harness's sign-in terminal
 *   GET  /agent-sessions               the session lineage tree
 *   POST /front-desk/prompt            type a turn into the kept front desk, or queue it
 *   GET  /front-desk/last-answer       the kept front desk's latest answer
 *   POST /front-desk/turn              whether a turn carrying a marker reached the desk's transcript
 *   POST /front-desk/submit            write one lone Enter into the kept front desk
 *   GET  /named-agents                 the named agents the sessions frame names, and their state
 *   POST /named-agents/{name}/prompt   type a turn into a named agent, or queue it
 *   GET  /named-agents/{name}/last-answer   a named agent's latest answer
 *   WS   /terminal/commands/{id}       the interactive terminal
 *   WS   /chat/commands/{id}           the chat transport
 * </pre>
 *
 * <p>A raw {@code vertx-core} {@link HttpServer}, exactly like {@link HookWebhook} and for the same
 * reason: the module carries {@code quarkus-vertx} only — no {@code quarkus-rest}, no {@code
 * quarkus-vertx-http}, no JAX-RS — so the native image stays lean and needs nothing registered.
 * Bodies are hand-built {@code JsonObject}s ({@link ProjectsJson}), because there is no Jackson
 * here either. No handler is allowed to throw into the event loop, so the dispatch is wrapped
 * whole.
 *
 * <h2>Why this is loopback-bound</h2>
 *
 * <p>This server binds {@code 127.0.0.1} and has no address on the shared docker network at all.
 * Its client is {@link DaemonStreamTunnel}, which dials <em>out</em> when qits asks for a stream
 * over the control socket and pipes that connection here. A peer agent container's connection is
 * refused by the network stack rather than by a token check — a boundary the topology has rather
 * than one a comment claims.
 *
 * <h2>Security</h2>
 *
 * <p>The threat model that shaped this surface: it drives processes over an <em>untrusted</em>
 * cloned repository, so an unauthenticated port would let whoever could reach it run code in this
 * container.
 *
 * <p><b>The bearer stays, and it is not the boundary.</b> Loopback is what makes this unreachable
 * from off-container; the token is defence in depth behind it, and it costs nothing to keep. This
 * is peer authentication (qits is calling), never user authentication: the daemon has no idea who
 * the user is and never will.
 *
 * <p>So the API requires a shared secret, {@code qits.projects-daemon.api-token} (injected as
 * {@code QITS_PROJECTS_DAEMON_API_TOKEN}), presented as {@code Authorization: Bearer <token>}.
 * Compared with {@link MessageDigest#isEqual} so a mismatch costs the same time whatever the
 * prefix, and never logged or echoed. <b>No child of this daemon holds it</b> ({@link
 * DaemonSecrets}, qits-1482): a session that could present it could attach to another session's
 * terminal and type there, so it is scrubbed from every spawn, and this class is its only reader.
 *
 * <p><b>Whose credential a launch runs on.</b> {@code POST /agents} is a person at the desk panel,
 * so it runs on the {@code desk-agents} session credential ({@link SessionCredentialStore}) — a
 * desk-session token, never the desk's delivery rights — whatever surface it names; with none
 * issued it answers 503 and launches nothing. Before qits sent any credential it runs on the
 * container's own token, never on {@code QITS_DELIVERY_TOKEN}.
 *
 * <p><b>Absent token ⇒ the server does not bind at all</b>, with a warning. Fail-closed rather than
 * fail-open is the deliberate choice: an omitted env is indistinguishable from a misconfiguration,
 * and the failure modes are not symmetric — refusing to bind costs qits a connection error, while
 * serving anonymously would publish a shell in the container with nothing in the logs to say so.
 * The daemon itself stays alive either way; nothing here may take the container down.
 *
 * <p>Everything past the token check carries no cookies, no CORS headers and no {@code
 * Access-Control-Allow-*} — a browser is not a client of this port, and the bearer scheme is not
 * ambient authority, so there is no CSRF surface to open. {@code X-Content-Type-Options: nosniff}
 * is set because the bodies embed repository-controlled text.
 */
@ApplicationScoped
public class ProjectsApi {

  private static final Logger LOG = Logger.getLogger(ProjectsApi.class);

  /**
   * The commands surface. It carries no {@code {projectId}} prefix: the daemon serves exactly one
   * project, so the segment would be a constant the caller has to get right. {@link CommandJson}
   * puts the identity back into the response bodies.
   */
  static final String COMMANDS_PATH = "/commands";

  /** {@code GET /commands/actions} — what this container declares. */
  static final String COMMAND_ACTIONS_PATH = "/commands/actions";

  /** The coding-agent surface. Prefix-free like {@link #COMMANDS_PATH}, for the same reason. */
  static final String AGENTS_PATH = "/agents";

  static final String AGENTS_AVAILABLE_PATH = "/agents/available";

  /**
   * {@code POST /agents/sign-in} — the sign-in terminal, opened deliberately.
   *
   * <p><b>The door had to be built, because the substitution that used to open it is gone.</b> A
   * login terminal only ever appeared here as a swap: an unauthenticated launch quietly returned
   * {@code launchLogin}'s bare REPL instead of the session that was asked for, and the caller
   * redirected you to it. The library refuses that launch now (see {@link
   * AgentNotSignedInException}), so without this route the terminal is unreachable and an estate
   * nobody has signed in on cannot be signed in at all.
   */
  static final String AGENTS_SIGN_IN_PATH = "/agents/sign-in";

  static final String AGENT_SESSIONS_PATH = "/agent-sessions";

  /** {@code POST /front-desk/prompt} — a turn for the kept front desk ({@link FrontDeskInbox}). */
  static final String FRONT_DESK_PROMPT_PATH = "/front-desk/prompt";

  /** {@code GET /front-desk/last-answer} — what the kept front desk answered last. */
  static final String FRONT_DESK_LAST_ANSWER_PATH = "/front-desk/last-answer";

  /**
   * {@code POST /front-desk/turn} {@code {"marker", "commandId"?}} — whether a turn carrying the
   * marker reached the transcript (qits-2839): qits calls a desk trigger delivered only then.
   */
  static final String FRONT_DESK_TURN_PATH = "/front-desk/turn";

  /** {@code POST /front-desk/submit} — one lone Enter into the kept front desk (qits-2839). */
  static final String FRONT_DESK_SUBMIT_PATH = "/front-desk/submit";

  /**
   * {@code GET /named-agents} — every named agent the current {@code sessions} frame names
   * (qits-2154, {@link NamedAgentHost}); {@code /named-agents/{name}/prompt} and {@code
   * /named-agents/{name}/last-answer} are the desk's two routes for one of them.
   */
  static final String NAMED_AGENTS_PATH = "/named-agents";

  static final String NAMED_AGENT_PROMPT_SUFFIX = "/prompt";

  static final String NAMED_AGENT_LAST_ANSWER_SUFFIX = "/last-answer";

  private static final String BEARER = "Bearer ";

  @Inject Vertx vertx;

  // The port qits reaches this daemon's API on, through the reverse tunnel. Distinct from
  // hooks-port: they are different surfaces with different callers, and collapsing them onto one
  // listener would put the unauthenticated hook endpoint behind the tunnel too.
  @ConfigProperty(name = "qits.projects-daemon.api-port", defaultValue = "13338")
  int apiPort;

  // Loopback: the only client that reaches this server shares the container's network namespace.
  // Configurable, but there is no deployment shape that wants it wider — see the class javadoc.
  @ConfigProperty(name = "qits.projects-daemon.api-bind-address", defaultValue = "127.0.0.1")
  String apiBindAddress;

  /**
   * The public base this API is addressed at, injected by qits-projects as {@code
   * /projects/container/{projectId}}. Empty when nothing fronts the daemon, which is what every
   * direct caller (a test, a loopback probe) gets.
   *
   * <p><b>Told, never derived.</b> The proxy in front of this daemon forwards the caller's path
   * untouched — deliberately, because a hop that rewrites a path leaves the two ends disagreeing
   * about the daemon's own address, and that disagreement surfaces far from the rewrite. So the
   * daemon is configured with the part of the path that is its address rather than guessing at one:
   * no leading segment is stripped by shape, no prefix is matched by pattern. It is the same
   * property the control-socket url has — handed over whole, dialled verbatim, never parsed.
   *
   * <p>The routes below stay written as the paths they are, {@code /commands} and not {@code
   * <base>/commands}: the base is where this server is mounted, not part of what it serves, so
   * exactly one place — {@link #route} — knows about it.
   *
   * <p>{@code Optional<String>} rather than a {@code defaultValue = ""}: SmallRye reads an empty
   * default as <em>no value</em> and then fails to resolve a plain {@code String} when nothing is
   * injected. A daemon with no base is the normal case, so that spelling would make the binary die
   * on startup — and nothing in the suite would see it, because these tests construct {@code
   * ProjectsApi} directly and never resolve config at all.
   */
  @ConfigProperty(name = "qits.projects-daemon.api-base-path")
  Optional<String> apiBasePath;

  /** {@link #apiBasePath}, normalized: no trailing slash, empty when nothing fronts the daemon. */
  private String basePath = "";

  // The shared secret every request must present. Optional<> for the same SmallRye reason as the
  // identity knobs. Blank or absent ⇒ the server never binds; see the class javadoc.
  @ConfigProperty(name = "qits.projects-daemon.api-token")
  Optional<String> apiTokenConfig;

  /**
   * Off-event-loop pool for the handlers: launching and terminating processes blocks, and a
   * blocking call on the event loop would stall the socket writes and the hook webhook with it. One
   * thread per in-flight request, mirroring {@link ControlSocket}'s worker pool.
   */
  private final ExecutorService workers =
      Executors.newCachedThreadPool(
          runnable -> {
            Thread thread = new Thread(runnable, "projects-daemon-api");
            thread.setDaemon(true);
            return thread;
          });

  private volatile HttpServer server;
  private volatile String token;

  /**
   * The commands capability. Null until wired, in which case every {@code /commands} route answers
   * 503 rather than NPEing into the event loop.
   */
  private volatile CommandService commands;

  private volatile CommandRegistry registry;
  private volatile ProjectContext projectContext;

  /** The agent capability, wired alongside commands; null until then — every route answers 503. */
  private volatile AgentLaunchService agentLaunch;

  private volatile AgentSessionQueryService agentSessions;
  private volatile AgentDefaults agentDefaults;

  /**
   * What the harnesses in this container's image can be configured with, probed once at boot by
   * {@link ControlSocket} and held. Empty for a daemon that took no report — the absent case the
   * host reads as "nothing to record", never a failure.
   */
  private volatile List<HarnessCapabilities> agentCapabilities = List.of();

  /** The image build this container runs, when it was told one; blank when it was not. */
  private volatile String imageVersion = "";

  /** Who took the report — this container, named for the project it serves. */
  private volatile String reportedBy = "";

  /**
   * The credentials a person's launch runs on: the {@code desk-agents} key's (qits-1482). Until
   * {@link #wireSessions} a store with no own token, so a test that never wires one launches with
   * {@code QITS_TOKEN} removed rather than inherited.
   */
  private volatile SessionCredentialStore sessionCredentials =
      SessionCredentialStore.withoutOwnToken();

  /**
   * Which session key a command was launched for (qits-770), served as {@code sessionKey} on the
   * command and session bodies. Names none until {@link #wireSessionKeys}.
   */
  private volatile Function<String, String> sessionKeys = CommandJson.NO_SESSION_KEYS;

  /** The front desk's inbox; null until wired, in which case its routes answer 503. */
  private volatile FrontDeskInbox frontDeskInbox;

  /** Wire the front desk's inbox. {@link ControlSocket} calls it beside {@link #wireAgents}. */
  void wireFrontDesk(FrontDeskInbox frontDeskInbox) {
    this.frontDeskInbox = frontDeskInbox;
  }

  /** The named agents (qits-2154); null until wired, in which case their routes answer 503. */
  private volatile NamedAgentHost namedAgents;

  /** Wire the named agents. {@link ControlSocket} calls it beside {@link #wireFrontDesk}. */
  void wireNamedAgents(NamedAgentHost namedAgents) {
    this.namedAgents = namedAgents;
  }

  /** Wire the commands surface. */
  void wireCommands(
      CommandService commands, CommandRegistry registry, ProjectContext projectContext) {
    this.commands = commands;
    this.registry = registry;
    this.projectContext = projectContext;
  }

  /**
   * Wire the coding-agent surface. Separate from {@link #wireCommands} only so a test can exercise
   * commands without standing up a harness; {@link ControlSocket} wires both together.
   */
  void wireAgents(
      AgentLaunchService agentLaunch,
      AgentSessionQueryService agentSessions,
      AgentDefaults agentDefaults) {
    wireAgents(agentLaunch, agentSessions, agentDefaults, List.of(), "", "");
  }

  /**
   * Wire the coding-agent surface, with the boot-time capability report {@code GET
   * /agents/available} answers beside the harness list.
   *
   * <p>The report is passed in rather than taken here for the reason it is taken at boot at all: it
   * spawns a process per harness, and a request path that did that would put two spawns on every
   * editor page load.
   */
  void wireAgents(
      AgentLaunchService agentLaunch,
      AgentSessionQueryService agentSessions,
      AgentDefaults agentDefaults,
      List<HarnessCapabilities> agentCapabilities,
      String imageVersion,
      String reportedBy) {
    this.agentLaunch = agentLaunch;
    this.agentSessions = agentSessions;
    this.agentDefaults = agentDefaults;
    this.agentCapabilities = agentCapabilities == null ? List.of() : List.copyOf(agentCapabilities);
    this.imageVersion = imageVersion == null ? "" : imageVersion;
    this.reportedBy = reportedBy == null ? "" : reportedBy;
  }

  /**
   * Wire the session credentials a launch from the desk panel runs on. {@link ControlSocket} calls
   * it beside {@link #wireAgents}.
   */
  void wireSessions(SessionCredentialStore sessionCredentials) {
    this.sessionCredentials =
        sessionCredentials == null ? SessionCredentialStore.withoutOwnToken() : sessionCredentials;
  }

  /** Wire the session-key lookup. {@link ControlSocket} calls it beside {@link #wireSessions}. */
  void wireSessionKeys(Function<String, String> sessionKeys) {
    this.sessionKeys = sessionKeys == null ? CommandJson.NO_SESSION_KEYS : sessionKeys;
  }

  /**
   * Bind, unless no token is configured. Called from {@link ControlSocket} once the boot provision
   * has run — <b>whether or not it produced a checkout</b>. A container whose provision failed
   * keeps running, so the surface has to be reachable for that failure to be visible; the routes
   * degrade honestly instead of not answering at all.
   */
  public void start() {
    String configured = apiTokenConfig.map(String::trim).orElse("");
    if (configured.isEmpty()) {
      LOG.warn(
          "No qits.projects-daemon.api-token configured — the API stays unbound. It runs processes"
              + " over an untrusted checkout, so it is never served anonymously.");
      return;
    }
    listen(vertx, apiBindAddress, apiPort, configured)
        .onSuccess(
            s -> LOG.infof("projects-daemon API listening on %s:%d", apiBindAddress, s.actualPort()))
        .onFailure(
            t -> LOG.errorf(t, "projects-daemon API failed to bind %s:%d", apiBindAddress, apiPort));
  }

  /**
   * The bind, with everything explicit. Package-private and returning the listen future so a test
   * can bind an ephemeral port (pass {@code 0}) and read the one it actually got — the handlers here
   * spawn processes, so they are worth exercising over a real socket rather than only through a
   * seam.
   */
  Future<HttpServer> listen(Vertx vertx, String bindAddress, int port, String token) {
    this.token = token;
    // Null when constructed directly rather than by CDI, which is how every test here builds it.
    this.basePath = normalizeBase(apiBasePath == null ? null : apiBasePath.orElse(null));
    HttpServer bound = vertx.createHttpServer();
    this.server = bound;
    return bound
        .requestHandler(this::onRequest)
        // The interactive half of commands. Authenticated at the handshake so an unauthenticated
        // caller never gets a socket, and served here rather than over the control socket because
        // that protocol's command messages are fire-and-collect — no stdin, no resize.
        .webSocketHandshakeHandler(
            handshake ->
                CommandSockets.onHandshake(
                    handshake,
                    registry != null && authorized(handshake.headers()),
                    route(handshake.path())))
        .webSocketHandler(socket -> CommandSockets.attach(socket, registry, route(socket.path())))
        .listen(port, bindAddress);
  }

  /**
   * Normalize a configured base: a leading slash, no trailing one, and empty for every spelling of
   * "nothing fronts me" ({@code null}, blank, {@code "/"}).
   */
  private static String normalizeBase(String configured) {
    if (configured == null || configured.isBlank() || configured.equals("/")) {
      return "";
    }
    String value = configured.strip();
    if (!value.startsWith("/")) {
      value = "/" + value;
    }
    while (value.endsWith("/")) {
      value = value.substring(0, value.length() - 1);
    }
    return value;
  }

  /**
   * The route a request addresses: what is left of its path once the base this server is mounted at
   * is accounted for, or {@code null} when the request was not addressed to this daemon at all.
   *
   * <p>The trailing-slash check is what keeps {@code /projects/container/12/commands} from matching
   * a base of {@code /projects/container/1}. A plain {@code startsWith} would route one project's
   * request into another's daemon — which, on a host that runs a container per project, is a
   * cross-project code execution, not a 404.
   */
  private String route(String path) {
    if (basePath.isEmpty()) {
      return path;
    }
    if (path == null || !path.startsWith(basePath)) {
      return null;
    }
    String rest = path.substring(basePath.length());
    if (rest.isEmpty()) {
      return "/";
    }
    return rest.startsWith("/") ? rest : null;
  }

  /**
   * The configured port, readable before {@link #start} runs — {@link DaemonStreamTunnel} needs it
   * to reach this server on loopback, and is constructed earlier in the boot sequence than the
   * bind.
   */
  int apiPort() {
    return apiPort;
  }

  /** The bound port, {@code 0} before a successful listen — the test's handle on an ephemeral. */
  int actualPort() {
    HttpServer s = server;
    return s == null ? 0 : s.actualPort();
  }

  /**
   * Authenticate, then hand the request to a worker. Nothing blocking runs here: the reply is
   * marshalled back onto the request's own context to write, the same discipline {@link
   * ControlSocket} uses for its socket frames.
   */
  private void onRequest(HttpServerRequest request) {
    if (!authorized(request.headers())) {
      // Deliberately indistinguishable from a bad token and stated without detail: a caller with no
      // credential learns only that one is required, never whether the path it asked for exists.
      respond(request, 401, ProjectsJson.error("Unauthorized"));
      return;
    }
    String path = route(request.path());
    if (path == null) {
      // Addressed at some other base — the same 404 an unknown endpoint gets, because a caller who
      // guessed the wrong container should learn no more than one who guessed the wrong path.
      respond(request, 404, ProjectsJson.error("No such endpoint"));
      return;
    }
    if (path.equals(COMMANDS_PATH) || path.startsWith(COMMANDS_PATH + "/")) {
      onBodyRequest(request, path, (method, body) -> dispatchCommand(method, path, request, body));
      return;
    }
    if (isAgentPath(path)) {
      if (agentLaunch == null) {
        respond(request, 503, ProjectsJson.error("Coding agents are not available yet"));
        return;
      }
      onBodyRequest(request, path, (method, body) -> dispatchAgent(method, path, body));
      return;
    }
    if (path.equals(FRONT_DESK_PROMPT_PATH)
        || path.equals(FRONT_DESK_LAST_ANSWER_PATH)
        || path.equals(FRONT_DESK_TURN_PATH)
        || path.equals(FRONT_DESK_SUBMIT_PATH)) {
      FrontDeskInbox inbox = frontDeskInbox;
      if (inbox == null) {
        respond(request, 503, FrontDeskJson.refused("The front desk is not available yet"));
        return;
      }
      onBodyRequest(
          request, path, (method, body) -> dispatchFrontDesk(inbox, method, path, body));
      return;
    }
    if (isNamedAgentPath(path)) {
      NamedAgentHost host = namedAgents;
      if (host == null) {
        respond(request, 503, FrontDeskJson.refused("Named agents are not available yet"));
        return;
      }
      onBodyRequest(
          request, path, (method, body) -> dispatchNamedAgent(host, method, path, body));
      return;
    }
    respond(request, 404, ProjectsJson.error("No such endpoint"));
  }

  /**
   * One answered request: the status, the body that goes with it, and a {@code Retry-After} in
   * seconds when the answer is "not yet" (null otherwise).
   */
  private record Reply(int status, JsonObject body, Integer retryAfterSeconds) {
    Reply(int status, JsonObject body) {
      this(status, body, null);
    }
  }

  /** The {@code Retry-After} a launch deferred for session credentials answers with. */
  static final int SESSION_CREDENTIALS_RETRY_AFTER_SECONDS = 5;

  /** Route and run, given the request's method and its (already read) body. */
  private interface Dispatch {
    Reply apply(HttpMethod method, String body);
  }

  /**
   * The shared shape of both surfaces: 503 until wired, GET/POST only, body read on the event loop
   * (it is a few dozen bytes) and only then handed to a worker. Both need a path segment after a
   * fixed prefix and a request body, which is why neither can be a plain query-parameter handler.
   */
  private void onBodyRequest(HttpServerRequest request, String path, Dispatch dispatch) {
    if (commands == null) {
      // Wired late, or not at all in a degraded boot. A retryable status rather than a 404 that
      // reads as "this daemon will never serve commands".
      respond(request, 503, ProjectsJson.error("Commands are not available yet"));
      return;
    }
    HttpMethod method = request.method();
    if (method != HttpMethod.GET && method != HttpMethod.POST) {
      respond(request, 405, ProjectsJson.error("Method not allowed"));
      return;
    }
    Context context = vertx.getOrCreateContext();
    request
        .body()
        .onFailure(t -> respond(request, 400, ProjectsJson.error("Could not read the request body")))
        .onSuccess(
            body -> {
              try {
                workers.execute(
                    () -> {
                      Reply reply = dispatch.apply(method, body.toString());
                      context.runOnContext(
                          v ->
                              respond(
                                  request,
                                  reply.status(),
                                  reply.body(),
                                  reply.retryAfterSeconds()));
                    });
              } catch (RejectedExecutionException shuttingDown) {
                // The pool is gone (a request that raced @PreDestroy). Answer rather than let the
                // rejection become an unhandled event-loop exception.
                respond(request, 503, ProjectsJson.error("Shutting down"));
              }
            });
  }

  /** Whether {@code path} belongs to the coding-agent surface. */
  private static boolean isAgentPath(String path) {
    return path.equals(AGENTS_PATH)
        || path.equals(AGENTS_AVAILABLE_PATH)
        || path.equals(AGENTS_SIGN_IN_PATH)
        || path.equals(AGENT_SESSIONS_PATH);
  }

  /**
   * Route and run one coding-agent request.
   *
   * <p>The catch ladder is {@link #dispatchCommand}'s, unchanged, and that is deliberate: because
   * qits-coding-agents depends on qits-commands, its services throw the <em>same</em> two exceptions
   * rather than declaring their own, so one mapping serves both surfaces and the frontend's error
   * handling does not fork.
   */
  private Reply dispatchAgent(HttpMethod method, String path, String body) {
    try {
      if (AGENTS_AVAILABLE_PATH.equals(path)) {
        return method == HttpMethod.GET
            ? new Reply(
                200,
                AgentJson.available(
                    agentDefaults.defaultAgentType(),
                    imageVersion,
                    reportedBy,
                    agentCapabilities))
            : new Reply(405, ProjectsJson.error("Method not allowed"));
      }
      if (AGENTS_PATH.equals(path)) {
        if (method != HttpMethod.POST) {
          return new Reply(405, ProjectsJson.error("Method not allowed"));
        }
        return new Reply(
            200,
            AgentJson.launched(
                agentLaunch.launch(personLaunch(AgentJson.launchRequest(jsonBody(body)))),
                projectContext.projectId(),
                projectContext.repoName()));
      }
      if (AGENTS_SIGN_IN_PATH.equals(path)) {
        return method == HttpMethod.POST
            ? new Reply(
                200,
                AgentJson.launched(
                    agentLaunch.launchLogin(signInHarness(body)),
                    projectContext.projectId(),
                    projectContext.repoName()))
            : new Reply(405, ProjectsJson.error("Method not allowed"));
      }
      if (AGENT_SESSIONS_PATH.equals(path)) {
        return method == HttpMethod.GET
            ? new Reply(200, AgentJson.sessions(agentSessions.sessionTree(), sessionKeys))
            : new Reply(405, ProjectsJson.error("Method not allowed"));
      }
      return new Reply(404, ProjectsJson.error("No such endpoint"));
    } catch (CommandNotFoundException e) {
      return new Reply(404, ProjectsJson.error(e.getMessage()));
    } catch (SessionCredentialStore.AwaitingSessionCredentialsException e) {
      // Not refused, not yet: the daemon is inside its grace window for qits' sessionCredentials
      // frame, and a launch now would run on the container's token for its whole life.
      return new Reply(
          503,
          ProjectsJson.error(WAITING_FOR_SESSION_CREDENTIALS),
          SESSION_CREDENTIALS_RETRY_AFTER_SECONDS);
    } catch (SessionCredentialStore.MissingSessionCredentialException e) {
      // Fail closed (qits-1482): qits has issued this desk no credential for the session, and a
      // launch never falls back to the container's own token. Retryable once qits sends one.
      LOG.warnf("Refused a launch: no session credential for '%s'", e.key());
      return new Reply(503, ProjectsJson.error(e.getMessage()));
    } catch (AgentNotSignedInException e) {
      // 409, and NOT the 500 this would otherwise fall through to. A signed-out platform is not a
      // broken one, and "Internal error" — which is what the ladder below deliberately answers,
      // message withheld — is indistinguishable from a daemon fault to the browser.
      //
      // The `error` discriminator is the point of the body. A caller matching this case on the
      // MESSAGE would be the display-string-as-contract mistake this epic exists to delete (the
      // frontend's old " (tickets desk)" match, now gone), and it would freeze a sentence written
      // for a human.
      // The key is machine-readable, the harness is named rather than parsed out of prose, and the
      // sentence stays free to be reworded.
      return new Reply(409, AgentJson.notSignedIn(e));
    } catch (InvalidCommandRequestException e) {
      return new Reply(400, ProjectsJson.error(e.getMessage()));
    } catch (CheckoutUnavailableException e) {
      return new Reply(503, ProjectsJson.error(e.getMessage()));
    } catch (RuntimeException e) {
      LOG.errorf(e, "projects-daemon agents API failed handling %s", path);
      return new Reply(500, ProjectsJson.error("Internal error"));
    }
  }

  /**
   * Route and run one {@code /front-desk} request (qits-1572). The bodies are a contract
   * qits-projects passes through verbatim ({@link FrontDeskJson}).
   */
  private Reply dispatchFrontDesk(
      FrontDeskInbox inbox, HttpMethod method, String path, String body) {
    try {
      if (FRONT_DESK_LAST_ANSWER_PATH.equals(path)) {
        if (method != HttpMethod.GET) {
          return new Reply(405, FrontDeskJson.refused("Method not allowed"));
        }
        return inbox
            .lastAnswer()
            .map(answer -> new Reply(200, FrontDeskJson.answer(answer)))
            .orElseGet(() -> new Reply(404, FrontDeskJson.refused("No front desk is kept")));
      }
      if (method != HttpMethod.POST) {
        return new Reply(405, FrontDeskJson.refused("Method not allowed"));
      }
      if (FRONT_DESK_SUBMIT_PATH.equals(path)) {
        FrontDeskInbox.Submit submit = inbox.submit();
        return submit.commandId() == null
            ? new Reply(409, FrontDeskJson.refused("The front desk is not running"))
            : new Reply(200, FrontDeskJson.submitted(submit));
      }
      JsonObject json;
      try {
        json = jsonBody(body);
      } catch (InvalidCommandRequestException e) {
        return new Reply(400, FrontDeskJson.refused(e.getMessage()));
      }
      if (FRONT_DESK_TURN_PATH.equals(path)) {
        String marker = json.getValue("marker") instanceof String value ? value : null;
        if (marker == null || marker.isBlank()) {
          return new Reply(400, FrontDeskJson.refused("marker is required"));
        }
        String commandId = json.getValue("commandId") instanceof String value ? value : null;
        return inbox
            .turn(marker, commandId)
            .map(turn -> new Reply(200, FrontDeskJson.turn(turn)))
            .orElseGet(() -> new Reply(404, FrontDeskJson.refused("No front desk is kept")));
      }
      String text = json.getValue("text") instanceof String value ? value : null;
      if (text == null || text.isBlank()) {
        return new Reply(400, FrontDeskJson.refused("text is required"));
      }
      FrontDeskInbox.Outcome outcome = inbox.prompt(text);
      return switch (outcome.kind()) {
        case DELIVERED, QUEUED -> new Reply(200, FrontDeskJson.prompted(outcome));
        case NO_DESK ->
            new Reply(409, FrontDeskJson.refused("The front desk is not running"));
        case FULL ->
            new Reply(
                429,
                FrontDeskJson.refused(
                    "The front desk inbox is full (" + FrontDeskInbox.CAPACITY + " turns)"));
      };
    } catch (RuntimeException e) {
      LOG.errorf(e, "projects-daemon front desk API failed handling %s", path);
      return new Reply(500, FrontDeskJson.refused("Internal error"));
    }
  }

  /**
   * Whether {@code path} is one of the named agents' three routes: {@code /named-agents}, or {@code
   * /named-agents/<segment>/prompt|last-answer} — any one segment, so a malformed name is answered
   * 400 by {@link #dispatchNamedAgent} rather than as an unknown route.
   */
  private static boolean isNamedAgentPath(String path) {
    if (path.equals(NAMED_AGENTS_PATH)) {
      return true;
    }
    String rest = namedAgentRest(path);
    return rest != null
        && (rest.equals(NAMED_AGENT_PROMPT_SUFFIX) || rest.equals(NAMED_AGENT_LAST_ANSWER_SUFFIX));
  }

  /** The name segment of a {@code /named-agents/<name>/…} path, or null. */
  private static String namedAgentName(String path) {
    if (!path.startsWith(NAMED_AGENTS_PATH + "/")) {
      return null;
    }
    String tail = path.substring(NAMED_AGENTS_PATH.length() + 1);
    int slash = tail.indexOf('/');
    return slash <= 0 ? null : tail.substring(0, slash);
  }

  /** What follows the name segment of a {@code /named-agents/<name>/…} path, or null. */
  private static String namedAgentRest(String path) {
    String name = namedAgentName(path);
    return name == null ? null : path.substring(NAMED_AGENTS_PATH.length() + 1 + name.length());
  }

  /**
   * Route and run one {@code /named-agents} request (qits-2154). Prompt and last answer are {@link
   * #dispatchFrontDesk}'s contract for one agent — same bodies, same statuses — plus a 404 for a name
   * the current {@code sessions} frame does not carry and a 400 for one that cannot be a name.
   */
  private Reply dispatchNamedAgent(
      NamedAgentHost host, HttpMethod method, String path, String body) {
    try {
      if (NAMED_AGENTS_PATH.equals(path)) {
        if (method != HttpMethod.GET) {
          return new Reply(405, FrontDeskJson.refused("Method not allowed"));
        }
        return new Reply(200, FrontDeskJson.namedAgents(host.agents()));
      }
      String name = namedAgentName(path);
      boolean prompt = NAMED_AGENT_PROMPT_SUFFIX.equals(namedAgentRest(path));
      if (method != (prompt ? HttpMethod.POST : HttpMethod.GET)) {
        return new Reply(405, FrontDeskJson.refused("Method not allowed"));
      }
      if (!NamedAgents.validName(name)) {
        return new Reply(400, FrontDeskJson.refused("Not a named agent's name: " + name));
      }
      Reply unknown = new Reply(404, FrontDeskJson.refused("No named agent '" + name + "'"));
      if (!prompt) {
        return host.lastAnswer(name)
            .map(answer -> new Reply(200, FrontDeskJson.answer(answer)))
            .orElse(unknown);
      }
      JsonObject json;
      try {
        json = jsonBody(body);
      } catch (InvalidCommandRequestException e) {
        return new Reply(400, FrontDeskJson.refused(e.getMessage()));
      }
      String text = json.getValue("text") instanceof String value ? value : null;
      if (text == null || text.isBlank()) {
        return new Reply(400, FrontDeskJson.refused("text is required"));
      }
      return host.prompt(name, text)
          .map(
              outcome ->
                  switch (outcome.kind()) {
                    case DELIVERED, QUEUED -> new Reply(200, FrontDeskJson.prompted(outcome));
                    case NO_DESK ->
                        new Reply(
                            409,
                            FrontDeskJson.refused("The named agent '" + name + "' is not running"));
                    case FULL ->
                        new Reply(
                            429,
                            FrontDeskJson.refused(
                                "The named agent '"
                                    + name
                                    + "' inbox is full ("
                                    + FrontDeskInbox.CAPACITY
                                    + " turns)"));
                  })
          .orElse(unknown);
    } catch (RuntimeException e) {
      LOG.errorf(e, "projects-daemon named agents API failed handling %s", path);
      return new Reply(500, FrontDeskJson.refused("Internal error"));
    }
  }

  /** The 503 a launch deferred for session credentials answers with, beside a Retry-After. */
  static final String WAITING_FOR_SESSION_CREDENTIALS =
      "Waiting for session credentials from qits; retry in a few seconds.";

  /**
   * A launch a person started from the desk panel, on the {@code desk-agents} session credential
   * whatever surface it names: no browser-started session holds the desk's delivery rights. In
   * legacy mode the container's own token — the delivery token is never a fallback here. Throws
   * {@link SessionCredentialStore.MissingSessionCredentialException} when there is none, and {@link
   * SessionCredentialStore.AwaitingSessionCredentialsException} inside the grace window.
   */
  AgentLaunchRequest personLaunch(AgentLaunchRequest request) {
    return DaemonSecrets.launchedAs(
        request, sessionCredentials.overlayFor(SessionCredentials.DESK_AGENTS_KEY));
  }

  /**
   * Which harness's sign-in terminal to open: what the body named, else the resolved default. A
   * deliberate door, so the caller states what it wants and gets exactly that.
   */
  private AgentType signInHarness(String body) {
    JsonObject json = jsonBody(body);
    String requested = json.getString("agentType");
    if (requested == null || requested.isBlank()) {
      return agentDefaults.defaultAgentType();
    }
    return AgentType.parse(requested)
        .orElseThrow(
            () -> new InvalidCommandRequestException("Invalid agentType: " + requested));
  }

  /**
   * Route and run one {@code /commands} request. An unknown command is 404, a malformed request or
   * unknown action is 400 — the same mapping the agent surface uses.
   */
  private Reply dispatchCommand(
      HttpMethod method, String path, HttpServerRequest request, String body) {
    try {
      String projectId = projectContext.projectId();
      String repoName = projectContext.repoName();
      // Everything after "/commands", so "" for the collection and "/{id}[/verb]" otherwise.
      String rest = path.substring(COMMANDS_PATH.length());
      if (rest.isEmpty() || rest.equals("/")) {
        return method == HttpMethod.POST
            ? launchCommand(body, projectId, repoName)
            : new Reply(
                200,
                CommandJson.commands(
                    commands.list(parseStatus(request.getParam("status"))),
                    projectId,
                    repoName,
                    sessionKeys));
      }
      if (COMMAND_ACTIONS_PATH.equals(path) && method == HttpMethod.GET) {
        return new Reply(200, CommandJson.actions(commands.availableActions()));
      }
      String[] segments = rest.substring(1).split("/", 2);
      String commandId = segments[0];
      String verb = segments.length > 1 ? segments[1] : "";
      return switch (verb) {
        case "" ->
            method == HttpMethod.GET
                ? new Reply(
                    200,
                    CommandJson.command(commands.get(commandId), projectId, repoName, sessionKeys))
                : new Reply(405, ProjectsJson.error("Method not allowed"));
        case "log" ->
            method == HttpMethod.GET
                ? new Reply(
                    200,
                    CommandJson.log(
                        commands.log(
                            commandId,
                            parseSeverity(request.getParam("severity")),
                            parseChannel(request.getParam("channel")))))
                : new Reply(405, ProjectsJson.error("Method not allowed"));
        case "terminate" ->
            method == HttpMethod.POST
                ? new Reply(
                    200,
                    CommandJson.command(
                        commands.terminate(commandId), projectId, repoName, sessionKeys))
                : new Reply(405, ProjectsJson.error("Method not allowed"));
        default -> new Reply(404, ProjectsJson.error("No such endpoint"));
      };
    } catch (CommandNotFoundException e) {
      return new Reply(404, ProjectsJson.error(e.getMessage()));
    } catch (InvalidCommandRequestException e) {
      return new Reply(400, ProjectsJson.error(e.getMessage()));
    } catch (CheckoutUnavailableException e) {
      // The checkout is missing, so nothing can be launched — a retryable 503 with the reason, not
      // a 500 that reads as a daemon bug. See the class javadoc on binding after a failed provision.
      return new Reply(503, ProjectsJson.error(e.getMessage()));
    } catch (RuntimeException e) {
      // The text of an arbitrary exception can carry container paths the caller has no business
      // seeing, so it is logged here and not returned.
      LOG.errorf(e, "projects-daemon commands API failed handling %s", path);
      return new Reply(500, ProjectsJson.error("Internal error"));
    }
  }

  /** {@code POST /commands} — launch a declared action by id. */
  private Reply launchCommand(String body, String projectId, String repoName) {
    String actionId = jsonBody(body).getString("actionId");
    if (actionId == null || actionId.isBlank()) {
      return new Reply(400, ProjectsJson.error("actionId is required"));
    }
    return new Reply(200, CommandJson.launched(commands.launch(actionId), projectId, repoName));
  }

  private static JsonObject jsonBody(String body) {
    try {
      return new JsonObject(body == null || body.isBlank() ? "{}" : body);
    } catch (RuntimeException notJson) {
      throw new InvalidCommandRequestException("Expected a JSON body");
    }
  }

  /**
   * Query-parameter enums. An unparseable value is a 400 rather than being silently ignored:
   * quietly widening a filter would show a caller more than it asked for.
   */
  private static CommandStatus parseStatus(String raw) {
    return parseEnum(raw, CommandStatus::valueOf, "status");
  }

  private static LogSeverity parseSeverity(String raw) {
    return parseEnum(raw, LogSeverity::valueOf, "severity");
  }

  private static LogChannel parseChannel(String raw) {
    return parseEnum(raw, LogChannel::valueOf, "channel");
  }

  private static <T> T parseEnum(String raw, Function<String, T> of, String name) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    try {
      return of.apply(raw.toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      throw new InvalidCommandRequestException("Invalid " + name + ": " + raw);
    }
  }

  /**
   * Constant-time bearer check over any carrier's headers — a request's or a handshake's. {@link
   * MessageDigest#isEqual} rather than {@link String#equals}: the latter returns on the first
   * differing character, which is a byte-at-a-time oracle on a secret that never rotates within a
   * container's life.
   */
  private boolean authorized(MultiMap headers) {
    String header = headers.get("Authorization");
    if (header == null || !header.startsWith(BEARER)) {
      return false;
    }
    return MessageDigest.isEqual(
        header.substring(BEARER.length()).getBytes(StandardCharsets.UTF_8),
        token.getBytes(StandardCharsets.UTF_8));
  }

  /** Write one JSON answer. Always runs on the request's context, never throws. */
  private static void respond(HttpServerRequest request, int status, JsonObject body) {
    respond(request, status, body, null);
  }

  private static void respond(
      HttpServerRequest request, int status, JsonObject body, Integer retryAfterSeconds) {
    try {
      if (retryAfterSeconds != null) {
        request.response().putHeader("Retry-After", String.valueOf(retryAfterSeconds));
      }
      request
          .response()
          .setStatusCode(status)
          .putHeader("Content-Type", "application/json")
          // The bodies embed repository-controlled text; nosniff keeps a client from ever deciding
          // this is anything other than the JSON it is labelled as.
          .putHeader("X-Content-Type-Options", "nosniff")
          .end(body.encode());
    } catch (RuntimeException e) {
      // A client that vanished mid-response must not surface as an event-loop exception.
      LOG.debugf("projects-daemon API could not write a response: %s", e.getMessage());
    }
  }

  /** Stop accepting first, then drop the pool — the reverse order rejects live requests. */
  @PreDestroy
  void close() {
    HttpServer s = server;
    if (s != null) {
      s.close();
    }
    workers.shutdownNow();
  }
}
