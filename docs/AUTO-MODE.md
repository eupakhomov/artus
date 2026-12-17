# Auto mode — the flow and the minimum you need to run it

Auto mode takes Linear tickets that carry a label, has a read-only "router" judge each one, and — depending on the mode — shows the
verdict, waits for a click, or acts by itself: it asks the author questions, or starts Docker sessions that work on the ticket,
review their own work and open pull requests. **Artus never merges.** Design and decisions: `docs/plan/phase-29-auto-mode.md`;
as-built architecture: `docs/ARCHITECTURE.md` §3o.

This page is the operator's view: what happens, what must be in place, and how to switch it on safely.

## 1. The flow

```
Linear (label "Artus" on a ticket)
   │  poll every N minutes — only new or changed tickets (title, description, other people's comments)
   ▼
Router (one at a time, read-only, in Docker)
   │  reads the ticket, the code and — through BigQuery / Datadog — the data;  verdict + confidence + definition of done
   ▼
verdict ── ready ───────► start a session           (aggregate when the services are unclear)
        ├─ needs_info ──► post the questions to the ticket (label + one comment, edited in place)
        └─ rejected ────► shown only (Start anyway · Skip)
   ▼
Session(s) in Docker, bypassPermissions, definition of done in the prompt
   │  ticket → started + assigned to you;  commit;  self-review (A);  PR opened by Artus;  PR bot + CI fixing (B)
   ▼
Pull request  ──►  a person reviews and merges
```

| Mode | What it does with a verdict |
|---|---|
| `off` | nothing is polled, triaged or started (also the kill switch) |
| `shadow` | triage only; verdicts are shown on the ticket board, nothing is written to Linear, nothing starts |
| `approve` | the board (or the Slack card) offers **Start · Post questions · Start anyway · Skip** — one click acts |
| `auto` | `needs_info` → questions posted; `ready` with confidence ≥ threshold (default 75%) → started; less sure → waits for a click and says why |

Rules worth knowing:

- A verdict is acted on **once**. Switching *to* `auto` leaves earlier verdicts to a click — only verdicts that arrive while `auto` is on are acted on by themselves.
- **One service the router is sure about** → a development session. **Anything else** (several, none named, unsure) → an **aggregate** that plans the services itself;
  its plan is approved by the backend only in `auto` mode, only for aggregates auto mode started.
- **Sessions never ask a person while unattended**: a question is declined with "decide, note the assumption, or report blocked". Anything blocked outside their control
  (a missing credential, an unreachable service) ends as a `blocked` report, not a wait.
- **Capacity**: routers run one at a time; auto launches never take the last `reserveSlots` session slot (`ARTUS_MAX_SESSIONS`), at most `maxInFlight` auto sessions may be
  open without a PR, at most `queueLimit` launches wait; the daily budget stops new triage and launches. Board launches are not held by these.
- **Kill switch**: the topbar chip `auto: <mode>` → confirm → mode `off`. Running sessions are not touched.
- The ticket text is untrusted input everywhere (wrapped as data); the router can neither write files nor run commands.

## 2. What must be in place

### Artus itself
- Backend started with a **non-loopback bind** (`--server.address=0.0.0.0`, what `start.sh` does) — containers reach it through `host.docker.internal`.
- Start it from an environment that has all the exports below (an interactive shell profile such as `~/.zshrc` is **not** loaded by an IDE terminal, a script or an agent:
  `zsh -ic './start.sh'` does). A restart from a bare shell silently drops them.
- `ARTUS_MAX_SESSIONS` large enough for your parallelism (default 4; auto keeps one slot free).

### Linear
- `ARTUS_LINEAR_API_KEY` — a personal API key of the user the work is done as (tickets are assigned to its owner). OAuth mode cannot run auto mode.
- The key needs to read issues, comments, labels and workflow states and to write comments, labels and issue state/assignee.
- The label is **by name** (`Artus` here): a filter with no team and no project matches that label in every team and project of the workspace (Linear keeps one label per team
  with the same name — that is fine). A "needs-info" label is created per team on first use.

### Docker
- A running engine, the session image built (`scripts/build-image.sh`; `artus-session-jvm:latest` from `docker/Dockerfile.jvm` for Gradle/Maven services) and
  Settings → Docker pointing at it; `docker.default-enabled` on. Full setup: `docs/DEPLOY.md` §8g.
