# Artus — Multi-Session Manager for Claude Code and Codex

Spring Boot backend + React dashboard for running parallel coding-agent sessions
(Claude Code via the Claude Agent SDK, or Codex via `codex app-server`), each in its
own git worktree, driven through per-session Node sidecar processes. Single user, LAN
deployment, PostgreSQL persistence. Renamed from `claude-ui` in 2026-09 — the
`ARTUS_*` env vars still work as fallbacks (see `application.yaml`), everything
else (config prefix, package, DB name, file names) uses the new name only.

## Repository layout

```
├─ src/                    # Spring Boot backend (Java 25, Boot 4.x, package de.pamir.agentic.ui)
│  └─ main/resources/db/migration/   # Flyway migrations — the ONLY way schema changes
├─ sidecar/                # Node + TypeScript session engine (Claude Agent SDK) — Phase 1
├─ sidecar-codex/          # Codex CLI provider adapter (codex app-server JSON-RPC) — Phase 5.13
├─ frontend/               # Vite + React dashboard — Phase 3
├─ docker-compose.yaml     # PostgreSQL 17 (pgvector image)
├─ docs/
│  ├─ plan/                # Phase plans; README.md holds the AUTHORITATIVE decision log
│  ├─ PROTOCOL.md          # Sidecar/WS message contracts
│  ├─ ARCHITECTURE.md      # As-built architecture + backlog implementation sketches
│  ├─ DEPLOY.md            # Deploying on macOS — prereqs, run, update, optional integrations
│  ├─ SLACK.md             # Slack app setup, tokens, env vars, troubleshooting (phase 18)
│  ├─ AUTO-MODE.md         # auto mode (phase 29): the flow, what must be in place, minimal settings, bring-up checklist
│  └─ DEMO-MEDIA.md        # Re-shooting the demo screenshots + screencast (phase 24)
├─ CLAUDE.md               # agent guide for Claude Code (AGENTS.md mirrors it — keep both in sync)
└─ AGENTS.md               # this file (same content as CLAUDE.md, for Codex)
```

Work proceeds phase by phase (`docs/plan/phase-*.md`). Each phase has a Definition of
Done checklist and a manual test script; a phase starts only after the previous one's
DoD fully passes. Check `docs/plan/README.md` (decision log) before questioning any
architectural choice — most have been explicitly decided.

## Prerequisites

| Tool | Version | Notes |
|---|---|---|
| JDK | 25 (Temurin) | WSL: installed at `~/.jdks/jdk-25.0.4.1+1`, exported in `~/.bashrc`. IntelliJ manages its own JDK 25 separately |
| Node | ≥ 22 LTS | via nvm (`~/.nvm`); needed by `sidecar/` and `frontend/`, not by the `claude` CLI (native binary) |
| Docker | any recent | Postgres runs in Docker Desktop (Windows). WSL integration may be OFF — see DB section |
| claude CLI | logged in | sidecars use the invoking user's `~/.claude` credentials |
| codex CLI | logged in (optional) | only needed for `provider: codex` sessions; sidecar-codex uses the invoking user's `~/.codex` credentials (`codex login` once, interactively) — same posture as the `claude` CLI row above |

## Build & test (CLI)

**WSL/Windows:**

```bash
# make sure JDK 25 is active (a login shell picks this up from ~/.bashrc)
export JAVA_HOME="$HOME/.jdks/jdk-25.0.4.1+1"; export PATH="$JAVA_HOME/bin:$PATH"
./mvnw -v                     # must report Java 25

./mvnw clean verify           # full build + tests — REQUIRES Postgres running (see below)
./mvnw clean verify -DskipTests   # compile-only, no DB needed
```

Gotcha (bash): `export A=x PATH=$A/bin:$PATH` in ONE statement expands `$A` before the
assignment takes effect — export `JAVA_HOME` and `PATH` as two statements.

**macOS:** JDK 25 and Maven are typically already on `PATH` (e.g. via sdkman/brew), and
`mvnw` loses its executable bit across some git checkouts (`git ls-files -s mvnw` shows
`100644`) — use the system `mvn` instead of `./mvnw`:

```bash
mvn -v                        # must report Java 25

mvn clean verify              # full build + tests — REQUIRES Postgres running (see below)
mvn clean verify -DskipTests  # compile-only, no DB needed
```

**Fast unit tests, no DB needed** (either OS, swap `mvn`/`./mvnw` per above): most backend
tests are plain JUnit against pure logic (no `@SpringBootTest`); the one exception —
`ApplicationTests`, which boots the full context — is tagged `@Tag("integration")` so it
can be excluded:

```bash
mvn -Dskip.installnodenpm -Dskip.npm -DexcludedGroups=integration test
```

CI (`.github/workflows/ci.yml`) runs exactly this, plus `npm test`+`tsc` for both
sidecars (guarded by `scripts/check-protocol-sync.mjs`, which fails the build if
`sidecar-codex/src/protocol.ts`/`stdio.ts` drift from their documented `sidecar/`
originals — see that package's file-header comments) and `npm test` + a full frontend
`npm run build`. It does not run `ApplicationTests` or any other `@Tag("integration")`
test — no Postgres service is wired up in CI yet, so those (including the
`*RepositoryDbTest`/`*DbTest` classes added in phase-9's T3) only run as part of a full
local `mvn`/`mvnw test` or `verify` against the compose DB.

## Database

```bash
docker compose up -d          # if WSL integration is enabled
# Fallback when the docker CLI is unavailable in WSL (integration off):
"/mnt/c/Program Files/Docker/Docker/resources/bin/docker.exe" compose -f 'D:\projects\artus\docker-compose.yaml' up -d
```

- DB `artus`, user `artus`, password `artus` (dev default), port
  `127.0.0.1:5432`. Docker Desktop relays the published port into WSL, so
  `localhost:5432` works from both Windows and WSL.
- A `pgdata` volume initialised before the 2026-09 rename still holds a `claude_ui`
  database/role — `POSTGRES_*` only apply on first init, so the backend fails to connect
  until you `docker compose down -v && docker compose up -d` once (wipes dev data).
- Password override env var is `ARTUS_DB_PASSWORD` — deliberately namespaced:
  the user's `~/.bashrc` exports an unrelated `DB_PASSWORD`; never use that name.
- **Schema changes go through Flyway only** (`src/main/resources/db/migration/V*__*.sql`,
  applied at startup). No manual DDL, no generated schema. Boot 4 note: Flyway needs
  `spring-boot-starter-flyway`; plain `flyway-core` silently does nothing.
- **`docker compose down` keeps the `pgdata` volume** (only `down -v` removes it) — editing
  or renaming an already-applied migration file during dev iteration then hits Flyway's
  checksum-mismatch validation error on next startup, since the old content is still
  recorded in `flyway_schema_history` on that persisted volume. If a migration you're
  actively iterating on hasn't shipped/been committed yet, `docker compose down -v` before
  the next `up -d` is the easy reset; don't do this once a migration is real/committed.

## Run the project

```bash
# 1. Postgres must be up (see Database section), then build the jar.
#    IMPORTANT: stop a running backend first — a live JVM holds the jar and the
#    spring-boot repackage fails half-written.
# WSL/Windows: use ./mvnw. macOS: use mvn (see "Build & test" above for why).
mvnw="./mvnw"; command -v mvn >/dev/null && [ "$(uname)" = "Darwin" ] && mvnw="mvn"
$mvnw package -DskipTests -Dskip.installnodenpm -Dskip.npm   # fast: reuses frontend/dist
$mvnw package -DskipTests                                    # full: rebuilds frontend too
# (run `cd frontend && npm run build` first if frontend sources changed and you use the fast form)

# 2. Generate a token (or reuse ARTUS_TOKEN if already exported — see below),
#    start in background, print the token for the browser login:
TOKEN="${ARTUS_TOKEN:-$(head -c 24 /dev/urandom | base64 | tr -dc 'a-zA-Z0-9' | head -c 20)}"
echo "$TOKEN" > /tmp/artus.token
JAR="$(ls -t target/artus-*.jar | head -1)"   # newest build (the version comes from pom.xml)
ARTUS_TOKEN="$TOKEN" nohup java -jar "$JAR" \
  --server.address=0.0.0.0 > /tmp/artus.log 2>&1 &
echo $! > /tmp/artus.pid
until curl -sf localhost:8080/actuator/health >/dev/null; do sleep 1; done
echo "UI: http://localhost:8080  token: $(cat /tmp/artus.token)"
```

- **WSL gotcha**: bind `0.0.0.0`, not `127.0.0.1` — the Windows→WSL localhost relay
  only forwards wildcard binds, so a loopback-bound server is invisible to the
  Windows browser (ERR_CONNECTION_REFUSED). With the token off the backend therefore checks the
  client, not the bind: only addresses in `artus.auth.trusted-cidrs` (default loopback) with an
  allowed `Host`/`Origin` are served — on WSL add the vEthernet range there (phase 17 B).
- Logs: `tail -f /tmp/artus.log` for raw stdout; structured logs land in `logs/`
  (override dir with env `ARTUS_LOG_DIR`):
  - `logs/artus.log` — everything INFO+, rolled daily/10MB, 14 days kept
  - `logs/error.log` — ERROR only with full stack traces, 30 days kept
  - `logs/sidecar/<sessionId>.log` — each session's sidecar stderr (timestamped)
- Token again: `cat /tmp/artus.token`.
- **Stable token across restarts**: export `ARTUS_TOKEN` (e.g. in `~/.bashrc`)
  before running `start.sh` — it reuses it instead of generating a new
  random token each time, so the browser doesn't need re-pasting it after every
  restart. Leave it unset to keep the old rotate-every-start behavior.

### Stop / kill

```bash
./stop.sh                              # SIGTERM (SidecarManager, a SmartLifecycle, stops the sidecars first), SIGKILL after 20 s
# what it does by hand:
kill "$(cat /tmp/artus.pid)"
# fallback when the pid file is stale — kill whatever listens on 8080:
kill "$(ss -tlnp | grep 8080 | grep -o 'pid=[0-9]*' | head -1 | cut -d= -f2)"
# orphaned sidecars, if any survive:
pkill -f "dist/index[.]js --cwd"
```

Note the `[.]` in the pkill pattern: `pkill -f` matches its own shell's command line,
so an unescaped pattern kills the shell that runs it (learned the hard way).

Config lives in `application.yaml` under `artus.*` (default repo path, worktree
root, skills root, max sessions, auth token, provider launch commands), bound by
`de.pamir.agentic.ui.config.AppProperties` and logged at startup (token masked). Service
repo and ecosystem path are selectable **per session** in the create dialog; the config
values are only defaults (the ecosystem root default itself is a persisted setting, not
env-based — see below). Local secrets belong in gitignored `application-local.yaml` or
env vars — never commit them. Provider launch commands (`artus.providers.<id>.command`)
ship two entries out of the box:
```yaml
artus:
  providers:
    claude:
      command: ["node", "sidecar/dist/index.js"]
    codex:
      command: ["node", "sidecar-codex/dist/index.js"]
```
Session/template `provider` (default from the persisted `session.default-provider`
setting, Settings dialog → "Sessions") selects which entry `SidecarManager` spawns. The
system sessions (ticket import, library AI-fill, reflection, service
discovery, commit/PR drafting, handoff briefs) — phase 19 (+22): **three stateless sessions, one per
`SystemTurnLane`** (`system-interactive`, `system-background`, `system-visualize`, all `kind='system'`, discriminated
by `name`; the visualize lane exists so a long diagram turn never makes the quick dialogs report "busy"), each recycled after every turn (terminate sidecar → `provider_session_id = NULL` →
PARKED; the next wake starts a fresh conversation) so a long reflection can never block the quick
dialog and context never accumulates — spawn as `session.system-provider`
(same dialog; empty = follow `session.default-provider`) at a model from
`ModelCatalog`'s "cheap" tier for that provider (no hardcoded model lists: `ModelProbeService` runs each provider's sidecar
with `--probe-models` at startup — no session, no prompt — saves the result as `models.catalog`, and every session's
`models_available` refreshes it; Settings → Sessions "Refresh models"; see docs/PROTOCOL.md) — a Codex system session gets no MCP
tool pre-approval (Codex rejects `allowedTools` outright), so a backend-initiated turn
needing Linear/memory tools has nobody to answer the resulting approval prompt and
simply times out.

## Sidecar (Phase 1+)

```bash
cd sidecar && npm install && npm run build    # tsc build to dist/
npm test                                      # vitest — permissions.ts, session.ts translation
npm run drive -- --cwd /path/to/dir           # manual REPL driver for the NDJSON protocol
```

One sidecar process per session; stdout is protocol NDJSON only, logs go to stderr.
The NDJSON contract is the provider adapter interface — keep it provider-neutral
(`providerSessionId`, capabilities handshake), Claude specifics stay inside the sidecar.
Once the backend has asked a sidecar to stop (`shutdown` or stdin closed), an error from the agent stream is
only logged to stderr and the sidecar exits 0 (`classifyStreamFailure`): the Claude Agent SDK otherwise throws the
text of the last turn that ended in an error result — an interrupt, max turns — when the process exits.

## Codex provider adapter (Phase 5.13)

```bash
cd sidecar-codex && npm install && npm run build   # tsc build to dist/
npm test                                            # vitest — rpc.ts, mcp.ts, approvals.ts
```

Second adapter implementation, wrapping `codex app-server`'s JSON-RPC-over-stdio
protocol (not `codex exec`, which is non-interactive and can't do the tool-approval
round trip) — translated to the same NDJSON adapter protocol v1 the Claude sidecar
speaks. `sidecar-codex/src/protocol.ts`/`stdio.ts` are synced copies of `sidecar/`'s
shared, provider-neutral types (a plain copy, not a cross-package import, to avoid
coupling the two packages' build order — keep both in sync if protocol v1 changes).
Narrower capability set than Claude's: no plan mode, no `acceptEdits`, no custom
agents (`agentSources`) — Codex has no equivalent to Claude's static subagent files at
all, confirmed permanently infeasible, not just deferred. An explicit `plan`/
`acceptEdits` permission mode or a non-empty `agentSources` on a `codex` session is
rejected at creation time, not silently downgraded. Skills and MCP **are** supported
(as of the 2026-08-30 follow-up): skills via `skills/extraRoots/set` pointing at the
worktree's already-materialized `.claude/skills/` (Codex reads the same `SKILL.md`
format), MCP via `thread/start`'s `config.mcp_servers` (thread-scoped, not the global
`codex mcp add` registration) — `sidecar-codex/src/mcp.ts` translates the same
Claude-shaped `mcpConfig` file the backend already writes, passing any bearer token as
a named env var on the spawned child (Codex's own auth mechanism) rather than an
inline header. Codex reports token counts but no per-turn USD, so `costUsd` is
estimated backend-side (`SessionService.applyCodexCostEstimate`) from a
Settings-editable price table (Settings dialog → "Codex" → Pricing). Full design
rationale, the capability/permission-mode mapping, and
live-confirmed protocol quirks: `docs/plan/phase-5.13-codex-provider.md`.

## Frontend (Phase 3+)

```bash
cd frontend && npm install && npm run dev     # Vite on :5173, proxies /api and /ws to :8080
npm test                                      # vitest — store/store.ts, protocol.ts helpers
npm run dev:demo | build:demo                 # phase 24: backend-less replay build (see "Demo build" below)
```

Production build is wired into `mvn package` (frontend-maven-plugin → `static/`), so
the backend jar serves everything at http://localhost:8080/.

**Build speed**: the FIRST `mvn package` downloads a Node distro into `target/` and
runs `npm install` — slow on /mnt/d (DrvFS), expect ~10+ min. Later builds are fast.
To skip the frontend rebuild entirely (reuses `frontend/dist`):
`./mvnw package -DskipTests -Dskip.installnodenpm -Dskip.npm`

**Vite dev-server watcher gotcha (WSL + DrvFS)**: `npm run dev`'s file watcher (chokidar/
inotify) does not reliably see edits to files on `/mnt/d` — Vite keeps serving its
in-memory transformed copy of a file indefinitely after the *first* request for it,
silently ignoring later on-disk changes (no error, no HMR log). Symptom: an edit that
provably typechecks and is on disk has *zero* effect in the browser, even after a hard
reload. Fix: kill and restart the `npm run dev` process after editing frontend source
while manually verifying in a browser — don't trust HMR here. (`mvn package`'s frontend
build is unaffected; it always reads fresh from disk.)

