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

- [x] Spikes recorded.
- [ ] A Claude and a Codex session run in Docker through the gateway: turn, approval prompt, park, wake/resume,
      backend restart (interrupted → Resume), close. No container or home dir left behind after close, `stop.sh`
      or `kill -9` + restart.
      *2026-11-23: Codex passes all of it (turn, park → wake with history, restart → interrupted → Resume, close, `stop.sh`,
      `kill -9` + restart: no container, no home). Not verified: Claude in Docker (no container credential on this machine),
      the gateway, an approval prompt inside a Docker session (bypass was used).*
- [x] From inside a `bypassPermissions` Docker session: host home unreadable, ecosystem unwritable, another
      session's worktree invisible, REST API outside `/api/mcp/**` refused, another session's `sessionId` refused,
      a planted git hook not executed by a host-side commit. *(2026-11-23, Codex session: `~` is the container home, host
      `~/.ssh` absent, ecosystem write fails; REST/actuator with the scoped token 403, foreign `sessionId` 403, no token 401;
      hook/config writes EROFS — plus the full H0 re-run below.)*
- [ ] Memory, orchestration and review MCP tools work from the container; Linear (http) works; Serena and graphify
      work; CodeGraph and a non-`docker` catalog entry are 400s with the reason.
      *2026-11-23: memory (`memory_search`) and orchestration (`spawn_child_session` → a Docker child, H6) work. Not run live:
      review, Linear from a container, the 400s (unit-tested). Serena/graphify are refused by design (deviation above).*
- [ ] Default-on setting, per-session override, template, duplicate and quick session all carry the choice; a custom
      image per session works; a missing image / stopped engine is a clear 400.
      *2026-11-23: default-on, override, template, duplicate (after fixing it — it dropped the provider) and the quick-session
      config carry it; a missing image is a 400 at creation and "No such image" on wake. Not verified: a working custom image,
      a stopped engine (Docker Desktop also hosts Postgres here — simulated by removing the image).*
- [ ] No secret value in the DB, journal, logs or `ps` output.
- [x] System sessions run in Docker with the flag on (ticket import, auto-title, reflection each verified once).
      *(2026-11-23, Codex system sessions; plus commit-message drafting; with a Claude system session and no container
      credential the turn fails with the reason.)*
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
on plain mounts and on a live session container, a legitimate `git add`/`commit` still works, no host execution. ~~Not done
(deemed unnecessary after the structural fix): running every host git with a pinned config~~ — **wrong, see handover H0**: a
nested repository inside the worktree brings its *own* config, which no mount can make read-only, and host git recursed into it.
Fixed by `GitGuard` (H0). Residual: a container can still write *file contents* the host later reads with git (e.g.
`.gitattributes`) — harmless without config-defined filters/drivers, which are read-only.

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
- **Not done:** ~~A14 `docker.system-sessions` is stored but **not implemented** (the Settings checkbox is shown disabled; system sessions
  still run on the host)~~ — implemented in the pre-push pass (2026-11-23, see the handover's live verification); the demo build needs nothing (new REST calls reject with the demo's 501); no macOS/Codex-in-container spike.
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
      *2026-11-23: created live (Claude Sonnet, Codex children in bypass). Template/duplicate/quick not run live.*
- [ ] One approval of a plan starts all ready children automatically; a dependent child starts only after its
      dependency reports `done` and receives that handover in its kickoff prompt; for a `publishes` dependency
      only after its PR was merged by the user and the default-branch CI of the merge commit is green and the user entered the published version; red PR
      checks wake the dependency, a red publish run wakes the aggregate.
      *2026-11-23: one approval started the ready child; the dependent started after `done` with the handover in its kickoff
      prompt. The publish chain was only exercised up to "no git remote → blocked" (the test ecosystem has no remote).*
- [x] `blocked`/`failed`/crash of a dependency holds dependents and wakes the aggregate; plan amendment works.
      *(2026-11-23: a blocked dependency held its dependent and woke the aggregate, which superseded it — S4 — and re-pointed
      the dependent in one approved amendment.)*