- **Model credentials for the containers** — the gateway/API variables in Settings → Docker → env passthrough (`ANTHROPIC_BASE_URL`, `ANTHROPIC_AUTH_TOKEN`, …).
- **Private packages**: a read-only GitHub package token passed by name (`ORG_GRADLE_PROJECT_githubTokenPrivateRepo`) and, for a repo that wants it under another name, an
  alias in the same list: `GITHUB_TOKEN_PRIVATE_REPO=ORG_GRADLE_PROJECT_githubTokenPrivateRepo` (`INNER=HOST`: the host's `HOST` variable, delivered as `INNER`, never stored).
  Without it `yarn install` / Gradle cannot fetch the company's packages and a session ends `blocked`.
- Testcontainers-based tests need the private engine of §8g (`scripts/test-engine.sh`, `network` + `DOCKER_HOST` overrides).

### GitHub
- `gh` logged in **on the host** (`gh auth status`) as the user: Artus pushes branches, opens PRs, polls CI and posts the bot trigger comment as that user.
  It never merges and never force-pushes.
- Read access for sessions that call `gh` inside the container: a fine-grained **read-only** `GH_TOKEN` in the env passthrough (a bypass-mode agent can use whatever the container holds).
- Settings → Review: a **bot profile** if a PR review bot is used (here `moss-review`, login `moss-code-review-agent[bot]`). Without a profile the loop has no bot stage.

### Data tools (BigQuery, Datadog)
Both are catalog entries (Settings → Tools) with a **bridge** — a host process Artus supervises behind an HTTP URL, so containers only ever talk to Artus's own proxy and never
hold a credential (`docs/DEPLOY.md` §8f-1):
- **BigQuery** — `uv` installed and `gcloud auth application-default login` done on the host; bridge `mcp-proxy` around `mcp-server-bigquery --project <p> --location <l>`;
  allow-list `execute-query`, `describe-table`; usage notes tell the model to `LIMIT`, filter by date and never `SELECT *`.
- **Datadog** — `npx` available; bridge `mcp-proxy` around `mcp-remote https://mcp.datadoghq.<site>/v1/mcp`; the **first start opens a browser sign-in** (shown as
  "needs sign-in" in Settings → Tools with the link), the token is cached by `mcp-remote`; allow-list = read-only tools only.
- Both are then ticked under Settings → Auto mode → router tools and session tools. A tool whose bridge is down or needs a sign-in is listed as a problem and blocks saving.

### Slack (optional)
Cards per verdict with the same buttons as the board (`docs/SLACK.md`). Off unless `ARTUS_SLACK_ENABLED` is set.

## 3. Minimal settings

Settings → **Auto mode**:

| Setting | Starting value | Why |
|---|---|---|
| Mode | `shadow`, then `approve`, then `auto` | climb one step at a time |
| Filter | label `Artus`, team/project empty or set, states `unstarted, backlog` | the label is the human act that hands a ticket to Artus |
| Poll | 10 min | a ticket is re-judged only when its text or someone else's comments change |
| Confidence | 0.75 | below it a `ready` ticket waits for a click |
| Router | tier `standard`, effort `high`, tools: the two data tools | a router run cost about $0.3–2 in the live runs |
| Sessions | permission `bypassPermissions`, tools: the two data tools, budget ~$15 each | always Docker; an aggregate cannot bypass itself, its children do |
| Limits | routers 1, in flight 2–3, reserve 1, queue 3, $60/day | |
| Linear | needs-info label `needs-info`, assign on start on, started state `started` | |
| Review | leave empty | auto-started sessions then get self-review + CI fixing + the PR bot (first profile) and `openPr: auto` |

Settings → **Docker** (see above), **Tools** (the two bridge entries), **Review** (bot profile), **Sessions** (ecosystem root = the folder that holds your service repos).

## 4. Bring-up checklist

1. `gh auth status`, `docker info`, `gcloud auth application-default print-access-token >/dev/null`, `echo $ARTUS_LINEAR_API_KEY | wc -c` (never print the key).
2. Start Artus from the environment that has the exports. Settings → Tools: both bridges `running` (Datadog: sign in once). Press **Test** on each.
3. Settings → Auto mode → **Test filters**: it lists what matches right now without queuing anything. Fix the problems list at the top until it is empty.
4. `shadow`: label one test ticket, wait one poll, read the verdict on the ticket board. Re-triage after editing the ticket.
5. `approve`: press **Post questions** on an incomplete ticket and **Start** on a complete one; check Linear (label, one comment, state, assignee) and the session (Docker,
   definition of done in the kickoff, the PR opened by Artus).
6. `auto` on a **test** project first. Label a new ticket and do not touch anything.

## 5. Things that surprised us in the live runs

- **Restarts interrupt running sessions** (they resume, but need a nudge); do not restart mid-run unless you have to.
- An **aggregate waiting at a prompt** looks like a stuck run — check the ticket board's session state before assuming a failure.
- **Idle sessions hold a slot** until they park (30 min by default); a queue "waiting for a free session slot" usually just needs time or a higher `ARTUS_MAX_SESSIONS`.
- A session that opened a PR is not counted against `maxInFlight`; one that stalls before the PR is — close stale ones.
- `cve` / vulnerability checks that fail on a PR are **report-only** for the loop: it never tries to "fix" them with code.
- A PR bot that never reviews ends the bot stage as `awaiting_user` after its timeout: check the bot's trigger and login in the profile.
- Results of data tools are capped (about 16 KB): the usage notes tell the model to narrow queries, and a failed or cut-off check is reported as incomplete, never as "no data".
