package eu.wohlben.qits.projectsdaemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link GitPushBase}: with a push base of its own, every push in the container goes there while
 * clones and fetches stay on the clone base (qits-3142; removed with qits-3168).
 */
class GitPushBaseTest {

  private static final String CLONE = "https://githost.qits.example.test/git";
  private static final String PUSH = "https://githost-go.qits.example.test/git";

  @Test
  void unsetBlankOrEqualAddsNothing() {
    assertEquals(Map.of(), GitPushBase.entries(CLONE, null, Map.of()));
    assertEquals(Map.of(), GitPushBase.entries(CLONE, " ", Map.of()));
    assertEquals(Map.of(), GitPushBase.entries(CLONE, CLONE + "/", Map.of()));
    assertEquals(Map.of(), GitPushBase.entries(null, PUSH, Map.of()));
  }

  @Test
  void aPushBaseOfItsOwnIsAPushInsteadOfRule() {
    assertEquals(
        Map.of(
            "GIT_CONFIG_KEY_0", "url." + PUSH + "/.pushInsteadOf",
            "GIT_CONFIG_VALUE_0", CLONE + "/",
            "GIT_CONFIG_COUNT", "1"),
        GitPushBase.entries(CLONE, PUSH, Map.of()));
  }

  @Test
  void itIsAppendedToTheEntriesAlreadyThereAndAddedOnce() {
    Map<String, String> view = new HashMap<>();
    view.put("GIT_CONFIG_COUNT", "2");
    view.put("GIT_CONFIG_KEY_0", "a.b");
    view.put("GIT_CONFIG_VALUE_0", "c");
    view.put("GIT_CONFIG_KEY_1", "d.e");
    view.put("GIT_CONFIG_VALUE_1", "f");
    Map<String, String> added = GitPushBase.entries(CLONE, PUSH, view);
    assertEquals("3", added.get("GIT_CONFIG_COUNT"));
    assertEquals("url." + PUSH + "/.pushInsteadOf", added.get("GIT_CONFIG_KEY_2"));
    assertEquals(CLONE + "/", added.get("GIT_CONFIG_VALUE_2"));

    view.putAll(added);
    assertEquals(Map.of(), GitPushBase.entries(CLONE, PUSH, view), "never twice");
  }

  /** Every spawn seam adds it: an agent's overlay, a library spawn, the daemon's own git. */
  @Test
  void everySpawnSeamCarriesTheRewrite() {
    var saved = GitPushBase.daemonEnvironment;
    GitPushBase.daemonEnvironment =
        () -> Map.of(GitPushBase.GIT_BASE, CLONE, GitPushBase.PUSH_URL, PUSH);
    try {
      String key = "url." + PUSH + "/.pushInsteadOf";
      assertEquals(key, DaemonSecrets.overlay(Map.of(), Map.of()).get("GIT_CONFIG_KEY_0"));
      assertEquals(key, DaemonSecrets.blanked(Map.of()).get("GIT_CONFIG_KEY_0"));
      Map<String, String> own = new HashMap<>(Map.of("GIT_CONFIG_COUNT", "1"));
      DaemonSecrets.scrubDaemon(own);
      assertEquals(key, own.get("GIT_CONFIG_KEY_1"));
      assertEquals("2", own.get("GIT_CONFIG_COUNT"));
      // An overlay a library seam blanks again keeps the one rule.
      Map<String, String> twice = DaemonSecrets.blanked(DaemonSecrets.overlay(Map.of(), Map.of()));
      assertEquals("1", twice.get("GIT_CONFIG_COUNT"));
    } finally {
      GitPushBase.daemonEnvironment = saved;
    }
  }