- [ ] `done` with a dirty worktree is refused; a silent child is nudged, then auto-handed-over.
- [ ] `message_child` and `read_child_changes` work on running and parked children.
      *2026-11-23: both work on an idle child (it committed the follow-up; its re-report was refused because its task was
      already `done` — S1). Not run on a parked one.*
- [ ] Final summary card after the last handover; `open_child_prs` creates cross-linked PRs and each child tracks CI.
      *2026-11-23: summary produced once every remaining task was done (the dropped one ignored). `open_child_prs` needs a
      GitHub remote — not run.*
- [ ] Tree budget stops every member of the tree; `orchestration.max-children` honoured; session-cap queueing works.
      *2026-11-23: a tree budget below the spend refused a turn in the child and in the aggregate; raising it worked. Cap and
      queueing not run live.*
- [x] Survives a backend restart mid-plan (waiting tasks still start later). *(2026-11-23: restarted with one task waiting;
      it started after its replacement dependency reported.)*
- [x] 7.4 fan-out from a development session is unchanged. *(2026-11-23: `spawn_child_session` from a Docker dev session.)*
- [ ] Works with children in Docker when track A has landed.
      *2026-11-23: not run — a Docker aggregate puts its children in Docker, and the aggregate must be Claude, which has no
      container credential on this machine. H6 (a Docker parent's child is Docker) verified live.*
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
- ~~**Git metadata isolation** (A0)~~ — answered by handover H0: the ro overlays are not sufficient on their own. Pinned config
  is not sufficient either (a nested repo names its own filters; `.gitmodules` overrides `diff.ignoreSubmodules`); host git in a
  Docker worktree runs through `GitGuard`, which refuses git inside any nested repository.
- **Egress control** (deferred): an allowlisting proxy as `docker.network` follow-up once v1 is in use.
- **Remote engine** (deferred): `DOCKER_HOST` pointing at another machine breaks identity-path mounts; running
  fully remote means moving the backend too, which decision A14 prepares but this phase does not deliver.
- **Changing an already published dependency**: its branch is merged, so a late contract change is a new task (new
  branch, new version, new merge) added by amending the plan; `message_child` only helps before the merge.

## Handover — pre-push review (2026-11-22)

Review of the 13 unpushed commits (`20c4568..312a946`). **Do not push before H0 is fixed**; H1–H8 should land in the same
push. Backend unit tests (DB-less run) pass on `312a946`; the `@Tag("integration")` tests, both sidecar suites and the frontend
suite were not run for this review, and the frontend, `DockerSettings*`/`DockerEngine`, the Slack mirror changes and the
Dockerfile were only skimmed or not read. Work top to bottom; tick a box only when the fix has a test.

### H0 — Blocker: a container can run code on the host through host-side git

- [x] **Nested repo + gitlink executes `core.fsmonitor` on the host.** The container may write the worktree and its own index
      (admin dir). It creates `sub/` as a git repo whose `sub/.git/config` sets `core.fsmonitor = <script>`, and adds a gitlink
      (`git update-index --add --cacheinfo 160000,<sha>,sub`). The next host `git status` / `git diff` recurses into `sub` and
      runs the script as the host user. Reproduced on git 2.50.1 with worktree + index writes only (marker file created by both
      `git status --porcelain` and `git diff HEAD`). The container can trigger it itself: `report_result` → `dirtyFiles` →
      `git status --porcelain` (`GitWorktreeService`). This overturns "Not done (deemed unnecessary after the structural fix)"
      in *As built — Track A* and answers the open question "Git metadata isolation (A0)": the pinned config **is** required.
      **Fix:** every host-side git and `gh` process (`GitCommandRunner`, both entry points; `GitOpsService.runGh`; any other
      `ProcessBuilder("git", …)`) gets command-scope config through its environment — `GIT_CONFIG_COUNT=2`,
      `core.fsmonitor=false`, `diff.ignoreSubmodules=all` — which outranks repo config and is inherited by the git processes
      `gh` and git itself spawn. In the repro each of the two settings alone blocked the execution; set both.
      **Test:** the repro as a JUnit test against a temp repo (marker file must not appear after `dirtyFiles`, `status`,
      `ChangesService.list`/`unifiedDiff`). Then re-run the 8 earlier attack variants plus this one on a live container.
      Also update the Track A text and CLAUDE.md's Docker paragraph.

### H1–H8 — Bugs

- [x] **H1 — A CI fix from a Docker child is never pushed; the task loops.** After red PR checks the child is told to "push to
      the same branch", but a container has no git credentials. On its re-report `AggregatePrService.openOne` returns
      `existing` without pushing, CI stays red, the child is asked again — one paid turn per round. Fix: in the `existing`
      branch push when the worktree head differs from the PR head (and refresh `pr_head_sha` so the CI poller re-arms); change
      the child's message to "fix it, commit, then call report_result again — Artus pushes".
- [x] **H2 — A task in `pushing` is stuck forever** after a backend restart or an exception in the async `publishPr`.
      `publishTick` polls only `awaiting_merge`/`publishing`/`awaiting_version`. Fix: include `pushing` and re-run `publishPr`
      (already idempotent); an exception there must end in `blockChain`, not only a log line.
- [x] **H3 — A version the user types can be silently lost.** `checkAwaitingMerge`/`checkPublishing` read the handover, call
      `gh` (seconds), then write the whole handover back without the aggregate lock; `transition(…, node)` does the same. A
      `submitVersions` in that window is overwritten although "version noted" was journaled. Fix: merge in SQL
      (`handover = handover || ?::jsonb`) for bookkeeping keys, or take `lock(aggregateId)` and re-read before every write.
- [x] **H4 — Wake-ups to the aggregate are lost, including the final summary.** `wake` only logs when `sendUserMessage`
      throws (aggregate `CRASHED`/interrupted, tree budget exhausted); `summaryRequested` is set before the attempt and never
      rolled back. Fix: persist a pending wake (a column on `session` or a small table — new Flyway migration, V26/V27 are
      committed) and deliver it from the 30 s tick and on resume. Also check the not-yet-verified case: waking a PARKED
      aggregate while its idle children occupy every `ARTUS_MAX_SESSIONS` slot.
- [x] **H5 — Stopping a child restarts it.** `ChildTurnSettled` is published on every `turn_complete` in
      `becomeIdleAndDrainQueue`, including a user Stop and a compaction turn, so the child is nudged at once and runs again; a
      second stop marks its task blocked. Fix: do not publish for an interrupted turn or a compact turn (and not while the
      user's own message is what just completed, if that can be told apart cheaply).
- [x] **H6 — `spawn_child_session` from a Docker parent creates a host child.** The overrides carry provider/model/ecosystem
      but not `dockerEnabled`/`dockerImage`, so the child follows the Settings default and may run unsandboxed on a
      container-written prompt. Fix: the child inherits the parent's Docker choice and image (fail closed: a 400, never a
      host fallback).
- [x] **H7 — Closing a Docker aggregate leaves its home behind.** The aggregate branch of `SessionService.close` never calls
      `sidecars.removeDockerFiles`; for Codex that home holds a copy of `~/.codex/auth.json`. Also make
      `POST /api/maintenance/orphans/clean` sweep homes of closed sessions.
- [x] **H8 — Closed aggregates are polled forever.** `findInStates` and `aggregatesWithWaitingTasks` ignore the aggregate's
      state, so a closed aggregate with a task in `awaiting_merge` costs a `gh pr view` every 30 s. Fix: join `session` and
      skip `CLOSED`/`CLOSING`/`FAILED` aggregates (or settle the open chain tasks when the aggregate closes).

### S1–S4 — Smaller issues

- [x] **S1 — Re-reports are unconditional.** `report_result` from a child whose task is `done`, `publishing` or
      `awaiting_version` rewrites the state (a publishing task falls back to `pushing` and loses `ciGreen`). Accept a report
      only from `running` or `blocked`; anything else is a tool error naming the current state.
- [x] **S2 — The publish timeout is checked before CI.** A backend that was down for more than 30 minutes after the merge
      blocks a task whose publish run is green. Query the checks first, apply the timeout only to `PENDING`/`NONE`.
- [x] **S3 — CLAUDE.md contradicts itself:** "`publishes:true` is rejected — not built yet" in the aggregate paragraph vs. the
      publish chain described right after it. Remove the stale clause.
- [x] **S4 — A started task can never leave the plan** (decided 2026-11-22: the aggregate must be able to drop or supersede
      one). A `failed` or `blocked` task may be omitted from an amended plan (dropped) or replaced by a new task that names it
      in a new optional `supersedes` field. A dropped/superseded task gets state `dropped`: it no longer counts for "every
      task is done" nor against `orchestration.max-children`, its row and child session stay for the record, and a dependent
      must be re-pointed in the same amendment (validation error otherwise). The service+branch uniqueness check ignores
      dropped tasks only when their child is closed (the branch is still checked out otherwise). Plan table, strip (muted
      row), Slack plan message and `plan_status` show it. Still one human approval, as for any amendment.

### D1 — Decision: `.git/config` stays read-only in the container

Considered whether this hurts a child's work; decided **to keep it** — it is the mount the host-execution defence rests on.
What a child loses: anything that writes repo config — `git remote add`, upstream tracking (`push -u`, `branch -u`,
`checkout --track`), local `git config`, `submodule init`, `sparse-checkout`, `lfs install --local`, `worktree add`. What an
aggregate/Docker child needs — `add`, `commit`, `merge`, `rebase`, `stash`, plain `checkout -b`, `log`/`diff` — writes only the
index, refs and objects, all writable. Identity comes from the generated `~/.gitconfig`; pushing is the backend's job (H1).
One side effect to know: the host's own `git push -u` rewrites `.git/config` by rename, so a running container keeps reading
the old file — harmless for the operations above.

- [x] Verify on a live container (not verified in this review): the operations listed as working do work, and
      `git checkout -b x origin/y` creates the branch with only a warning about the upstream.
- [x] Tell the agent instead of letting it discover the errors: one sentence in a Docker session's system-prompt block
      (`SessionConfigFactory`) — repo git config is read-only; do not add remotes or set upstreams; commit, Artus pushes.
- [x] Document it in `docs/DEPLOY.md` §8g as a known limitation.

### V — Verification before the push

- [ ] Run "Manual test script (A)" and "Manual test script (B)" end to end on the fixed build, and tick every box of
      "Definition of Done (A)" and "(B)" that passes — all are still unticked. Leave a failing one unticked with a one-line
      note. Pay particular attention to "survives a backend restart mid-plan" (H2, H4) and "works with children in Docker"
      (H0, H1, H6).
- [x] Full local `./mvnw clean verify` against the compose DB (includes the `*DbTest` classes CI does not run), `npm test` +
      `tsc` in both sidecars, `npm test` + `npm run build` in `frontend/`, `scripts/check-protocol-sync.mjs`.
- [x] Review what this pass did not read: `DockerSettings`/`DockerSettingsService`/`DockerEngine`, `ToolCatalogService`
      changes, `SlackSessionMirror`/`SlackToolSummary`, `docker/Dockerfile`, `scripts/build-image.sh`, and the frontend beyond
      `AggregateStrip.tsx`.

### Resolution (2026-11-22)

All H/S/D items are fixed with tests; where the implementation differs from the text above, this is what was built and why.

- **H0 — the config pins proposed above were not enough.** Re-tested per command with a fresh fixture: a nested repo can use a
  clean filter (`filter.<x>.clean`, any name) instead of fsmonitor; a `.gitmodules` with `ignore = none` overrides
  `diff.ignoreSubmodules`; and plumbing (`diff-files`, `diff-index`) ignores that setting entirely — all still executed. Git's
  ownership check does not help either (it is skipped when `GIT_DIR` is set, which is how git starts the nested child).
  What every variant needs is that child process, which git starts from its exec path. **`GitGuard`**: git and `gh` processes
  whose cwd is inside a Docker session's worktree (looked up per call; a failed lookup guards) get `GIT_EXEC_PATH` =
  `<worktree-root>/.git-guard/` — symlinks to the real exec path, except a `git` wrapper that refuses to run anywhere but the
  worktree root — plus pinned `core.fsmonitor=false`, `diff.ignoreSubmodules=all`, `submodule.recurse=false`,
  `push.recurseSubmodules=no`, `fetch.recurseSubmodules=false`. Fails closed (unbuildable guard → git refused there, Docker
  creation refused). `GitGuardTest` runs every vector × command against real git (and proves the fixture executes on
  unguarded git). Found on the way and fixed: `<repo>/.git/modules` (the main checkout's submodule gitdirs) was container-
  writable — now mounted read-only when it exists. Trade-offs, documented in DEPLOY §8g: a Docker session's submodules are not
  recursed into; a push to a local-path remote fails.
- **H1** — `AggregatePrService.pushNewCommits`: an existing PR whose head moved is pushed and `attachPr` re-arms the poller.
- **H2** — the tick handles `pushing`; single-flight per task (`claimPush`) so a report's in-flight push and the tick never
  open two PRs; any exception in `publishPr` blocks the task.
- **H3** — every handover write is a SQL merge of only the writer's own keys (`mergeHandover`, merging `transition`,
  `finishMerging`); `submitVersions` and `maybeSatisfy` run under the aggregate lock.
- **H4 — no new table/migration:** the session's message queue already persists and drains on resume and after a turn.
  `SessionService.deliverOrHold` queues the update when the aggregate cannot take a turn (crashed/interrupted, no live sidecar,
  budget exhausted) and only a closed aggregate refuses. New: raising a budget delivers held messages (the session's and, for an
  aggregate, its children's). Verified by reading `wake()`: waking a PARKED session never enforces `ARTUS_MAX_SESSIONS`, so the
  "all slots taken" case cannot block a wake.
- **H5** — `quietTurn`: set by `interrupt` (only while a turn is in flight) and by `compact`; such a turn's end publishes no
  `ChildTurnSettled`. Not done: a turn started by the *user* typing into a child is still chased like any other — not cheaply
  distinguishable from the aggregate's own messages, and a nudge there is harmless.
- **H6, H7, H8, S2, S3** — as written above.
- **S1 — `failed` may report too**, not only `running`/`blocked`: the aggregate can message a failed child to retry. Refused:
  `done`, the publish-chain states and `dropped`; refused in `report_result` before anything is journaled.
- **S4 — explicit, not by omission:** a started task left out of the plan still stays (as before — omitting a blocked task the
  aggregate means to unblock must not drop it). It leaves through `plan_children`'s `drop` list or a new task's `supersedes`.
  The approval table ("Replaces" column + "Leaves the plan" line), the sidebar summary and Slack (first line, so the length cap
  cannot cut it) all show what leaves. No migration: `dropped` is a state value, `droppedBy` lives in the handover.
- **D1 — verified in a container** (artus-session image, the session's mount layout recreated with kernel read-only bind
  mounts): commit, `checkout -b`, merge, stash, rebase, log/diff work; `remote add`, `git config`, `sparse-checkout`,
  `worktree add` fail. **Upstream tracking is worse than predicted:** `push -u`, `branch -u` and `checkout -b x origin/y` exit 0
  and may even print "set up to track", but nothing is recorded. The system-prompt note (`DOCKER_GIT_NOTE`) and DEPLOY §8g say so.
- **Review of the unread files** (V, last item): one fix — a per-session/template `dockerImage` (and the Settings image) was put
  into `docker run`'s argv unvalidated; a value like `--privileged` is parsed as a flag and makes the next word the image. Now
  `DockerSettings.requireImage` (400). Only the user controls these values (no model-facing tool sets them), so this was
  hardening, not an exploitable path. `DockerSettings.systemSessions` was stored but never read — implemented
  on 2026-11-23 (below). Left as is: `DockerEngine` reads output after `waitFor` (fine for its few-line
  outputs); the Dockerfile installs `@openai/codex` unpinned.
- **Checks run:** `./mvnw clean verify` against the compose DB (908 tests incl. `ApplicationTests` and every `*DbTest`), both
  sidecars (`tsc` + 53/29 tests), `check-protocol-sync`, frontend `tsc` + 204 tests + production build, `capture-demo --check`.

### Live verification and follow-ups (2026-11-23)

Run on this machine after Docker Desktop's WSL integration was enabled: the real backend, Postgres, the `artus-session` image and
real containers, against a throwaway two-service ecosystem (local repos, no remotes). Model turns used **Codex** in containers
(its `auth.json` is copied into the session home); Claude has no container credential here, so Claude ran only on the host.

**User decisions (2026-11-23):** H5's remaining case (a turn the user typed into a child is still chased) is accepted;
`docker.system-sessions` is to be exposed and implemented; commit later, once this is done.

- [x] **H0 live re-run** against a running session container (planted with `docker exec` as the container user, as a
      bypass agent could): repo hook, repo `.git/config`, renaming / rewriting the worktree's `.git` file, the admin dir's
      `commondir`/`gitdir`, a new admin dir under `.git/worktrees` — all EROFS/EBUSY. Planted but inert: `config.worktree` (the
      read-only config never enables it), a new `.git/modules/x` (the main checkout has no such submodule). The nested repo
      (fsmonitor + clean filter + `.gitmodules ignore = none` + gitlink): Git panel status/diff, Changes list/file and commit
      all refused by `GitGuard` with a clear message; **no marker on the host**. Control: plain unguarded host git on the same
      worktree did execute it. After removing the gitlink the Git panel works again.
- [x] **Decision 14 implemented** (`docker.system-sessions`): Settings → Docker "System sessions" checkbox enabled;
      `SessionConfigFactory.systemDockerImage` (flag off → host; on → the Settings image, or an `IllegalStateException` naming
      what is missing — never a host fallback); `SystemSessionService` bakes it into a new system row and `syncDocker` updates
      a reused PARKED/CRASHED row before its wake; `DockerLauncher.plan` mounts only the scratch dir for `kind = 'system'`; no
      git note in its prompt. Tests: `SessionConfigFactoryTest`, `SystemSessionServiceRunTurnTest` (follows the flag, fails
      closed), `DockerLauncherTest`. Live: commit-message drafting, reflection, auto-title and ticket import each ran in a
      container; with a Claude system session the turn failed with the credential reason.
- [x] **Found live and fixed** (each with a test):
  - *Codex session pinned in RUNNING at start* (phase 25 bug): Codex sends `system_init` once per thread right after `ready`;
    the "system_init while IDLE = provider-started turn" rule now applies to Claude only (`SessionStateMachineTest`).
  - *Codex session that never ran a turn could not be resumed* ("no rollout found for thread id" — after a restart or a park
    before the first prompt; seen twice in normal use): `sidecar-codex` falls back to a new thread with a non-fatal notice
    (`isMissingRollout`, vitest). Needs the image rebuilt (`scripts/build-image.sh`).
  - *Duplicate dropped the provider* (a Codex duplicate became Claude): `SessionService.duplicate` carries it
    (`SessionStateMachineTest`); the quick session still follows the default provider, as before.
  - *A Codex aggregate was neither contained nor usable*: Codex has no `disallowedTools` (the aggregate kept its shell —
    only the per-command approval gated it) and no context dirs (no ecosystem → it could not list services or plan). An
    aggregate on such a provider is now a 400; its children may still be Codex (`SessionConfigFactoryTest`).
  - *A wake after the image was removed tried to pull it from Docker Hub*: `docker run --pull never`
    (`DockerCommandBuilderTest`); the crash card now says "No such image".
- [x] **Script (A)** with a Codex session: steps 2, 4, 5, 6 (image removed instead of stopping the engine) and step 3 up to a
      host-side commit (no PR: no remote). The DoD (A) boxes above say what passed and what was not run.
- [x] **Script (B)** with a Claude aggregate on the host and Codex children: steps 1, 2, 4 (on an idle child), 5 (summary;
      no PRs), 6, 7, plus a blocked publishing task superseded live (S4). Step 3 (publish chain) needs a GitHub remote and your
      merges. The DoD (B) boxes above say what passed.
- [x] Checks after these changes: `./mvnw clean verify` against the compose DB (916 tests, 0 failures), `sidecar-codex` `tsc`
      + 31 tests, frontend `tsc` + 204 tests (+ the production build inside `verify`), `check-protocol-sync`, `capture-demo --check`.
- [x] Cleanup verified: closing removes container, home and container MCP copy; `kill -9` stops the containers within 2 s
      and the restart marks sessions interrupted; the orphan sweep removed the homes of retired system sessions.

- [x] **A follow-up message reopens a done task** (decided by the user 2026-11-23, after the live run showed a child's follow-up
      commit could not be reported): `message_child` to a `done` task without a publish chain, or to one in `awaiting_merge`
      (PR still open — the re-report pushes to it, as after red CI), moves it back to `running`; the child is told to commit and
      report again, the silent-child chase and the final summary re-arm, dependents not started yet wait for the new report,
      and the tool result names dependents that already started. Refused: `pushing` (try again), merged/published
      (`publishing`, `awaiting_version`, published `done` — a late change is a new task), `dropped`. `AggregateServiceTest`.
- [x] **No MCP credential enters a container — credential proxy** (option (c), decided by the user 2026-11-23). Found: the
      container's MCP copy carried the Linear API key (and would carry any catalog http tool's `${ENV}` secret) in plain text,
      readable by a bypass agent and usable directly against the API, past the per-session tool allow-list. Now
      `DockerMcpConfig` replaces every `http` entry except Artus's own with `/api/mcp/proxy/<name>` + the scoped token;
      `McpProxyController` binds the session to the token (`McpScopeFilter` skips its `sessionId` rule on that path only), reads
      URL and headers from the host-side MCP file, forwards the streamable-HTTP exchange both ways (SSE streamed, redirects not
      followed, Authorization never forwarded), enforces `enabledTools` itself and refuses targets on the backend's own port. A
      legacy `sse` entry cannot be proxied: it keeps its URL, loses its headers. Tests: `McpProxyControllerTest` (real local
      upstream), `DockerMcpConfigTest`, `McpScopeFilterTest`. Live: Linear `list_issues` from a Docker Codex session through the
      proxy; no copy of the key anywhere in the container; a tool outside the allow-list → 403; the scoped token against
      Linear directly → 401. Unchanged and host-only: the DB row and the host MCP file still hold the keys, as before phase 27.

**Still open — needs the user:**
- [ ] A Claude session in Docker and an aggregate with Docker children: needs `CLAUDE_CODE_OAUTH_TOKEN` (`claude setup-token`) or
      `ANTHROPIC_API_KEY` in Artus's environment.
- [ ] The publish chain and `open_child_prs` end to end (script B step 3, script A step 3's PR): needs services with a GitHub remote
      and your merges.
- [ ] Not live-tested, unit-tested only: approval prompt inside a Docker session, review/Linear MCP from a container, CodeGraph /
      non-`docker` catalog 400s, custom image, a stopped engine, dirty-`done` refusal, the silent-child chase, `max-children` and
      session-cap queueing, template/duplicate/quick for an aggregate.
