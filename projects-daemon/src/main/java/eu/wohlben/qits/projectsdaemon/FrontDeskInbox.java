package eu.wohlben.qits.projectsdaemon;

import eu.wohlben.qits.commands.GuardedInput;
import eu.wohlben.qits.projectsdaemon.SessionKeeper.Scheduler;
import eu.wohlben.qits.projectsdaemon.protocol.DaemonProtocol.AgentState;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.jboss.logging.Logger;

/**
 * Turns typed into the front desk on qits' behalf (qits-1572): {@code POST /front-desk/prompt}
 * lands here, and {@code GET /front-desk/last-answer} reads the desk's answer back.
 *
 * <p><b>Only the keeper's own session.</b> A prompt goes to {@link
 * FrontDeskKeeper#keptCommandId()} — the session that holds the delivery rights — and never to a
 * {@code project.work} session a person started. No kept command running: {@link Kind#NO_DESK}.
 *
 * <p><b>Typed now, or queued.</b> A prompt is typed at once when the desk is RUNNING, its last hook
 * state is exactly {@code IDLE}, nothing is queued ahead of it, no turn the inbox typed is still
 * waiting to start, and no person holds an unsent draft there. Anything else appends it to a FIFO
 * of {@link #CAPACITY}; a full FIFO answers {@link Kind#FULL}. Every {@code IDLE} activity of the
 * kept command ({@link #onActivity}, fed by {@link HookWebhook}) flushes exactly one queued turn;
 * one held for a draft stays at the head for the next {@code IDLE}. The queue survives a relaunch
 * of the desk: the new session's {@code SessionStart} is an {@code IDLE} like any other.
 *
 * <p><b>Typed but not started.</b> Between the keystrokes and the {@code UserPromptSubmit} that
 * turns the desk {@code BUSY} the stored state still reads {@code IDLE}. A second write in that
 * gap would land in the first turn's input, so a typed turn counts as pending until any non-{@code
 * IDLE} activity arrives. It is the inbox's own unsent draft, which the registry's draft flag (the
 * person's keystrokes only) never sees, so it does not simply expire (qits-2840: on 2026-11-29 the
 * desk's Enter became a newline, and the 15:31Z trigger was typed onto the unsent 15:07Z one once
 * the grace ran out). When {@link #START_GRACE_MS} pass with no hook, the transcript decides: a real
 * prompt recorded since the turn was typed releases it (a hook that never comes must not wedge the
 * desk). Otherwise the turn is still in the input line: one lone Enter is pressed, unless a person
 * holds a draft there, and the grace starts again. A turn that still did not start stays pending,
 * and nothing more is typed on top of it, until its hook, a person's Enter or the transcript shows
 * it taken.
 *
 * <p><b>The only writer the daemon has.</b> Nothing else types into the desk on a schedule
 * (qits-1597): every inbox write holds one monitor, so two prompts never interleave keystrokes.
 *
 * <p><b>One per named agent, too</b> (qits-2154, {@link NamedAgentHost}): the same class over that
 * agent's kept command instead of the desk's, with one difference the desk never has — a named
 * agent is started <em>by</em> its first prompt, so while its key is wanted and its session is still
 * launching ({@code launching}) a prompt is queued rather than refused, and the new session's first
 * {@code IDLE} types it. The desk's inbox is built with {@code launching} always false, so its
 * behaviour is exactly what it was.
 */
final class FrontDeskInbox {

  private static final Logger LOG = Logger.getLogger(FrontDeskInbox.class);

  /** How many turns may wait for the desk. */
  static final int CAPACITY = 16;

  /**
   * How long a typed turn may go without a hook confirming it started before the transcript is
   * consulted, and again after the lone Enter that follows.
   */
  static final long START_GRACE_MS = 30_000;

  /** What became of one prompt. */
  enum Kind {
    DELIVERED,
    QUEUED,
    FULL,
    NO_DESK
  }

  /**
   * One prompt's outcome.
   *
   * @param commandId the kept command, null for {@link Kind#NO_DESK}
   * @param state its last hook state, null when none was heard
   * @param position the 1-based place in the queue for {@link Kind#QUEUED}, else null
   */
  record Outcome(Kind kind, String commandId, String state, Integer position) {}

