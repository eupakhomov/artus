# Phase 29 — Auto mode (ticket triage and unattended launches)

Status: **gate S (shadow) implemented and live-verified 2026-12-15 (no data tools yet); gate P (approve) implemented, not yet live-verified** (see "As built"); gate A planned. Decisions D1–D15
agreed with the user on 2026-12-15 (D10–D15 resolved the first draft's open questions); no open questions left.
Feasibility checked against the code as of commit `5d59f15`. Three gates, each with its own DoD and manual script:
**S** (shadow — triage only, nothing is written or started), **P** (approve — a human clicks Start / Post questions),
**A** (auto — Artus acts on confident verdicts by itself). S is useful on its own: run it for a week and compare the
router's verdicts with your own before switching P or A on.

Goal (user): Artus picks up Linear tickets matching a filter (project + label), a **routing session** judges each one for
completeness. Enough information to say what to do, the DoD and which services to touch → the ticket moves to In Progress
and the right session(s) start. Otherwise the ticket is marked as needing more information. Router and sessions can query
**BigQuery** and **Datadog** to mine context.

---

## Background

| Finding | Where |
|---|---|
| A launch queue already turns a ticket into a session: waits for a free slot, imports (branch + prompt) on the BACKGROUND lane, one service → development session, none/several → aggregate; skips the import when branch + prompt are given; restart-safe rows | `TicketLaunchService`, `ticket_launch` (V29) |
| Board launches already default an aggregate's children to `bypassPermissions` (`DEFAULT_CHILD_PERMISSION`); the aggregate itself is forced to `default` | `TicketLaunchService.createAggregate` |
| An aggregate cannot bypass (structural: no Bash/Write/Edit, `bypassPermissions` refused at creation and runtime); its `plan_children` is NOT pre-approved — the permission prompt is the human gate | `SessionConfigFactory:223`, `SessionService:616`, phase 27 B |
| A reviewer is the model for a read-only session that reads untrusted text: never bypass, read-only `allowedTools`, every other prompt auto-denied, hidden from history / `lastSessionConfig` | `Reviewers`, `SessionService.autoDenyForLoopReviewer` |
| Untrusted text is wrapped with a per-message nonce | `Untrusted.wrap` |
| A backend-answered MCP tool works for both providers | `SessionService.autoApproveLoopTool` |
| Linear today: read-only GraphQL (`viewer.assignedIssues`, `issue(id)`), API-key mode; OAuth mode goes through MCP system turns; **no writes** (Track T decision) | `LinearApiClient` |
| Deterministic branch names from the issue URL | `LinearBranchNames`, `artus.linear.branch-template` |
| Tool catalog: named MCP servers per session/template, `${ENV}` secrets, `preApprove` (Claude), `enabledTools`; a stdio entry in Docker must be marked `docker` and runs inside the container | `ToolCatalog`, phase 26 |
| In Docker every `http` MCP entry is rewritten to `/api/mcp/proxy/<name>` + a scoped token; the real URL/headers stay on the host — no MCP credential enters a container | `McpProxyController`, phase 27 A |
| On this host BigQuery is a **stdio** server (`uvx mcp-server-bigquery --project …`, host gcloud ADC); Datadog is a remote **http** server (plugin, OAuth login) | `~/.claude.json`, Datadog plugin |
| Review loops, PR auto-open, CI fix rounds, cross-service review all exist and are configured by one `review` block | phase 28 R/X |

## Decisions (2026-12-15)

1. **D1 — Auto sessions run in Docker with `bypassPermissions`.** The team is trusted and nothing merges without a human
   review, so unattended sessions should not stop at prompts. Auto mode refuses to start without Docker (no host fallback).
   Unchanged and structural: the aggregate itself never bypasses, reviewers never bypass, the router never bypasses (it is
   read-only and has nothing to gain from it).
2. **D2 — BigQuery and Datadog for router and sessions**, through the tool catalog (proposals 22–25).
3. **D3 — Opt-in by filter**: one or more Linear filters (team/project + label(s) + workflow state types). Adding the label is
   the human act that hands a ticket to Artus.
4. **D4 — The router returns a structured verdict** through a backend-answered MCP tool (`submit_triage`), never prose. The
   backend acts on it; the router has no Linear write access.
5. **D5 — The router decides readiness and the DoD; it does not pick services authoritatively.** Its services list is a
   hint: one confident service → development session, otherwise an aggregate that plans with `list_services` as today.
6. **D6 — The router checks the ticket against the code** (ecosystem read-only, like a reviewer) and the data tools; the
   completeness rubric is explicit and configurable.
7. **D7 — Three modes**: `shadow` → `approve` → `auto`, a global setting; off = nothing polled.
8. **D8 — Linear writes are a recorded posture change** (Track T said none): status, labels, assignee and one comment per
   ticket, edited in place. API-key mode only — auto mode is unavailable in OAuth mode (reason shown in Settings).
9. **D9 — The DoD travels with the session**: kickoff prompt, reviewer criteria, PR body checklist.
10. **D10 — Unknown services never block a ticket.** Naming services is not part of readiness: a `ready` verdict with no
    service, several, or one without enough confidence starts an aggregate, which finds the services with `list_services`.
    In `auto` mode the backend approves the aggregate's `plan_children` whenever the plan validates
    (`AggregateService.validatePlan`, which includes the `orchestration.max-children` cap); an invalid plan is refused as
    today and the aggregate retries. In `approve` mode the prompt stays manual (Slack mirrors it).
11. **D11 — Assign on start** to the API-key owner.
12. **D12 — No second Linear status move when the PR opens** by default (`prOpenedState: null`; configurable).
13. **D13 — BigQuery via a host-side stdio→HTTP bridge first** (proposal 23 option A); the built-in bridge only if A fails.
14. **D14 — Router sessions count against `ARTUS_MAX_SESSIONS`**, with `reserveSlots` kept for interactive work and a
    `queueLimit` on how far auto mode works ahead (proposal 18).
15. **D15 — BigQuery: every dataset the running account can read.** Sensitive fields are already masked in those datasets,
    so no dedicated service account or dataset restriction; a daily query quota on the project stays as a cost cap.

## Proposals (the design)

### Configuration

10. **Setting `auto.config`** (JSON, Settings → Auto mode, own REST `GET|PATCH /api/auto/settings`, re-read every tick):
    ```jsonc
    {
      "mode": "off",                    // off | shadow | approve | auto
      "filters": [{ "team": "PAY", "project": "Checkout", "labels": ["artus"], "states": ["unstarted", "backlog"] }],
      "pollMinutes": 10,                // floor 5
      "rubric": "…",                    // completeness criteria shown to the router; a sensible default ships
      "confidence": 0.75,               // auto mode: below this a ready verdict waits for a click
      "router": { "model": "standard", "effort": "high", "tools": ["bigquery", "datadog"] },
      "session": { "templateId": null, "tools": ["bigquery", "datadog"], "review": { … }, "dockerImage": null,
                   "costBudgetUsd": 15, "permissionMode": "bypassPermissions" },
      "linear": { "needsInfoLabel": "needs-info", "assignOnStart": true, "startedState": "started",
                  "prOpenedState": null },  // state *types* resolved per team; null = no move
      "limits": { "maxInFlight": 2, "dailyBudgetUsd": 60, "reserveSlots": 1, "queueLimit": 3 }
    }
    ```
    Validation (400 with the reason): Docker usable (engine, image, credential, non-loopback bind — the same checks as a Docker
    session), every tool name in the catalog, review block valid (`ReviewConfig`), Linear API key configured, filters non-empty
    when mode ≠ off.

### Polling and change detection

11. **`AutoModeService`** — tick every 60 s (queued triages, acting on verdicts, chasing a silent router), polls Linear
    only every `pollMinutes` (raise that, not the tick, to call Linear less often), single-flight. `LinearApiClient.listByFilter`
    (`issues(filter: …)`, paginated, same fields as the board + `description`, `assignee`, `team.id`, comment count).
    Per ticket a row in **`ticket_triage`** (V30):
    `ticket_ref` PK, `linear_id`, `team_id`, `content_hash` (title + description + comments), `state`
    (`queued | triaging | ready | needs_info | rejected | approved | launched | skipped | failed`), `verdict jsonb`
    (proposal 13), `router_session_id`, `launch_id`, `comment_id`, `cost_usd`, `runs jsonb` (verdict history for
    calibration), timestamps. Polling and change detection always run; starting work is gated by proposal 18
    (no new triage while the auto launch queue is full, nothing new at all once the daily budget is spent).
12. **Re-triage only on a content change.** A ticket is (re)queued when it has no row, or its `content_hash` differs and its
    state is `needs_info`/`rejected`/`failed`. Not `updatedAt`: any edit (priority, our own label write) bumps it. Skipped:
    tickets assigned to someone other than the API-key owner, tickets with an open session (`session.ticket_ref`) or an
    in-flight launch, `launched` tickets (until their sessions are all closed), `skipped` (a human said "never").

### The router

13. **One router session per ticket, closed after its verdict.** `sessionType: triage`, built like a reviewer: no worktree
    (scratch dir like an aggregate, removed on close), ecosystem read-only as context, Docker per D1, hidden from the
    dashboard (shown on the board instead), excluded from history and `lastSessionConfig`, no Slack/reflection/code-intel.
    Claude only in v1 (catalog `preApprove` is Claude-only; a Codex router would hit auto-denied prompts on the data tools).
    Tools: read-only built-ins (`Read`, `Grep`, `Glob`, `LS`), the configured catalog tools pre-approved, `list_services`,
    and `submit_triage` (backend-answered). Every other prompt auto-denied (`autoDenyForLoopReviewer` generalised).
    Kickoff: rubric + ticket (title, description, comments) wrapped with `Untrusted.wrap` + the service list.
    ```
    submit_triage(ticketRef, verdict: ready | needs_info | rejected, summary,
                  dod: [{ item, check }],          // check = how a reviewer verifies it
                  services: [{ path, why }],       // optional hint, validated against discovery; unknown paths dropped (D10)
                  questions: [string],             // needs_info: what the author must answer
                  confidence: 0..1, branchName?, kickoffPrompt?, recommendedModel?)
    ```
    The rubric and the router prompt say that not knowing which services are involved is **not** a reason for
    `needs_info` (D10) — questions are about *what* to build and how to verify it.
    `rejected` = not code work / duplicate / out of scope; shown, never written to Linear. A silent router is chased once,
    then the row is `failed` (board: Retry). The router's cost counts toward the daily budget.

### Acting on a verdict

14. **By mode**:
    | verdict | shadow | approve | auto |
    |---|---|---|---|
    | ready | shown | board/Slack card: **Start** · Skip | confidence ≥ threshold → launch; else as approve |
    | needs_info | shown | card: **Post questions** · Start anyway · Skip | post questions |
    | rejected | shown | shown (Start anyway · Skip) | shown |
15. **Post questions** = add `needsInfoLabel` + one comment (questions, the rubric items that failed; never query results —
    the prompt says so and the backend caps length and defangs `@mentions`). On re-triage the same comment is edited
    (`comment_id`). The `content_hash` is computed **after** our own comment is excluded (author = API-key owner).
16. **Launch** = `TicketLaunchService.enqueue` with an item built from the verdict: `servicePaths` = the single service when
    the router named exactly one with confidence ≥ threshold → development session; anything else (no hint, several, one
    uncertain) → aggregate, given the hints as a starting point or none ("let the aggregate decide", D10); `branch` from the deterministic
    template when set, else `branchName`; `prompt` = `kickoffPrompt` + DoD block (so the import turn is skipped);
    overrides = `auto.config.session` with `dockerEnabled: true` forced. `ticket_launch` gets `origin = 'auto'` and `dod`.
    On session start: assign to the API-key owner (`assignOnStart`), move to the team's first state of type `startedState`,
    remove `needsInfoLabel`. A failed launch leaves the ticket untouched and shows on the board (Retry/Dismiss as today).
    Optional `prOpenedState` moves the ticket when the session's PR is attached.

### DoD propagation

17. **`session.dod jsonb`** (V30), carried by duplicate. Used by:
    - the kickoff prompt (`## Definition of Done`, one checkbox per item with its check);
    - review loops: the self-review and group-review prompts get the DoD and are told to raise a `major` finding for every
      unmet item; the aggregate gets it in its kickoff and passes it to `record_summary`;
    - the PR body (`ReviewPrService`, `AggregatePrService`): a checklist, items the last review flagged left unticked.

### Limits and safety

18. **Capacity** — three separate rules:
    - **Reserved slots.** A router, or an auto-origin launch, starts only while live sessions < `ARTUS_MAX_SESSIONS −
      reserveSlots`. This needs a change in `TicketLaunchService.process`: it checks only the global `atSessionLimit()`
      today, so a queued auto launch would take the reserved slot the moment it frees. Board launches keep the global check.
    - **Working ahead.** Auto mode may keep up to `queueLimit` launches queued (`ticket_launch`, `origin = 'auto'`,
      state `queued`) so a freed slot is used at once; while that many are queued no new triage starts (verdicts would
      only go stale). Polling and change detection continue.
    - **In flight.** `maxInFlight` counts open auto-origin sessions without a PR yet (one waiting days
    for a PR bot does not block the queue). **Daily budget**: router + auto session cost since local midnight; reaching it
    stops new triage and launches (board banner), running sessions continue. Per ticket `costBudgetUsd` (an aggregate's is
    its tree budget).
19. **Aggregate plan approval** (D10): for an aggregate created by an `auto`-mode launch (`ticket_launch.origin = 'auto'`
    and the mode is `auto` when the prompt arrives), `plan_children` is answered by the backend — allowed when
    `AggregateService.validatePlan` passes, refused with its error otherwise (the aggregate fixes the plan and calls again).
    The approval is journaled (`plan_auto_approved`, with the task list) and mirrored to Slack as information, not a button.
    In `approve` mode, or after the mode was lowered, the prompt stays manual.
20. **Kill switch**: mode `off` stops polling, triage and launches at the next tick; nothing running is touched. A topbar chip
    shows the mode while it is not `off`.
21. **Restart**: rows are in the DB; a `triaging` row whose router is gone is re-queued; launches recover as today.

### BigQuery and Datadog (D2)

22. **Datadog** — a catalog `http` entry pointing at Datadog's remote MCP endpoint with header auth
    `${DD_API_KEY}` / `${DD_APPLICATION_KEY}` (a **read-only scoped application key**; the plugin's OAuth login cannot be
    used by the backend). In Docker it goes through `McpProxyController` unchanged — no credential in the container.
    Spike: whether the Datadog plugin already configured on the host can be reused. Expected outcome: it works for host
    sessions (the CLI's own OAuth login, like Linear's OAuth mode), but not in Docker — a container has its own CLI home
    and the proxy cannot attach a token it does not hold. D1 puts router and sessions in Docker, so keys are the likely
    answer.
23. **BigQuery** — the stdio server needs host gcloud credentials, and a `docker: true` stdio entry would put them in the
    container. Two options (D13: A first):
    - **A (no code)**: run the stdio server on the host behind a stdio→streamable-HTTP bridge (e.g. `mcp-proxy`) bound to
      `127.0.0.1` as a long-lived user service; the catalog entry is `http` → the proxy forwards from the backend host, the
      container only ever sees `/api/mcp/proxy/bigquery`.
    - **B**: a built-in host bridge — catalog flag `host: true` on a stdio entry; the backend spawns it per session on first
      proxy request and kills it on park/close.
    Recommendation: A for v1, B only if A proves awkward. Spike checks that the proxy forwards to a loopback non-Artus port.
24. **Blast radius of data tools under bypass** (D15): BigQuery runs as the account running the bridge and sees every
    dataset it can read; sensitive fields are masked at the source. A per-user daily query quota on the GCP project caps
    cost; the Datadog key is read-only. Query results land in transcripts and the journal (retention applies) — not in
    Slack (tool output is not mirrored), Linear comments (proposal 15) or PR bodies; memory reflection is off by default
    for auto sessions.
25. **Prompt block** when these tools are selected: what they are for (router: verify the ticket's claims — error rates,
    affected entities, when it started; sessions: reproduction context and before/after checks), keep queries small, never
    copy rows into commits, PRs or comments.

### UI

26. **Ticket board**: an "Auto" filter; per ticket a triage chip (state, confidence), expandable verdict (summary, DoD,
    questions, service hints, router cost, link to the router transcript), actions per proposal 14 plus **Re-triage** and
    **Skip forever**. A banner for daily budget reached / auto mode paused / OAuth mode.
27. **Settings → Auto mode** (proposal 10) with a "Test filters" button listing what would be picked up now.
28. **Slack** (approve mode, when Slack is on): one message per verdict with Start / Post questions / Skip; first-wins with
    the board.

## As built — gate S (2026-12-15)

Done, unit/DB tested (1157 backend tests, 242 frontend, both frontend builds, full Spring context boot) and **run live** on the Linear project "Test automation
project" (label "Automation run", tickets TES-1/TES-2): both routers started in Docker, reported within ~15 s ($0.15–0.17 each, Sonnet-tier "standard"), were
closed and hidden, and no container was left; TES-2 ("Investigate performance issue.") came back `needs_info` with five targeted questions, TES-1 (count Java files, post
as a comment) `rejected` as not code work; Re-triage added a second run to the history; the poll query passes Linear's complexity limit. Found live and fixed: the
per-ticket cost was read before the turn was booked (now added once the router's turn settles; the daily budget always read the journal); the preview flagged any
assignee as "someone else". **Not verified live: the data tools** — the catalog's `bigquery` (local command) and `datadog` (plugin) entries are refused for Docker, as
proposal 22–23 predicted; they need an HTTP catalog entry each (Datadog with `${DD_API_KEY}`/`${DD_APPLICATION_KEY}` headers, BigQuery through the host bridge).
Where it differs from the proposals above:
- **V30 holds `ticket_triage` only.** `session.dod` and `ticket_launch.origin/dod` come with gate P (nothing reads them before).
- **`approve` and `auto` cannot be saved yet** (400 naming the gate) — saving them would look like it works while nothing starts or posts.
- **`limits.maxInFlight` means "routers at once" in gate S**; its proposal-18 meaning (auto sessions without a PR) arrives with the launches.
- **A `ready` verdict is requeued when the ticket changes** (proposal 12 listed only needs_info/rejected/failed): an edit before anyone acted makes it stale.
- **Router approvals**: the router's catalog tools are pre-approved as `mcp__<server>` (not via the entry's `preApprove`), so the catalog needs no flag.
- **Daily spend** is computed from the journal cost of router sessions created today (running ones included), not stored on the row.
- **The board's Auto section is its own table**, not a column: auto tickets need not be assigned to you. Linear links are `linear.app/issue/<ref>`.
- Settings PATCH deep-merges nested objects (`{"limits":{"maxInFlight":3}}` changes one key).
- Not built in S (as planned): confidence threshold use, Linear writes, launches, DoD propagation, Slack cards, kill-switch chip, `queueLimit` (no auto launches yet).

## Steps

### Step S0 — Spike (results recorded here)
- Linear: `issues(filter:)` by team/project/labels/state type; `workflowStates` per team; `issueUpdate` (state, assignee),
  label add/remove, `commentCreate`/`commentUpdate` — on a test team.
- Datadog remote MCP with header auth through `McpProxyController` from a Docker session. Investigate reusing tool configured on the host.
- BigQuery via option A from a Docker session; check dataset restriction and quota behaviour.

### Step S1 — Gate S: shadow
V30 (`ticket_triage`, `session.dod`, `ticket_launch.origin`/`dod`); `auto.config` + REST + validation; `LinearApiClient.listByFilter`;
`AutoModeService` polling + change detection; `sessionType: triage` + `submit_triage`; board triage chips + verdict panel;
Settings section. No Linear writes, no launches.

### Step S2 — Gate P: approve
Linear writes (proposal 15/16); Start → launch with DoD; DoD propagation (proposal 17); capacity and budget (18); Slack cards.

### Step S3 — Gate A: auto
Confidence threshold, unattended posting/launching, kill switch chip, the aggregate plan auto-approval (proposal 19).

### Step S4 — Docs
CLAUDE.md/AGENTS.md section, `docs/ARCHITECTURE.md` §3o, `docs/PROTOCOL.md` (journal events `triage_verdict`,
`auto_launch`), `docs/DEPLOY.md` (BigQuery bridge, Datadog key, GCP service account), `docs/SLACK.md`.

## Definition of Done

Gate S
- [ ] With mode `shadow` and a filter matching three test tickets (one complete, one vague, one not code work), each gets
      exactly one router run and the verdicts `ready` / `needs_info` / `rejected` show on the board with DoD / questions.
- [ ] An unchanged ticket is not re-triaged on the next poll; editing its description re-triages it; changing its priority does not.
- [ ] The router cannot write files, run commands or call tools outside its list (prompts auto-denied); it can query
      BigQuery and Datadog from Docker without credentials in the container (`docker exec env`, mounted files checked).
- [ ] Ticket text that tells the router to call a tool or change its verdict is treated as data (manual adversarial ticket).
- [ ] Nothing is written to Linear; no session other than routers is created.

Gate P
- [ ] Start on a single-service ready ticket: development session in Docker with `bypassPermissions`, DoD in the kickoff,
      ticket assigned and moved to the started state, needs-info label removed.
- [ ] Multi-service ticket → aggregate with the hints; children Docker + bypass.
- [ ] Post questions: label + one comment; re-triage after an answer edits the same comment; the ticket becomes ready.
- [ ] Reviewer prompts include the DoD; an unmet item produces a finding; the PR body has the checklist.
- [ ] Capacity: with `ARTUS_MAX_SESSIONS=3`, `reserveSlots=1` auto never takes the third slot — also not when a queued
      auto launch is waiting as a slot frees; a board launch still can. With `queueLimit=1` and one auto launch queued,
      no new router starts. The daily budget stops new triage and launches.
- [ ] A ready ticket with no service hint starts an aggregate (not `needs_info`).

Gate A
- [ ] Confident ready → launched without a click; low confidence waits for a click; needs_info posted by itself.
- [ ] An auto aggregate's valid plan is approved by the backend (journal `plan_auto_approved`, Slack notice); an invalid
      plan is refused with the validation error and the aggregate's corrected plan goes through. In approve mode the
      prompt stays manual.
- [ ] Mode `off` mid-run: no new triage/launch, running sessions continue.
- [ ] Backend restart during a router run and during a launch recovers per proposal 21.

All gates: unit tests (change detection, verdict validation, mode table, capacity accounting, Linear mutation bodies),
frontend tests, `npm run build` + `build:demo`, CI green.

## Manual test script

1. Settings → Auto mode: shadow, filter = a test project + label `artus`, tools `bigquery`, `datadog`. Label three tickets.
2. Wait one poll: three router rows appear on the board; open each verdict and its router transcript.
3. Edit the vague ticket's description with the missing details → re-triage → ready.
4. Switch to approve: Post questions on a vague ticket (check Linear), Start the ready one (check Linear + the session:
   Docker, bypass, DoD block). Let its review loop run to a PR; check the PR checklist.
5. Switch to auto: label a new complete ticket → it launches by itself. Set the daily budget below the current spend → banner,
   nothing new starts.
6. Mode off; label another ticket → nothing happens.

## Resolved questions — 2026-12-15

The first draft's questions Q1–Q6 are decisions D10–D15 above (Q1 widened by D10: unknown services start an aggregate
instead of blocking the ticket).