### Demo build (phase 24)

`npm run build:demo` (`vite build --mode demo`, output `frontend/dist-demo/`, relative base — the site serves it at `/demo/`) compiles the real
dashboard with `src/api/rest.ts` and `src/api/ws.ts` swapped (a `resolveId` plugin in `vite.config.ts`) for
`rest.demo.ts`/`ws.demo.ts`, which replay scrubbed recorded journals from `frontend/demo/fixtures/*.json` — no
backend, no network. The normal build never contains demo code (`main.tsx` lazy-loads the demo bar only when
`MODE === 'demo'`). Rules when touching the frontend:
- A REST method missing from `rest.demo.ts` rejects with a 501 `ApiError` ("Not available in the demo") by design;
  add it there only if the demo should show real content for it.
- A WS command or journal event type the player should honour goes in `demo/player.ts` / `ws.demo.ts`.
- Absolute URLs break the relative demo base: use `import.meta.env.BASE_URL` (`./` in the demo build).
- Fixtures are real sessions recorded on the public `eupakhomov/artus-demo-repo`, captured by `scripts/capture-demo.mjs` (records journal, changes, diagram and the Git panel's status/log/diff; scrubs
  paths/secrets/emails/the Artus token; `--check` + `frontend/demo/denylist.txt` fail on leaks, CI runs it) — workflow in
  `frontend/demo/SCENARIOS.md`. Hand-made playback (seed point, which prompts pause, Deny tails, trims) lives in
  `frontend/demo/scripts.json`, never in the fixture files, so a re-capture is one command. The demo bundle uses a relative base, so it works under any path. Embed params: `?theme=dark|light&speed=1|4&autoplay=0`.

### Visual style (read before touching UI)

IntelliJ-inspired: dense, monochrome, keyboard-first; dark palette is the default and
light is a first-class peer. The rules below are already applied across the dashboard —
follow them rather than inventing a new look for one component.