  /**
   * The desk's latest answer: the assistant text after the last real user prompt.
   *
   * @param text null when there is none yet
   * @param at the timestamp of the last entry the text came from, null with it
   * @param sessionId the Claude session, when the transcript names one
   */
  record Answer(String commandId, String sessionId, String state, String text, String at) {}

  /**
   * Whether a typed turn reached the session (qits-2839): what qits asks before it calls a desk
   * trigger window delivered, since written keystrokes are not a taken turn.
   *
   * @param commandId the command whose transcript was read for the marker
   * @param keptCommandId the kept command now, null when none runs
   * @param takenAt the timestamp of the first real user prompt carrying the marker, null if none
   * @param queued whether a turn carrying the marker still waits in the inbox, untyped
   * @param lastPromptAt the timestamp of the kept command's latest real user prompt, null if none
   */
  record Turn(
      String commandId,
      String keptCommandId,
      String takenAt,
      boolean queued,
      String lastPromptAt) {}

  /**
   * One lone Enter's outcome (qits-2839).
   *
   * @param submitted whether it was written
   * @param commandId the kept command it went to, null when none runs
   */
  record Submit(boolean submitted, String commandId) {}

  private final Supplier<Optional<String>> frontDesk;
  private final BooleanSupplier launching;
  private final String label;
  private final DeliveryKeeper.Session session;
  private final Function<String, List<String>> transcript;
  private final Scheduler scheduler;
  private final LongSupplier clock;

  private final Object lock = new Object();

  // Guarded by lock.
  private final Deque<String> queue = new ArrayDeque<>();
  private long typedAt = -1;

  /** Where the pending turn's current grace started: its typing, or the lone Enter after it. */
  private long graceFrom = -1;

  /** Whether the lone Enter for the pending turn was pressed already. */
  private boolean enterPressed;

  /** Whether the log already said the pending turn is held. */
  private boolean heldLogged;

  /**
   * @param frontDesk the keeper's own command ({@link FrontDeskKeeper#keptCommandId()})
   * @param session the seam the inbox types through ({@link DeliveryKeeper.Session})
   * @param transcript the raw TRANSCRIPT channel lines of a command, oldest first
   * @param scheduler where a flush runs, off the hook webhook's event loop
   */
  FrontDeskInbox(
      Supplier<Optional<String>> frontDesk,
      DeliveryKeeper.Session session,
      Function<String, List<String>> transcript,
      Scheduler scheduler,
      LongSupplier clock) {
    this(frontDesk, () -> false, "Front desk", session, transcript, scheduler, clock);
  }

  /**
   * An inbox over any kept command — a named agent's (qits-2154).
   *
   * @param target the kept command prompts go to, empty while none runs
   * @param launching whether the session is wanted and still launching: a prompt then queues for
   *     its first {@code IDLE} instead of being refused {@link Kind#NO_DESK}
   * @param label how the log names it ({@code Front desk}, {@code Named agent ui-builder})
   */
  FrontDeskInbox(
      Supplier<Optional<String>> target,
      BooleanSupplier launching,
      String label,
      DeliveryKeeper.Session session,
      Function<String, List<String>> transcript,
      Scheduler scheduler,
      LongSupplier clock) {
    this.frontDesk = target;
    this.launching = launching;
    this.label = label;
    this.session = session;
    this.transcript = transcript;
    this.scheduler = scheduler;
    this.clock = clock;
  }