  /**
   * Real git: a clone from the clone base, with the entries in its environment beside one it
   * already had, pushes to the push base and still fetches from the clone base. The checkout's own
   * config holds no rewrite. Clone-alone: {@code file://} urls, a scratch global config.
   */
  @Test
  void gitPushesToThePushBaseAndFetchesFromTheCloneBase() throws Exception {
    Path root = Files.createTempDirectory("git-push-base");
    try {
      Path gitConfig = root.resolve("gitconfig");
      Files.writeString(
          gitConfig,
          "[user]\n\tname = t\n\temail = t@example.invalid\n[init]\n\tdefaultBranch = main\n");
      Path cloneHost = Files.createDirectories(root.resolve("java"));
      Path pushHost = Files.createDirectories(root.resolve("go"));
      Path seed = Files.createDirectories(root.resolve("seed"));
      git(gitConfig, Map.of(), seed, "init", "-q");
      Files.writeString(seed.resolve("a"), "a\n");
      git(gitConfig, Map.of(), seed, "add", "-A");
      git(gitConfig, Map.of(), seed, "commit", "-qm", "first");
      git(gitConfig, Map.of(), root, "clone", "-q", "--bare", seed.toString(), cloneHost.resolve("repo").toString());
      git(gitConfig, Map.of(), root, "clone", "-q", "--bare", seed.toString(), pushHost.resolve("repo").toString());

      String cloneBase = "file://" + cloneHost;
      String pushBase = "file://" + pushHost;
      Map<String, String> env = new HashMap<>();
      env.put("GIT_CONFIG_COUNT", "1");
      env.put("GIT_CONFIG_KEY_0", "user.name");
      env.put("GIT_CONFIG_VALUE_0", "agent");
      env.putAll(GitPushBase.entries(cloneBase, pushBase, env));

      Path work = root.resolve("work");
      git(gitConfig, env, root, "clone", "-q", cloneBase + "/repo", work.toString());
      Files.writeString(work.resolve("b"), "b\n");
      git(gitConfig, env, work, "add", "-A");
      git(gitConfig, env, work, "commit", "-qm", "second");
      String head = git(gitConfig, env, work, "rev-parse", "HEAD").trim();
      git(gitConfig, env, work, "push", "-q", "origin", "HEAD:main");

      assertEquals(head, git(gitConfig, Map.of(), pushHost.resolve("repo"), "rev-parse", "main").trim());
      assertNotEquals(
          head, git(gitConfig, Map.of(), cloneHost.resolve("repo"), "rev-parse", "main").trim());
      assertEquals(
          "agent", git(gitConfig, env, work, "log", "-1", "--format=%an").trim(), "kept its own");
      assertEquals(
          cloneBase + "/repo",
          git(gitConfig, env, work, "remote", "get-url", "origin").trim(),
          "fetches stay on the clone base");
      assertEquals(
          pushBase + "/repo",
          git(gitConfig, env, work, "remote", "get-url", "--push", "origin").trim());
      assertEquals(
          cloneBase + "/repo",
          git(gitConfig, Map.of(), work, "remote", "get-url", "--push", "origin").trim(),
          "the checkout's own config holds no rewrite");
      assertTrue(
          !Files.readString(work.resolve(".git/config")).contains("pushInsteadOf"),
          "nothing is written into the checkout");
    } finally {
      try (var paths = Files.walk(root)) {
        paths.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(java.io.File::delete);
      }
    }
  }

  private static String git(Path globalConfig, Map<String, String> env, Path dir, String... args)
      throws Exception {
    List<String> argv = new ArrayList<>();
    argv.add("git");
    argv.addAll(List.of(args));
    ProcessBuilder builder = new ProcessBuilder(argv).directory(dir.toFile());
    builder.environment().keySet().removeIf(name -> name.startsWith("GIT_CONFIG_"));
    builder.environment().put("GIT_CONFIG_GLOBAL", globalConfig.toString());
    builder.environment().put("GIT_CONFIG_SYSTEM", "/dev/null");
    builder.environment().putAll(env);
    builder.redirectErrorStream(true);
    Process process = builder.start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    int exit = process.waitFor();
    if (exit != 0) {
      throw new IllegalStateException(
          "git " + String.join(" ", args) + " exited " + exit + ": " + output);
    }
    return output;
  }
}
