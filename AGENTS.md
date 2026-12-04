# qits-projects-daemon

The per-project agent container's process. Adapted from `qits-workspace-daemon`, which stays the
reference implementation: same architecture, one project instead of one workspace, and a lot less
of it.

This file records what changed in the adaptation and the two contracts that reach outside this
repository. Read it before adding anything back.

## Modules

    projects-daemon-protocol/   the wire contract: records, the codec, the constants. No dependencies.
                                Published as `eu.wohlben.qits:qits-projects-daemon-protocol`, and it
                                carries this release's version as the `qits/project-agent` image tag
                                (`ProjectAgentImage`) — see "The published contract" below.
    projects-daemon/            the Quarkus module: sockets, provisioning, the loopback API.

## The harness is a dependency, not a module

`qits-commands` and `qits-coding-agents` used to sit here as two more modules — a copy of
qits-workspace-daemon's, under `eu.wohlben.qits.projectsdaemon.*` package roots. The two copies
drifted (this side grew the tickets desk, that side grew plugins and prompt refinement) because
every harness change had to be written twice, and the second write is what kept not happening. The
**union** of both moved to <https://github.com/QuicklyIterateTheSoftware/qits-coding-agents> and
both daemons depend on the released artifact:

    eu.wohlben.qits:qits-commands        the PTY, the registry, the store, the chat transports
    eu.wohlben.qits:qits-coding-agents   the harnesses, launch rendering, ACP, transcripts, plugins

**What that costs, and it is deliberate.** The coordinate is a released CalVer, so a daemon runs
the library version it was built against and there is no way to change shared harness behaviour and
this daemon in one commit. Harness work is therefore a two-step: prove it in the library's own
suite, release it, then bump `qits-coding-agents.version` in the root pom here and release this.
The library's suite is where harness behaviour is proven now — this repository cannot prove it.

**What stayed here is what is genuinely this product's**, and it is exactly the set of seams the
library declares:

    ProjectContext          extends the library's CheckoutContext with projectId/repoName
    ProjectMcpServers       the MCP servers a launch attaches: ONE, the central `qits` server
    DaemonAgentDefaults     the harness default, activity tracking, the mounted document, the facts
    AgentConfigurationBoot  materializing the per-surface configuration document at boot
    CheckoutFollower        supervising `qits checkout-daemon`, which holds /workspace at what the
                            repositories released; started after the boot provision and the API
    FrontDeskKeeper         keeping the project.work front desk running when the lifecycle is ALWAYS_ON or
                            delivery is on — or, once qits sent `sessions`, while its front-desk entry is
                            RUNNING; started after the follower, only on a successful provision with
                            agents wired; while delivering it tracks and keeps ITS OWN command
    SessionKeeper           the session multiplex (qits-770): one ladder per session key of qits' `sessions`
                            frame, the front desk's being FrontDeskKeeper's; answers with `sessionReport`
    SessionLadder           one key's keep-it-running ladder — launch, backoff, resume, preflight, fail-closed
                            credential, stop — written once; FrontDeskKeeper and every entity key climb it
    FrontDeskSessionRecord  the desk's current session id on the claude volume, at
                            <claudeMount>/.qits/front-desk/<projectId>.session, so a new daemon
                            process resumes it when qits could not store the id
    FrontDeskCredential     the one seam deciding the front desk launch's credential: the `front-desk` session
                            credential once qits sent any; before that (legacy) the delivery token as
                            QITS_TOKEN while delivering, the container's own token otherwise
    DeliveryKeeper          the delivery settings and the front desk session seam; it types nothing — no
                            turn reaches the desk on a schedule (qits-1597)
    FrontDeskInbox          turns qits types into the keeper's own front desk (POST /front-desk/prompt),
                            queued while it is busy, and its last answer (GET /front-desk/last-answer)
    NamedAgentHost          the named agents (qits-2154): one FrontDeskInbox per agent:<name> key of the
                            sessions frame, behind /named-agents; the sessions are SessionKeeper's
    DaemonSecrets           keeping the daemon's secrets — QITS_DELIVERY_TOKEN(_SUBJECT), the API token,
                            its own QITS_TOKEN(_SUBJECT) — out of every child that is not meant to hold them
    SessionCredentialStore  the per-session tokens qits sends over the control socket, by session key, and
                            the grace window before legacy mode

Both library modules are framework-free — no CDI, no JAX-RS, no Jackson — so they cannot read
configuration. `ControlSocket` is the single reader and hands every setting down as a constructor
argument. That is not tidiness: two readers of the hook port is how `HookWebhook` and
`AgentLaunchService` end up bound to different ports, which fails invisibly (the agent runs and
simply never reports lineage).

## The front desk's inbox (qits-1572)

qits-projects reaches the front desk through two loopback API routes (same bearer as every other
route); their JSON is a contract qits-projects passes through verbatim, so keep the field names:

    POST /front-desk/prompt {"text"}  200 {commandId, state, delivered, queued, position}
                                      400 blank/missing text · 409 no kept desk running · 429 queue full
    GET  /front-desk/last-answer      200 {commandId, sessionId, state, text, at} (text/at null: none yet)
                                      404 no kept desk
    POST /front-desk/turn {"marker", "commandId"?}
                                      200 {commandId, keptCommandId, takenAt, queued, lastPromptAt}
                                      400 blank/missing marker · 404 no command named and none kept
    POST /front-desk/submit           200 {commandId, submitted} · 409 no kept desk running

