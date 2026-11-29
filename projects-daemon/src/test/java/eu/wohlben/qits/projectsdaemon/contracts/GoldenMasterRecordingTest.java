package eu.wohlben.qits.projectsdaemon.contracts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>Records qits-projects-daemon's provider golden masters</b> (ticket qits-1149) — {@code
 * golden-masters/} at the repository root, the source of the published golden-master packages
 * consumers write their pacts against. Modeled on qits-edge-service's class of the same name.
 *
 * <p>For each (state, operation) pair in {@link #INTERACTIONS} it starts the state ({@link
 * ProviderStates}), asks the daemon's API and renders {@code
 * golden-masters/<state-slug>/<operationId>.json}; then it renders {@code
 * golden-masters/index.json} in the format qits-projects-service set (format version 1). The path is
 * the route template, a query would be recorded apart as {@code query}, a request body is recorded
 * as {@code body}, and an operation that takes no body records none.
 *
 * <p><b>Almost nothing is frozen.</b> The state fixes every value, so a body is recorded as it is and
 * the index's {@code frozen} lists are empty — except for an interaction marked {@link
 * Interaction#frozen()}, whose answer carries what the daemon generated while answering (the id
 * and instant of a command {@code POST /commands} really launched). That one answer goes through
 * {@link Freezer}, seeded with the state's params — already fixed, frozen-shaped ids, so each keeps
 * its own number — and the paths it froze are the operation's {@code frozen} lists.
 *
 * <p>It <b>compares by default</b> and fails with a unified diff per differing file — including a
 * committed {@code .json} no interaction produces any more. {@code -Dgolden.update=true} (or {@code
 * QITS_GOLDEN_UPDATE=true}) rewrites instead, and deletes such stale files; see {@link
 * GoldenFiles}.
 */
class GoldenMasterRecordingTest {

  static final int FORMAT_VERSION = 1;

  /** The application name, as the index and the golden-master packages name it. */
  static final String PROVIDER = "qits-projects-daemon";

  /**
   * One recorded interaction. {@code path} is the route template; its {@code {params}} come from
   * the state. {@code body} is the JSON request body, null for an operation that takes none.
   */
  record Interaction(
      String state,
      String operationId,
      String method,
      String path,
      String body,
      int status,
      boolean freeze) {

    Interaction(
        String state, String operationId, String method, String path, String body, int status) {
      this(state, operationId, method, path, body, status, false);
    }

    Interaction(String state, String operationId, String method, String path, int status) {
      this(state, operationId, method, path, null, status);
    }

    /** This interaction with its answer frozen ({@link Freezer}). */
    Interaction frozen() {
      return new Interaction(state, operationId, method, path, body, status, true);
    }
  }