  /** Type {@code text} into the front desk now if it is idle, else queue it. */
  Outcome prompt(String text) {
    synchronized (lock) {
      Optional<String> kept = frontDesk.get();
      if (kept.isEmpty() || !session.running(kept.get())) {
        if (!launching.getAsBoolean()) {
          return new Outcome(Kind.NO_DESK, null, null, null);
        }
        // Wanted and not up yet: the turn waits for the session's first IDLE, like a busy one's.
        if (queue.size() >= CAPACITY) {
          LOG.infof("%s prompt refused: the inbox is full (%d turns).", label, CAPACITY);
          return new Outcome(Kind.FULL, null, null, null);
        }
        queue.addLast(text);
        LOG.debugf("%s prompt queued at %d while it launches.", label, queue.size());
        return new Outcome(Kind.QUEUED, null, null, queue.size());
      }
      String commandId = kept.get();
      String state = session.activityState(commandId).orElse(null);
      if (queue.isEmpty() && !awaitingStart() && AgentState.IDLE.equalsIgnoreCase(state)) {
        long started = clock.getAsLong();
        GuardedInput written = session.send(commandId, text);
        if (written == GuardedInput.WRITTEN) {
          typed(started);
          LOG.debugf("%s prompt typed into %s.", label, commandId);
          return new Outcome(Kind.DELIVERED, commandId, state, null);
        }
        if (written == GuardedInput.NOT_RUNNING) {
          return new Outcome(Kind.NO_DESK, null, null, null);
        }
        // Held for a person's draft: it waits its turn like a busy desk's would.
      }
      if (queue.size() >= CAPACITY) {
        LOG.infof("%s prompt refused: the inbox is full (%d turns).", label, CAPACITY);
        return new Outcome(Kind.FULL, commandId, state, null);
      }
      queue.addLast(text);
      LOG.debugf("%s prompt queued at %d (desk %s).", label, queue.size(), state);
      return new Outcome(Kind.QUEUED, commandId, state, queue.size());
    }
  }

  /**
   * One activity of a command, as {@link HookWebhook} stores it. Only the kept command's matter: a
   * non-IDLE state confirms a typed turn started, an IDLE one flushes one queued turn (off the
   * caller's thread — the webhook answers on the event loop).
   */
  void onActivity(String commandId, String state) {
    if (commandId == null || !frontDesk.get().map(commandId::equals).orElse(false)) {
      return;
    }
    if (!AgentState.IDLE.equalsIgnoreCase(state)) {
      synchronized (lock) {
        typedAt = -1;
      }
      return;
    }
    scheduler.schedule(this::flushOne, 0);
  }

  /** Type the head of the queue, if the desk is idle; keep it when a draft holds it back. */
  void flushOne() {
    synchronized (lock) {
      if (queue.isEmpty() || awaitingStart()) {
        return;
      }
      Optional<String> kept = frontDesk.get();
      if (kept.isEmpty() || !session.running(kept.get())) {
        return;
      }
      String commandId = kept.get();
      if (!session
          .activityState(commandId)
          .map(AgentState.IDLE::equalsIgnoreCase)
          .orElse(false)) {
        return;
      }
      long started = clock.getAsLong();
      GuardedInput written = session.send(commandId, queue.peekFirst());
      if (written == GuardedInput.WRITTEN) {
        queue.removeFirst();
        typed(started);
        LOG.debugf(
            "%s queued turn typed into %s; %d still queued.", label, commandId, queue.size());
      } else {
        LOG.debugf("%s queued turn kept: %s.", label, written);
      }
    }
  }

  /**
   * Whether a turn carrying {@code marker} reached {@code commandId}'s transcript — the kept
   * command's when null — and whether one still waits untyped here. Empty when neither a command
   * is named nor one is kept.
   */
  Optional<Turn> turn(String marker, String commandId) {
    String kept = frontDesk.get().orElse(null);
    String target = commandId == null || commandId.isBlank() ? kept : commandId;
    if (target == null) {
      return Optional.empty();
    }
    boolean queued;
    synchronized (lock) {
      queued = queue.stream().anyMatch(text -> text.contains(marker));
    }
    List<String> lines = transcriptOf(target);
    String takenAt = promptAt(lines, marker);
    String lastPromptAt =
        kept == null ? null : lastPromptAt(kept.equals(target) ? lines : transcriptOf(kept));
    return Optional.of(new Turn(target, kept, takenAt, queued, lastPromptAt));
  }

  /**
   * Writes one lone Enter into the kept command, under the lock every write holds, so it never
   * lands inside a turn being typed: what submits a turn left in the input line (qits-2839).
   */
  Submit submit() {
    synchronized (lock) {
      Optional<String> kept = frontDesk.get();
      if (kept.isEmpty() || !session.running(kept.get())) {
        return new Submit(false, null);
      }
      boolean written = session.submit(kept.get());
      LOG.infof("%s: a lone Enter %s %s.", label, written ? "written into" : "not written to", kept.get());
      return new Submit(written, kept.get());
    }
  }