Refusals carry `{"reason"}` (plus this server's usual `message`). `FrontDeskInbox` targets only
`FrontDeskKeeper.keptCommandId()`. A prompt is typed at once when that command is RUNNING, its hook
state is exactly `IDLE`, nothing is queued, no inbox-typed turn is still waiting for its
`UserPromptSubmit` and no draft holds it; otherwise it joins a FIFO of 16. An inbox-typed turn with
no `UserPromptSubmit` is the inbox's own unsent draft, which the registry's draft flag (the person's
keystrokes only) cannot see (qits-2840), so it never simply expires: after a 30 s grace the
transcript decides (a prompt recorded since it was typed releases it), else one lone Enter is pressed
unless a person holds a draft, and after a second grace the turn stays held, with nothing typed on
top of it, until its hook, a person's Enter or the transcript shows it taken. Every `IDLE`
activity of the kept command (`HookWebhook.setActivityListener`) flushes exactly one queued turn; a
draft keeps it at the head. The inbox is the only writer the daemon has into the desk — nothing types
turns on a schedule (qits-1597) — and every inbox write holds one lock, so keystrokes never interleave.
A written turn is not a taken one (qits-2839): `turn` is how qits checks. It
reads the named command's TRANSCRIPT (the kept one's by default) for the first real user prompt whose
text carries `marker` (qits sends `desk trigger <window id>`) and answers its timestamp as `takenAt`,
whether a queued turn still carries it, and the kept command's latest prompt as `lastPromptAt`.
`submit` writes one lone Enter (`TerminalTurns.enter()`) under the inbox's lock: qits sends it once
when a typed trigger has not reached the transcript within its bound. The last answer is
the `text` blocks of the main-chain assistant entries after the last real user prompt on the
TRANSCRIPT channel — `tool_result` user entries, meta and sidechain entries are not prompts, and
`tool_use`/`thinking` blocks are never part of it.

## Named agents (qits-2154)

A **named agent** is a further kept Claude session in the desk's container, beside the front desk:
tied to no entity, one per project and name, on its own surface and its own credential. `ui-builder`
(surface `project.ui-builder`) is the pilot. The front desk is not one of them here — it keeps
`FrontDeskKeeper`, its inbox and `/front-desk/*` exactly as they were.

It is nothing but a key of the session multiplex: `agent:<name>`, the name matching
`[a-z][a-z0-9-]{0,31}` (`NamedAgents` in the protocol module: `KEY_PREFIX`, `namedAgentKey(name)`,
`namedAgentName(key)`, `validName`). qits sends it in `sessions` (its surface, `entity` null, its
`resumeSessionId`) and `sessionCredentials` (the token it runs on) only to a daemon announcing
capability 4. `SessionKeeper` runs it on the generic ladder; its surface is never `project.work`, so
the desk's `holdOff` (a live `project.work` session) never sees it. Beside the ladder's rules it keeps
the desk's session record, at `<claudeMount>/.qits/named-agents/<projectId>/<name>.session`
(`FrontDeskSessionRecord.ofNamedAgent`), its resume when qits names none.

Three loopback routes, same bearer, the desk's bodies for prompt and answer:

    GET  /named-agents                     200 {agents: [{name, key, surface, state, commandId, sessionId}]}
                                           in the frame's order; state is the key's sessionReport state
    POST /named-agents/{name}/prompt {"text"}   200 {commandId, state, delivered, queued, position}
                                           400 blank text or malformed name · 404 not in the frame ·
                                           409 not running · 429 queue full
    GET  /named-agents/{name}/last-answer  200 {commandId, sessionId, state, text, at} · 400 · 404

The one difference from the desk's inbox: a named agent is started *by* being prompted, so while its
key is `STARTING` a prompt queues (`commandId`/`state` null, a `position`) and the new session's first
`IDLE` types it. A `STOPPED` or `FAILED` agent answers 409. Its last answer outlives the session that
gave it (the last command this process saw it run), and is all-null before it ran at all. The
terminal is the existing `WS /terminal/commands/{commandId}`.

## The clone-alone rule

`./mvnw verify` must be green from a clone of this repository alone: no monorepo, no sibling
checkouts, no docker. Nothing here may depend on a `-SNAPSHOT` this repository does not build.

The rule gained one word with the harness cutover: **no network beyond Maven Central and the
platform's own Maven registry**, where `eu.wohlben.qits:qits-coding-agents` is published. That is
why the root pom now declares a `qits-maven` repository and why both CI recipes and
`docker/Dockerfile` derive `https://registry.qits.$QITS_DOMAIN/artifacts/maven/maven` (qits-731) — the
id has to stay `qits-maven` or the settings file's exact-id mirror stops outranking Maven's
http-repository blocker.

Tests that need a PTY are `@EnabledOnOs(LINUX)` — `ForeignPty` calls libc through
`java.lang.foreign`, and the descriptors are Linux ABI. Keep that annotation on anything that
spawns.

## The published contract

`projects-daemon-protocol` is **a released jar**, `eu.wohlben.qits:qits-projects-daemon-protocol`,
and qits-projects-service depends on it. It was a source module vendored into that repository until
the agent image version became a pom line there; the vendoring contract this section used to record
is repealed, and with it the three-edit ordering that ended in editing a copy.

**Its version is the `qits/project-agent` image tag.** `ProjectAgentImage.VERSION` is this module's
`${project.version}`, filtered into a resource at build time, and the release pipeline tags both
images with the version it stamped that pom with. So the thing a consumer must pin and the thing it
must speak are one artifact and one release, and there is no way to bump one without the other.

A change to the protocol is therefore:

