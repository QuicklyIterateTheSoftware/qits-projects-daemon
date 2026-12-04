package eu.wohlben.qits.projectsdaemon;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Sends every git push in the container to the push base qits-projects names (qits-3142): {@code
 * QITS_PROJECTS_DAEMON_GIT_PUSH_URL}, from the githost-go-writes toggle when the desk was created.
 *
 * <p>When it is set and differs from the clone base {@code QITS_PROJECTS_DAEMON_GIT_BASE}, every
 * process the daemon spawns — its own git, an agent, a command — gets {@code
 * url.<push base>/.pushInsteadOf=<clone base>/} through {@code GIT_CONFIG_COUNT}/{@code
 * GIT_CONFIG_KEY_n}/{@code GIT_CONFIG_VALUE_n}, appended to any it already has. So agent reads move
 * no pushes, and the desk agent's own {@code git push} goes there too.
 *
 * <p>{@code pushInsteadOf} and not a {@code pushurl}: git applies {@code insteadOf} rewrites to an
 * explicit pushurl, and on a runner node the mirror's routing file rewrites the githost base to the
 * read-only mirror. Nothing is ever written into {@code /workspace}'s git config (the checkout
 * follower's never-write rule). Unset, blank or equal to the clone base: nothing is added.
 *
 * <p>Temporary: goes with the githost toggles, qits-3168.
 */
final class GitPushBase {

  static final String PUSH_URL = "QITS_PROJECTS_DAEMON_GIT_PUSH_URL";
  static final String GIT_BASE = "QITS_PROJECTS_DAEMON_GIT_BASE";

  static final String COUNT = "GIT_CONFIG_COUNT";
  static final String KEY = "GIT_CONFIG_KEY_";
  static final String VALUE = "GIT_CONFIG_VALUE_";

  private GitPushBase() {}

  /** The daemon's own environment: where the two bases are read and a child inherits from. */
  static Supplier<Map<String, String>> daemonEnvironment = System::getenv;

  /**
   * The entries to add to a child whose environment reads {@code view}: empty when the push base is
   * unset or equal to the clone base, or when {@code view} already carries the rewrite.
   */
  static Map<String, String> entries(String cloneBase, String pushBase, Map<String, String> view) {
    String clone = trimmed(cloneBase);
    String push = trimmed(pushBase);
    if (clone.isEmpty() || push.isEmpty() || clone.equals(push)) {
      return Map.of();
    }
    String key = "url." + push + "/.pushInsteadOf";
    String value = clone + "/";
    int count = count(view.get(COUNT));
    for (int i = 0; i < count; i++) {
      if (key.equals(view.get(KEY + i)) && value.equals(view.get(VALUE + i))) {
        return Map.of();
      }
    }
    Map<String, String> out = new LinkedHashMap<>();
    out.put(KEY + count, key);
    out.put(VALUE + count, value);
    out.put(COUNT, Integer.toString(count + 1));
    return out;
  }

  /** {@link #entries} for this container, reading the bases from the daemon's environment. */
  static Map<String, String> entries(Map<String, String> view) {
    Map<String, String> env = daemonEnvironment.get();
    return entries(env.get(GIT_BASE), env.get(PUSH_URL), view);
  }

  /** Adds the rewrite to a {@link ProcessBuilder#environment()}, in place. */
  static void applyTo(Map<String, String> processEnvironment) {
    processEnvironment.putAll(entries(processEnvironment));
  }

  /**
   * {@code overlay} with the rewrite added, for a child spawned with the daemon's environment and
   * {@code overlay} laid over it. A blank value in the overlay is a removal.
   */
  static Map<String, String> overlay(Map<String, String> overlay) {
    Map<String, String> view = new HashMap<>(daemonEnvironment.get());
    if (overlay != null) {
      overlay.forEach(
          (name, value) -> {
            if (value == null || value.isEmpty()) {
              view.remove(name);
            } else {
              view.put(name, value);
            }
          });
    }
    Map<String, String> added = entries(view);
    if (added.isEmpty()) {
      return overlay;
    }
    Map<String, String> out = overlay == null ? new HashMap<>() : new HashMap<>(overlay);
    out.putAll(added);
    return out;
  }

  private static int count(String text) {
    if (text == null || text.isBlank()) {
      return 0;
    }
    try {
      return Math.max(0, Integer.parseInt(text.trim()));
    } catch (NumberFormatException e) {
      return 0;
    }
  }

  private static String trimmed(String base) {
    String out = base == null ? "" : base.trim();
    while (out.endsWith("/")) {
      out = out.substring(0, out.length() - 1);
    }
    return out;
  }
}
