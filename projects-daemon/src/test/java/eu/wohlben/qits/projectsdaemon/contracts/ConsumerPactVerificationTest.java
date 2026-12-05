package eu.wohlben.qits.projectsdaemon.contracts;

import static org.junit.jupiter.api.Assertions.fail;

import au.com.dius.pact.core.model.Interaction;
import au.com.dius.pact.core.model.Pact;
import au.com.dius.pact.core.model.ProviderState;
import au.com.dius.pact.provider.junit5.HttpTestTarget;
import au.com.dius.pact.provider.junit5.PactVerificationContext;
import au.com.dius.pact.provider.junit5.PactVerificationInvocationContextProvider;
import au.com.dius.pact.provider.junitsupport.Provider;
import au.com.dius.pact.provider.junitsupport.State;
import au.com.dius.pact.provider.junitsupport.loader.PactSource;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import kotlin.Pair;
import org.apache.hc.core5.http.HttpRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestTemplate;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>Verifies every consumer's pact against the running daemon API</b> (ticket qits-1149), the way
 * qits-edge-service and qits-projects-service do.
 *
 * <p>The pacts come off the test classpath: each consumer publishes its pact as a jar holding
 * {@code pacts/<consumer>_qits-projects-daemon.json} (repository names on both sides), this repo
 * pins that jar as a test dependency, and qits-maintenance bumps the pin when the consumer releases
 * a changed pact. {@link ClasspathPactLoader} finds them all.
 *
 * <p><b>Pinned today:</b> qits-projects-service's pact (its agent-harness read of a project's
 * daemon), qits-platform-access-monorepo's (the {@code qits} CLI's agent-session reads) and
 * qits-landing-app's (the landing SPA's agent-session view, qits-3038). {@link
 * ClasspathPactLoader#REQUIRED} is true, so a classpath that lost its pinned pacts fails rather than
 * verifying nothing.
 *
 * <p><b>The bearer</b> ({@link DaemonTarget}): qits-projects-service and the CLI send {@code
 * Authorization: Bearer ${apiToken}} from the state's params, and that header is replayed as is.
 * The landing SPA sends none — it reaches the daemon through qits-projects' container proxy, which
 * adds the daemon token in production — so an interaction without an {@code Authorization} header
 * gets the state's token added, as the proxy would.
 *
 * <p>Plain JUnit, no Quarkus application: the API is a raw Vert.x server the state starts on its own
 * ({@link ProviderStates}). Each interaction gets a fresh daemon in the state it names, over real
 * HTTP on loopback. {@link #target} fails an unknown state, and an interaction without {@code
 * comments.references.qits-call} or {@code qits-trigger}.
 */
@Provider(ConsumerPactVerificationTest.PROVIDER)
@PactSource(ClasspathPactLoader.class)
class ConsumerPactVerificationTest {

  /** The provider's name in a pact: the repository name. */
  static final String PROVIDER = "qits-projects-daemon";

  static {
    // pact-jvm reports usage metrics over the network unless told not to; a test never should.
    System.setProperty("pact_do_not_track", "true");
  }

  private final ProviderStates states = new ProviderStates();

  @TempDir Path root;

  private ProviderStates.Setup running;

  @BeforeEach
  void target(PactVerificationContext context, Pact pact, Interaction interaction) {
    String consumer = pact.getConsumer().getName();
    List<ProviderState> named = interaction.getProviderStates();
    if (named.size() != 1) {
      fail(
          "Consumer '"
              + consumer
              + "' interaction '"
              + interaction.getDescription()
              + "' names "
              + named.size()
              + " provider states; each daemon interaction names exactly one");
    }
    String state = named.get(0).getName();
    if (!states.names().contains(state)) {
      fail(
          "Consumer '"
              + consumer
              + "' needs the provider state '"
              + state
              + "' (interaction '"
              + interaction.getDescription()
              + "'), which qits-projects-daemon does not answer for — it answers for "
              + states.names());
    }
    var references = interaction.getComments().get("references");
    for (String key : List.of("qits-call", "qits-trigger")) {
      if (references == null || !references.isObject() || !references.asObject().has(key)) {
        fail(
            "Consumer '"
                + consumer
                + "' interaction '"
                + interaction.getDescription()
                + "' carries no comments.references."
                + key);
      }
    }
    running = states.setUp(state, root);
    context.setTarget(new DaemonTarget(running.api().port()));
  }

  @AfterEach
  void stop() {
    if (running != null) {
      running.close();
      running = null;
    }
  }

  @TestTemplate
  @ExtendWith(PactVerificationInvocationContextProvider.class)
  void consumerPactHolds(PactVerificationContext context) {
    context.verifyInteraction();
  }

  /**
   * The daemon's loopback port, adding the daemon token to a request that carries no {@code
   * Authorization} of its own — what qits-projects' container proxy does for the landing SPA. A
   * request with its own bearer (qits-projects-service, the CLI) is left as the consumer sent it.
   */
  static final class DaemonTarget extends HttpTestTarget {

    DaemonTarget(int port) {
      super("127.0.0.1", port);
    }

    @Override
    public Pair<Object, Object> prepareRequest(
        Pact pact, Interaction interaction, Map<String, Object> context) {
      Pair<Object, Object> prepared = super.prepareRequest(pact, interaction, context);
      HttpRequest request = (HttpRequest) prepared.getFirst();
      if (!request.containsHeader("Authorization")) {
        request.setHeader("Authorization", "Bearer " + ProviderStates.API_TOKEN);
      }
      return prepared;
    }
  }

  // --- the states: the daemon is already started in @BeforeEach; these hand back the params ----

  @State(ProviderStates.A_DAEMON_WHOSE_HARNESSES_WERE_PROBED)
  Map<String, String> aDaemonWhoseHarnessesWereProbed() {
    return running == null ? Map.of() : running.params();
  }

  @State(ProviderStates.A_DAEMON_WHOSE_AGENTS_ARE_NOT_WIRED_YET)
  Map<String, String> aDaemonWhoseAgentsAreNotWiredYet() {
    return running == null ? Map.of() : running.params();
  }

  @State(ProviderStates.A_DAEMON_WHOSE_FRONT_DESK_IS_RUNNING)
  Map<String, String> aDaemonWhoseFrontDeskIsRunning() {
    return running == null ? Map.of() : running.params();
  }

  @State(ProviderStates.A_DAEMON_WHOSE_NAMED_AGENT_IS_RUNNING)
  Map<String, String> aDaemonWhoseNamedAgentIsRunning() {
    return running == null ? Map.of() : running.params();
  }

  @State(ProviderStates.A_DAEMON_THAT_RAN_ONE_COMMAND)
  Map<String, String> aDaemonThatRanOneCommand() {
    return running == null ? Map.of() : running.params();
  }

  @State(ProviderStates.A_DAEMON_THAT_DROVE_ONE_AGENT_SESSION)
  Map<String, String> aDaemonThatDroveOneAgentSession() {
    return running == null ? Map.of() : running.params();
  }

  @State(ProviderStates.A_DAEMON_WAITING_FOR_SESSION_CREDENTIALS)
  Map<String, String> aDaemonWaitingForSessionCredentials() {
    return running == null ? Map.of() : running.params();
  }
}