1. the record and the `DaemonProtocol` constants here,
2. `DaemonCodecTest` here, green,
3. handled in qits-projects-service — **in its own release, after this one**. The module is not
   mirrored there any more: the new message reaches that repository as a version bump on its pom and
   is gated by *its* release request. That is slower than editing a vendored copy and it is the
   point — the host that must understand a frame is the one whose gate now sees the change.

Bump `CAPABILITY_VERSION` whenever the backend must branch on the change (2: `sessionCredentials`,
qits-1482 — sent only to a daemon announcing 2; 3: `sessions`/`sessionReport`, the session multiplex,
qits-770 — `sessions` sent only to a daemon announcing 3; 4: named agents, `agent:<name>` keys and
`/named-agents`, qits-2154). It starts at **1**, not
at the workspace daemon's 4: the two protocols share a shape and a lineage but not a namespace,
and a shared number would suggest a compatibility relation that does not exist. Version 1 already
binds loopback and serves `OpenStream`, which the workspace daemon only reached at 4 — there is no
reason to reproduce the versions it took to get there.

## Cross-repo path contracts

Two paths are agreed with qits-projects and are **append-only**. Changing either breaks every
container already running.

    control socket   ws://<host>/projects/daemon/<projectId>
    proxy prefix     /projects/container/<projectId>/

Both are recorded as constants in `DaemonProtocol` and asserted as literals in `DaemonCodecTest`,
because they are a cross-repo agreement rather than a value either side may re-derive.

The daemon **never parses either one**. It dials the control-socket url it was handed, verbatim,
and it is *told* its proxy base path (`QITS_PROJECTS_DAEMON_API_BASE_PATH`) rather than deriving
one by stripping a segment. No hop in the chain rewrites a path, so a daemon that guessed at its
own address would disagree with its caller — and that disagreement surfaces a long way from the
guess that caused it.

## The two channels

Out: the control socket, dialled by the daemon and held open. Everything unsolicited rides it —
clone output, provisioning outcome, agent activity, change nudges.

In: nothing. `ProjectsApi` binds `127.0.0.1` and has no address on the shared docker network at
all. qits sends an `OpenStream` over the socket, `DaemonStreamTunnel` dials *out* and pipes that
connection to loopback. A peer agent container is refused by the network stack rather than by a
token check. The bearer on `ProjectsApi` is defence in depth behind that, never the boundary.

## What was renamed

Everything naming the domain moved from workspace terms to project terms. The workspace daemon's
spellings are on the left.

| Workspace daemon | Here | Note |
| --- | --- | --- |
| `Hello(workspaceId, repoId, branch, parent, …)` | `Hello(projectId, repoName, …)` | no branch claim, so no branch and no parent |
| `Heartbeat(workspaceId)` | `Heartbeat(projectId)` | |
| `WorkspaceInfo(workspaceId, repoId, branch, parent, head, dirty)` | `ProjectInfo(projectId, repoName, head, dirty)` | reply to `Describe` |
| `Provisioned(workspaceId, head)` | `Provisioned(projectId, head)` | |
| `ProvisionFailed(workspaceId, message)` | `ProvisionFailed(projectId, message)` | |
| `WorkspaceChanged(workspaceId, topic)` | `ProjectChanged(projectId, topic)` | |
| `Field.WORKSPACE_ID` / `REPO_ID` / `BRANCH` / `PARENT` | `Field.PROJECT_ID` / `REPO_NAME` | |
| `WorkspaceApi` | `ProjectsApi` | |
| `WorkspaceJson` | `ProjectsJson` | trimmed to the envelope bodies |
| `WorkspaceDescriber` | `ProjectDescriber` | also supplies `head()` for command records |
| `WorkspaceContext` (`repoId`, `workspaceId`, `branch`, `commitHash`) | `ProjectContext` (`projectId`, `repoName`, `branch`, `commitHash`) | |
| `DaemonWorkspaceContext` | `DaemonProjectContext` | |
| `ConfigActionResolver` | `NoDeclaredActions` | the seam survives, the config source did not |
| `QITS_WORKSPACE_DAEMON_*` | `QITS_PROJECTS_DAEMON_*` | env prefix |
| package `…qits.workspacedaemon` | `…qits.projectsdaemon` | |

`AgentActivity`, `CommandChunk`, `CommandExit`, `RunCommand`, `Describe`, `OpenStream`, `Ack` and
`DaemonLog` keep their names and their fields: they name the transport, not the domain.

## What was trimmed

Each of these was deliberate. Adding one back is a decision, not a restoration.

**Whole modules.**

- `workspace-daemon-files` — the file browser and its path-safety policy. Nothing in a project
  agent reads the checkout over HTTP; the agent reads it directly, in-process.
- `workspace-daemon-detection` — framework detection and the Angular component map. Both exist to
  drive a workspace's web view, which a project agent has none of.

**Workspace-resolution machinery.** A project agent claims no branch, so none of this has a
meaning here:

- `OriginSync` — auto-push, incoming `PullBranch`, fast-forward and merge-from-parent. Its two
  write endpoints (`/fast-forward`, `/update-from-parent`) went with it.
- `GitStatusMonitor` — the inotify-debounced working-tree watcher and the `GitStatus` frame. There
  is no dirty badge to drive. `ProjectDescriber.head()` forks git per launch instead, which is
  cheaper than a watcher for something read once per command.
- `PullBranch`, `GitStatus`, `WorkspaceInfo`'s `branch`/`parent` on the wire.

**Repository-declared configuration.** The wrapper checkout declares none of its own, so the reader
went and the seams that consumed it were answered differently:

- `ConfigReader`, `ConfigParser`, `ConfigJson`, `DaemonQitsConfig` — the `.qits-config.yml` parse,
  and with it the `snakeyaml` dependency.
- `BootstrapRunner` and the whole bootstrap chain: `RunBootstrap`, `BootstrapStep`,
  `BootstrapOutcome`, `Bootstrapped`, `/bootstrap-commands`.
- `DescribeConfig` / `ConfigView`.
- `ConfigActionResolver` → `NoDeclaredActions`. The `ActionResolver` seam stays and answers empty,
  so `GET /commands/actions` returns `[]` and `POST /commands` answers 400 rather than 500 from a
  null. A real resolver lands in that seam.
- `DaemonAgentDefaults` lost its middle resolution step. Order is now *request > daemon config*,
  where the workspace daemon had *request > `.qits-config.yml` > daemon config*.

**Agent surface.** These were *deleted* while the harness was a copy in this repository. Since the
cutover the code exists — the library is the union of both daemons' copies — and what is trimmed is
that nothing here **wires** it. The distinction matters: unwiring is a line, un-deleting was a port.

- `PromptRefinementService` and `POST /prompt-refinements`: no route. `refinementModel()` answers
  empty, and `qits.refinement.model` is not read.
- `AgentPluginService`, `InstalledPluginDto` and `/agent-plugins`: no route.
- The action and observability pre-approval lists are gone with their servers (qits-1174).

**A launch attaches exactly one MCP server**, `qits` — the central platform-access server, scoped by
the caller's own bearer (qits-1174). The per-service `repository`, `observability` and `actions`
servers are retired. Nothing can put them back at runtime: Claude is launched with
`--strict-mcp-config`, so the rendered `--mcp-config` is the complete set and the shared
`/claude-home` volume's own MCP entries are ignored; Kimi gets a launch-local `mcp.json` in a
throwaway `KIMI_CODE_HOME`. Both are asserted in the **library's** suite, against this daemon's
servers reproduced there as the `ProjectHostMcpServers` fixture.

**Stored surfaces may still attach a retired server.** The pinned library skips it at launch and
notes that in the launch record, so the boot reads the document as it came.

**Other.**

- `docs/openapi.yml` and `OpenApiContractTest`. The surface here is four routes plus two sockets;
  a spec would be a second description of it to keep in step.
- The id-addressed clone fallback. `Provisioner` is always name-addressed
  (`<gitBase>/<projectId>/<repoName>`) because that is qits-githost's public repository address and
  a wrapper's relative submodule urls resolve to sibling names below the same project segment.
- `--branch` on the clone. The wrapper is cloned at its default branch.

## The two axes of a launch

A launch carries two values on `AgentLaunchRequest`. The scope no longer changes anything (the one
MCP server is scoped by the caller's bearer); it stays because callers still send it.

    scope     AgentMcpScope   PROJECT | REPOSITORY   still parsed, no longer used
    surface   AgentSurface    project.work           where in the product it started

**The surface replaced the desk.** `AgentDesk` was a two-valued enum with its prompt inlined,
because there was nowhere to put a prompt; the library's `AgentSurface` is an open vocabulary of
seven keys, and `PROJECT_WORK` is `project.work` — the one project desk, the merged epics+tickets
front desk `AgentDesk`'s two values folded into once the estate turned over onto it (`project.epics`
and `project.tickets` retired, task qits-404). This container serves **one** of the seven.

- **On the way in**, `AgentJson.launchRequest` reads `surface` off the `POST /agents` body, and it
  is **required**: an *unknown* one is a 400 at the door (`AgentSurface.of`) and a *missing* one is
  a 400 from the launch (`AgentLaunchRequest.requiredSurface`), so the answer says which of the two
  went wrong. Both crutches are gone — the shape-implied guess with the library pin carrying task
  747a0225, and `desk` with task 56a914b7. A caller still sending `desk` is ignored rather than
  served, which is the answer it should get.
- **On the way out**, `CommandJson` emits `agentSurface` on every command body. That is what let
  the frontend stop matching `" (tickets desk)"` in `actionName` to tell a tickets session from an
  epics one; that match is deleted, so `actionName` is a label again and nothing parses it.
- **Beside it, `agentLaunchRecord`** — what the session *actually ran with*: surface, harness,
  model, effort, permission mode, remote control, activity tracking, the platform MCP servers it
  attached and the catalog entries it attached **by key**. A container keeps the document it was
  born with and an edit applies to the next one, so the store cannot answer what a past session ran
  with — only this can, and it is the evidence the epic's per-surface verification reads instead of
  logs. Absent, not null, for a non-agent command, the sign-in terminal, and any session launched
  before the record existed. **No credential can travel in it**: external servers are named by key,
  never by url or header value, and the rendered command line is stored already redacted
  (`AgentLaunchMetadata.redact`). Nothing may be added to that object which reintroduces either.

**What a surface is configured with lives in a document**, not in this repository: harness, model,
effort, remote control, permission mode, activity tracking, system prompt, initial prompt, and which
MCP servers attach. See below.

## The document a container is born with

qits-projects resolves every surface this container serves into one JSON document and injects it at
container creation. `AgentConfigurationBoot` materializes it at boot, before anything is started, and
hands the library the path; `DaemonAgentDefaults.surfaceConfigurations()` is where the launch path
reads it.

    QITS_PROJECTS_DAEMON_AGENT_CONFIGURATION        the document bytes
    QITS_PROJECTS_DAEMON_AGENT_CONFIGURATION_PATH   /tmp/qits/agent-configuration.json

