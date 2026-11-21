# Phase 27 — Docker-isolated sessions and aggregate (cross-service) sessions

Status: **planned (2026-11-21)**, decisions below agreed with the user. Feasibility checked against the code as of
commit `27f5cb9`. Two independent tracks: **A** (Docker) and **B** (aggregate sessions). They touch only at one
point — an aggregate's children inherit its Docker choice — so either can land first; A's Step 0 spikes gate A only.

## Background

| Finding | Where |
|---|---|
| A sidecar is one host process: `ProcessBuilder(command + args)`, cwd = worktree, NDJSON over stdio, stderr to `logs/sidecar/<id>.log`. Everything the agent needs arrives as absolute host paths in flags (`--cwd`, `--writable-root`, `--context-dir`, `--mcp-config`, `--plugin-dir`) | `SidecarManager.spawn`/`buildArgs` |
| The only write boundary is `readOnlyDenial` inside `canUseTool`, which the CLI does not call in `bypassPermissions`; Bash can reach the whole host home in every mode | `sidecar/src/permissions.ts`, CLAUDE.md "Permission modes" |
| The managed MCP entry points at `http://127.0.0.1:<port>/api/mcp/memory` and carries the dashboard token; MCP tools trust a `sessionId` *parameter* | `SessionConfigFactory:472`, `OrchestrationMcpTools.sessionOf` |
| Skills/agents are materialised as **symlinks with absolute targets** into the skills root (copy is only the fallback) | `AssetProvisioningService:193` |
| A worktree's `.git` is a pointer into `<repo>/.git/worktrees/<name>` — git inside a container needs the main repo's `.git` too | git worktree layout |
| Orphan cleanup relies on a pid file in the worktree and `kill` | `SidecarManager.writePidFile`, `SessionHousekeeping` |
| Parent/child fan-out exists (7.4): `list_services`, `spawn_child_session` (model override, depth 1, `MAX_CHILDREN = 5` lifetime), `check_children`, `report_result` (free-text summary, wakes the parent). Every spawn is a separate approval prompt; the parent **cannot message a child**, cannot read its diff, has no ordering between children, and always has its own worktree on one service | `OrchestrationMcpTools` |
| A session without a worktree already exists: system sessions use a scratch dir with `repoPath`/`branch` = `"(system)"` | `SystemSessionService:364` |
| `sessionType ∈ {development, review}` is identity, carried explicitly by `duplicate()`, never by `configOverridesFrom` | `SessionConfigFactory.resolveSessionType` |
| `costBudgetUsd` is per session; memory is scoped by `servicePath` | `SessionService`, phase 11 Step 5 |

---

# Track A — sessions in Docker

Goal (user): **isolation** — `bypassPermissions` that is actually safe, no access to the host home. Network stays
open in v1. Model access goes through the LiteLLM gateway (`ANTHROPIC_BASE_URL` + token).

## Decisions (A)

1. **The whole sidecar runs in the container.** The spawn command becomes
   `docker run -i --rm --init --name artus-<sessionId> --label artus.session=<sessionId> <flags> <image> node
   /opt/artus/<sidecar>/dist/index.js <same args>`. NDJSON stays on stdio (`-i`), stderr is still captured by
   `SidecarHandle`. No protocol change, no sidecar change; git, Changes, PR and code-intel builds stay on the host.