  private List<String> transcriptOf(String commandId) {
    try {
      List<String> lines = transcript.apply(commandId);
      return lines == null ? List.of() : lines;
    } catch (RuntimeException e) {
      LOG.debugf(
          "Could not read the %s transcript: %s", label.toLowerCase(Locale.ROOT), e.getMessage());
      return List.of();
    }
  }

  /**
   * The timestamp of the first real user prompt whose text carries {@code marker} — main-chain,
   * not meta, not only tool results, as {@link #answerOf} reads a prompt — or null.
   */
  static String promptAt(List<String> lines, String marker) {
    for (String line : lines) {
      JsonObject entry = promptEntry(line);
      if (entry != null && promptText(entry).contains(marker)) {
        return entry.getValue("timestamp") instanceof String ts ? ts : null;
      }
    }
    return null;
  }

  /** The timestamp of the last real user prompt, or null. */
  static String lastPromptAt(List<String> lines) {
    String at = null;
    for (String line : lines) {
      JsonObject entry = promptEntry(line);
      if (entry != null && entry.getValue("timestamp") instanceof String ts) {
        at = ts;
      }
    }
    return at;
  }

  /** The entry when it is a real user prompt, else null. */
  private static JsonObject promptEntry(String line) {
    JsonObject entry = parse(line);
    if (entry == null
        || entry.getBoolean("isSidechain", false)
        || entry.getBoolean("isMeta", false)
        || !"user".equals(entry.getValue("type"))) {
      return null;
    }
    JsonObject message = entry.getValue("message") instanceof JsonObject m ? m : new JsonObject();
    return isPrompt(message.getValue("content")) ? entry : null;
  }

  /** A prompt entry's text: its string content, or its text blocks joined. */
  private static String promptText(JsonObject entry) {
    JsonObject message = entry.getValue("message") instanceof JsonObject m ? m : new JsonObject();
    return String.join("\n", textBlocks(message.getValue("content")));
  }

  /** Whether turns wait: queued, or typed and not yet started. For a test. */
  boolean pending() {
    synchronized (lock) {
      return !queue.isEmpty() || awaitingStart();
    }
  }

  /** How many turns wait. For a test and the log. */
  int queued() {
    synchronized (lock) {
      return queue.size();
    }
  }

  /** A turn was typed, its first keystroke at {@code started}: it is pending until it starts. */
  private void typed(long started) {
    typedAt = started;
    graceFrom = started;
    enterPressed = false;
    heldLogged = false;
  }

  /**
   * Whether a turn the inbox typed may still sit unsent in the input line. Within the grace, yes.
   * After it, the transcript decides, then one lone Enter, then the turn stays held (see the class
   * comment). Callers hold the lock.
   */
  private boolean awaitingStart() {
    if (typedAt < 0) {
      return false;
    }
    long now = clock.getAsLong();
    if (now - graceFrom < START_GRACE_MS) {
      return true;
    }
    Optional<String> kept = frontDesk.get();
    if (kept.isEmpty() || !session.running(kept.get())) {
      // The session it was typed into is gone, and its input line with it.
      typedAt = -1;
      return false;
    }
    String commandId = kept.get();
    if (promptSince(transcriptOf(commandId), typedAt)) {
      LOG.debugf("%s: the typed turn reached the transcript without a hook.", label);
      typedAt = -1;
      return false;
    }
    if (!enterPressed && !session.hasDraft(commandId)) {
      enterPressed = true;
      boolean written = session.submit(commandId);
      LOG.infof(
          "%s: the turn typed into %s did not start within %d ms; a lone Enter %s.",
          label, commandId, START_GRACE_MS, written ? "was pressed" : "could not be written");
      // A new grace for that Enter; typedAt stays the turn's start, for the transcript check.
      graceFrom = now;
      return true;
    }
    if (!heldLogged) {
      heldLogged = true;
      LOG.warnf(
          "%s: the turn typed into %s is still unsent in its input line; nothing more is typed on"
              + " top of it until it is submitted.",
          label, commandId);
    }
    return true;
  }