**Two environment variables rather than the mounted file the epic asked for**, because a host bind
mount is not expressible on this estate's container wire: qits-containers' `ContainerSpec` carries
`volumeMounts` and `sharedMounts` and no host path at all, deliberately — the shape is the security
boundary — and neither host that creates an agent container holds a docker socket to write one with.
Every decision the epic made survives that; only the transport moved. qits-workspaces-service settled
the same shape first (`QITS_WORKSPACE_DAEMON_AGENT_CONFIGURATION`, commit `38534c4`); each daemon
reads its own prefix and hands the library a path, so the shared *shape* is the contract rather than
a shared spelling.

**Both or neither.** Absent is quiet and permanent — a container created before this shipped runs on
the constants the library still ships. One without the other, or a document that will not parse,
fails the boot naming the cause: half a contract must not read as "this container was given no
configuration", because that state is indistinguishable from a working one until somebody notices an
agent behaving as it did three releases ago.

**A container keeps what it was born with.** An edit in the store applies to the next container;
nothing here polls, and there is no staleness flag anywhere.

## The seams this daemon fills

`ProjectMcpServers` answers the library's `AgentMcpServers`: `serversFor(scope)` is the `qits`
server when `QITS_PLATFORM_MCP_URL` is set, at every scope, and nothing otherwise. It carries the
`QITS_TOKEN` bearer as a header when the container has one.