2. **Identity-path mounts.** Every mount uses the same absolute path inside the container, so no flag or journal
   path is translated:

   | Host path | Mode | Why |
   |---|---|---|
   | session worktree | rw | the work |
   | `<repo>/.git` | rw, with `hooks/` and `config` overlaid **ro** | git inside the worktree; the overlays stop a container from planting a hook or `core.*` setting that the backend's host-side git would then execute (Step 0 spike) |
   | ecosystem path, `contextDirs` | ro | read-only becomes a real boundary |
   | skills root, agents root, `pluginDirs` | ro | symlink targets of provisioned assets |
   | per-session MCP config file | ro | `--mcp-config` |
   | graphify graph dir (if used) | ro | `graphify-mcp <graph>` |
   | per-session CLI home (decision 4) | rw | conversation store for resume |
   | `docker.extra-mounts` (Settings) | as configured | build caches (`~/.m2`, `~/.npm`), anything project-specific |

   Never mounted: the host home, `~/.claude`, `~/.codex`, the Docker socket, the memory vault, the worktree root as
   a whole (only this session's worktree).
3. **Image.** We ship `docker/Dockerfile` → `artus-session:<version>` (Node 22, both sidecars' `dist/`, the `claude`
   and `codex` CLIs, git, gh, uv + Python, Serena and graphify pre-installed, a non-root user). `docker.image`
   (Settings) names the default; `dockerImage` per session/template overrides it, so a project can use an image
   `FROM artus-session` with its JDK/toolchain. `scripts/build-image.sh` builds it; the backend never pulls or builds
   by itself — a missing image is a 400 at creation naming the image.
4. **Per-session CLI home, not the user's.** `<docker.home-root>/<sessionId>/` (default `~/agentic-docker-home`),
   mounted rw and passed as `CLAUDE_CONFIG_DIR` / `CODEX_HOME`. Removed on close and by the orphan cleaner. One
   session cannot read another's transcripts, none sees host settings or history.
5. **`dockerEnabled` is baked at creation** (`session.docker_enabled`, `session.docker_image`; same rule as
   `code_intel`): the conversation store lives in the container home, so a live session cannot be flipped.
   Default from `docker.default-enabled` (Settings); create dialog checkbox; template key; carried by
   `configOverridesFrom` (so duplicate, quick session and `lastSessionConfig` inherit it). Widget shows a chip.
6. **Credentials = env allowlist.** `docker.env-passthrough` (Settings; names only, default
   `ANTHROPIC_BASE_URL,ANTHROPIC_AUTH_TOKEN,ANTHROPIC_API_KEY`) is passed as `-e NAME` — the value comes from the
   backend's own environment and never appears in the command line, DB or log. `docker.env-overrides`
   (`NAME=value`, non-secret) replaces a value for the container only — needed when the gateway is on the host:
   `ANTHROPIC_BASE_URL=http://host.docker.internal:4000`. Session `envVars` are applied on top as today. A Claude
   Docker session with neither `ANTHROPIC_AUTH_TOKEN` nor `ANTHROPIC_API_KEY` resolvable is a 400. Codex: the home
   gets a read-only copy of `~/.codex/auth.json` at spawn (file-based login, works unchanged).
7. **Backend MCP from inside the container — scoped, not the dashboard token.** The managed entry's URL becomes
   `http://host.docker.internal:<port>/api/mcp/memory` (`--add-host=host.docker.internal:host-gateway` for Linux
   engines) and carries a **per-session MCP token** (random, in memory, minted at spawn): valid only for
   `/api/mcp/**`, and the MCP tools reject a `sessionId` other than the token's. Without this the container would
   hold a credential for the whole REST API (it could create a non-Docker bypass session — an escape).
   `LocalClientFilter`/`AuthTokenFilter` accept that token on `/api/mcp/**` only; a request from a Docker network
   to any other path is refused even when the dashboard token is off.
8. **Hardening flags, fixed:** `--cap-drop ALL --security-opt no-new-privileges --user <host uid>:<gid>
   --pids-limit`, plus `docker.cpus` / `docker.memory` (Settings, optional). `docker.network` (default `bridge`)
   is a setting; no egress filtering in v1.
9. **Lifecycle.** One container per sidecar spawn — parking removes it. `terminate` = close stdin, grace, then
   `docker kill artus-<id>`. Startup sweep, `stop.sh` and `POST /api/maintenance/orphans/clean` remove containers by
   the `artus.session` label (the pid file only tracks the `docker` client process). Docker unreachable → 400 at
   creation / CRASHED with the reason on wake, never a silent host fallback.
10. **Permissions inside Docker are unchanged.** Modes behave as on the host; Docker makes `bypassPermissions` safe,
    it does not switch it on. (The create dialog's bypass warning text is softened when Docker is ticked.)
11. **Codex in Docker** runs with its own sandbox off (`danger-full-access`) if Landlock is unavailable in the
    container (Step 0) — the container is then the boundary, and the approval policy still follows the mode.
12. **Code intelligence.** Serena and graphify work (baked into the image; the graph is still built on the host and
    mounted ro). **CodeGraph + Docker is a 400 in v1** — the host builds the index, a Linux container cannot serve
    a macOS-built checkout with native modules.
13. **Catalog tools.** A catalog `mcp` entry gains `docker: true|false` ("command exists in the image"; `url`
    entries are always fine, default `false` for `command` entries). Selecting an entry without it on a Docker
    session is a 400 naming the entry. A `url` on `localhost`/`127.0.0.1` is rewritten to `host.docker.internal`.
    Plugin dirs are mounted ro; their stdio servers follow the same flag.
14. **System sessions: a flag.** `docker.system-sessions` (Settings, default off). On = the three lanes spawn in
    the same image (scratch dir rw, nothing else mounted) — the step toward running everything on a remote machine.
    Off = host, as today.

## Steps (A)

### Step A0 — Spikes (before any code; results recorded in this doc)
- Claude CLI in a container through LiteLLM with `CLAUDE_CONFIG_DIR`: turn, park, **resume** from the mounted home.
- macOS Docker Desktop: file ownership with `--user`, VirtioFS speed for a Maven/npm build in the worktree,
  `host.docker.internal` reaching a backend bound to `0.0.0.0`.
- Git: worktree + `<repo>/.git` mount works for `status/add/commit`; ro overlays on `hooks/` and `config` hold; a
  container cannot make host-side `git` run its code (also try `.gitattributes` filters, `core.fsmonitor`).
  Fallback if overlays are not enough: backend git for Docker sessions runs with `-c core.hooksPath=/dev/null` and
  a pinned safe config.
- Codex `app-server` in the container: Landlock yes/no, `CODEX_HOME` with a copied `auth.json`.
- Stdin close → sidecar exit → container gone; `docker kill` on a hung one; no orphan after `kill -9` of the backend.

#### Spike results (2026-11-21, Docker 29.8.2 in WSL)
- **Git metadata: confirmed for `hooks/` and `config` only — the first conclusion below was INCOMPLETE, see the correction after
  A as-built.** Worktree rw + `<repo>/.git` rw + `hooks/` and `config` mounted `:ro`, run with the host
  uid: `git add/commit` in the worktree works; writing `.git/hooks/*` fails ("Read-only file system"), `git config`
  writes to the repo config fail ("Resource busy"), `git config --worktree` is refused (no `extensions.worktreeConfig`
  in the ro config, so a `config.worktree` file is never read). The overlays are sufficient; no pinned config needed
  for backend git. Accepted residual: a container can move refs/HEAD of *other* worktrees of the same repo (shared
  `.git`) — same blast radius as the session's own branch tooling, not a code-execution vector.
- **Lifecycle: confirmed.** `docker run -i --rm --init`: closing stdin ends the container (exit 0, nothing left);
  `docker kill <name>` removes a hung one; `--cap-drop ALL --security-opt no-new-privileges --pids-limit --user
  <uid>:<gid>` all accepted, `/root` unwritable as non-root.
- **Not run (need credentials / a second platform / a listener):** Claude CLI + LiteLLM + resume from the mounted home,
  Codex Landlock + `CODEX_HOME`, macOS file ownership/VirtioFS/`host.docker.internal`, label-wide sweep. These run
  when the image exists (A1); the `host.docker.internal` + sweep checks need the user's go-ahead for a temporary
  listener / a label-wide `docker kill`.

### Step A1 — Image
- `docker/Dockerfile`, `scripts/build-image.sh`, `.dockerignore`; image labelled with the Artus version and the
  sidecar protocol version. `docs/DEPLOY.md` section: build, extend, update.

### Step A2 — Settings, model, creation
- Settings `docker.*` (default-enabled, image, home-root, extra-mounts, env-passthrough, env-overrides, network,
  cpus, memory, system-sessions) in `Settings`/`SettingsPatch`/`SettingsService`; validation (mount syntax, absolute
  paths, env names). `GET /api/docker/status` (engine reachable, image present) for the dialog.
- `V26__session_docker.sql` (`docker_enabled`, `docker_image`); `SessionEntity`/`Repository`, `CreateOptions`,
  `SessionConfigFactory` (resolve default, the 400s of decisions 3/6/12/13), `configOverridesFrom`, template key.
- Catalog entry `docker` flag (`ToolEntry`, validation, Settings → Tools UI column).

### Step A3 — Spawn and lifecycle
- `DockerCommandBuilder` (pure, unit-tested): session → `docker run` argv (mounts table, env, flags).
  `SidecarManager.spawn` picks host or Docker; `terminate`, startup sweep, `SessionHousekeeping`, `stop.sh`,
  orphan cleaner by label; per-session home create/remove.
- Scoped MCP token: `SessionMcpTokens` (mint/revoke), filter changes, `sessionOf` check, URL rewrite in
  `refreshManagedMcp`/`writeMcpConfig` for Docker sessions.
- System sessions behind `docker.system-sessions`.

### Step A4 — UI
- Settings → "Docker" section; create dialog + template editor checkbox and image field (hidden when
  `/api/docker/status` says no engine); widget chip; catalog picker greys out entries without `docker`.
- Demo build: `rest.demo.ts` reports Docker unavailable.

### Step A5 — Docs and live verification
- `ARCHITECTURE.md`, `DEPLOY.md`, `CLAUDE.md`, README decision log; PROTOCOL.md unchanged.

## Definition of Done (A)

- [ ] Spikes recorded.
- [ ] A Claude and a Codex session run in Docker through the gateway: turn, approval prompt, park, wake/resume,
      backend restart (interrupted → Resume), close. No container or home dir left behind after close, `stop.sh`
      or `kill -9` + restart.
- [ ] From inside a `bypassPermissions` Docker session: host home unreadable, ecosystem unwritable, another
      session's worktree invisible, REST API outside `/api/mcp/**` refused, another session's `sessionId` refused,
      a planted git hook not executed by a host-side commit.
- [ ] Memory, orchestration and review MCP tools work from the container; Linear (http) works; Serena and graphify
      work; CodeGraph and a non-`docker` catalog entry are 400s with the reason.
- [ ] Default-on setting, per-session override, template, duplicate and quick session all carry the choice; a custom
      image per session works; a missing image / stopped engine is a clear 400.
- [ ] No secret value in the DB, journal, logs or `ps` output.
- [ ] System sessions run in Docker with the flag on (ticket import, auto-title, reflection each verified once).
- [ ] Backend unit/DB tests, both sidecar suites, frontend vitest + `tsc`, demo `--check`; both themes.

## Manual test script (A)

1. `scripts/build-image.sh`; Settings → Docker: default on, add `~/.m2` as an extra mount, set the gateway override.
2. Quick session → runs in Docker (chip); ask it to `ls ~` and to write into the ecosystem folder → both fail.
3. Bypass mode: build the project inside the container; commit from the Git panel; open a PR.
4. Park, wake, continue the conversation. Restart the backend mid-turn → interrupted → Resume.
5. Untick Docker for one session → runs on the host; duplicate a Docker session → Docker.
6. Stop Docker Desktop → create is refused with the reason; a parked Docker session reports why it cannot wake.

## As built — Track A (2026-11-21)

Steps A1–A4 landed (backend, image, UI); A5's docs are `DEPLOY.md` §8g and the `CLAUDE.md` entry. Verified live against a
real backend + Postgres + the real image + a real container (no model credential was available, so no agent turn was run —
the sidecar starts, handshakes, lists models and idles; turn/approval/resume-with-history are **not** verified).

**Spike results beyond A0 (all confirmed live):** hooks/config read-only inside a rw `.git` mount; closing the docker
client's stdin (e.g. `kill -9` of the backend) stops the container by itself, so the startup sweep is a backstop; an
unknown token → 401, a scoped token on REST/actuator → 403, on another session's `tools/call` → 403, `initialize` → 200;
no secret value on the host process list; `host.docker.internal` works once the backend binds `0.0.0.0`.

**Correction — host-side git code execution (found by a review after the first A build, reproduced, fixed).** The A0 spike
only proved `.git/hooks` and `.git/config` unwritable. But the backend runs git *inside the worktree*, and the worktree's own
`.git` **file** sits in the rw worktree mount: a container could `mv` it aside and create a `.git/` directory with its own
`config` (`core.fsmonitor = "…"`), and the next host `git status` executed it (reproduced: marker file created on the host).
Fix, applied to decision 2: the worktree's `.git` file is bind-mounted **read-only** (a mounted file cannot be renamed or
unlinked); `<repo>/.git/worktrees` is **read-only** except this session's own admin dir (so one container cannot poison another
session's git), whose `commondir` and `gitdir` are read-only again (they redirect where git reads its config); and
`DockerLauncher.validateGitLayout` re-checks all of it **on every spawn** (standard `git worktree` pointer, `commondir == ../..`,
`gitdir` points back, no `extensions.worktreeConfig`) and refuses to start a tampered session. Verified: 8 attack variants blocked
on plain mounts and on a live session container, a legitimate `git add`/`commit` still works, no host execution. Not done (deemed
unnecessary after the structural fix): running every host git with `GIT_DIR`/`-c core.fsmonitor=false`; `gh` also runs git in the
worktree and is covered by the same read-only plumbing. Residual: a container can still write *file contents* the host later
reads with git (e.g. `.gitattributes`) — harmless without config-defined filters/drivers, which are read-only.

**Two more review findings on the committed code, both reproduced/verified and fixed (same principle: the session home is
container-writable, so the *host* must never read or write through it).**
1. *Symlink-following host writes:* a container could plant `<home>/.gitconfig` (or `.codex`, `tmp`) as a symlink to a host path;
   the next spawn's host-side write/`chmod`/`auth.json` copy would follow it. Now `prepareHome` treats the home as untrusted:
   a non-directory entry is deleted itself, files are written with `deleteIfExists` + `CREATE_NEW` + `NOFOLLOW_LINKS` (owner-only
   at creation). Verified live: planted link, `kill -9`, resume — host file unchanged, link replaced.
2. *Host docker client steered by the home:* the env was applied to the docker client process, including `HOME=<session home>`, so
   a planted `~/.docker/config.json` / context (credential helper, `ssh://` daemon with `ProxyCommand`) would have run on the host.
   Variables that steer the client (`HOME PATH TMPDIR TMP TEMP USERPROFILE APPDATA DOCKER_* XDG_* SSH_* LD_* DYLD_* BUILDX_*
   BUILDKIT_* COMPOSE_*`, from the allowlist, overrides or the session's `envVars`) now travel as `-e NAME=value` in the argv
   (non-secret by nature); only the remaining variables use the client's process env with `-e NAME`. Verified live: the client
   process has the backend user's own `HOME`, the container still gets its `HOME`/`TMPDIR`/token.

**Deviations from the plan above**
- **Code intelligence (Serena/graphify) is refused for Docker sessions, not supported** (decision 12 said it would work):
  their MCP entries point at host checkouts (`uv run --directory <host path>`), which do not exist in the image. Needs fixed
  image paths first; deferred. CodeGraph stays refused as planned.
- **Skills/agents are copied, not mounted** (decision 2 listed a ro mount of the skills root): `provision(..., copy=true)`.
- **Added (not in the plan):** per-session `TMPDIR`/`CLAUDE_CODE_TMPDIR` (the Claude CLI refuses a root-owned `/tmp/claude-<uid>`,
  which Docker creates as a mount-point parent); a generated `.gitconfig` (host `core.autocrlf` otherwise gives phantom diffs
  and the container has no commit identity); a creation-time 400 when the backend is bound to loopback; automatic
  loopback→`host.docker.internal` rewrite of passthrough URLs.
- **The container MCP file is a copy** (`<worktree-root>/.mcp/<id>.docker.json`, rewritten at every spawn with a fresh token) —
  `SidecarManager` does this, so `SessionService`'s constructor is unchanged.
- **Not done:** A14 `docker.system-sessions` is stored but **not implemented** (the Settings checkbox is shown disabled; system sessions
  still run on the host); the demo build needs nothing (new REST calls reject with the demo's 501); no macOS/Codex-in-container spike.
- **Pre-existing, unrelated:** every `@SpringBootTest` DB test fails on a clean `HEAD` ("`jakarta.websocket.server.ServerContainer`
  not found in ServletContext", `WebSocketConfig`), so none of V26/repository code is covered by those; V26 was validated by
  running the real app on a scratch database instead.

---

# Track B — aggregate sessions

A third `sessionType`: **`aggregate`**. It owns a cross-service task, has no worktree of its own, plans the work
as a set of child development sessions with dependencies, and ends with one summary and cross-linked PRs. The 7.4
tools on ordinary development sessions stay as they are.

## Decisions (B)

1. **No worktree.** cwd = scratch dir `<worktree-root>/.aggregate/<sessionId>/` (writable, for notes),
   `repoPath`/`branch` = `"(aggregate)"`, `servicePath` = the ecosystem root. An ecosystem path is **required**
   (400 without). The ecosystem is read-only context; `Edit`/`Write` outside the scratch dir are denied as today.
   No Git panel, Changes panel, Visualize or PR poller on the aggregate itself; close has no dirty-worktree step.
2. **Child defaults are part of the aggregate's config** (`session.child_config` jsonb): `provider`, `model`,
   `effort`, `permissionMode`, `template` (optional session template), `tools`. Set in the create dialog's
   "Children" group and in templates. A child = template (if any) ← child defaults ← per-task override from the
   plan; `dockerEnabled`/`dockerImage`, `slackEnabled` and the ecosystem path always follow the parent. The
   aggregate's own model is its normal `model` field — so e.g. Opus plans, Sonnet implements.
3. **The plan is data, approved once.** New tool `plan_children(tasks[])`, each task
   `{key, servicePath, branch, prompt, dependsOn: [key], publishes?: bool, model?}` (`publishes` = other tasks
   consume an artifact this one's CI publishes, see decision 5a). It is **not** pre-approved: the permission card
   renders the plan as a table (service, branch, depends on, publishes, model) with edit-before-allow. On approval the backend
   validates (known services, acyclic, unique keys, child cap) and stores it (`aggregate_task`, V27). The plan can
   be amended later with the same tool (new/changed tasks not yet started) — again one approval.
4. **The backend schedules, not the model** (`AggregateScheduler`). Tasks with no unmet dependency start
   automatically in the inherited permission mode (answer 7). A task whose dependencies are not all `done` stays
   `waiting` — no session, no worktree, not counted against any cap. When a dependency is **satisfied** — reported `done`, and
   for a `publishes` task also merged, published by CI and given its version by the user (decision 5a) — the
   dependents start with the **dependencies' handovers appended to their kickoff prompt** (this is how "client lib
   `orders-client` 2.4.0 is published" reaches the consumer). At `ARTUS_MAX_SESSIONS` a ready task queues instead
   of failing. A dependency that reports `failed`/`blocked`, crashes, or is closed unreported leaves its dependents
   waiting and wakes the aggregate with the facts; it can amend the plan, message the child, or ask the user.
   The aggregate may park while children work — the scheduler lives in the backend.
5. **Structured handover.** `report_result` gains `status ∈ {done, blocked, failed}`, `artifacts[]` (name, version,
   where published), `contractChanges`, `openIssues`, `testStatus` beside `summary`. For a child of an aggregate,
   `done` is **refused while the worktree is dirty** (tool error listing the files → the child commits), so a
   handover always matches a branch state. A child that goes IDLE without reporting gets one automatic nudge turn;
   if it still does not report, the backend writes the handover itself via `HandoffService` (`status: blocked`).
5a. **Artifacts are published by CI on merge to the default branch — the backend pushes, the user merges and
   names the version.** (User decisions: real publish to the registry; CI publishes on merge to `master` and bumps
   the version itself, so the child must **not** touch the version; for a start the published version is asked
   from the user.) A `publishes` task goes through these states after the child reports `done`:
   - **push + PR** — the backend pushes the branch with the existing `GitOpsService` (ambient host `git`/`gh` auth:
     **the GitHub token never enters a container**, the child needs no registry credentials) and opens a regular PR
     (title/body drafted by the aggregate when it receives the handover). The handover's `artifacts` name what is
     published (e.g. `orders-client`), without a version.
   - **`awaiting-merge`** — PR checks tracked by the existing `PrCheckPollingService`. `FAILURE` wakes the child
     to fix and report again. `SUCCESS` raises a desktop/Slack notification "ready to merge — N tasks are waiting
     on it". **Merging stays a human action on GitHub**; Artus never merges.
   - **`publishing`** — once the poller sees `MERGED`, the scheduler watches the checks of the merge commit on the
     default branch (`gh api repos/{o}/{r}/commits/{sha}/check-runs`, same interval as the PR poller, 30 min cap).
     Red or timeout → the aggregate is woken with the facts (the fix is a new task/PR — the branch is already
     merged).
   - **`awaiting-version`** — on green, a prompt card on the aggregate widget (and in Slack, like a question) asks
     "Published version of `orders-client`?" with a link to the publish run; one text field per artifact. It is
     answered through `POST /api/sessions/{id}/tasks/{key}/version`, journaled, and is available as soon as the PR
     is merged, so the user can fill it in while CI still runs. The task is **satisfied** when CI is green *and*
     the version is entered.
   - Dependents then start with name + version in their kickoff prompt ("use `orders-client` 2.4.0").
   The push and PR need no separate prompt: the approved plan card states "push, PR, waits for your merge and the
   version" on that row. Tasks without `publishes` are not pushed until `open_child_prs`.
6. **Two-way channel.** `message_child(childKey, message)` sends a user message to a child (wakes it if parked);
   `read_child_changes(childKey)` returns the file list + capped unified diff (`ChangesService`), so the summary
   rests on the real diff. Both pre-approved for aggregates (they stay inside the tree).
7. **Final summary.** When every task is `done` (or the user asks), the aggregate is woken with all handovers and
   writes the cross-service summary: what changed per service, contract changes, merge/release order (from the
   dependency graph), open issues. Journaled as `aggregate_summary` and rendered as a card (latest wins).
8. **Cross-linked PRs.** `open_child_prs(title, bodies per task)` — human-gated like `submit_pr_review`. For each
   `done` child with commits: push + `gh pr create` through the existing `GitOpsService` (a `publishes` task already has
   its PR from decision 5a, usually merged by then — it is not recreated, only its body gets the links); then a second pass edits
   every body with a "Related PRs" section (links, merge order). PR URLs land on the children (`session.pr_url`, so
   the CI poller tracks each) and on the summary card. Partial failure reports per child and can be re-run.
9. **Limits.** `orchestration.max-children` (Settings, default 5) replaces the constant for both aggregates and
   7.4. An aggregate's `costBudgetUsd` is a **tree budget**: a turn on the aggregate or any child is refused once
   parent + children cost reaches it; children get no budget of their own. The cost chip shows tree cost.
10. **Memory.** Reflection on an aggregate is scoped to the ecosystem root (`servicePath`), so cross-service
    lessons are recalled by later aggregates; children reflect per service as today.
11. **Dashboard.** The aggregate widget shows a task strip instead of the Git button: one row per task (state dot,
    service, branch, cost, `waiting on …`, pending-approval badge; click focuses the child). Children show a
    parent chip. Closing an aggregate offers "close children too" (clean ones only, the rest listed). Hiding an
    aggregate does not hide its children. `sessionType` is carried by `duplicate()` together with `child_config`;
    a duplicate starts with an empty plan.
12. **Depth stays 1.** A child cannot plan or spawn; an aggregate cannot be a child. Review sessions are never
    children.
13. **Codex as aggregate** is allowed, but without tool pre-approval (Codex rejects `allowedTools`) every
    `message_child`/`read_child_changes` prompts; the dialog says so.

## As built — Track B, slice 1 (backend core; 2026-11-21, not yet committed)

**Done and verified live** (real app + Postgres + real git repos + real child sessions; an MCP client script played the aggregate
model and the children, since no model credential was available): V27 (`session.child_config`, `aggregate_task`); `aggregate`
session type (no worktree, scratch cwd, ecosystem required, child defaults incl. Docker) created through the REST API
(branch/baseBranch no longer required for it); `plan_children` with validation (a cyclic plan is rejected with a message) and
amendment rules; the scheduler (only `lib` started, `app` waited on it, then started with `lib`'s handover in its kickoff prompt);
`report_result` with the structured handover and the **dirty-worktree refusal** (named the file; accepted after the commit);
`message_child`, `read_child_changes` (real diff), `plan_status`, `record_summary` (`aggregate_summary` journaled); the last
`done` woke the aggregate exactly once with both handovers; `spawn_child_session` and the aggregate-only tools refuse the wrong
caller; closing the aggregate removes its scratch dir and leaves the children open. Unit tests: scheduler lifecycle (14), tool layer
(6), factory (7), tree budget (3). 761 backend tests green.

**Found only by running it** (all fixed): Spring AI's schema generator marked *every* record component of `plan_children`'s task
required (a real model would have been rejected unless it always sent `model` and `publishes`) → `@JsonProperty(required=false)`;
the create endpoint demanded a branch for an aggregate; a child stopped by its aggregate's budget said `cost budget exhausted
($null)`.

**UI slice (B4, partly) — built and checked in a real browser in both themes (2026-11-21):** create dialog Type "Aggregate" (Ecosystem
+ Children group — provider/model/effort/permissions —, repo-only rows hidden, bypass chip hidden, Create gated on name +
ecosystem; created through the actual dialog against the real backend); store folding of `aggregate_plan` /
`aggregate_task_changed` / `aggregate_summary` into `SessionView.aggregate` (6 tests, 197 frontend tests green); widget: aggregate
chip, plan strip with live child cost, summary card (markdown), no Git/Changes/Visualize buttons or hotkeys; the plan prompt as a table
(`PermissionCard`; seen rendering in both themes by replaying real `permission_request` journal events inserted into a scratch DB — the
pending card, the approved one, and Edit → JSON — plus the sidebar: an aggregate plan is **open-only there** (never a blind inline Allow,
`isAggregatePlan`/`needsFullCard`) with a one-line summary, and the strip says a plan awaits approval). Found by running it: the widget polled `/changes` for the aggregate (409 on every poll) — now skipped. **"Close children too" (built, verified live):** `DELETE
/api/sessions/{id}?closeChildren=true` closes the aggregate first, then each open child whose worktree is clean; the rest stay open with
the reason, and — found live — each kept child gets a `warning` journaled in *its own* transcript, because the aggregate's widget (and the
dialog showing a result) unmounts the instant the aggregate is CLOSED, seconds before the response arrives. **Still missing from B4:**
the template editor's session type, Slack mirroring of plan approval/summary.

**Follow-ups built and verified live (2026-11-21):** the silent-child chase (decision 5: a reminder, then an automatic `blocked` handover —
driven for real by the dummy credentials making every child turn end without a report; the aggregate was woken with the marker-wrapped
text); the `orchestration.max-children` setting + Settings → Orchestration panel (a 3-task plan with cap 2 is refused, 13 is a 400); the
template editor's session type (a session created from an aggregate template got the type, the child defaults and the mode); the restart
gap (a `kill -9` left the task `running` and journaled a `warning` on the aggregate; an already-blocked task was left alone); reflection on
an aggregate was read through and needs nothing (it never touches repo/worktree; service discovery is not requested for aggregates).

**Slack mirroring (built, unit-tested only — no workspace here):** the plan approval message lists every task (the default summary
would have shown just a session id next to Allow — the same blind-approval hole as the sidebar's), blocked/failed tasks post a notice,
the summary is posted; all child-written text is masked, truncated and `esc`aped (tested with `<!channel>` and a link).

**`open_child_prs` (B3, built):** `AggregatePrService` + MCP tool (not pre-approved); `GitOpsService.editPullRequestBody`. Unit-tested (8) and
run live against real children with local bare repos as `origin`: the tool is registered and gated, the pushes really landed, and
`gh pr create` failed *per child* with its real message ("none of the git remotes … point to a known GitHub host") — i.e. **no real PR was
created or edited anywhere; the success path through `gh` is only mocked.** **Race found by that run and fixed:** the automatic handover of
the silent-child chase takes seconds to generate, and when it finished it unconditionally overwrote a real `done` report that had arrived
meanwhile with `blocked`. It is now a conditional update (`finishIfRunning`, one statement) and the finished brief is dropped when the
task is no longer running (regression test reproduces the sequence).

**Publish chain (decision 5a, built 2026-11-21).** `publishes: true` is accepted; a `publishes` task's `done` report now starts `pushing` (the
backend pushes and opens the PR — `AggregatePrService.openForTask`) → `awaiting_merge` (the 30 s tick asks `gh pr view`: CI green posts a
"ready to merge" notice once; failing CI sends the child back to fix and re-report, its typed-in versions survive; closed-unmerged blocks) →
`publishing` once merged (`GitOpsService.mergeCommitChecks`: failure or 30 minutes → blocked, no check run for 3 ticks → nothing to wait for,
a transient gh error is retried) → `awaiting_version` → **done only when CI is green and every artifact has a version**. Versions can be
entered from the moment the PR exists (`POST /api/sessions/{id}/tasks/{key}/versions`, validated). Strip: new states, an amber "needs the
version" row with the PR link and one field per artifact; the plan card has a "Publishes" column; Slack posts `needsYou` events and marks
publishing tasks in the plan approval. 29 new backend tests, 2 frontend. **Verified live (real app + Postgres):** `publishes` accepted; a
real done report really pushed (branch in the bare remote) and `gh pr create` failed → `blocked` with the reason, dependent still waiting,
aggregate woken; the conditional-transition SQL and `findInStates` via a task forced to `awaiting_version` — the prompt rendered, a bad
version showed its 400 inline, `2.4.0` took the task to `done` and the dependent started with `published versions … orders-client 2.4.0`.
**NOT verified against GitHub** (none here): `gh pr view` merge detection, `gh api …/check-runs`, a real merge — those paths are unit-tested
with mocks and `summarizeCheckRuns` against hand-written GitHub payloads only. Endpoint is `…/versions` (plural: one entry per artifact), not
the `…/version` this plan first wrote.

**Nothing from decisions A and B is left unbuilt; open items are limited to what could not be verified without GitHub/Slack/a model credential
(above) and a macOS/Codex-in-container spike (Track A).**

**Review finding on slice 1, fixed and verified live: the aggregate must not be the unsandboxed link.** The first cut ran the
aggregate on the host (only its Docker *choice* went to the children) while it consumes their reports — a compromised Docker child
could steer a host-side agent that could run Bash, or read files and hand them back out through `message_child`. Now: with Docker
selected the aggregate runs in the container too (scratch rw, ecosystem ro, no git mounts; verified: ecosystem write fails, 0 git
mounts); `Bash/Write/Edit/NotebookEdit/Task/Agent` are always disallowed for it (an explicit empty `disallowedTools` cannot lift
that) and `bypassPermissions` is refused at creation and at runtime; child text reaches it only inside `<<<child-report …>>>`
markers with any marker inside the text defanged (tested), and its system prompt says so. Residual: for a provider that rejects
`disallowedTools` (Codex) the tool restriction cannot be enforced — only the bypass refusal and the prompt apply.

**Accepted by the user (2026-11-21), deliberately unchanged:** a Docker session's container receives the backend's Linear API key
(`ARTUS_LINEAR_API_KEY`) through the default Linear MCP entry in its MCP file, outside the env allowlist — children need to read
tickets for details. (Pre-existing and also unchanged: the key is stored in every session's `mcpConfig` and returned by
`GET /api/sessions/{id}`.)

## Steps (B)

### Step B1 — Session type and creation
- `V27__aggregate.sql`: `session.child_config`, table `aggregate_task` (parent, key, service_path, branch, prompt,
  depends_on, model, state, child_id, handover jsonb).
- `SessionConfigFactory`: `aggregate` type, ecosystem required, scratch cwd, system-prompt block (role, the tools,
  "plan first"), `allowedTools` for the pre-approved tools; `SessionService.create` skips worktree/provisioning git
  steps; `GitSessionController`/`ChangesController` 409 for aggregates; close path; memory scope.

### Step B2 — Plan, scheduler, handover
- `AggregateMcpTools`: `plan_children`, `message_child`, `read_child_changes`, `open_child_prs`; extended
  `report_result`. `AggregateScheduler` (start-when-ready, queue at the session cap, failure propagation, nudge,
  auto-handover, the push → PR → awaiting-merge → publishing → awaiting-version chain for `publishes` tasks, all-done wake-up) driven by journal/state events, restart-safe (state in `aggregate_task`).
- Tree budget in the turn gate; `orchestration.max-children` setting.
- Journal events `aggregate_plan`, `aggregate_task_changed`, `aggregate_summary` (+ PROTOCOL.md).
- Tests: plan validation (cycle, unknown service, cap), scheduler transitions, dirty-worktree refusal, budget.

### Step B3 — PRs
- `open_child_prs`: two-pass create + cross-link, per-child result, idempotent re-run (existing PR → edit body).

### Step B4 — UI
- Create dialog: type selector gains "Aggregate" (service/branch fields replaced by the "Children" group); template
  editor; plan permission card (table + edit); task strip; summary card; parent chip; close-children dialog;
  tree cost chip. Slack: plan approval and summary mirrored like plan-mode approval.
- Demo build: new event types rendered by the player; no fixture required.

### Step B5 — Docs and live verification
- `ARCHITECTURE.md`, `PROTOCOL.md`, `CLAUDE.md`, README decision log.

## Definition of Done (B)

- [ ] An aggregate session is created without a worktree, on an ecosystem, with its own model and child defaults;
      template, duplicate and quick session carry the type and child config.
- [ ] One approval of a plan starts all ready children automatically; a dependent child starts only after its
      dependency reports `done` and receives that handover in its kickoff prompt; for a `publishes` dependency
      only after its PR was merged by the user and the default-branch CI of the merge commit is green and the user entered the published version; red PR
      checks wake the dependency, a red publish run wakes the aggregate.
- [ ] `blocked`/`failed`/crash of a dependency holds dependents and wakes the aggregate; plan amendment works.
- [ ] `done` with a dirty worktree is refused; a silent child is nudged, then auto-handed-over.
- [ ] `message_child` and `read_child_changes` work on running and parked children.
- [ ] Final summary card after the last handover; `open_child_prs` creates cross-linked PRs and each child tracks CI.
- [ ] Tree budget stops every member of the tree; `orchestration.max-children` honoured; session-cap queueing works.
- [ ] Survives a backend restart mid-plan (waiting tasks still start later).
- [ ] 7.4 fan-out from a development session is unchanged.
- [ ] Works with children in Docker when track A has landed.
- [ ] Tests and checks as in track A's last item.

## Manual test script (B)

1. New aggregate (Opus) with child model Sonnet on the ecosystem; prompt: a change in service A's client library
   that service B must adopt.
2. Approve the plan card (A; B depends on A). A starts, B shows "waiting on A".
3. A finishes and reports `done` → the backend pushes A's branch and opens a PR; the strip shows A "awaiting
   merge" and a notification arrives when its checks are green. Merge it on GitHub → A shows "publishing" → the
   master build goes green → the version card asks for the published version; enter it → B starts and its first
   message names that version. (Repeat once with failing PR checks: A is woken with the failure, B keeps waiting.)
4. Message B from the aggregate ("use the builder, not the constructor") → B wakes, changes, reports again.
5. Summary card appears; "open PRs" → two PRs, each linking the other with the merge order.
6. Set a low tree budget → the next turn anywhere in the tree is refused; raise it on the aggregate's cost chip.
7. Restart the backend while B is waiting → B still starts when A reports.

## Open questions

- **Merge from the dashboard** (deferred): v1 leaves the merge on GitHub. A "Merge" action on the task row would
  remove one context switch but makes Artus able to change the default branch — decide after first real use.
- **Reading the version automatically** (deferred): v1 asks the user. The version is in the publish run's build
  output, so a later step can parse it from `gh run view --log` (per-repo regex in Settings) and only fall back to
  the prompt when nothing matches.
- **Git metadata isolation** (A0): whether ro overlays on `hooks/` + `config` are sufficient, or backend git for
  Docker sessions must additionally run with a pinned config.
- **Egress control** (deferred): an allowlisting proxy as `docker.network` follow-up once v1 is in use.
- **Remote engine** (deferred): `DOCKER_HOST` pointing at another machine breaks identity-path mounts; running
  fully remote means moving the backend too, which decision A14 prepares but this phase does not deliver.
- **Changing an already published dependency**: its branch is merged, so a late contract change is a new task (new
  branch, new version, new merge) added by amending the plan; `message_child` only helps before the merge.