  /**
   * The daemon publishes no OpenAPI document — its API is a raw Vert.x server with no JAX-RS — so
   * the operationIds are this table's, and renaming one is a contract change all the same.
   */
  static final List<Interaction> INTERACTIONS =
      List.of(
          new Interaction(
              ProviderStates.A_DAEMON_WHOSE_HARNESSES_WERE_PROBED,
              "listAvailableAgents",
              "GET",
              "/projects/container/{projectId}/agents/available",
              200),
          new Interaction(
              ProviderStates.A_DAEMON_WHOSE_AGENTS_ARE_NOT_WIRED_YET,
              "listAvailableAgents",
              "GET",
              "/projects/container/{projectId}/agents/available",
              503),
          new Interaction(
              ProviderStates.A_DAEMON_WHOSE_FRONT_DESK_IS_RUNNING,
              "promptFrontDesk",
              "POST",
              "/projects/container/{projectId}/front-desk/prompt",
              "{\"text\":\"What is ready for dev?\"}",
              200),
          new Interaction(
              ProviderStates.A_DAEMON_WHOSE_FRONT_DESK_IS_RUNNING,
              "getFrontDeskLastAnswer",
              "GET",
              "/projects/container/{projectId}/front-desk/last-answer",
              200),
          new Interaction(
              ProviderStates.A_DAEMON_WHOSE_FRONT_DESK_IS_RUNNING,
              "getFrontDeskTurn",
              "POST",
              "/projects/container/{projectId}/front-desk/turn",
              "{\"marker\":\"desk trigger 00000000-0000-4000-8000-00000000fd03\"}",
              200),
          new Interaction(
              ProviderStates.A_DAEMON_WHOSE_FRONT_DESK_IS_RUNNING,
              "submitFrontDesk",
              "POST",
              "/projects/container/{projectId}/front-desk/submit",
              "{}",
              200),
          new Interaction(
              ProviderStates.A_DAEMON_WHOSE_NAMED_AGENT_IS_RUNNING,
              "promptNamedAgent",
              "POST",
              "/projects/container/{projectId}/named-agents/{name}/prompt",
              "{\"text\":\"Pitch a calmer header.\"}",
              200),
          new Interaction(
              ProviderStates.A_DAEMON_WHOSE_NAMED_AGENT_IS_RUNNING,
              "getNamedAgentLastAnswer",
              "GET",
              "/projects/container/{projectId}/named-agents/{name}/last-answer",
              200),
          new Interaction(
              ProviderStates.A_DAEMON_WHOSE_NAMED_AGENT_IS_RUNNING,
              "listNamedAgents",
              "GET",
              "/projects/container/{projectId}/named-agents",
              200),
          new Interaction(
              ProviderStates.A_DAEMON_THAT_RAN_ONE_COMMAND,
              "listCommands",
              "GET",
              "/projects/container/{projectId}/commands",
              200),
          new Interaction(
              ProviderStates.A_DAEMON_THAT_RAN_ONE_COMMAND,
              "listCommandActions",
              "GET",
              "/projects/container/{projectId}/commands/actions",
              200),
          new Interaction(
              ProviderStates.A_DAEMON_THAT_RAN_ONE_COMMAND,
              "getCommand",
              "GET",
              "/projects/container/{projectId}/commands/{commandId}",
              200),
          new Interaction(
              ProviderStates.A_DAEMON_THAT_RAN_ONE_COMMAND,
              "getCommandLog",
              "GET",
              "/projects/container/{projectId}/commands/{commandId}/log",
              200),
          new Interaction(
              ProviderStates.A_DAEMON_THAT_RAN_ONE_COMMAND,
              "terminateCommand",
              "POST",
              "/projects/container/{projectId}/commands/{commandId}/terminate",
              200),
          new Interaction(
                  ProviderStates.A_DAEMON_THAT_RAN_ONE_COMMAND,
                  "launchCommand",
                  "POST",
                  "/projects/container/{projectId}/commands",
                  "{\"actionId\":\"check\"}",
                  200)
              .frozen(),
          new Interaction(
              ProviderStates.A_DAEMON_THAT_DROVE_ONE_AGENT_SESSION,
              "listAgentSessions",
              "GET",
              "/projects/container/{projectId}/agent-sessions",
              200),
          new Interaction(
              ProviderStates.A_DAEMON_WHOSE_AGENTS_ARE_NOT_WIRED_YET,
              "launchAgent",
              "POST",
              "/projects/container/{projectId}/agents",
              "{\"scope\":\"REPOSITORY\",\"surface\":\"project.work\"}",
              503),
          new Interaction(
              ProviderStates.A_DAEMON_WHOSE_AGENTS_ARE_NOT_WIRED_YET,
              "openAgentSignIn",
              "POST",
              "/projects/container/{projectId}/agents/sign-in",
              "{\"agentType\":\"CLAUDE\"}",
              503),
          new Interaction(
              ProviderStates.A_DAEMON_WAITING_FOR_SESSION_CREDENTIALS,
              "launchAgent",
              "POST",
              "/projects/container/{projectId}/agents",
              "{\"scope\":\"REPOSITORY\",\"surface\":\"project.work\"}",
              503));

  private static final ObjectMapper JSON = new ObjectMapper();

  @TempDir Path root;