`DaemonAgentDefaults` answers `refinementModel()` empty (nothing here refines a prompt — that is the
workspace daemon's flow) and `ambientFacts()` with `project` and `repository`. `epic`, `workspace`
and `ticket` are a workspace container's facts and stay unresolved, so an initial-prompt template
naming one renders it literally rather than as `null`.

`ControlSocket` passes the library its own task-prompt bootstrap sentence — "for this **project**",
where qits-workspace-daemon says "workspace". The two diverge on purpose; the library made the
sentence a constructor argument rather than picking a winner.

## What the harnesses in this image can be configured with

`GET /agents/available` answers `agents` and `defaultAgent` as it always did, plus `imageVersion`,
`reportedBy` and `capabilities[]` — one `HarnessCapabilities` report per harness, produced by
running the binaries **once, at boot** (`ControlSocket.capabilities`). qits-projects caches it per
(harness, image version) behind the editor's model and effort dropdowns.

Once and at boot because each report spawns a process: probing per request would put that on the
path of every editor page load, and probing host-side is impossible — the binaries live in the image
and the editor is a platform-wide route with no container in front of it. A probe that fails yields
the library's shipped fallback, flagged `probeFailed`, and never stops the daemon starting.

`imageVersion` is **blank unless a deployment injects `QITS_PROJECTS_DAEMON_IMAGE_VERSION`**, and
that is not a gap: nothing tells a container its own image tag (the daemon's `build.version` is this
repository's release, a different thing from the `qits/project-agent` calver the container was
created from), and the host that chose that pin fills the blank from it. A daemon that names one
wins. `reportedBy` is `project-agent/<projectId>` — the same spelling the host would have filled in,
so the catalogue keys a container's reports the same way whichever side named them.

## Signing in is a door, and being signed out is a 409

`POST /agents/sign-in` (optional `{"agentType"}`) opens a harness's sign-in terminal and answers the
ordinary `{command: …}` envelope. **The route is new because the thing that used to open that
terminal was a substitution**: an unauthenticated launch quietly returned a bare REPL instead of the
session you asked for, and the caller redirected you to it. The library refuses that launch now
(`AgentNotSignedInException`), so without this door the terminal would be unreachable and a
signed-out estate could not be signed in at all.

Every route that can raise the refusal answers **409** with

    {"error": "not-signed-in", "agentType": "CLAUDE", "message": "<the library's sentence>"}

and not the 500 the dispatch ladder would otherwise give it — a signed-out platform is not a broken
one, and "Internal error" (message deliberately withheld) is indistinguishable from a daemon fault.
**`error` is a required discriminator and is the point**: a caller matching this case on the message
text would be the display-string-as-contract mistake this epic exists to delete, and it would freeze
a sentence written for a human. `agentType` is there so the caller can name the harness — and open
the right terminal — without parsing prose.

The unattended paths keep failing loudly rather than opening a terminal nobody is watching: a
dispatch that "started an agent" which is actually a sign-in prompt is a green-while-dead shape.

## Derivations, and which ones are honest

No address is derived from the url the container is handed any more.

- **The git host** (`Provisioner`): the control socket is qits-projects, the git host is
  qits-githost. Different services, so there is nothing to derive. `QITS_PROJECTS_DAEMON_GIT_BASE`
  is stated on every container qits-projects creates, and unset now means a `DaemonLog` WARN plus
  `ProvisionFailed` — no clone. The old fallback (`<authority>/artifacts/git`) named the pre-split
  host, which serves no git at all, so it could only convert a missing setting into a connection
  error against the wrong service.
- **The central platform MCP server** (`ProjectMcpServers`, qits-630): `qits` is a separately
  deployed service with no relationship to the control socket's authority, so there is nothing to
  derive. Unset means no server is attached to any launch.

Keep that distinction if either moves. A warning on a sound derivation trains people to ignore
warnings; a silent unsound one loses a whole class of misconfiguration; an address nothing can
derive fails at the boundary instead of far from it.

## Environment

    QITS_PROJECTS_DAEMON_URL             ws://<host>/projects/daemon/<projectId>; absent ⇒ idle, container stays up
    QITS_PROJECTS_DAEMON_PROJECT_ID      the project served, and the clone url's first segment
    QITS_PROJECTS_DAEMON_REPO_NAME       the wrapper repository cloned into /workspace
    QITS_PROJECTS_DAEMON_GIT_BASE        git host; absent ⇒ a WARN and NO clone (nothing to derive)
    QITS_PROJECTS_DAEMON_GIT_PUSH_URL    push base; set and unlike GIT_BASE ⇒ every spawned process gets a pushInsteadOf
                                         rule through GIT_CONFIG_* (GitPushBase; qits-3142, removed with qits-3168)
    QITS_PROJECTS_DAEMON_API_TOKEN       bearer for the loopback API; absent ⇒ the API DOES NOT BIND
    QITS_PROJECTS_DAEMON_API_BASE_PATH   /projects/container/<projectId>/; absent ⇒ nothing fronts the daemon
    QITS_PROJECTS_DAEMON_API_PORT        default 13338
    QITS_PROJECTS_DAEMON_HOOKS_PORT      default 13337
    QITS_PROJECTS_DAEMON_CLAUDE_MOUNT    shared credential volume, default /claude-home
    QITS_PLATFORM_MCP_URL                the central qits platform MCP server, the one a launch attaches; absent ⇒ none, NOTHING derived
    QITS_TOKEN                           runner-placed (edge) container's project token, and this daemon's ONLY dial-home
                                         credential; set ⇒ it is the bearer on the control socket, every dial-back, the
                                         clone's git header and the qits MCP server, and NOTHING is minted; absent ⇒ every
                                         one of those dials anonymously (qits-876 retired the commissioned-pair fallback).
                                         The daemon's own: its git/maintenance children keep it, no session inherits it
                                         (DaemonSecrets) — a session runs on its own credential, see below
    QITS_TOKEN_SUBJECT                   whom that token names; read for the boot log only
    QITS_PROJECTS_DAEMON_SESSION_CREDENTIALS_GRACE  ISO-8601, default PT20S: how long a launch waits for qits'
                                         first sessionCredentials frame before legacy mode, from daemon start and
                                         again from the first connection
    QITS_PROJECTS_DAEMON_LIFECYCLE       ALWAYS_ON | ON_DEMAND (default; anything else ⇒ one WARN, ON_DEMAND);
                                         ALWAYS_ON keeps a project.work front-desk session running (FrontDeskKeeper) —
                                         until qits sends a `sessions` frame, whose front-desk entry decides from then on:
                                         launched at boot unless one is live, relaunched on exit (5 s doubling to
                                         5 min, reset after 10 min up, never gives up), resuming the previous
                                         session while its transcript exists; not signed in ⇒ a DaemonLog WARN and
                                         a retry every 5 min, never a sign-in terminal
    QITS_PROJECTS_DAEMON_DELIVERY        on | off (default; anything else ⇒ one WARN, off). on AND a delivery token ⇒
                                         the front desk holds the delivery rights: ONE session, no separate
                                         project.delivery one (owner ruling, 2026-10-22). The keeper keeps the
                                         front desk whatever the lifecycle, launches it with the delivery token,
                                         tracks the command it launched and counts only THAT one as live — a
                                         project.work session a person started from the desk panel neither
                                         stops it launching its own nor ever gets the rights. The desk runs a
                                         delivery pass only when a person prompts it (directly, or through
                                         POST /front-desk/prompt): nothing types turns into it on a schedule, and
                                         there is no interval setting (qits-1597). Off ⇒ the keeper behaves
                                         exactly as the lifecycle alone says (deferring to any live project.work
                                         session)
    QITS_DELIVERY_TOKEN                  LEGACY MODE ONLY (no sessionCredentials frame): the desk's delivery token
                                         (desk-delivery commission, qits:desk); the keeper's front desk gets it as
                                         its QITS_TOKEN (and so as its qits MCP bearer), decided in one place,
                                         FrontDeskCredential. Once a frame arrived it is not read
    QITS_DELIVERY_TOKEN_SUBJECT          whom it names; the front desk's QITS_TOKEN_SUBJECT. NEITHER name reaches
                                         any child as itself, and the token reaches no child but the keeper's
                                         front desk (DaemonSecrets): every other launch — /agents
                                         project.work and project.delivery included — gets an overlay mapping
                                         both to "" (removed), and the daemon's own spawns — RunCommand, the
                                         checkout follower, the git reads, the probes, the sign-in terminal —
                                         strip or blank them

**The desk's brief is the platform-served guide, not a file** (qits-1734). The desk reads its brief with
`qits help guide` (the delivery desk variant of the guide the platform serves for wherever it is run);
the daemon writes no brief file any more. Every prompt that points the desk at it — qits-projects-service's
and this daemon's alike — composes `DeskBrief` from projects-daemon-protocol (`DeskBrief.INSTRUCTION`,
`DeskBrief.pointer(hash)`) rather than spelling the sentence out itself, so find-usages on those constants
lists every prompt that relies on the brief. The restart notice (`FrontDeskKeeper.interruptedPrompt`) states
no hash, because the daemon never fetches the guide itself — it composes `DeskBrief.pointer(null)`, which
falls back to `DeskBrief.HASH_CHECK`.

## No child holds the daemon's secrets, and each session runs on its own token (qits-1482)

**The API token reaches no child.** `QITS_PROJECTS_DAEMON_API_TOKEN` is read by `ProjectsApi` through
configuration and by nothing else. A child that held it could attach to another session's terminal
over the loopback API and type into it — a confused deputy no token isolation stops — so every spawn
loses it.