**Icons — one vocabulary, `frontend/src/icons.ts`.** Every glyph is a `lucide-react`
icon re-exported from that file under a *role* name (`Refresh`, `PullRequest`,
`MemoryDoc`), not a shape name. Components import from `../icons`, never from
`lucide-react` directly, and never add a new icon library.
- Size/stroke/colour are set once by `<LucideProvider size={16} strokeWidth={1.5}>` in
  `main.tsx` — don't pass `size`/`strokeWidth`/`color` per icon. Larger inline contexts
  may override size locally, but the 1.5px stroke stays (lucide's default 2 reads heavy
  against this UI's light type).
- **No emoji, no Unicode symbol glyphs, no CSS-dot pseudo-icons in UI text.** Emoji drag
  in their own palettes (a pink brain beside a grey glyph) and several legacy glyphs
  (`🗖 🗗 🗕 ⑂ ⎇`) are simply absent on macOS — the deployment target — where they render
  as tofu. Emoji are fine in prose/comments, never in the DOM.
- One glyph = one meaning. Before adding an icon, check `icons.ts` for a collision and
  pick a distinguishable pair (e.g. keyboard vs. Exposé, usage vs. library).

**Colour = state, never decoration.** Icons are `currentColor`, so they inherit from the
button/chip around them: `--muted` at rest → `--text` on hover → `--accent` when active.
Saturated colour is reserved for meaning — `--green` ok/success, `--amber`
attention/pending, `--red` error/danger, `--purple` plan mode / merged — and at most one
saturated element per row at rest.
- Never hardcode a hex in a component or a rule; use the tokens on `:root` in
  `styles.css` (`--bg --panel --panel2 --border --text --muted --accent --on-accent`,
  the four state colours, and the tinted backgrounds `--warn-bg --error-bg --perm-bg
  --plan-bg --ask-bg --user-bubble`).
- A new token must be added in **all three** blocks: `:root` (dark default),
  `@media (prefers-color-scheme: light) :root:not([data-theme="dark"])`, and
  `:root[data-theme="light"]`. Check both themes before calling it done.

**Controls.** Reuse the base classes in `styles.css` instead of one-off styling:
`button.icon-btn` (square, centred, icon-only), `button.with-icon` (icon + label),
`button.with-badge` (badge/state dot rides the corner so every toolbar button keeps the
same footprint — an inline badge would make its button wider than its neighbours),
plus `.primary`, `.danger`, `.active`, and `.pulse` for a disabled-while-in-flight
control. Chips are `.chip` (+ a state modifier like `.mode-plan`, `.pr-SUCCESS`).
Every icon-only control carries a `title` describing the action, with its hotkey in
parentheses when it has one: `title="Templates (t)"`.
The widget header is full: a new *occasional* per-session action goes into its ⋯ menu
(`ActionMenu` items in `SessionWidget.tsx`), not as another header button — a 2-column grid
has no room left, and the session name must keep its 120 px. Topbar buttons go into one of
its `.topbar-sep`-separated groups.

**Type & geometry.** Font sizes are always `calc(Npx * var(--font-scale))`, never a bare
px — the Settings font-size control scales the whole UI through that variable. Scale:
14 body, 13 controls/inputs, 12.5 code (JetBrains Mono), 11–11.5 chips and footers.
Radius 6px for anything rectangular, 10px for pills/chips; 1px `--border` for every
edge; 5–6px gaps inside a control, and long-running affordances animate via the shared
`pulse`/`spin` keyframes rather than new ones.

**Feedback.** Any action that can take more than ~1s must show it: disable + `.pulse` on
the button that fired it, and journal/render the outcome so the result is visible after
the fact — a silent request that resolves in 45s reads as a broken button.

## Limits & caps

All operational limits are env-tunable (read at backend startup; the sidecar inherits
the backend's environment):

| Env var | Default | What it caps |
|---|---|---|
| `ARTUS_MAX_SESSIONS` | `4` | Concurrent live sidecar processes; create/resume beyond it → 409 (including 7.4's `spawn_child_session`, surfaced to the parent as a tool error). PARKED sessions don't count, so a parent that parks after spawning fans out wider than the raw count suggests — raise this for wide fan-outs |
| `ARTUS_IDLE_PARK_MINUTES` | `30` | Minutes a session may sit IDLE before its sidecar is shut down (PARKED); next message transparently wakes it |
| `ARTUS_TOOL_OUTPUT_LIMIT` | `16384` | Bytes of tool output kept per result (sidecar truncates, `truncated` flag set) |
| `ARTUS_JOURNAL_PAYLOAD_CAP` | `65536` | Max bytes for one journal event payload; larger payloads stored as a truncated preview |
| `ARTUS_WS_BUFFER_LIMIT` | `1048576` | Per-client WS outbound buffer; a slow consumer overflowing it is disconnected (reconnects + replays losslessly) |
| `ARTUS_LOG_DIR` | `logs` | Log directory (backend rolling logs + per-session sidecar stderr) |
| `ARTUS_TOKEN` | — | Dashboard/API auth token. Enforced when set, unless Settings → Access → "Require access token" is switched off (read at startup, applies on restart); with the token off only trusted local clients are served (`artus.auth.*`, see DEPLOY.md). Pre-export a fixed value to keep the same token across restarts — `start.sh` reuses it instead of generating a random one; leave unset to keep the old behavior (a fresh random token printed on every start) |
| `ARTUS_REPO` | `/mnt/d/projects/artus` | Default service repo (per-session selectable in the UI) |
| `ARTUS_WORKTREE_ROOT` | `~/agentic-worktrees` | Where session worktrees live |
| `ARTUS_SKILLS_ROOT` | `~/agentic-skills` | *Default* for the managed skills root, which is now a persisted setting (`library.skills-root`) — the create-dialog picker, provisioning's repo cache, and library imports all read the setting |
| `ARTUS_MEMORY_ROOT` | `~/agentic-memory` | *Default* for the managed semantic-memory root (`memory.root` persisted setting) — an Obsidian-compatible vault of Markdown files with YAML frontmatter; the DB is a rebuildable search index over it, not the source of truth |
| `ARTUS_VOYAGE_API_KEY` | — | Voyage AI API key (a secret — env var only); enables the library's "vectorize" setting + semantic search (`VoyageEmbeddingClient`, voyage-3.5-lite, pgvector) **and** memory's dense-search arm. Unset = those features fall back to sparse-only (Postgres FTS + trigram for memory), everything else works |
| `ARTUS_SLACK_ENABLED` (+ `_BOT_TOKEN`, `_APP_TOKEN`, `_CHANNEL`, `_ALLOWED_USERS`, `_VERBOSE`, `ARTUS_PUBLIC_URL`) | off | Slack mirroring (phase 18, `docs/SLACK.md`). Off = no Slack beans at all. Tokens are secrets (env only); `_CHANNEL` is a channel **ID**; `_ALLOWED_USERS` is a comma-separated allowlist of Slack member IDs, **empty = every inbound message and click is ignored**. `ARTUS_SLACK_START_ENABLED` (default off) additionally lets those users start review/development sessions by mentioning the bot (`@bot review <PR>`, `@bot dev <service> <branch> [prompt]`, and `review-with`/`dev-with <template> …` to start from a session template; the new session inherits the last session's settings incl. permission mode, exactly like the dashboard quick start). Per session it is opt-in (`slackEnabled`; create-dialog checkbox, default from Settings → Slack); a child follows its parent; the system session never posts. Tool inputs are secret-masked unless `_VERBOSE`. |
| `ARTUS_LINEAR_API_KEY` | — | Linear personal API key (a secret — env var only, never persisted); enables "Import ticket" in the create dialog (phase 19: with the key set, the ticket list comes straight from Linear's GraphQL API with no LLM turn and import inlines the issue + comments into a single no-tool Haiku turn — `LinearApiClient`, falling back to the MCP system-turn path with a WARN on any API failure; OAuth mode always uses the MCP path). When configured (or the OAuth toggle is on), the Linear MCP server is also layered by default into every regular session's `mcpConfig` (`SessionService.linearMcpServer()`/`withDefaultLinearMcp()`), restricted to the **Linear allowed tools** list (Settings dialog → "Linear integration", `linear.allowed-tools`, default `get_issue,list_issues,list_comments,get_attachment,extract_images,save_comment`; snapshotted into each session at creation, so edits apply to new sessions only) — unless the session's own `mcpConfig` already declares its own `linear` entry, which wins and is unrestricted. The list is carried as our own `enabledTools` key on the entry: the Claude sidecar strips it and enforces it with a `PreToolUse` hook (the SDK has no allow-only control for MCP tools; the hook fires in every permission mode, bypass included), the Codex sidecar maps it to Codex's per-server `enabled_tools`. The system session's Linear entry is unrestricted. Regular sessions go through the normal permission-approval flow for its tools (the system session always gets it and pre-approves them instead, since backend-initiated turns have nobody to answer a prompt). |

**Per-session limits** (create dialog / template / `PATCH /api/sessions/{id}`, not env):
`costBudgetUsd` (turns are refused once cumulative cost reaches it; in-flight turns
finish; raise via the widget's cost chip), `maxTurns` (agentic turns per prompt),
`thinking` budget and `effort` level, `reflectionEnabled` (opt-in end-of-session memory
retrospective — see "Long-term memory" below; the widget's ⋯ menu → "Reflect now"
triggers one manually regardless of this flag).

**Session types** (create dialog/template `sessionType ∈ {development, review}`, default
`development` — see `docs/plan/phase-15-review-sessions.md`): a **review** session targets an
existing PR (picked from `GET /api/repo/prs`) or a plain branch, checked out as a **detached
worktree at the reviewed branch's tip** (`GitWorktreeService.createReviewWorktree` — `git fetch`
then `git worktree add --detach`, never the branch itself, so a live development session already
holding that branch doesn't conflict and the ref can never be moved by us). Commit/push/PR are
blocked both in the UI (Git panel hides the controls) and at the REST layer (`GitSessionController`
returns 409 for `/git/commit`, `/git/push`, `/git/pr`, and `close(dirtyMode: "commit")` is refused
— stash/discard stay available for scratch notes). The agent gets a review-role system-prompt block
(`SessionConfigFactory`) and submits findings via a human-gated `submit_pr_review` MCP tool
(`ReviewMcpTools`, same in-process server as memory/orchestration) — one `gh api …/reviews` call
posting a summary + inline file/line comments atomically, **not** pre-approved in `allowedTools`,
so every submission passes the normal permission prompt. `sessionType` is identity, not tunable
config — never copied via `configOverridesFrom`/`lastSessionConfig`, but `duplicate()` and a
template's own `sessionType` config key both carry it explicitly.

**Aggregate sessions** (`sessionType: aggregate`; phase 27 track B, `docs/plan/phase-27-docker-and-aggregate-sessions.md`, V27;
create dialog → Type "Aggregate" (Ecosystem + a "Children" group; no service/branch/base/ticket rows, no bypass chip), or `POST
/api/sessions` with `sessionType: "aggregate"`, `overrides.ecosystemPath` and optional `overrides.childConfig {provider, model,
effort, permissionMode, templateId, tools}` — branch/baseBranch not needed; the widget shows an `aggregate` chip, **a plan strip**
(one row per task: state dot, service · branch, "waiting on …", child cost, click opens the child; `store.SessionView.aggregate` is
folded from `aggregate_plan`/`aggregate_task_changed`/`aggregate_summary`), the cross-service summary card, and no Git/Changes/Visualize
(none of them is fetched either — an aggregate has no checkout); `plan_children`'s permission prompt renders as a table, Edit still
edits the JSON; children show the existing parent chip and nest under it in the sidebar): an
orchestrator with **no worktree** (the aggregate itself must be Claude: a provider without `disallowedTools` + context dirs —
Codex — is a 400; its children may still be Codex) — cwd is a scratch dir `<worktree-root>/<id>/` (removed on close), `repoPath = "(aggregate)"`,
`servicePath` = the ecosystem root (required). With Docker selected it runs in the same container isolation as its children
(scratch dir rw, ecosystem ro, no git plumbing) and that choice is also its children's default (`session.child_config`) — it
reads their untrusted reports, so it must not be the unsandboxed link. **Structurally** it cannot run commands or edit files
(`Bash/Write/Edit/NotebookEdit/Task/Agent` always in `disallowedTools`) and `bypassPermissions` is refused at creation and at
runtime; everything a child writes reaches it wrapped in `<<<child-report … #nonce>>>` markers (`AggregateService.untrusted`: random per-message nonce, every run of 3+ `<`/`>`
collapsed so the text cannot rebuild a marker) and its
system prompt says to treat that as data. It has no repo tools; its MCP tools (same in-process server) are `plan_children` (NOT pre-approved — the
permission prompt is the human gate for the whole plan), and pre-approved `plan_status`, `message_child`, `read_child_changes`,
`record_summary`, `list_services`, `check_children`; `spawn_child_session` is refused for it. `plan_children(tasks[{key, servicePath,
branch, prompt, dependsOn[], model?, publishes?, supersedes?}], drop?[])` is validated (`AggregateService.validatePlan`: keys, branch names, known services,
dependencies exist, no cycles, at most `orchestration.max-children` tasks (Settings → Orchestration, default 5, 1–12; the same cap bounds
7.4's `spawn_child_session`; `OrchestrationSettingsService`, `/api/orchestration/settings`), no two tasks on one service+branch),
stored in `aggregate_task`, and **the backend scheduler** (`AggregateService.schedule`, also a 30 s tick) starts every task whose
dependencies are `done` as an ordinary development child (template ← child defaults ← task model; Docker/Slack/ecosystem follow
the aggregate; permission mode inherited, `plan` → `acceptEdits`), with the dependencies' structured handovers appended to its
kickoff prompt; at `ARTUS_MAX_SESSIONS` a ready task simply waits. A child ends with `report_result(status, summary, artifacts,
contractChanges, openIssues, testStatus)`; `done` is **refused while its worktree is dirty**, and any report is refused once the task is
settled (`done`, in its publish chain, or `dropped` — `AggregateService.reportProblem`; only `running`/`blocked`/`failed` may report). A follow-up `message_child` **reopens** a `done` task (no publish chain) or one whose PR is
still open (`awaiting_merge`): it is `running` again until the child reports, the silent-child chase and the final summary re-arm,
and the tool result names dependents that already started (`AggregateService.reopenForMessage`); a merged/published, pushing or
dropped task is refused (a late change is a new task). A
**failed or blocked task can leave the plan** with the same one approval: `plan_children`'s `drop` list, or a new task's `supersedes`
(state `dropped`, `handover.droppedBy`; its row and child stay; it no longer counts for "every task is done" nor against the cap;
dependents must be re-pointed in the same call; a replacement may reuse its branch only once its child is closed; the approval table,
the sidebar row and Slack name what leaves the plan). The aggregate is woken only when a task
is blocked/failed/crashed/closed-unreported (`ChildSessionEnded`) or when every remaining task is done (once per plan; it then calls
`record_summary`). Wake-ups go through `SessionService.deliverOrHold`: when the aggregate cannot take a turn (interrupted/crashed,
tree budget exhausted) the update is **held in its persisted message queue** and drains on resume or when the budget is raised —
never dropped. Waking a PARKED aggregate never counts against `ARTUS_MAX_SESSIONS` (`wake()` does not enforce the cap). A **silent child** is chased: the first time a running child goes idle without having reported (`ChildTurnSettled`;
not published for a turn the user stopped or a compaction turn — `SessionService.quietTurn`) it gets one reminder; the second time the backend writes the handover itself (`HandoffService` brief from its transcript, or a note that
none could be made; status `blocked`) and wakes the aggregate. A child the startup sweep marks interrupted (`backend_restart`) keeps its
task `running` (it is resumable) and the aggregate gets a `warning`. A template may carry `sessionType: aggregate` + `childConfig`
(template editor "Type"; the create dialog follows it). `costBudgetUsd` on an aggregate is a **tree budget** (its own + all children;
children have none). Slack mirrors the plan approval (task list in the message, never a blind Allow), blocked/failed tasks and the summary (`docs/SLACK.md`).
`open_child_prs(title)` (NOT pre-approved — it pushes and posts to GitHub as the user; `AggregatePrService`) opens one PR per DONE child that has
commits and no PR yet (`createPullRequest` + `attachPr`, so the CI poller tracks it), then rewrites every PR body with a "Related pull
requests — merge in this order" list (dependencies first); re-runnable (existing PRs are kept, bodies refreshed), per-child failures are
reported and never stop the others, and child-written text is defanged of `@mentions` (the PR is the user's). **Publish chain** (`publishes: true`
on a task whose service publishes an artifact others consume; decision 5a): the child's `done` is not "done" — the backend pushes its branch
and opens the PR (`pushing`; a task left there by a restart or a failure is retried by the tick, single-flight per task, and any
exception blocks it), CI is watched by the 30 s tick (`awaiting_merge`; green → a "ready to merge" notice; failing → the child is
asked to fix it, **commit** (not push — a Docker child has no git credentials) and report again; its re-report makes the backend push
the new commits to the existing PR (`AggregatePrService.pushNewCommits`, re-arming the CI poller); **merging stays with the user, Artus never merges**), once merged the default branch's CI run for the merge
commit is watched (`publishing`, `gh api …/commits/{sha}/check-runs` — asked *before* the 30-minute timeout is applied, so a run that went
green while the backend was down still counts; failure or 30 min pending → blocked; no run at all for 3 ticks → nothing to wait for), then `awaiting_version`: the strip asks "Published version of X?" (`POST /api/sessions/{id}/tasks/{key}/versions`,
accepted from the moment the PR exists) — **done only when CI is green and every artifact has a version**, and only then do dependents start,
with `published versions (use exactly these): …` in their prompt. All state is in the `aggregate_task` row (restart-safe, conditional
`transition`/`finishIfRunning` updates; every handover write **merges** only the keys its writer owns — `jsonb ||` — so a slow CI check
can never wipe a version typed in meanwhile; a closed aggregate's tasks are neither scheduled nor polled); the child is told not to bump versions (CI does). Closing an aggregate (`DELETE /api/sessions/{id}?closeChildren=true`,
the close dialog's checkbox, default on) closes the aggregate first (so its scheduler cannot start another child), then every open child
with a clean worktree (`SessionService.closeChildren`, never commits/stashes/discards for you); a child that cannot be closed stays
open and gets a `warning` in its own transcript (the aggregate's widget — and its dialog — are gone by then). 400 for a non-aggregate.

**Review loops** (phase 28 track R, `docs/plan/phase-28-review-loops-and-ticket-board.md`, V28; create dialog → Advanced →
"Review", quick session, template editor, Settings → Review, widget `review` chip + ⋯ menu; opt-in per session, a standalone
`development` session only — aggregate/7.4 children and reviewers never have one): the session's `review` block (snapshot at creation,
`session.review_config`; carried by templates, duplicate, quick session, the Slack starter; `PATCH /api/sessions/{id}` `review` while no
round exists, `null` = off) switches on up to three stages. **A — self-review:** the agent commits and calls the in-process MCP tool
`request_review(sessionId, notes?)` (refused while the worktree is dirty, listing the files); the backend (`ReviewLoopService`, state in
`session.review_state` + `review_round`, restart-safe, 30 s tick, per-loop lock) creates ONE reviewer session per loop
(`sessionType: review`, `session.review_of` = the developer, **not** `parent_session_id` — it does not count against the child cap and
never nests as a child) as a **detached checkout of the developer's local HEAD SHA** (`GitWorktreeService.createSnapshotWorktree`: no push,
works for Docker), on the provider/model/effort/template from `review.self` (the tool has no model parameter); the reviewer reports through
`submit_review(sessionId, verdict, summary, findings[{severity, path, line, body}])` (ids are assigned by the backend); findings go back as
`<<<review-findings …#nonce>>>` untrusted data (`Untrusted.wrap`); later rounds reuse the same reviewer (`git reset --hard <sha>`; after an
amend/rebase it is told to do a FULL re-review). `approve` with no findings ends the stage, `approve` with nits is optional (no further
round), `changes_requested` in the last round is still fixed but not re-reviewed ("Last review — not re-reviewed" in the PR body, with the
developer's own answer from its final `request_review` notes); a `request_review` with nothing new committed = "declined everything".
**Opening the PR** (`review.openPr`): `auto` (default) — `ReviewPrService` pushes and opens it **as the user, without a prompt** (the stored
config is the approval — a recorded posture change, `docs/plan/phase-28` 19a; only the session's own branch, never forced, never merged;
title/body from the `GitAssistService` draft on the background lane + the review section; every agent/reviewer/bot-written piece
`@mention`-defanged and capped; an already-open PR for the branch is adopted); `manual` waits for a PR (`pr_url`) from the Git panel/agent.
**B — PR bot + CI** (`review.bot`, `review.ci.fix`; needs Settings → PR checks): from `bot_waiting` the tick polls `gh` (paginated): the
bot profile (`review.bot-profiles` setting; Settings → Review) names the logins, what starts round 1 / later rounds (`on_open|on_push|comment`
+ the fixed trigger comment, e.g. `/review`), the done signal (`review` | `check_run`), quiet period and timeout, and a **findings
strategy** (`review/FindingsStrategies`: `all`, `inline`, `inline+sections`, `sections` + parameters) that says how *this* bot's layout
becomes findings — a new bot is new parameters or one new strategy, not new detector code (`BotReviewDetector` is pure and tested against the
recorded output of a real bot; the default `moss-review` profile = inline comments + the "not posted inline" section of its sticky summary,
a round with nothing to report only edits that summary → `cleanPattern`). **Bot output is read, not matched by wording** (`BotOutputClassifier`/`LlmBotOutputClassifier`): a PR review by the bot or a `cleanPattern` match stays the strict, free signal; when the bot wrote anything after the round started, went quiet and neither matches (a sticky summary with findings only "not posted inline", "no issues found" vs "no open findings", a review-limit notice), `BotReviewDetector` returns `UNCERTAIN` and `PrRounds.resolveUncertain` has the background system lane classify the (untrusted-wrapped) text → `finished` (findings or clean) / `in_progress` (keep waiting) / `limit_reached` (post the trigger comment once, restarting the round, then `awaiting_user`); cached per text hash, journal `bot_output_classified`; classifier unavailable → the profile's strategy reading (findings = ready, none = wait until the timeout). Bot findings (`source: bot`) and failing CI (`source: ci`: check
names + log tails, own cap `ci.maxRounds`, never twice for one head) reach the agent as untrusted data; its next `request_review` makes
**Artus push** (a Docker session has no git credentials), post the trigger comment if the profile needs one and start the next bot round
(`bot.maxRounds`); no new commit = declined = done. **Declining** (`request_review` with nothing new committed) is CI-aware: while CI has not passed it goes back to `bot_waiting` (Artus keeps watching CI and writes to the agent only for a failure that needs a code change) and ends the loop only once CI is green or not tracked. A developer that ends its turn **twice** without calling the tool is reminded once (the text says that explaining in prose does not end the loop); the second time, if its worktree is clean and HEAD is the commit the findings were about, Artus treats it as declining (`ReviewLoopService.declineWhenNothingNew`) — anything newer or uncommitted stays with the user (a Continue would push it). **Report-only checks:** CI checks whose name contains one of `review.ci.reportOnly` (default `cve`, `vulnerab`, `wiz`, `trivy`, `snyk`; `[]` switches it off) are vulnerability/compliance gates code edits do not fix — when only those are red no fix round starts: the agent gets one message to report the check, link and log findings and stop, the loop is `done` (`ci_report_only` event + warning); mixed with a real failure they are left out of the findings. A loop in `bot_waiting` says what is outstanding (`waitingOn`: "bot: done (found nothing) · CI: running" — review panel and ticket board). `done` needs the bot finished and CI green (a PR that still has **no check at all** 15 min
after the push counts as settled — `GitOpsService.hasChecks`; CI that is merely slow is waited for); a silent bot → `awaiting_user` (Retry re-triggers).
`review.pauseBeforeFix` holds every round's findings in the widget's review panel (untick/edit → "Send n to agent" / "Skip round";
`POST …/review/rounds/{n}/release`; a skipped bot/CI round keeps its findings marked `skipped`, so a skipped red CI on that head counts as settled).
⋯ → "Continue review loop" = `request_review` on the agent's behalf in `self_fixing` **and** `bot_fixing` (then Artus pushes). A loop that is
`done`/`stopped`/`failed` **starts over** on the next `request_review` / "Request review now": its rounds are archived to stage `A~1`, `B~1`, …
(`ReviewRoundRepository.archiveLoop` — history kept, caps and round numbers fresh). A **failed reviewer round** (never started, silent twice,
crashed again, closed) — self-review and group reviews alike — never lets the work through: the loop goes to `awaiting_user`; Continue re-queues
the same round (`ReviewRoundRepository.requeue`: same commit, same number, so it never counts toward the cap), Stop ends a self-review loop (open
the PR yourself) or lets a group carry on without its review. Code layout: `ReviewLoopService` (entry points, events, tick, self-review),
`GroupReviews` (cross-service) and `PrRounds` (stage B) are peers over the shared `LoopState` (per-loop lock, every state change, async hand-off,
per-loop memory), `Reviewers` (reviewer sessions: overrides, reuse, closing, silence/crash counters) and `CommittedWork` (git checks); none calls
back into another. `git push` and the trigger comment run outside the loop lock. Plumbing worth knowing: the loop's tools are answered
**by the backend** (`SessionService.autoApproveLoopTool` — Codex has no `allowedTools`), Claude also gets them in `allowedTools`; a session
waiting on a review is **parked at once** (`parkIfIdle`, `TurnSettled`) so `ARTUS_MAX_SESSIONS` cannot deadlock; a reviewer that waits for a
slot stays `self_queued`; reviewer cost counts against the developer's `costBudgetUsd`; a silent reviewer is chased once then its round fails,
a silent developer once; a reviewer interrupted by a restart (or crashed once) is resumed and nudged; a crashed reviewer shows as "reviewer
needs you" on the developer; a reviewer **never runs with `bypassPermissions`** (inherited → `default`; configured → 400) — it reads text another
model wrote — and **every approval prompt it raises is denied at once** by the backend with a "review by reading" reason
(`SessionService.autoDenyForLoopReviewer`; found live: a reviewer asked to run `node -e …` and the loop sat at the prompt) — nor is it offered or allowed the orchestration tools (`spawn_child_session` refuses a reviewer); the reviewer's Slack/reflection/code-intel are off and it is excluded from history and
`lastSessionConfig`. A Claude reviewer gets a **read-only `allowedTools`** set (`Reviewers.READ_ONLY_TOOLS`) with deny rules
for the write/exec flags prefix rules would let through (`git * --output*`, `--ext-diff`, `--textconv`, `--filters`, `--no-index`, `-O`) — anything else
(e.g. running tests) is auto-denied (a Codex reviewer's reads run in its sandbox without a prompt; only escalations are denied). REST: `GET|POST /api/sessions/{id}/review[/start|continue|retry|stop|rounds/{n}/release]`,
`GET|PATCH /api/review/settings` (defaults, bot profiles, templates, strategies). Journal events: `docs/PROTOCOL.md`. Design/as-built:
`docs/ARCHITECTURE.md` §3n; Slack: one line per round (`docs/SLACK.md`).

**Cross-service review** (phase 28 track X, no schema change; aggregates, and — last paragraph — 7.4 parents): an **aggregate's** `review`
block (create dialog → Review, template editor) means: `self.*` = the group reviewer (provider/model/effort/template, `maxRounds`), `openPr`
auto|manual, `bot`/`ci` = what each **child** carries for its own PR (self-review forced off; a publisher's CI stays with its publish chain), `pauseBeforeFix`
holds a round for you. The backend (`GroupReviews`, a helper of `ReviewLoopService`; `GroupSnapshots` decides what is shown) runs two reviews, each a
**reviewer over exported snapshots**: `git archive` of every service's exact commit (no `.git`; `SnapshotExporter`/`SnapshotMaterializer`) in a scratch dir
(`1-orders/`, `changes/<n>-<svc>.diff|.log` computed by the backend, `context/…` = other services as `origin/<default>` **fetched now**, never the local
checkout, `INDEX.md`) — so a Docker reviewer mounts only its scratch dir and no host git ever runs in a directory a container controls. **Contract
review** (round stage `K:<task>`): a `publishes` task that reports done goes to the new task state **`in_review`** instead of straight to its PR; the reviewer
sees the publisher's change + its consumers' current code + the dependent tasks' prompts. **Integration review** (stage `I`): when every task is done, instead
of waking the aggregate for `record_summary`; every unmerged child's change, merged publishers as context. Findings carry a **`service`** (a changed service or
`cross-service`, required — `submit_review` rejects the rest) and reach the **aggregate**, grouped by service with `cross-service` first; it decides which side
moves and forwards with `message_child` (allowed from `in_review`; it reopens the task); when the reopened tasks report done again the next round starts by itself;
the aggregate ending its turn without reopening anything = "declined everything" (`TurnSettled`). Caps count only rounds that produced a verdict. A **failed round
does not let the work through**: the coordinator goes to `awaiting_user` — ⋯ → "Continue review loop" (or `POST /api/sessions/{id}/review/start` = "Review the
services now") retries it with the same snapshots, ⋯ → "Stop review loop" ends the review and lets what waited on it carry on unreviewed (the user's call;
`GroupReviews.roundFailed`/`retryFailed`/`stoppedByUser`). At the cap or on `approve` the review ends (`GroupReviewFinished`): a
contract review lets the publish chain continue (outstanding findings → the PR description), the integration review lets Artus open **every child's PR** (`openPr:
auto`, cross-linked in merge order, the last round's unresolved findings listed per service as "not re-reviewed") and start each child's PR-bot/CI loop (`request_review`
works for a child only to answer those findings); the aggregate is asked for its summary once every child loop has ended (restart-safe: the
journal markers `summary_deferred`/`summary_requested`, re-checked by the aggregate tick). A publisher's "ready to merge" waits for
its bot loop. While a group review is queued or running the aggregate and its idle children **park** so they cannot starve their reviewer of a session slot. A Claude
snapshot reviewer gets a git-free read-only tool list. Slack gets one line per round (integration / contract labelled).

**7.4 parents** (phase 28 track X4, `ParentReviewService`): a standalone development session with `review.self` on that spawned children with
`spawn_child_session` is a lightweight coordinator. `message_child(sessionId, taskKey = the child's session id / name / service folder, message)` is open to it
(a `[message from parent …]` message plus a `parent_message` journal event on the child; no task state). `request_review` is **refused until every open child
is idle/parked, has reported with `report_result` since the parent's last message to it and has a clean worktree** (the error lists what is missing, as does a
dirty parent); then ONE review (stage `I`, same machinery as an aggregate's) covers the parent's HEAD and every child's HEAD as exported snapshots, findings
carry a `service` and go to the parent, which fixes its own and forwards the rest with `message_child`, then calls `request_review` again (the same caps/"nothing
new = declined" rules; the parent is not chased while it waits for children). At the end (`GroupReviewFinished`) `openPr: auto` makes Artus open **each child's PR**
(`parent.name (service)`, body = the child's report defanged + unresolved findings) and start its PR-bot / CI loop (a child carries the parent's bot/CI part,
self-review off — `ReviewConfig.childLoopBlock`, passed by `spawn_child_session`), then the parent's own PR through the ordinary loop; the parent's PR lists the
children's PRs, and once it exists every child's PR body is rewritten to list all of them. `manual`: no PR is opened, the parent waits for one. A parent with
`self` off or no open child keeps the single-session review. No waiting for the children's bot loops (an aggregate waits for them before its summary).

**Permission modes** (create dialog, or click the widget's mode chip to cycle at
runtime): `default` (ask for edits & commands), `acceptEdits`, `plan`, and
`bypassPermissions` — the last skips **every** approval prompt, Bash included, with
no per-session safety net of our own (the worktree-only `readOnlyDenial` check in
`sidecar/src/permissions.ts` lives inside the `canUseTool` callback, which the
underlying CLI does not invoke at all in this mode — `allowDangerouslySkipPermissions`
is its own explicit opt-in, set in `sidecar/src/session.ts` only when this mode is
selected). A Claude session **not** launched in bypass can still be cycled
into it at runtime: the SDK can't switch in, so the sidecar emulates it — SDK stays in `default`,
`canUseTool` auto-allows (readOnlyDenial still applies) and pending prompts are approved. Use only for sessions you already fully trust.

**Persisted settings** (Settings dialog; `app_setting` table, `SettingsService`/
`SettingsController` — `GET`/`PATCH /api/settings`): non-secret, UI-editable, take
effect on the next use with no backend restart.
- **Ecosystem root** (Settings dialog → "Sessions") — default read-only context folder
  + service discovery root (parent of all sibling services); empty = no default wider
  context. Overridable per session in the create dialog (`ecosystemPath`, `null` = no
  wider context for that session). Replaces the old `ARTUS_ECOSYSTEM_ROOT` env var.
  Workspace-manifest detection (one git repo whose `packages/*`/`services/*`/`apps/*`/
  `libs/*`-style folders are the real services, via each folder's own workspace
  manifest — `ecosystem.monorepo-service-globs` next to it a glob-only fallback) is
  **off by default** — `ecosystem.monorepo-detection-enabled` (Settings dialog →
  "Sessions" → "Monorepo detection", a single global toggle covering every repo under
  the root) must be turned on explicitly, so a repo with a `workspaces` manifest used
  only for publishing sub-packages (not an actual monorepo) doesn't get silently split
  into several services. When on, and a folder points *at* a monorepo, the picker
  lists those packages individually; a session on one gets a worktree of the whole
  monorepo with cwd at the package subfolder, the whole worktree writable, and the
  worktree itself (not the original checkout) as its context — see
  `docs/plan/phase-11-monorepo.md`. Polyrepo (a folder of separate repos, or detection
  left off) is unchanged.
- **Access** (Settings dialog → "Access", `auth.token-required`; phase 17 B) — whether the bearer
  token is enforced. Default: on when a token is configured, off otherwise. **Read once at backend
  startup** (`AuthTokenService`), so a change applies on the next restart; the dialog compares the
  stored choice with `GET /api/auth/status` (what the running process enforces). With the token
  off, `LocalClientFilter` (REST, the WS handshake, non-health actuator) accepts only
  `artus.auth.trusted-cidrs` clients (env/yaml, default loopback) with a `Host` in
  `allowed-hosts` and, when sent, an `Origin` on an allowed host or in `allowed-origins`;
  `Sec-Fetch-Site: cross-site` is refused. These lists are security boundaries and are
  deliberately not editable from the dashboard.
- **Changes panel** (phase 17 C; widget header button or `c`) — read-only CodeMirror 6 diff of what the
  branch would carry into a PR (working tree vs merge-base with `baseBranch`; one list with
  `committed`/`staged`/`unstaged`/`untracked` badges). No editing: select lines and "Ask about these
  lines" drops path, line range and the code into the composer. Backend `ChangesService`
  (`GET /api/sessions/{id}/changes[/file?path=]`): only paths in the current change list are
  readable (404 otherwise), never through symlinks or into `.git`, 1 MB cap, UTF-8 only.
- **MCP servers / code intelligence** (Settings dialog → "MCP servers"; feature docs:
  `docs/plan/phase-12-linear-cache-serena-context.md` Track B for Serena,
  `docs/plan/phase-13-graphify.md` for graphify, `docs/plan/phase-14-codegraph.md` for
  CodeGraph, `docs/ARCHITECTURE.md` §3g for all three) — a **Code intelligence** selector
  `mcp.code-intel ∈ {none, serena, graphify, codegraph}` (one tool per install, never more
  than one: each spawns a process per session and wants a competing "use me first" prompt;
  unset reads `serena` when a Serena root exists, else `none`), plus `mcp.serena-root` /
  `mcp.graphify-root` / `mcp.codegraph-root` (paths to local checkouts; empty = that tool
  unavailable) and `mcp.uv-path` (default `uv`, shared by Serena/graphify — CodeGraph runs
  on the backend's own `node`, no `uv` involved). Saving validates a root (directory,
  `pyproject.toml` names `serena-agent` / `graphifyy` for the uv-based tools, `package.json`
  names `@colbymchenry/codegraph` plus a built `dist/bin/codegraph.js` for CodeGraph; a
  version probe runs for each — for graphify `uv run --directory <root> --no-dev --extra mcp
  --extra sql graphify --version`, which is also the first env sync, 180 s budget; for
  CodeGraph `node <root>/dist/bin/codegraph.js version`, 30 s budget, installs nothing) and
  refuses selecting a tool without its root or blanking the selected tool's root ("select
  none first"); failures are 400s with the reason. Sessions/templates opt in with one flag,
  **`codeIntelEnabled`** (default off; phase 12's `serenaEnabled` is accepted as a legacy
  alias), resolved at creation to the selected tool and stored as `session.code_intel`
  (`'serena'`/`'graphify'`/`'codegraph'`/NULL — baked per session, so flipping the selector
  later doesn't change a live session; the widget chip reads the tool name). The create
  dialog's checkbox names the selected tool and is hidden when `none`; the flag with `none`
  selected is a 400, never a silent downgrade.
  - *Serena* (symbolic code tools): a `serena` stdio entry layered into `mcpConfig`
    (unless the session already declares one — same rule as Linear/memory) pointing at
    its own `cwdPath` with `--context` from the provider's `capabilities.json`
    (`claude-code`/`codex`); Claude sessions also get Serena's own system-prompt override
    via `extraSystemPrompt`; the sidecar env gets `MCP_TIMEOUT=300000` (cold language-server
    download).
  - *graphify* (knowledge-graph tools — `query_graph`, `get_neighbors`, `shortest_path`,
    `get_community`, `god_nodes`, `graph_stats`…): a `graphify` stdio entry (`… graphify-mcp
    <graph>`) plus our own provider-neutral prompt block (both providers). The graph is
    **per session, code-only, built in the background** right after the worktree exists
    (`GraphifyService.build`, the session is usable immediately) and **refreshed after
    every completed turn** (single-flight + coalesced — turns finishing mid-build queue
    exactly one more run; ~11 s from empty / ~7 s refresh for this repo on ext4), stored
    at `<worktree-root>/.graphify/<sessionId>/` (never inside the worktree — the Git panel
    stays clean), logged to `logs/graphify/<sessionId>.log`, removed on close and by
    `POST /api/maintenance/orphans/clean`. Status is journaled as `code_intel_status`
    (chip pulses while building, `--red` on failure; a failed build never fails the
    session, the next turn retries). Posture from the pre-phase security review: only the
    `update` CLI (AST-only — no semantic pass, no API key, nothing leaves the machine) and
    the MCP server are used, from a reviewed local checkout via `uv run … --no-dev`; never
    graphify's `/graphify` skill, `graphify install`, git hooks or `graph.html`.
  - *CodeGraph* (`codegraph_explore` — a natural-language/symbol question → verbatim
    line-numbered source, call paths including dynamic dispatch, and a blast-radius
    summary): indexed **synchronously during PROVISIONING**, right after asset provisioning
    and before the MCP config is written (`CodegraphService.index`, `codegraph init
    <cwdPath> --yes`; a few seconds for a repo this size, hard cap 5 min — the session still
    starts, unindexed, with a warning + `--red` chip on failure/timeout, never fails
    creation). A `codegraph` stdio entry (`node <root>/dist/bin/codegraph.js serve --mcp
    --path <cwdPath>`) plus our own provider-neutral prompt block. **No refresh pipeline of
    our own** — unlike graphify, codegraph runs its own file watcher and a startup catch-up
    sync, so the index stays current on its own; `resume`/wake only re-run the index
    (`ensureIndexed`) when `<cwdPath>/.codegraph/codegraph.db` is missing (a prior
    failure/timeout, or a fresh backend). `.codegraph/` lands **inside** the worktree
    (forced by the tool, unlike graphify's out-of-tree dir) so it needs the same
    `info/exclude` treatment as `.serena/` — `SessionService.excludeProvisionedAssets`
    lists it unconditionally; nothing to clean up on close, the worktree removal takes it
    with it. Status reuses the `code_intel_status` journal event, emitted once (BUILDING at
    the start of `init`, READY/FAILED at its end). Posture from the pre-phase security
    review: only `init`, `serve --mcp` and `version` are ever run, from a reviewed local
    checkout on the backend's own `node`, with telemetry/update-check/the shared daemon off
    on every process (`CODEGRAPH_TELEMETRY=0`, `DO_NOT_TRACK=1`,
    `CODEGRAPH_NO_UPDATE_CHECK=1`, `CODEGRAPH_NO_DAEMON=1`); never codegraph's own
    installer, upgrade, prompt hook, git hooks or `codegraph ui`. Checkout build:
    `npm ci --ignore-scripts && npx tsc && npm run copy-assets` (no lifecycle scripts, no
    kernel/UI workspace build); re-review before moving to a newer commit.
- **Context warning threshold** (Settings dialog → "Sessions", `session.context-warn-
  percent`, default 70, floor 30, ceiling 95) — one number, same meaning for every
  session. Every session carries `contextTokens`/`contextWindow` (latest known,
  refreshed after each completed turn and after a compaction — see `context_usage`/
  `context_compacted` in docs/PROTOCOL.md), shown on the widget as a `ctx N%` chip
  beside the cost chip (`--amber` at/above the threshold, `--red` at ≥90%). Crossing
  the threshold once per session (re-armed by a compaction) raises a dismissable
  suggestion card with a **Compact** action (`POST /api/sessions/{id}/compact`,
  refused with 409 unless the session is IDLE or PARKED — a PARKED session is woken
  first and compacted once it reports ready); the button is hidden, chip-only, for a
  provider whose capabilities report `compact: false` (both shipped providers report
  `true`). See docs/plan/phase-12-linear-cache-serena-context.md track C.
- **Tool catalog** (Settings dialog → "Tools"; phase 26, `docs/plan/phase-26-tool-catalog.md`; `tools.catalog`
  setting, own REST under `/api/tools/{catalog,test,import}`) — named MCP servers (Claude-shaped `server` block) and
  references to installed Claude/Codex **plugin directories**, picked per session/template as a list of names
  (`session.tools`, create dialog / template editor "Tools" group, carried by duplicate and quick session) and resolved
  **at creation** into `mcpConfig` (catalog edits never touch a live session). A Claude session gets a plugin via the
  SDK `plugins` option (`--plugin-dir`, `session.plugin_dirs`); a provider listing `pluginDirs` in
  `unsupportedSessionFields` (Codex) gets the plugin's `.mcp.json` servers carried as ordinary entries. **Secrets only
  as `${ENV_VAR}`** — expanded from the backend's environment when the per-session MCP file is written, never stored;
  an unset variable is a 400 naming the entry. Names `memory/linear/serena/graphify/codegraph` are reserved. "Import…"
  scans `~/.claude.json`, installed Claude plugins and both Codex plugin dirs read-only, replacing literal
  `env`/`headers` values with placeholders; "Test" starts a server, lists its tools and stops it (30 s). `enabledTools`
  (allow-list) and `preApprove` (Claude only) per entry. The same group holds the three built-in toggles (Web search /
  Web fetch / Notebook edit) over `disallowedTools`: ticking one sends the *rest* of `DEFAULT_DISALLOWED_TOOLS`, so the
  others stay blocked; hidden for a provider whose `/api/providers` capabilities report `toolPresets: false`.
  `sidecar-codex/capabilities.json` is **generated** from `CODEX_CAPABILITIES` in `src/protocol.ts` by `npm run build`
  — edit the TypeScript, never the JSON. **Managed bridges** (phase 29, `docs/plan/phase-29-auto-mode.md`, `docs/DEPLOY.md` §8f-1): an `http` entry may carry a `bridge` block (`command`, `args`, `env`, `port`, `autostart`, `signInPattern`) — `BridgeSupervisor` starts that host process on a loopback port (`{port}` in the url/args), probes it, restarts it with backoff, stops it with the backend (env = `PATH`/`HOME`-class + the entry's own); `ToolCatalogService.resolve` writes the real url; `GET /api/tools/bridges`, `POST …/{name}/restart|stop`, state chips in Settings → Tools. Per-entry **usage notes** (`notes`) are appended to the system prompt of every session/router that selects the tool.
- **Docker** (Settings dialog → "Docker"; phase 27 track A, `docs/plan/phase-27-docker-and-aggregate-sessions.md`, setup in
  `docs/DEPLOY.md` §8g; `docker.config` setting, own REST under `/api/docker/{settings,status}`) — run a session's whole sidecar
  in `docker run -i` (`DockerCommandBuilder`/`DockerLauncher`; no protocol change). `session.docker_enabled`/`docker_image` are
  **baked at creation** (V26), default from `defaultEnabled`, overridable per session/template (`dockerEnabled`/`dockerImage`
  config keys), carried by `configOverridesFrom` so duplicate/quick session inherit it. Identity-path mounts (worktree rw;
  `<repo>/.git` rw with `hooks/`+`config` ro, the worktree's own `.git` file ro, `.git/worktrees` ro except this session's admin dir
  (whose `commondir`/`gitdir` are ro), `.git/modules` ro when it exists (the main checkout's submodule gitdirs) — all of it
  re-validated on every spawn (`DockerLauncher.validateGitLayout`), because host git runs in the worktree and a container-planted
  `core.fsmonitor` would execute on the host; ecosystem/context ro). **Host git and `gh` in a Docker worktree run through
  `GitGuard`** (phase 27 handover H0): a container can still plant a *nested* repo (its own config: fsmonitor, clean filters, hooks)
  as a gitlink, and every status/diff/add/stash — porcelain or plumbing, whatever `.gitmodules` says — would run it. So those
  processes get `GIT_EXEC_PATH` = `<worktree-root>/.git-guard/` (symlinks to the real exec path, except a `git` wrapper that runs
  only in the session's worktree root — the nested repo's child git is refused) plus pinned `core.fsmonitor=false`,
  `diff.ignoreSubmodules=all`, `submodule.recurse=false`. Which cwd is guarded is looked up per call (Docker sessions not CLOSED;
  a failed lookup guards); an unbuildable guard refuses git there and refuses Docker creation. Consequence: a Docker session's
  real submodules are not recursed into (and a push to a *local-path* remote fails). **Every push Artus does** (`GitOpsService.push`: Git panel, `request_review`, Retry, PR opening) first fetches the branch on the host and rebases the unpushed local commits onto a remote that moved (a CI formatting commit, a human fix) — never forced; dirty worktree or branch not on the remote yet = plain push as before; a conflict aborts the rebase (worktree untouched) and fails with the files named. Agents are not told to `git pull` themselves: a Docker session has no remote or credentials. The container's repo git config is
  read-only, so the agent is told (`SessionConfigFactory.DOCKER_GIT_NOTE`): no remotes/upstreams/`git config`/submodule init,
  commit but never push — pushing happens outside (Git panel, or Artus for an aggregate task); a Docker session's
  `spawn_child_session` child is Docker too (never a host fallback); skills/agents are **copied** into the worktree instead of
  symlinked; per-session CLI home with `TMPDIR`/`CLAUDE_CODE_TMPDIR` inside it and a whitelisted generated `.gitconfig`. The home is container-writable, so the host never follows links in it
  (`DockerLauncher.prepareHome`: delete-then-`CREATE_NEW`+`NOFOLLOW_LINKS`) and never lets it steer the docker client: secret and
  ordinary env values never reach argv/DB/logs (`-e NAME`, values via the docker client's process env), except variables that
  steer the client itself (`HOME`, `PATH`, `TMPDIR`, `DOCKER_*`, `XDG_*`, `SSH_*`, `LD_*` …), which travel as `-e NAME=value`
  (`DockerLauncher.clientSensitive`); `env-passthrough` = names, `env-overrides` =
  non-secret `NAME=value`; a loopback gateway URL is rewritten to `host.docker.internal`. The container's MCP file carries a
  **scoped token** (`McpSessionTokens`, `McpScopeFilter`: `/api/mcp/**` only, `tools/call` must name the token's own `sessionId`) —
  never the dashboard token. Every other `http` MCP entry (Linear, catalog tools — their headers carry API keys) is replaced
  in the container copy by `/api/mcp/proxy/<name>` + the scoped token: `McpProxyController` takes the session from the token,
  reads the real URL/headers from the session's host-side MCP file and forwards the MCP exchange (SSE streamed), enforcing the
  entry's `enabledTools` server-side and never forwarding to Artus itself — **no MCP credential enters a container**; a legacy
  `sse` entry keeps its URL but loses its headers. Creation is a 400 (never a silent host fallback) for: no engine/image, no model credential, backend
  bound to loopback, code intelligence, a catalog stdio tool not marked `docker`. Needs `scripts/build-image.sh` and a
  non-loopback `--server.address`. **Toolchain and gateway** (see `docs/DEPLOY.md` §8g): the base image has no JDK — `docker/Dockerfile.jvm`
  (Temurin 25 + Maven, `scripts/build-image.sh artus-session-jvm:latest docker/Dockerfile.jvm`) is the image for Gradle/Maven services; a Codex container gets,
  besides `auth.json`, the host `~/.codex/config.toml` **subset** (`CodexConfigSubset`: `model`, `model_reasoning_effort`, `model_provider`, `[model_providers.*]`,
  loopback `base_url` rewritten — never `notify`/projects/MCP) so a LiteLLM provider works; a gateway that renames models needs the model-name variables in the
  passthrough list. The host Docker socket is **never** mounted: Testcontainers tests use `scripts/test-engine.sh` (a rootless dind engine on the private network
  `artus-tc`, nothing published) selected through the `network` + `DOCKER_HOST`/`TESTCONTAINERS_*` env overrides; a shared Gradle cache is an extra mount +
  `GRADLE_USER_HOME` override (writable by every session — see the DEPLOY caveat). Private package credentials: `ORG_GRADLE_PROJECT_<name>` (user = override,
  token = passthrough name only). Cleanup: container exit revokes the token; close removes the home (aggregates too); startup sweep
  kills by name; `POST /api/maintenance/orphans/clean` also removes homes of sessions that are no longer active. `docker run`
  gets `--pull never` (a removed image is "No such image" on wake, never a registry pull). **System sessions in Docker**
  (`docker.system-sessions`, Settings → Docker "System sessions", decision 14): the three lanes run in the Settings image with only
  their scratch dir mounted; the persisted system rows follow the setting before every wake (`SystemSessionService.syncDocker`,
  `SessionConfigFactory.systemDockerImage`), and with the flag on an unusable Docker (no engine/image/credential, loopback bind) fails
  the system turn with the reason — never a host fallback. They keep the provider they were created with (`session.system-provider`
  applies to newly created system rows).
- **Visualize** (Settings dialog → "Visualize", `visualize.model` ∈ `cheap|standard|premium`, default `standard`; phase 22,
  `docs/plan/phase-22-visualize.md`) — the widget's Visualize button runs one system turn on its own lane over the branch
  diff (`ChangesService.unifiedDiff`) plus a digest tail and gets a Mermaid diagram (model picks one of flowchart/sequence/
  class/er/state; the dialog can override), rendered in the dashboard by `beautiful-mermaid` (lazy chunk, pinned exact
  version; the renderer is the validator → one repair turn, then raw source). Stored as a `diagram_generated` journal
  event (latest wins); an "outdated" chip shows when the diff's SHA-256 fingerprint differs. Pop-out: `/?diagram=<sessionId>`.
- **Slack** (Settings dialog -> "Slack", `slack.default-enabled`, default off; phase 18, setup and
  operations in `docs/SLACK.md`, as-built design in `docs/ARCHITECTURE.md` section 3i) — mirrors opted-in
  sessions into one private channel and lets allowlisted Slack users Allow/Deny, approve a plan, answer a
  question, reply to prompt the session, or Stop/Status/Close it (Close only when the worktree is clean, no turn is running and no child session is live). The default only seeds the create dialog's
  **Slack** checkbox (shown when `GET /api/slack/status` reports the server has Slack on); the per-session choice is
  the `slackEnabled` override. Server switch, tokens, channel ID, `ALLOWED_USERS` (empty = nobody can act) and
  masking are env-only (see the env table). A child session follows its parent's choice; the system session
  never posts. Decisions are first-wins between the dashboard and Slack (`PendingPermissions`).
- **Ticket board** (phase 28 track T, `docs/plan/phase-28-review-loops-and-ticket-board.md`; needs Linear configured, same switch as "Import ticket"; V29
  `ticket_launch`) — a "Tickets" view in place of the session grid (topbar button or `w`, persisted as `artus.view`; the grid stays mounted underneath):
  every open ticket assigned to me (`GET /api/tickets/board?refresh=` — `LinearApiClient.listAssigned`, now `first: 100` with url/priority/team/project/labels/updatedAt,
  15-minute cache, Refresh bypasses it; OAuth mode gets the old three fields) left-joined by `session.ticket_ref` with the ticket's sessions (state dot, review-loop chip,
  PR + CI status, cost) and its pending launches; filters on text/state/team/has-session. Selecting tickets → "Start sessions…" (`TicketLaunchDialog`: the shared config
  seeded exactly like a quick session — last session or a template — plus the Review block, always shown and on by default (Settings → Review defaults if they switch anything on, else self-review + CI fix + the first bot profile); per ticket a service picker pre-ticked from `ticket.team-services`, the team's
  last launch; tickets with an open session start unticked) → `POST /api/tickets/launch` stores `ticket_launch` rows; **`TicketLaunchService`** (30 s tick + an immediate
  kick, single-flight) works them off one at a time: wait while `SessionService.atSessionLimit()` ("queued — waiting for a free session slot"), import the ticket on
  the **`BACKGROUND` system lane** (`TicketImportService.importTicket(ref, lane)` — the dialogs on the interactive lane stay free; skipped when branch+prompt are given),
  then create the session with `ticketRef`, the import's branch/prompt and `recommendedModel` (unless the shared config pins a model). **One service = a development
  session** (Track R loop from the shared `review` block); **none ("let the aggregate decide") or several = an aggregate** (Track X): the aggregate always runs on
  Claude's default model, the shared provider/model/effort/permissions/tools move into its `childConfig` (a Codex last-session config → Codex children), the ecosystem
  is the setting, else the services' common parent; its plan approval stays manual. Failures end the row `failed` with the reason (Retry / Dismiss —
  `POST /api/tickets/launches/{id}/retry`, `DELETE …`); a restart redoes an `importing` row and marks a `starting` one failed rather than guess (it may have created
  the session). A ticket whose launch is still in flight is not queued twice (the existing launch is returned). No writes to Linear; no standalone review
  sessions from the board.
- **Auto mode** (phase 29, `docs/plan/phase-29-auto-mode.md`; **all gates implemented (S shadow, P approve, A auto)** — in `approve` the ticket board's Auto section offers Start / Post questions / Start anyway (`AutoActions`: Linear label+comment, state change, Docker sessions carrying the verdict's definition of done via `session.dod`, auto launches held by `reserveSlots`/`maxInFlight`; V31), gate A: in `auto` every verdict is acted on once without a click (`AutoModeService.actOnVerdicts`, `ticket_triage.acted_runs` V32; questions posted, `ready` at/above `confidence` launched, less sure waits with a note; switching *to* auto leaves earlier verdicts to a click), an auto-launched aggregate's `plan_children` prompt is answered by the backend only while the mode is `auto` (`AutoPlanGate`; journal `plan_auto_approved`), the topbar chip `AutoModeChip` is the kill switch, `SlackTriageCards` posts a card per verdict (buttons only in `approve`); one router at a time by default (`limits.maxRouters` 1); a filter with neither team nor project matches its labels workspace-wide; Settings dialog → "Auto mode",
  `auto.config` setting, `GET|PATCH /api/auto/settings`, runtime `GET /api/auto/{status,triage,preview}`, `POST /api/auto/poll`, `/triage/{ref}/{retriage,skip}`;
  V30 `ticket_triage`; needs `ARTUS_LINEAR_API_KEY` (OAuth mode cannot run it) and a usable Docker setup) — `AutoModeService` ticks every 60 s and polls
  Linear every `pollMinutes` (`LinearApiClient.listByFilter`: team/project + **every** label + workflow state types, paginated). Per ticket one
  `ticket_triage` row; a ticket is (re)queued only when its **content hash** (title + description + other people's comments — never `updatedAt`, never the
  API key owner's own comments) is new or changed (`TriageDecisions`); tickets assigned to someone else, with an open session or a launch in flight, or
  `skipped` are left alone. A queued row gets a **router**: `sessionType: triage` (`TriageService`, session package for `Untrusted`) — scratch dir only
  (`scratchOnly()`, repo `(triage)`), **always Docker** (creation is a 400 otherwise), hidden, never bypass, Claude only, read-only `allowedTools` + the
  catalog data tools named in `router.tools` as `mcp__<name>`, every other prompt auto-denied (`autoDenyForLoopReviewer`, `ROUTER_DENIAL`), excluded from
  history / `lastSessionConfig`, no Slack/reflection/code-intel, `spawn_child_session` refused. It reports through the backend-answered MCP tool
  `submit_triage(verdict ready|needs_info|rejected, summary, confidence, dod[], services[], questions[], branchName?, kickoffPrompt?, recommendedModel?)`
  (`TriageMcpTools`; validated in `TriageService.validate` — a ready ticket needs a DoD, needs_info 1–5 questions; unknown service hints are dropped, and
  naming no service is fine: decision D10, an unknown-services ticket becomes an aggregate in gate P). A silent router is reminded once, then its row fails;
  a router that reported is closed when its turn settles; `reconcile()` (every tick) fails/re-queues rows whose router is gone or crashed. Ticket text reaches
  the router wrapped with `Untrusted.wrap`. Capacity: a router starts only while live sessions < `ARTUS_MAX_SESSIONS − reserveSlots`, at most
  `limits.maxInFlight` at once (gate S meaning), and not once today's router cost (journal, running ones included) reaches `dailyBudgetUsd`. Only `off` and
  `shadow` can be saved so far; **shadow writes nothing to Linear and starts no session other than routers**. The ticket board shows an "Auto" section
  (status line, verdict chip with confidence, details: summary/DoD/questions, Re-triage, Skip) — its tickets need not be assigned to you.
- **OAuth toggle** (Settings dialog → "Linear integration") — alternative to
  `ARTUS_LINEAR_API_KEY` for SSO-gated Linear accounts (e.g. Google identity): omits
  the Authorization header, relying on the ambient `claude` CLI's own cached OAuth
  credential for `mcp.linear.app` — run
  `claude mcp add --transport http linear https://mcp.linear.app/mcp` once,
  interactively, on the backend host first. Ignored if `ARTUS_LINEAR_API_KEY` is set.
- **Branch-naming guidance** (Settings dialog → "Linear integration") — free text
  appended to the Haiku prompt that generates a ticket import's `branchName`/`prompt`,
  e.g. "keep the ticket number uppercase" or "format as feat(TICKET)-description /
  fix(TICKET)-description".
- **Deterministic branch names** (`artus.linear.branch-template` / env `ARTUS_LINEAR_BRANCH_TEMPLATE`, blank = off) — a
  template such as `mustermann/{{ticket}}-{{description}}` is filled from the Linear issue URL (`…/issue/TKT-530/the-slug`:
  ticket = `TKT-530`, description = the slug; `LinearBranchNames`), from a pasted URL or the API's issue `url` for a bare
  ref. Then the import turn no longer asks the model for `branchName` (it still writes the prompt/model), and the ticket
  board's launches get the same name. No URL available (OAuth mode + bare ref) → the model suggests it as before.
- **PR checks** (Settings dialog → "PR checks") — `enabled` (default on) and
  `poll-interval-seconds` (default 180, floor 30) for the background GitHub PR CI
  poller (`PrCheckPollingService`, ticks every 30s and re-reads both settings each
  time, so changes take effect on the next tick). Uses the ambient `gh` CLI auth
  already used for PR creation — no separate token. One PR tracked per session
  (`session.pr_url`/`pr_check_status`/`pr_head_sha`/`pr_checked_at`); polling stops
  once a terminal result (`SUCCESS`/`FAILURE`/`MERGED`/`CLOSED`) is seen and re-arms
  on the next push to that branch. A failed `gh` call is not a result: the status and head
  are kept and the check retried next interval; only 5 failures in a row store `ERROR`,
  which (unlike the terminal results) keeps being polled while the session is open. Status changes journal a `pr_status_changed` event
  (see docs/PROTOCOL.md) that drives the Git panel's status pill and a desktop
  notification via the same unfocused-tab `notify()` helper used for turn completion.
- **Skill library** (Settings dialog → "Skill library"; feature docs:
  `docs/plan/phase-6-skill-library.md`, `docs/ARCHITECTURE.md` §3a) —
  `library.skills-root` / `library.agents-root` (managed import destinations;
  skills root defaults to `ARTUS_SKILLS_ROOT`), `library.vectorize` (default
  off; needs the Voyage key), `library.sync-enabled` (default on) and
  `library.sync-interval-minutes` (default 60, floor 5) for the background source
  sync (`LibrarySyncService`, ticks every 60s, interval as cutoff — PR-checks
  pattern). The topbar library dialog scans a local folder or GitHub repo (via `gh`,
  GitHub-only for now), imports skills/agents with metadata + tags (AI-fill via the
  Haiku system session), and synced sources auto-update/archive assets and surface
  new upstream files as badge + desktop notification.
- **Long-term memory** (Settings dialog → "Memory"; feature docs:
  `docs/plan/phase-5.3-memory-reflection.md`, `docs/ARCHITECTURE.md` §3b) —
  `memory.root` (managed vault; defaults to `ARTUS_MEMORY_ROOT`), `memory.enabled`
  (default on — injects the memory MCP tools + episodic window into every session),
  `memory.reflection-default` (default off — per-session `reflectionEnabled` always
  overrides), `memory.reflection-model` (a tier — `cheap`/`standard`/`premium`, default
  `cheap` — resolved to a concrete model via `ModelCatalog` for whatever
  `session.system-provider` is set to; a legacy raw Claude alias from before this was a
  tier is normalized on read), `memory.sync-interval-minutes` (default 5, floor 1) for
  picking up hand-edited vault files
  (`MemorySyncService`), and `memory.retention-days` (default 0 = never prune) for
  pruning a CLOSED-and-reflected session's raw journal (`MemoryRetentionService`,
  hourly tick — the episode/semantic memory a reflection wrote is the durable record
  from that point on), and `memory.reflection-approval-required` (**default on**) —
  a reflection is held as a pending proposal for explicit approve/discard (editable
  first, like a permission prompt's "edit before allow") rather than written
  immediately; turn off to restore straight auto-apply. The topbar memory dialog
  searches (hybrid dense+sparse) and browses/edits/archives memory across services,
  plus a "Pending" tab (topbar badge count) for approving/discarding proposals; the
  widget's ⋯ menu → "Reflect now" triggers an immediate reflection on that session. **Curation**
  (phase 21, `docs/plan/phase-21-memory-curation.md`; marks and remember-this only while `memory.enabled`, extract-skill always): hover a
  user/assistant block to mark it *important* (pin — starred and kept verbatim in the
  digest even past its 100k cap) or *excluded* (eye-off — its text never reaches the
  reflection model); marks are `block_marked` journal events (`POST /api/sessions/{id}/marks`),
  so they replay and sync across tabs. Marking after a reflection re-arms "Reflect now"
  (a refresh knows the earlier episodes and supersedes a pending proposal); the ⋯ menu's
  "Extract skill" distils the session's procedure into a pending **skill** proposal
  (always approval-gated, editable; approving writes `SKILL.md` into the managed skills root
  and registers it in the library); an important block's "remember this" action turns just
  that block into a small memory proposal. Proposals show the transcript blocks they cite
  ("based on N blocks").

**Live turn visibility, background work, hiding** (phase 25, `docs/plan/phase-25-feedback-visibility-cost.md`):
`turn_complete.costUsd` is the turn's own cost — the Claude sidecar turns the SDK's per-process running total into a
delta (never sum `total_cost_usd`). While a turn runs the widget shows a sticky activity line (current tool, elapsed,
tool count, `~$` estimate from `turn_usage` priced by Settings → Claude → "Live cost pricing", `claude.pricing`).
The Claude CLI backgrounds Explore subagents by default and opens a turn by itself when a background task settles, so
a `system_init` arriving while IDLE moves a **Claude** session to RUNNING (Codex sends `system_init` once per thread, right
after `ready`, so for Codex it opens no turn); live background tasks show as a strip and block idle
parking. Sessions can be hidden from the dashboard (`session.hidden`, widget ⋯ menu or `h`, sidebar "Hidden"; back by
itself on an approval prompt or crash; Settings → Sessions "Hide when parked"). Auto-title is switchable (Settings →
Sessions) and journals a note when it renames. The dashboard re-lists sessions every 10 s, so backend-created
sessions (spawned children) appear on their own (there is no manual refresh button).

**Interrupted vs crashed**: a session the startup sweep finds live after a backend restart is CRASHED with
`session.crash_reason = 'backend_restart'` (V25; journaled as `state_changed.reason`, cleared by any other
transition). The dashboard shows it as *interrupted* — amber dot and note, no red frame — via `protocol.ts`
`isInterrupted`/`dotClass`; red stays for real crashes (sidecar exit, failed wake). Both resume the same way: on a
CRASHED session the composer's Send button becomes **Resume**.

**MCP tool search**: every sidecar is spawned with `ENABLE_TOOL_SEARCH=true`
(`SidecarManager.applySidecarEnvironment`) so MCP tool schemas (Linear alone is ~80 tools) are
deferred and loaded on demand instead of filling the first request. A session overrides it via its
`envVars` (`ENABLE_TOOL_SEARCH=auto|false`). Sidecars also **drop an inherited
`CLAUDE_CODE_DISABLE_EXPERIMENTAL_BETAS`** — a shell that exports it (typical for LiteLLM/gateway
setups) makes the CLI silently ignore `ENABLE_TOOL_SEARCH`, which measured ~37k extra tokens per
session (deferred MCP *and* built-in tool schemas) on Opus 4.6 / Sonnet / Haiku 4.5 through a
LiteLLM proxy; a session's `envVars` can set it back if a gateway rejects the beta headers.
Built-ins `NotebookEdit`, `WebFetch`, `WebSearch` are blocked by default
(`SessionConfigFactory.DEFAULT_DISALLOWED_TOOLS`) for providers that support `disallowedTools`;
a session that sets its own `disallowedTools` (even `[]`) replaces that default. The widget's
`ctx N%` chip tooltip shows the per-category / per-MCP-server breakdown
(`context_usage.breakdown`, Claude only) — use it to check what a session's context is made of.

**Fixed internals** (code constants, for awareness): stream_delta journal batching
50 events / 250 ms with coalescing after each completed turn; crash stderr tail 100
lines; WS send timeout 10 s; git command timeout 60 s; sidecar shutdown grace 5 s + 2 s
before force-kill; auto-title ≤6 words / 60 s timeout; log rotation 10 MB daily,
14 days app / 30 days errors (200 MB / 100 MB total caps); 7.4's `spawn_child_session`
MAX_CHILDREN = 5 (lifetime per parent, not concurrent — children aren't recycled).

## Conventions

- Ports: backend 8080, Vite 5173, Postgres 5432.
- Commit style: imperative summary line; commits/pushes only when asked.
- Errors over REST: RFC 7807 problem+json. All inter-process protocols: NDJSON.
- Per-session event ordering uses a backend-assigned monotonic `seq`; clients resume
  with `afterSeq`.
- The repo lives on `/mnt/d` (Windows drive) under WSL — git prints CRLF warnings;
  `.gitattributes` normalizes endings, this is expected noise. Primary deployment
  target is macOS; keep everything platform-neutral.