  @Test
  void goldenMastersMatchTheProvider() throws Exception {
    Path dir = GoldenFiles.repositoryRoot().resolve("golden-masters");
    boolean update = GoldenFiles.updating();
    List<String> failures = new ArrayList<>();
    Set<String> written = new TreeSet<>();
    ProviderStates states = new ProviderStates();

    Map<String, ObjectNode> indexStates = new TreeMap<>();
    Map<String, Map<String, ObjectNode>> indexOperations = new TreeMap<>();

    for (Interaction interaction : INTERACTIONS) {
      JsonNode body;
      Map<String, String> params;
      try (ProviderStates.Setup setup = states.setUp(interaction.state(), root)) {
        params = setup.params();
        body = call(interaction, params, setup.api().port());
      }
      String slug = ProviderStates.slug(interaction.state());
      String file = slug + "/" + interaction.operationId() + ".json";

      // The params are fixed and already frozen-shaped, so seeding them as their own committed form
      // pins each to its own number and the answer's generated ids number above them.
      Freezer freezer = interaction.freeze() ? new Freezer().seed(params, params) : null;
      if (freezer != null) {
        body = freezer.freeze(body);
      }
      ObjectNode frozenParams = JsonNodeFactory.instance.objectNode();
      params.forEach(
          (key, value) ->
              frozenParams.put(key, freezer == null ? value : freezer.freezeParam(value)));
      ObjectNode state = indexStates.get(slug);
      if (state == null) {
        state = JsonNodeFactory.instance.objectNode();
        state.put("name", interaction.state());
        state.put("slug", slug);
        state.set("params", frozenParams);
        state.set("dependsOn", JsonNodeFactory.instance.arrayNode());
        indexStates.put(slug, state);
      } else if (!state.get("params").equals(frozenParams)) {
        failures.add("State '" + interaction.state() + "' gave different params per operation");
      }

      ObjectNode operation = JsonNodeFactory.instance.objectNode();
      operation.put("operationId", interaction.operationId());
      operation.put("method", interaction.method());
      operation.put("path", interaction.path());
      if (interaction.body() != null) {
        operation.set("body", JSON.readTree(interaction.body()));
      }
      operation.put("status", interaction.status());
      operation.put("file", file);
      ObjectNode frozen = operation.putObject("frozen");
      ArrayNode ids = frozen.putArray("ids");
      ArrayNode instants = frozen.putArray("instants");
      ArrayNode strings = frozen.putArray("strings");
      if (freezer != null) {
        freezer.idPaths().forEach(ids::add);
        freezer.instantPaths().forEach(instants::add);
        freezer.stringPaths().forEach(strings::add);
      }
      frozen.putNull("listFilteredTo");
      if (indexOperations
              .computeIfAbsent(slug, k -> new TreeMap<>())
              .put(interaction.operationId(), operation)
          != null) {
        failures.add("Duplicate interaction " + file);
      }

      written.add(file);
      check(dir.resolve(file), GoldenJson.render(body), update, failures);
    }

    ObjectNode index = JsonNodeFactory.instance.objectNode();
    index.put("formatVersion", FORMAT_VERSION);
    index.put("provider", PROVIDER);
    ArrayNode stateArray = index.putArray("states");
    indexStates.forEach(
        (slug, state) -> {
          ArrayNode operations = state.putArray("operations");
          indexOperations.get(slug).values().forEach(operations::add);
          stateArray.add(state);
        });
    written.add("index.json");
    check(dir.resolve("index.json"), GoldenJson.render(index), update, failures);

    for (String stale : committedJson(dir)) {
      if (written.contains(stale)) {
        continue;
      }
      if (update) {
        Files.delete(dir.resolve(stale));
      } else {
        failures.add(
            dir.resolve(stale)
                + " is committed but no interaction records it any more — rerun with"
                + " -Dgolden.update=true to delete it.");
      }
    }

    if (!failures.isEmpty()) {
      throw new AssertionError(String.join("\n\n", failures));
    }
  }

  /** The daemon's answer, asked with the bearer the state names, as qits-projects asks it. */
  private static JsonNode call(Interaction interaction, Map<String, String> params, int port)
      throws Exception {
    String path = interaction.path();
    for (Map.Entry<String, String> param : params.entrySet()) {
      path = path.replace("{" + param.getKey() + "}", param.getValue());
    }
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Authorization", "Bearer " + params.get("apiToken"));
    if (interaction.body() == null) {
      builder.method(interaction.method(), HttpRequest.BodyPublishers.noBody());
    } else {
      builder
          .header("Content-Type", "application/json")
          .method(interaction.method(), HttpRequest.BodyPublishers.ofString(interaction.body()));
    }
    HttpRequest request = builder.build();
    HttpResponse<String> response;
    try (HttpClient client = HttpClient.newHttpClient()) {
      response = client.send(request, HttpResponse.BodyHandlers.ofString());
    }
    if (response.statusCode() != interaction.status()) {
      throw new AssertionError(
          interaction.method()
              + " "
              + path
              + " in state '"
              + interaction.state()
              + "' answered "
              + response.statusCode()
              + ", expected "
              + interaction.status()
              + ": "
              + response.body());
    }
    return JSON.readTree(response.body());
  }

  private static void check(Path golden, String actual, boolean update, List<String> failures) {
    String failure = GoldenFiles.check(golden, actual, update, UnaryOperator.identity());
    if (failure != null) {
      failures.add(failure);
    }
  }

  /** Every committed {@code .json} under the directory, relative and {@code /}-separated. */
  private static List<String> committedJson(Path dir) throws IOException {
    if (!Files.isDirectory(dir)) {
      return List.of();
    }
    try (Stream<Path> files = Files.walk(dir)) {
      return files
          .filter(Files::isRegularFile)
          .filter(p -> p.getFileName().toString().endsWith(".json"))
          .map(p -> dir.relativize(p).toString().replace('\\', '/'))
          .sorted()
          .toList();
    }
  }
}