**What each spawn keeps** (`DaemonSecrets`):

    agent launches (front desk, POST /agents)     all five scrubbed, then the session's own QITS_TOKEN laid on
    RunCommand (CommandExecutor)                  all five removed
    declared actions (POST /commands)             all five blank, via the ActionResolver seam (CommandService
                                                  has no env/process seam; its registry cannot remove a name)
    checkout follower, Provisioner, git reads     delivery token + API token removed; QITS_TOKEN KEPT
    sign-in terminal, probes, token preflight     all five blank (the library's seams cannot express a removal)

The daemon's own git and maintenance processes keep `QITS_TOKEN` because they need it: the base
image's `/usr/local/bin/qits-git-credential` (named by `/etc/qits-gitconfig`) answers qits-githost with
`QITS_TOKEN` when set — it is this daemon's only dial-home credential, with no commissioned pair to
fall back on (qits-876) — and `qits checkout-daemon` picks its edge-token mode off the same name.

**Per-session credentials ride the control socket** (`sessionCredentials`, capability 2). qits sends
the full list — `[{key, token, subject}]` — on `hello` and on every change; the daemon holds it in
memory (`SessionCredentialStore`), replaced wholesale per frame. Two keys, plus an entity id per
refinement session (qits-770, see "The session multiplex"):

    front-desk    the ONE front desk session (FrontDeskKeeper), which runs a delivery pass when prompted.
                  qits puts the desk-delivery token (qits:agent + qits:desk) here while the loop is on,
                  a desk-session token (qits:agent) otherwise
    desk-agents   every POST /agents launch — a person's sessions from the desk panel, whatever surface.
                  A desk-session token: a person-started session never holds qits:desk

- **Waiting** — no frame yet, grace window open (PT20S from daemon start, and again from the control
  socket's first connection, right after `hello`): the keeper retries on its 2 s poll without a WARN
  or a backoff step; `POST /agents` answers 503 "Waiting for session credentials…" with `Retry-After: 5`.
- **Legacy mode** — no frame and the window passed (an older qits): exactly the pre-1482 behaviour.
  The front desk runs on `QITS_DELIVERY_TOKEN` while delivering (on + token), else on the container's
  own `QITS_TOKEN`; `POST /agents` on the container's own token, NEVER the delivery token. One INFO.
- **Per-session mode** — from the first frame on, for the life of the process. The front desk runs on
  `front-desk`, `POST /agents` on `desk-agents`; a missing key **fails closed** (keeper: WARN + backoff
  ladder; `POST /agents`: 503), never another credential. With delivery on, the loop needs no env
  token: the `front-desk` credential carries the rights.
- **Credential change** — the keeper re-reads `front-desk` on every poll. When a frame changed its token
  or subject (the loop toggled, a rotation), the kept command is terminated (`CommandRegistry.terminate`)
  and relaunched at once, resuming its transcript, so the new environment and MCP bearer take effect.
  An unchanged frame, a withdrawn key and legacy mode restart nothing.

Token values are never logged; keys and subjects are.

**The front desk refreshes the claude.ai token before every launch** (qits-1102, `ClaudeTokenPreflight`).
`claude --remote-control` connects Remote Control once, at startup, on whatever access token
`$CLAUDE_CONFIG_DIR/.credentials.json` holds (else `<claude-mount>/.claude/`), and never retries; the
model refreshes an expired token on its first call, Remote Control does not, so a desk launched on a
stale token sits at "Remote Control failed · /login" for good. So before the boot launch and every
relaunch the keeper reads `claudeAiOauth.expiresAt` and, when it is missing, unreadable or within
5 min of now, runs `claude -p --model haiku --max-turns 1 --tools "" --strict-mcp-config
--no-session-persistence ok` with the launch's `HOME` (90 s cap, output discarded), then re-reads the
expiry: INFO "refreshed … (valid until …)", or WARN and launch anyway. The official client does the
refresh because the refresh token rotates and the file is shared by every container — never refresh
it by hand. `claude auth status` is not a substitute: the library runs it before every launch and
it left the token expired in the incident; `--bare` never reads OAuth at all. No token value is logged.

`QITS_PLATFORM_MCP_URL` is one of the odd names out — no `QITS_PROJECTS_DAEMON_` prefix — because it
is the existing `qits.platform-mcp.url` key, the same spelling the workspace daemon uses. qits-projects
injects it on every container it creates; absent, the `qits` server is simply not attached.

`QITS_TOKEN` and `QITS_TOKEN_SUBJECT` carry no prefix either, and for the same reason: they are the
spellings qits-workspace-daemon already reads (qits-625), and the CLI's EDGE_TOKEN mode reads the
same `QITS_TOKEN` for the checkout follower and the `qits` MCP entry's headers helper. With the
token set the dial-home url is the edge's `wss://projects.qits.<domain>/projects/daemon/<projectId>`;
`DaemonDial` (copied from the workspace daemon) turns `wss` into TLS on 443 for both the control
socket and the dial-back.

Every identity value is `Optional<String>` in the code, never `@ConfigProperty(defaultValue = "")`:
SmallRye reads an empty default as *no value* and then fails to resolve a plain `String`, which
kills the binary at startup — and no test sees it, because the tests construct these classes
directly and never resolve config.

## The session multiplex (qits-770)

One container runs every session of the desk — the front desk and one per refinement — each under a
**session key**, and qits says which it wants over the control socket (capability 3). Both frames are
always the full list, and the receiver replaces what it held:

    sessions        qits → daemon   [{key, surface, state: RUNNING|STOPPED, resumeSessionId,
                                      entity: {qualifiedId, title, status, blocked, blockSource} | null}]
                                    on hello, on every change, and periodically
    sessionReport   daemon → qits   [{key, state: STARTING|RUNNING|STOPPED|FAILED, commandId, sessionId,
                                      detail}] — front-desk first, then the frame's keys in its order;
                                    on every change, once per applied frame, once per reconnect

The keys are `sessionCredentials`' keys, and each session runs on its own:

    front-desk    the front desk (FrontDeskKeeper), surface project.work. Its entry REPLACES
                  QITS_PROJECTS_DAEMON_LIFECYCLE: RUNNING keeps the desk, STOPPED or absent does not (the
                  kept session is terminated). Delivery on still keeps it either way. Surface and entity
                  are ignored; the desk stays the container's own entity
    <entity UUID> a refinement (SessionKeeper): an interactive REPOSITORY-scoped session of the entry's
                  surface (epic.chat), launched withSessionKey(key, qualifiedId, facts) so it is named from
                  its entity, on the key's credential ONLY — no legacy fallback, so a refinement never
                  runs as the container
    agent:<name>  a named agent (capability 4, qits-2154): the same ladder, its entry's own surface
                  (project.ui-builder), no entity, its own credential and session record — see "Named
                  agents"

**One ladder per key** (`SessionLadder`), the front desk's rules written once: launch when wanted and
missing; relaunch on exit, 5 s doubling to 5 min, reset after 10 min up, never giving up; resume while
the transcript exists — qits' `resumeSessionId` first (it learns it from the report's `sessionId`, so a
key survives a container recreation), else the key's previous session, never one the harness already
refused; `ClaudeTokenPreflight` before each launch; not signed in ⇒ WARN every 5 min; no credential ⇒
fail closed on the backoff ladder; a changed credential ⇒ terminate and relaunch at once, resuming. A
key whose entry turns STOPPED or leaves the frame is SIGTERMed and its entity forgotten
(`forgetEntity`); a running key whose entity changed is renamed in place (`setEntity(key, …)`). The
same frame again changes nothing — no relaunch, no rename, no backoff cut short — which is what makes
the periodic resend safe.

**Threading.** Frames only schedule. The entity ladders and the frame's application share the
SessionKeeper's one worker thread — the library's `setEntity`/`forgetEntity` assume one caller, and the
token preflights must not race on the shared credential file — while the front desk keeps its own, as
it always had. A frame that arrives before the boot provision finished is held and its keys reported
STARTING ("waiting for the checkout"); a failed provision reports every wanted key FAILED for good.

**Legacy.** Until the first `sessions` frame — a capability-2 qits — nothing of this exists: the front
desk follows the lifecycle, no other session is kept, and no `sessionReport` is sent.

**The desk panel can tell them apart.** `GET /commands`, `GET /commands/{id}` and `/terminate` carry
`sessionKey` on a command a keeper launched (front-desk or an entity UUID), `GET /agent-sessions` on a
node whose newest command was; absent on everything else — a person's `POST /agents` launch, an action,
the sign-in terminal. Additive: no existing key moved.

**The two frames have no golden master.** `golden-masters/` records the loopback HTTP API, and no
control-socket frame has ever been recorded there; the wire shape is pinned by `DaemonCodecTest`, which
asserts both frames' maps as literals, and qits-projects-service consumes it as the released protocol
jar.

## Two rules that keep the container alive

- **Nothing may take the container down.** This process is PID 1's child. Every failure path logs
  and retries or degrades; no exception escapes to the top. A daemon with no url, a backend that is
  down, a tunnel that will not dial — all of them leave the container running.
- **Nothing blocks the event loop.** Frames arrive on a Vert.x event loop. Process launches and git
  reads go to a worker pool, and every reply is marshalled back onto the connection's context to
  write.

## A release publishes four artifacts out of one build

`.config/qits/ci-event-release.yml` declares them and carries the reasoning; the short form:

- `qits/projects-daemon` — the binary's distribution image, as before.
- `qits/project-agent` — that image layered onto the released toolchain, as before. This is what a
  refinement run actually starts.
- `qits-projects-daemon` (a `daemon` artifact) — the daemon as a **runnable uber-jar**, JVM-packaged
  on top of the same `build` stage (`--opt target=binary`) and PUT to qits-artifacts' `daemons`
  store. Not an image: qits-projects' pin test starts the daemon as a **process**, and a CI step
  container has no docker.

  **A jar and not the native binary, and that is not a shortcut.** Every CI step image on this
  platform is Alpine — `maven-base` is `maven:3.9-eclipse-temurin-25-alpine`, `ci-base` is
  `docker:cli` — so **musl**, while the native image is compiled on UBI9 and run on ubi-minimal, so
  **glibc**. A bare native binary would be an artifact the consumer's gate could never execute,
  skipping for ever, which is worse than having no pin test. What the pin test covers is the wire
  contract; what it does not is the native image's own linkage and reflection registration, and those
  stay covered by this repository's own pipeline.
- `eu.wohlben.qits:qits-projects-daemon-protocol` — the wire contract plus `ProjectAgentImage`,
  which carries this release's version. **This is what makes the agent image version a pom line in
  qits-projects instead of a `qits-configuration` entry rewritten underneath it.**

**The jar's `${project.version}`, both image tags and the daemon binary's coordinate are one string
by construction**, and the construction is the only thing holding them together: the tags come from
the `SCMRelease` payload, the jar's version comes from the checked-out pom, and they agree because
the release flow stamps the pom with the version it tags and both steps check that tag out.

**Do not add a way to publish one without the others.** A "just the jar" or "just the image" path is
a pin that names bytes nobody published, or bytes nobody can pin — which is the failure the four
entries exist to remove, re-introduced by a convenience.