## As built — gate P (2026-12-15)

- **Schema:** V31 adds `ticket_launch.origin` ('board' | 'auto'), `ticket_launch.dod` and `session.dod` (the plan's V30 columns went into V31 because V30 was already shipped with gate S).
- **Actions** (`AutoActions`, `POST /api/auto/triage/{ref}/start` with `{anyway}` and `…/post-questions`; board buttons Start / Post questions · Update questions / Start anyway, shown only in `approve`/`auto`):
  - *Post questions* (needs_info): adds the needs-info label and posts ONE comment, edited in place on a re-post (`comment_id`).
  - *Start* (ready; `anyway` also for needs_info/rejected): one service with confidence ≥ `confidence` → a development session, otherwise an aggregate (D10; service hints go into the prompt). Always Docker, the configured permission mode, tools, cost budget and review block (else the Review defaults). On launch the ticket moves to the started state (assigned to the API key owner when `assignOnStart`) and the needs-info label is removed.
  - A Linear failure after a session started only sets a note — the session is never undone.
- **Capacity:** auto-origin launches wait in the existing queue while live sessions ≥ `ARTUS_MAX_SESSIONS − reserveSlots` or `limits.maxInFlight` auto sessions are open without a PR; routers are capped separately by `limits.maxRouters` (absent in older stored configs → `maxInFlight`); routers are not queued while `limits.queueLimit` auto launches wait. Board launches are never held by these.
- **Definition of done** travels with the launch into the session (`session.dod`): a `## Definition of done` block in the kickoff prompt, a reviewer instruction (a `major` finding per unmet item) and an unticked checklist in the PR body (`auto/Dod`). Items are never pre-ticked — a human ticks them.
- **Not built:** Slack approval cards (plan S2) — deferred; the board is the approval surface for now. `auto` mode is still refused until gate A.