  /** Whether a real user prompt was recorded at or after {@code since} (epoch millis). */
  static boolean promptSince(List<String> lines, long since) {
    for (String line : lines) {
      JsonObject entry = promptEntry(line);
      if (entry != null
          && entry.getValue("timestamp") instanceof String ts
          && epochMillis(ts) >= since) {
        return true;
      }
    }
    return false;
  }

  private static long epochMillis(String timestamp) {
    try {
      return java.time.Instant.parse(timestamp).toEpochMilli();
    } catch (RuntimeException unreadable) {
      return Long.MIN_VALUE;
    }
  }

  /** The kept command's latest answer, or empty when there is no kept command. */
  Optional<Answer> lastAnswer() {
    Optional<String> kept = frontDesk.get();
    if (kept.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(answerFor(kept.get()));
  }

  /**
   * {@code commandId}'s latest answer, whether or not it is the kept command now — a named agent's
   * last session after it stopped ({@link NamedAgentHost}).
   */
  Answer answerFor(String commandId) {
    String state = session.activityState(commandId).orElse(null);
    List<String> lines;
    try {
      lines = transcript.apply(commandId);
    } catch (RuntimeException e) {
      LOG.debugf(
          "Could not read the %s transcript: %s", label.toLowerCase(Locale.ROOT), e.getMessage());
      lines = List.of();
    }
    return answerOf(commandId, state, lines == null ? List.of() : lines);
  }

  /**
   * The answer in a raw Claude JSONL transcript: the {@code text} blocks of the main-chain
   * assistant entries after the last real user prompt, joined by a blank line. A user entry made
   * only of {@code tool_result}s is not a prompt, and neither is a meta or sidechain one; {@code
   * tool_use} and {@code thinking} blocks are never part of the answer. Unreadable lines are
   * skipped.
   */
  static Answer answerOf(String commandId, String state, List<String> lines) {
    List<String> texts = new ArrayList<>();
    String at = null;
    String sessionId = null;
    for (String line : lines) {
      JsonObject entry = parse(line);
      if (entry == null || entry.getBoolean("isSidechain", false)) {
        continue;
      }
      if (entry.getValue("sessionId") instanceof String id && !id.isBlank()) {
        sessionId = id;
      }
      String type = entry.getValue("type") instanceof String t ? t : "";
      JsonObject message =
          entry.getValue("message") instanceof JsonObject m ? m : new JsonObject();
      if ("user".equals(type)) {
        if (!entry.getBoolean("isMeta", false) && isPrompt(message.getValue("content"))) {
          texts.clear();
          at = null;
        }
      } else if ("assistant".equals(type)) {
        List<String> blocks = textBlocks(message.getValue("content"));
        if (!blocks.isEmpty()) {
          texts.addAll(blocks);
          at = entry.getValue("timestamp") instanceof String ts ? ts : at;
        }
      }
    }
    String text = texts.isEmpty() ? null : String.join("\n\n", texts);
    return new Answer(commandId, sessionId, state, text, text == null ? null : at);
  }

  /** Whether a user entry's content is a prompt: a string, or any block but a tool result. */
  private static boolean isPrompt(Object content) {
    if (content instanceof String text) {
      return !text.isBlank();
    }
    if (content instanceof JsonArray blocks) {
      for (Object block : blocks) {
        if (block instanceof JsonObject json && !"tool_result".equals(json.getValue("type"))) {
          return true;
        }
      }
    }
    return false;
  }

  private static List<String> textBlocks(Object content) {
    List<String> texts = new ArrayList<>();
    if (content instanceof String text) {
      if (!text.isBlank()) {
        texts.add(text);
      }
    } else if (content instanceof JsonArray blocks) {
      for (Object block : blocks) {
        if (block instanceof JsonObject json
            && "text".equals(json.getValue("type"))
            && json.getValue("text") instanceof String text
            && !text.isBlank()) {
          texts.add(text);
        }
      }
    }
    return texts;
  }

  private static JsonObject parse(String line) {
    if (line == null || line.isBlank()) {
      return null;
    }
    try {
      return new JsonObject(line);
    } catch (RuntimeException notJson) {
      return null;
    }
  }

  /** Stop flushing. */
  void stop() {
    scheduler.shutdown();
  }
}
