package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.review.ReviewRoundRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import de.pamir.agentic.ui.config.AppProperties;
import de.pamir.agentic.ui.config.SettingsService;
import de.pamir.agentic.ui.git.GitCommandRunner;
import de.pamir.agentic.ui.integration.CodegraphService;
import de.pamir.agentic.ui.integration.GraphifyService;
import de.pamir.agentic.ui.git.GitWorktreeService;
import de.pamir.agentic.ui.discovery.ServiceDiscoveryRequested;
import de.pamir.agentic.ui.journal.EventJournal;
import de.pamir.agentic.ui.journal.JournalPublisher;
import de.pamir.agentic.ui.memory.ReflectionRequested;
import de.pamir.agentic.ui.process.SidecarManager;
import de.pamir.agentic.ui.provision.AssetProvisioningService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class SessionService {

	private static final Logger log = LoggerFactory.getLogger(SessionService.class);

	/** {@code session.crash_reason}: the startup sweep found the session live — nothing failed in the session itself. */
	public static final String CRASH_BACKEND_RESTART = "backend_restart";

	private final AppProperties props;
	private final SettingsService settings;
	private final SessionRepository sessions;
	private final GitWorktreeService worktrees;
	private final GitCommandRunner git;
	private final AssetProvisioningService assets;
	private final SidecarManager sidecars;
	private final EventJournal journal;
	private final JournalPublisher journalPublisher;
	private final ObjectMapper mapper;
	private final ApplicationEventPublisher events;
	private final SessionConfigFactory configFactory;
	private final SystemSessionService systemSessionService;
	private final AutoTitleService autoTitleService;
	private final ProviderCatalog catalog;
	/** Graph build lifecycle for {@code codeIntel == "graphify"} sessions (docs/plan/phase-13-graphify.md Step 3); null in unit tests. */
	private final GraphifyService graphify;
	/** Index-at-create for {@code codeIntel == "codegraph"} sessions (docs/plan/phase-14-codegraph.md Step 2); null in unit tests. */
	private final CodegraphService codegraph;
	private final Map<UUID, Object> locks = new ConcurrentHashMap<>();
	/** Requests each live session is blocked on (phase 18): lets the dashboard and Slack race for one decision safely. */
	private final PendingPermissions pendingPermissions = new PendingPermissions();

	public PendingPermissions pendingPermissions() {
		return pendingPermissions;
	}

	/** Guards the enforceSessionLimit()+insert critical section — see {@link #enforceSessionLimitAndInsert}. */
	private final Object sessionLimitLock = new Object();
	/** Sessions woken by {@link #compact} for being PARKED — the compact command fires once
	 * {@link #becomeIdleAndDrainQueue} sees the freshly-spawned sidecar report ready, ahead of
	 * any queued text turn. */
	private final Set<UUID> pendingCompactAfterWake = ConcurrentHashMap.newKeySet();
	/**
	 * Phase 27 H5: sessions whose current turn was stopped by the user or is a compaction. Its end is not the child
	 * "settling" — an aggregate must not nudge (and so restart) a child the user just stopped.
	 */
	private final Set<UUID> quietTurn = ConcurrentHashMap.newKeySet();
	/** Live provider background tasks per session, from the latest {@code background_tasks} event (phase 25). */
	private final Map<UUID, Integer> backgroundTaskCounts = new ConcurrentHashMap<>();
	/** Per child: the state its parent was last told about ({@code child_attention}), until the child's turn settles (phase 25). */
	private final Map<UUID, SessionState> childAttentionNoted = new ConcurrentHashMap<>();

	/** Phase 28; setter-injected so the many test constructions of this service stay unchanged. */
	private ReviewRoundRepository reviewRounds;
	/** Phase 28 track X: exports a group reviewer's snapshots; setter-injected like {@link #reviewRounds}. */
	private SnapshotMaterializer snapshots;

	@org.springframework.beans.factory.annotation.Autowired
	void setSnapshotMaterializer(SnapshotMaterializer snapshots) {
		this.snapshots = snapshots;
	}

	@org.springframework.beans.factory.annotation.Autowired
	void setReviewRounds(ReviewRoundRepository reviewRounds) {
		this.reviewRounds = reviewRounds;
	}

	public SessionService(AppProperties props, SettingsService settings, SessionRepository sessions,
						  GitWorktreeService worktrees, GitCommandRunner git,
						  AssetProvisioningService assets, SidecarManager sidecars, EventJournal journal,
						  JournalPublisher journalPublisher, ObjectMapper mapper,
						  ApplicationEventPublisher events,
						  SessionConfigFactory configFactory, SystemSessionService systemSessionService,
						  AutoTitleService autoTitleService, ProviderCatalog catalog, GraphifyService graphify,
						  CodegraphService codegraph) {
		this.props = props;
		this.settings = settings;
		this.sessions = sessions;
		this.worktrees = worktrees;
		this.git = git;
		this.assets = assets;
		this.sidecars = sidecars;
		this.journal = journal;
		this.journalPublisher = journalPublisher;
		this.mapper = mapper;
		this.events = events;
		this.configFactory = configFactory;
		this.systemSessionService = systemSessionService;
		this.autoTitleService = autoTitleService;
		this.catalog = catalog;
		this.graphify = graphify;
		this.codegraph = codegraph;
	}

	// ------------------------------------------------------------------ creation

	/**
	 * Options for {@link #create(CreateOptions)} — replaces a three-deep overload ladder that had
	 * grown one trailing optional param per phase (7.3's continuedFromId, 7.4's parentSessionId;
	 * see docs/plan/phase-9-production-hardening.md S4). The 8-arg constructor covers the common
	 * case (plain create, no continuation/parent link); {@link #withContinuedFrom}/{@link
	 * #withParent} attach those independently so callers that need one don't have to spell out
	 * the other as {@code null}.
	 */
	public record CreateOptions(String name, String branch, String baseBranch, String repoPath, UUID templateId,
								JsonNode overrides, Map<String, String> kickoffValues, boolean syncBaseBranch,
								UUID continuedFromId, UUID parentSessionId, String servicePath, String sessionType,
								String prUrl, UUID reviewOf, String snapshotSha, SnapshotSet snapshotSet) {

		public CreateOptions(String name, String branch, String baseBranch, String repoPath, UUID templateId,
							  JsonNode overrides, Map<String, String> kickoffValues, boolean syncBaseBranch) {
			this(name, branch, baseBranch, repoPath, templateId, overrides, kickoffValues, syncBaseBranch, null, null,
					null, null, null, null, null, null);
		}

		/** With an explicit continuation provenance link (7.3's "continue from" picker). */
		public CreateOptions withContinuedFrom(UUID continuedFromId) {
			return copy(o -> o.continuedFromId = continuedFromId);
		}

		/** With an explicit parent link (7.4's spawn_child_session tool). */
		public CreateOptions withParent(UUID parentSessionId) {
			return copy(o -> o.parentSessionId = parentSessionId);
		}

		/**
		 * With a service subfolder (docs/plan/phase-11-monorepo.md Step 3) — a folder inside {@code
		 * repoPath}'s git repo, or {@code repoPath} itself; {@link SessionConfigFactory#prepare}
		 * resolves {@code repoPath} from it when blank and validates it's a known service otherwise.
		 */
		public CreateOptions withServicePath(String servicePath) {
			return copy(o -> o.servicePath = servicePath);
		}

		/**
		 * Explicit session type from the create request (docs/plan/phase-15-review-sessions.md
		 * decision 6/7) — wins over a template's own {@code sessionType} config key in {@link
		 * SessionConfigFactory#prepare}; null resolves from the merged config, defaulting to
		 * {@code development}.
		 */
		public CreateOptions withSessionType(String sessionType) {
			return copy(o -> o.sessionType = sessionType);
		}

		/** Phase 28: a review loop's reviewer of {@code developerId} — a detached checkout of exactly {@code snapshotSha}. */
		public CreateOptions withReviewOf(UUID developerId, String snapshotSha) {
			return copy(o -> {
				o.reviewOf = developerId;
				o.snapshotSha = snapshotSha;
				o.snapshotSet = null;
			});
		}

		/** Phase 28 track X: a reviewer of a group (aggregate / 7.4 parent) — scratch dir with exports of {@code set}, no worktree. */
		public CreateOptions withSnapshotSet(UUID coordinatorId, SnapshotSet set) {
			return copy(o -> {
				o.reviewOf = coordinatorId;
				o.snapshotSha = null;
				o.snapshotSet = set;
			});
		}

		/**
		 * PR to attach at creation (proposal 1: PR-first review target picking) — {@code branch}/
		 * {@code baseBranch} are still derived by the caller (dialog) from the picked PR's head/base;
		 * this is only the URL to record once the review worktree exists.
		 */
		public CreateOptions withPrUrl(String prUrl) {
			return copy(o -> o.prUrl = prUrl);
		}

		/** Every {@code withX} is one change to a copy — a new field is added here and in the record header, not in each method. */
		private CreateOptions copy(java.util.function.Consumer<Fields> change) {
			Fields f = new Fields(this);
			change.accept(f);
			return new CreateOptions(f.name, f.branch, f.baseBranch, f.repoPath, f.templateId, f.overrides, f.kickoffValues, f.syncBaseBranch,
					f.continuedFromId, f.parentSessionId, f.servicePath, f.sessionType, f.prUrl, f.reviewOf, f.snapshotSha, f.snapshotSet);
		}

		/** The mutable working copy behind {@link #copy}. */
		private static final class Fields {
			String name, branch, baseBranch, repoPath, servicePath, sessionType, prUrl, snapshotSha;
			UUID templateId, continuedFromId, parentSessionId, reviewOf;
			JsonNode overrides;
			Map<String, String> kickoffValues;
			boolean syncBaseBranch;
			SnapshotSet snapshotSet;

			Fields(CreateOptions o) {
				name = o.name;
				branch = o.branch;
				baseBranch = o.baseBranch;
				repoPath = o.repoPath;
				templateId = o.templateId;
				overrides = o.overrides;
				kickoffValues = o.kickoffValues;
				syncBaseBranch = o.syncBaseBranch;
				continuedFromId = o.continuedFromId;
				parentSessionId = o.parentSessionId;
				servicePath = o.servicePath;
				sessionType = o.sessionType;
				prUrl = o.prUrl;
				reviewOf = o.reviewOf;
				snapshotSha = o.snapshotSha;
				snapshotSet = o.snapshotSet;
			}
		}
	}

	public SessionEntity create(CreateOptions options) {
		UUID id = UUID.randomUUID();
		Path worktree = Path.of(props.worktreeRoot()).resolve(id.toString());
		SessionConfigFactory.Prepared prepared = configFactory.prepare(id, worktree, options);
		SessionEntity entity = prepared.entity();
		enforceSessionLimitAndInsert(entity);
		if (startsHidden(entity)) {
			setHidden(id, true); // journaled, so open tabs drop the window; the sidebar's "Hidden" section still lists it
		}
		record(id, "state_changed", mapper.createObjectNode().put("state", "CREATING"));
		for (String warning : prepared.warnings()) {
			record(id, "warning", mapper.createObjectNode().put("message", warning));
		}

		try {
			transition(id, SessionState.PROVISIONING);
			if (options.syncBaseBranch() && !entity.scratchOnly()) {
				worktrees.syncBaseBranch(Path.of(entity.repoPath()), options.baseBranch());
			}
			if (entity.scratchOnly()) {
				// phase 27 track B: no checkout — the "worktree" is just a scratch dir for the aggregate's own notes
				try {
					Files.createDirectories(worktree);
				} catch (IOException e) {
					throw new IllegalStateException("cannot create the scratch dir " + worktree + ": " + e.getMessage(), e);
				}
				if (entity.snapshotSet()) {
					// phase 28 track X: exports of exact commits + the backend-computed diffs, no .git anywhere
					snapshots.materialize(options.snapshotSet(), worktree);
				}
			} else if (entity.reviewOf() != null) {
				// phase 28: a loop reviewer — a detached checkout of the developer's exact committed HEAD (local ref, no fetch)
				worktrees.createSnapshotWorktree(Path.of(entity.repoPath()), worktree, options.snapshotSha());
			} else if ("review".equals(entity.sessionType())) {
				// proposal 5: a detached checkout of the reviewed branch's tip — sidesteps "already
				// checked out elsewhere" (the likely reviewer scenario: a live dev session owns the
				// branch) and makes "the branch ref is never moved" structural, not just promised.
				worktrees.createReviewWorktree(Path.of(entity.repoPath()), worktree, options.branch());
				if (options.prUrl() != null && !options.prUrl().isBlank()) {
					String headSha = git.runOrThrow(worktree, "rev-parse", "HEAD").stdout();
					sessions.attachPr(id, options.prUrl(), headSha);
				}
			} else {
				worktrees.createWorktree(Path.of(entity.repoPath()), worktree, options.branch(), options.baseBranch());
			}
			// decision A (docs/plan/phase-11-monorepo.md Step 0): assets materialize at the service
			// cwd, which equals the worktree root for a polyrepo session (servicePath == repoPath) —
			// byte-identical to before this phase for every existing session.
			Path assetsRoot = Path.of(entity.cwdPath());
			if (!entity.scratchOnly()) {
				excludeProvisionedAssets(worktree, assetsRoot); // writes into the checkout's git info/exclude
			}
			for (var warning : assets.provision(assetsRoot, entity.skillSources(), entity.agentSources())) {
				record(id, "warning", mapper.createObjectNode().put("message", warning.message()));
			}
			// phase-14 decision 2: codegraph indexes synchronously, right here — before the MCP
			// config (with its codegraph entry) is written, so the server never starts pointed at a
			// directory that isn't indexed yet. Unlike graphify's fire-and-forget build below, this
			// blocks; failure/timeout never throws (SessionEntity stays usable, chip goes --red).
			if (codegraph != null) {
				codegraph.index(entity);
			}
			writeMcpConfig(entity);
			// decision 2: the graph builds in the background from here on — the session is usable
			// immediately, its MCP server tolerates the graph appearing later (Step 0)
			if (graphify != null) {
				graphify.build(entity);
			}

			transition(id, SessionState.STARTING);
			SessionEntity persisted = sessions.get(id);
			spawn(persisted, false);
		} catch (RuntimeException e) {
			record(id, "error", mapper.createObjectNode().put("message", e.getMessage()).put("fatal", true));
			transition(id, SessionState.FAILED);
			throw e;
		}
		if (entity.kickoffPrompt() != null && !entity.kickoffPrompt().isBlank()) {
			sessions.enqueue(id, entity.kickoffPrompt());
			recordQueue(id);
		}
		return sessions.get(id);
	}

	public SessionEntity resume(UUID id) {
		synchronized (lock(id)) {
			SessionEntity session = sessions.get(id);
			if (session.state() != SessionState.CRASHED) {
				throw new IllegalStateException("session is " + session.state() + ", only CRASHED sessions can be resumed");
			}
			// no providerSessionId means the sidecar crashed before its first turn (no conversation
			// to resume yet) — buildArgs omits --resume in that case and spawns fresh, which is correct
			enforceSessionLimit(session.kind());
			transition(id, SessionState.STARTING);
			spawn(session, true);
			if (graphify != null) {
				graphify.ensureBuilt(session);
			}
			if (codegraph != null) {
				codegraph.ensureIndexed(session);
			}
			return sessions.get(id);
		}
	}

	// ------------------------------------------------------------------ inbound commands

	public void sendUserMessage(UUID id, String text) {
		synchronized (lock(id)) {
			SessionEntity session = sessions.get(id);
			SessionState state = session.state();
			if (state == SessionState.IDLE && sidecars.hasLiveHandle(id)) {
				requireBudget(session);
				dispatch(id, text);
			} else if (state == SessionState.PARKED) {
				requireBudget(session);
				sessions.enqueue(id, text);
				recordQueue(id);
				wake(session);
			} else if (state == SessionState.CREATING || state == SessionState.PROVISIONING
					|| state == SessionState.STARTING || state == SessionState.RUNNING
					|| state == SessionState.WAITING_INPUT) {
				sessions.enqueue(id, text);
				recordQueue(id);
			} else {
				throw new IllegalStateException("session is " + state + " and does not accept messages");
			}
		}
	}

	/**
	 * Phase 28: replace a development session's {@code review} block. Only before the loop has a round — after that the
	 * block is what the running loop was approved with. {@code null} switches the loop off.
	 */
	public SessionEntity updateReviewConfig(UUID id, JsonNode review) {
		SessionEntity session = sessions.get(id);
		if (!SessionEntity.SESSION_TYPE_DEVELOPMENT.equals(session.sessionType()) || session.reviewOf() != null) {
			throw new IllegalArgumentException("only a development session has a review loop");
		}
		if (reviewRounds.anyRound(id)) {
			throw new IllegalStateException("the review loop has already started — its configuration is fixed");
		}
		JsonNode normalized = configFactory.validateReviewUpdate(session, review);
		sessions.updateReviewConfig(id, normalized);
		record(id, "review_config_updated", mapper.createObjectNode().set("review", normalized == null ? mapper.nullNode() : normalized));
		return sessions.get(id);
	}

	/** For the loop's own "Request review now": stores a block that was already validated by the settings service. */
	void updateReviewConfigUnchecked(UUID id, JsonNode review) {
		JsonNode normalized = configFactory.validateReviewUpdate(sessions.get(id), review);
		sessions.updateReviewConfig(id, normalized);
		record(id, "review_config_updated", mapper.createObjectNode().set("review", normalized == null ? mapper.nullNode() : normalized));
	}

	public void updateCostBudget(UUID id, BigDecimal budget) {
		sessions.get(id);
		sessions.updateCostBudget(id, budget);
		record(id, "budget_updated", mapper.createObjectNode()
				.put("costBudgetUsd", budget == null ? null : budget.toPlainString()));
		// messages held while the budget was exhausted (an aggregate's update, H4) are delivered now. An aggregate's budget
		// covers its whole tree, so its children's held messages go too.
		releaseHeld(id);
		for (SessionEntity child : sessions.findByParent(id)) {
			releaseHeld(child.id());
		}
	}

	/** Delivers what waits in an IDLE/PARKED session's queue once its budget allows it again. Best effort. */
	private void releaseHeld(UUID id) {
		try {
			synchronized (lock(id)) {
				SessionEntity session = sessions.get(id);
				if (sessions.queued(id).isEmpty() || budgetExhausted(session)) {
					return;
				}
				if (session.state() == SessionState.IDLE && sidecars.hasLiveHandle(id)) {
					drainQueue(id);
				} else if (session.state() == SessionState.PARKED) {
					wake(session); // drains once it reports ready
				}
			}
		} catch (RuntimeException e) {
			log.warn("session {}: could not deliver held messages after a budget change: {}", id, e.getMessage());
		}
	}

	/**
	 * Phase 27 H4: a backend-generated message (an aggregate's update) that must not be lost. Delivered like {@link
	 * #sendUserMessage} when the session can take it; when it cannot take a turn right now — interrupted or crashed (it
	 * drains on resume), budget exhausted (drains when raised), no live sidecar — it is held in the persisted queue.
	 *
	 * @return true when delivered or queued behind running work, false when held
	 * @throws IllegalStateException for a closed/closing/failed session: nobody is left to read it
	 */
	public boolean deliverOrHold(UUID id, String text) {
		synchronized (lock(id)) {
			SessionEntity session = sessions.get(id);
			SessionState state = session.state();
			if (state == SessionState.CLOSED || state == SessionState.CLOSING || state == SessionState.FAILED) {
				throw new IllegalStateException("session is " + state + " and does not accept messages");
			}
			boolean held = state == SessionState.CRASHED
					|| (state == SessionState.IDLE && !sidecars.hasLiveHandle(id))
					|| ((state == SessionState.IDLE || state == SessionState.PARKED) && budgetExhausted(session));
			if (!held) {
				try {
					sendUserMessage(id, text);
					return true;
				} catch (RuntimeException e) {
					// a PARKED wake that failed after queueing (the session is CRASHED now): queued, it drains on resume
					if (sessions.queued(id).stream().anyMatch(q -> text.equals(q.text()))) {
						return false;
					}
					throw e;
				}
			}
			sessions.enqueue(id, text);
			recordQueue(id);
			return false;
		}
	}

	public void rename(UUID id, String name) {
		sessions.get(id);
		sessions.updateName(id, name);
		record(id, "session_renamed", mapper.createObjectNode().put("name", name).put("auto", false));
	}

	public void updateReflectionEnabled(UUID id, boolean enabled) {
		sessions.get(id);
		sessions.updateReflectionEnabled(id, enabled);
		record(id, "reflection_setting_changed", mapper.createObjectNode().put("reflectionEnabled", enabled));
	}

	/** The dashboard's decision: always forwarded (as before), and it also settles the pending request. */
	public void respondPermission(UUID id, JsonNode command) {
		pendingPermissions.take(id, command.path("requestId").asText(""));
		deliverPermissionResponse(id, command);
	}

	/**
	 * A decision that must not double-send: delivered only if the request is still pending, in which
	 * case it is settled atomically. Returns false when it was already decided (by the dashboard, or
	 * by another Slack click) — the caller reports that instead of sending a second response.
	 */
	public boolean respondPermissionIfPending(UUID id, JsonNode command) {
		var taken = pendingPermissions.take(id, command.path("requestId").asText(""));
		if (taken.isEmpty()) {
			return false;
		}
		try {
			deliverPermissionResponse(id, command);
		} catch (RuntimeException e) {
			// not delivered (e.g. the sidecar just died): the request is still open, don't lose it
			pendingPermissions.add(id, taken.get().requestId(), taken.get().toolName(), taken.get().input());
			throw e;
		}
		return true;
	}

	/**
	 * Journals the decision as received (including who made it, for a Slack-originated one) but forwards
	 * the sidecar only the protocol fields — the audit fields are ours, not part of the adapter protocol.
	 */
	private void deliverPermissionResponse(UUID id, JsonNode command) {
		record(id, "permission_response", command);
		JsonNode forSidecar = command;
		if (command instanceof ObjectNode obj) {
			ObjectNode copy = obj.deepCopy();
			copy.remove("source");
			copy.remove("slackUser");
			forSidecar = copy;
		}
		sidecars.handle(id).send(forSidecar.toString());
		synchronized (lock(id)) {
			if (sessions.get(id).state() == SessionState.WAITING_INPUT) {
				transition(id, SessionState.RUNNING);
			}
		}
	}

	/** An aggregate child's one way to hand its work back; the backend answers it (Codex has no allowedTools), never a prompt for the user. */
	static final String REPORT_RESULT_TOOL = "mcp__memory__report_result";

	private boolean isAggregateChild(SessionEntity session) {
		return session.parentSessionId() != null && sessions.find(session.parentSessionId()).map(SessionEntity::isAggregate).orElse(false);
	}

	static final String PLAN_CHILDREN_TOOL = "mcp__memory__plan_children";

	private AutoPlanGate autoPlanGate;

	@org.springframework.beans.factory.annotation.Autowired(required = false)
	void setAutoPlanGate(AutoPlanGate gate) {
		this.autoPlanGate = gate;
	}

	/** What an unattended auto-mode session is told when it asks a person a question (found live: an aggregate sat at AskUserQuestion). */
	static final String UNATTENDED_NOTE = "Nobody can answer this: the session was started by Artus's auto mode and nobody is watching it. Do not ask — "
			+ "pick the most reasonable option yourself, write the assumption down in your result, and carry on. If you truly cannot go on without "
			+ "an answer, finish what you can and report the task as blocked, saying exactly what is missing.";

	/** A question to a person from a session auto mode started, while the mode is {@code auto}: declined at once with {@link #UNATTENDED_NOTE}. */
	private boolean autoDeclineQuestion(UUID id, JsonNode event) {
		if (autoPlanGate == null || !"AskUserQuestion".equals(event.path("toolName").asText("")) || !autoPlanGate.approves(id)) {
			return false;
		}
		try {
			boolean answered = respondPermissionIfPending(id, mapper.createObjectNode().put("type", "permission_response")
					.put("requestId", event.path("requestId").asText("")).put("behavior", "deny").put("message", UNATTENDED_NOTE).put("source", "auto"));
			if (answered) {
				record(id, "warning", mapper.createObjectNode().put("message", "declined a question to a person automatically — this session was started by auto mode"));
			}
			return answered;
		} catch (RuntimeException e) {
			log.warn("session {}: could not decline the question: {}", id, e.getMessage());
			return false;
		}
	}

	/**
	 * Phase 29 gate A (proposal 19): the plan of an aggregate that auto mode started is approved here, while the mode is {@code auto}. The tool
	 * still validates the plan itself ({@code AggregateService.validatePlan}) and hands its error to the aggregate when it is wrong, so an
	 * approved prompt never means an invalid plan runs. Journaled ({@code plan_auto_approved}, with the task list) and noted in its transcript.
	 */
	private boolean autoApprovePlan(UUID id, JsonNode event) {
		String tool = event.path("toolName").asText("");
		if (autoPlanGate == null) {
			return false;
		}
		SessionEntity session = sessions.find(id).orElse(null);
		if (session == null || !session.isAggregate()) {
			return false;
		}
		boolean plan = PLAN_CHILDREN_TOOL.equals(tool);
		if (plan ? !autoPlanGate.approves(id) : !autoPlanGate.approvesTool(id, tool)) {
			return false;
		}
		try {
			boolean answered = respondPermissionIfPending(id, mapper.createObjectNode().put("type", "permission_response")
					.put("requestId", event.path("requestId").asText("")).put("behavior", "allow").put("source", "auto"));
			if (answered && plan) {
				ObjectNode payload = mapper.createObjectNode();
				var tasks = payload.putArray("tasks");
				event.path("input").path("tasks").forEach(t -> tasks.addObject().put("key", t.path("key").asText(""))
						.put("servicePath", t.path("servicePath").asText("")).put("branch", t.path("branch").asText("")));
				record(id, "plan_auto_approved", payload);
			}
			return answered;
		} catch (RuntimeException e) {
			log.warn("session {}: could not auto-approve the plan: {}", id, e.getMessage());
			return false;
		}
	}

	/** The review loop's own tools: answered by the backend (phase 28 proposal 10a) — Codex has no allowedTools to pre-approve them. */
	static final String SUBMIT_TRIAGE_TOOL = "mcp__memory__submit_triage";
	static final java.util.Set<String> LOOP_TOOLS = java.util.Set.of("mcp__memory__request_review", "mcp__memory__submit_review",
			"mcp__memory__message_child", SUBMIT_TRIAGE_TOOL);

	/**
	 * Allows exactly the loop's own tools for a session that is part of a loop (a developer with a {@code review} config, or
	 * a loop reviewer); nothing else is ever auto-approved. Journaled like any decision, marked {@code source: "auto"}.
	 *
	 * @return true when the request was answered here
	 */
	private boolean autoApproveLoopTool(UUID id, JsonNode event) {
		String tool = event.path("toolName").asText("");
		if (!LOOP_TOOLS.contains(tool) && !REPORT_RESULT_TOOL.equals(tool)) {
			return false;
		}
		SessionEntity session = sessions.find(id).orElse(null);
		if (session == null) {
			return false;
		}
		boolean allowed = REPORT_RESULT_TOOL.equals(tool)
				? isAggregateChild(session)
				: SUBMIT_TRIAGE_TOOL.equals(tool) ? session.triage()
				: session.reviewOf() != null || session.reviewConfig() != null;
		if (!allowed) {
			return false;
		}
		try {
			return respondPermissionIfPending(id, mapper.createObjectNode().put("type", "permission_response")
					.put("requestId", event.path("requestId").asText("")).put("behavior", "allow").put("source", "auto"));
		} catch (RuntimeException e) {
			log.warn("session {}: could not auto-approve {}: {}", id, event.path("toolName").asText(), e.getMessage());
			return false;
		}
	}

	/** What a loop reviewer is told when it asks for anything outside its read-only toolset. */
	static final String REVIEWER_DENIAL = "Denied automatically: this is an unattended review-loop session and nobody is there to approve "
			+ "anything outside your read-only tools. Do not retry it or work around it — review by reading the code and the diff, then call "
			+ "submit_review.";

	/** What an auto-mode router is told when it asks for anything outside its read-only toolset (phase 29). */
	static final String ROUTER_DENIAL = "Denied automatically: this is an unattended triage session and nobody is there to approve "
			+ "anything outside your read-only tools. Do not retry it or work around it — judge the ticket by reading the code and "
			+ "querying with the tools you were given, then call submit_triage.";

	/**
	 * A review loop's reviewer is unattended (phase 28, found live: a reviewer asked to run {@code node -e …} and the whole loop sat at the
	 * prompt): whatever it asks approval for — anything outside its pre-approved read-only set (Claude) or outside the sandbox (Codex) —
	 * is denied at once with {@link #REVIEWER_DENIAL}, so it carries on by reading. Its own {@code submit_review} is approved before this
	 * ({@link #autoApproveLoopTool}). Journaled like any decision ({@code source: "auto"}) plus a note in its transcript.
	 *
	 * @return true when the request was answered here
	 */
	private boolean autoDenyForLoopReviewer(UUID id, JsonNode event) {
		SessionEntity session = sessions.find(id).orElse(null);
		if (session == null || (session.reviewOf() == null && !session.triage())) {
			return false;
		}
		try {
			boolean router = session.triage(); // phase 29: an auto-mode router is just as unattended and reads text strangers wrote
			boolean answered = respondPermissionIfPending(id, mapper.createObjectNode().put("type", "permission_response")
					.put("requestId", event.path("requestId").asText("")).put("behavior", "deny")
					.put("message", router ? ROUTER_DENIAL : REVIEWER_DENIAL).put("source", "auto"));
			if (answered) {
				record(id, "warning", mapper.createObjectNode().put("message", "denied " + event.path("toolName").asText("a tool")
						+ " automatically — " + (router ? "a triage router" : "a review-loop reviewer") + " only has its read-only tools"));
			}
			return answered;
		} catch (RuntimeException e) {
			log.warn("session {}: could not auto-deny {}: {}", id, event.path("toolName").asText(), e.getMessage());
			return false;
		}
	}

	/** Journals who asked for something done from outside the dashboard (Slack): an audit trail, not a state change. */
	public void recordExternalInput(UUID id, ObjectNode payload) {
		record(id, "slack_input", payload);
	}

	public void interrupt(UUID id) {
		record(id, "interrupt", mapper.createObjectNode());
		SessionState state = sessions.get(id).state();
		if (state == SessionState.RUNNING || state == SessionState.WAITING_INPUT) {
			quietTurn.add(id); // only a turn in flight ends because of this; an idle session would carry the mark to the next one
		}
		sidecars.handle(id).send("{\"type\":\"interrupt\"}");
	}

	public void setPermissionMode(UUID id, String mode) {
		if ("bypassPermissions".equals(mode) && sessions.get(id).isAggregate()) {
			throw new IllegalArgumentException("aggregate sessions cannot run in bypassPermissions mode");
		}
		sidecars.handle(id).send(mapper.createObjectNode()
				.put("type", "set_permission_mode").put("mode", mode).toString());
	}

	public void setModel(UUID id, String model) {
		sidecars.handle(id).send(mapper.createObjectNode()
				.put("type", "set_model").put("model", model).toString());
	}

	/** In-place context compaction (docs/plan/phase-12-linear-cache-serena-context.md decision
	 * 9): only meaningful for an idle sidecar, so this refuses outright rather than queuing
	 * behind in-flight work the way {@link #sendUserMessage} does. A PARKED session is woken
	 * first and the compact command fires once it reports ready ({@link #becomeIdleAndDrainQueue}). */
	public void compact(UUID id) {
		synchronized (lock(id)) {
			SessionEntity session = sessions.get(id);
			SessionState state = session.state();
			if (state == SessionState.IDLE && sidecars.hasLiveHandle(id)) {
				quietTurn.add(id);
				sidecars.handle(id).send(mapper.createObjectNode().put("type", "compact").toString());
			} else if (state == SessionState.PARKED) {
				pendingCompactAfterWake.add(id);
				wake(session);
			} else {
				throw new IllegalStateException("session is " + state + " and cannot be compacted right now");
			}
		}
	}

	public boolean deleteQueued(UUID id, long pos) {
		boolean removed = sessions.deleteQueued(id, pos);
		if (removed) {
			recordQueue(id);
		}
		return removed;
	}

	// ------------------------------------------------------------------ close

	public void close(UUID id, String dirtyMode, String commitMessage) {
		synchronized (lock(id)) {
			SessionEntity session = sessions.get(id);
			if (session.state() == SessionState.CLOSED) {
				return;
			}
			// A concurrent close holds this lock, so CLOSING seen here means an earlier close died
			// part-way (failed worktree removal, backend killed mid-close) — retry it instead of
			// leaving the session stuck: CLOSING rejects messages and nothing else ever resolves it.
			boolean retry = session.state() == SessionState.CLOSING;
			if ("system".equals(session.kind())) {
				if (!retry) {
					transition(id, SessionState.CLOSING);
				}
				sidecars.terminate(id);
				deleteRecursively(Path.of(session.worktreePath()));
				deleteGraph(id);
				sidecars.removeDockerFiles(session);
				transition(id, SessionState.CLOSED);
				releaseSessionState(id);
				return;
			}
			if (session.scratchOnly()) {
				// no worktree, nothing dirty to commit: stop the sidecar and drop the scratch dir (children stay open)
				if (!retry) {
					transition(id, SessionState.CLOSING);
				}
				sidecars.terminate(id);
				deleteRecursively(Path.of(session.worktreePath()));
				sidecars.removeDockerFiles(session); // H7: a Docker aggregate's home (Codex: a copy of auth.json)
				transition(id, SessionState.CLOSED);
				releaseSessionState(id);
				events.publishEvent(new SessionClosed(id, session.reviewOf())); // phase 28: the loop closes its reviewers / notices a lost one
				if (session.reflectionEnabled()) {
					events.publishEvent(new ReflectionRequested(id));
				}
				return;
			}
			Path worktree = Path.of(session.worktreePath());
			// a retry has already been through the dirty handling (commit/stash/discard runs before
			// removal), and the half-removed worktree may no longer be a git repo to ask
			List<String> dirty = retry ? List.of() : worktrees.dirtyFiles(worktree);
			if (!dirty.isEmpty() && (dirtyMode == null || dirtyMode.equals("fail"))) {
				throw new DirtyWorktreeException(dirty);
			}
			if ("commit".equals(dirtyMode) && "review".equals(session.sessionType())) {
				// proposal 10: a review session never commits — the reviewed branch ref is structurally
				// immovable (detached checkout), stash/discard stay available for scratch notes
				throw new IllegalStateException("review sessions cannot commit — use stash or discard");
			}
			if (!retry) {
				transition(id, SessionState.CLOSING);
			}
			sidecars.terminate(id);
			if (!dirty.isEmpty()) {
				switch (dirtyMode) {
					case "commit" -> worktrees.commitAll(worktree,
							commitMessage != null && !commitMessage.isBlank() ? commitMessage : "WIP from Artus session " + session.name());
					case "stash" -> worktrees.stashAll(worktree, "Artus close: " + session.name());
					case "discard" -> { /* worktree remove --force discards */ }
					default -> throw new IllegalArgumentException("unknown dirty mode: " + dirtyMode);
				}
			}
			worktrees.removeWorktree(Path.of(session.repoPath()), worktree);
			deleteGraph(id);
			sidecars.removeDockerFiles(session);
			transition(id, SessionState.CLOSED);
			releaseSessionState(id);
			publishChildEnded(session, "closed");
			events.publishEvent(new SessionClosed(id, session.reviewOf()));
			if (session.reflectionEnabled()) {
				events.publishEvent(new ReflectionRequested(id));
			}
			if (settings.current().serviceDiscoveryEnabled()) {
				events.publishEvent(new ServiceDiscoveryRequested(id, session.servicePath(), session.repoPath()));
			}
		}
	}

	/** A child left open by {@link #closeChildren}, and why. */
	public record KeptChild(String id, String name, String reason) {
	}

	/** What {@link #closeChildren} did: names of the children closed, and the ones that stay open. */
	public record ChildCloseResult(List<String> closed, List<KeptChild> kept) {
	}

	/**
	 * Phase 27 track B "close children too": closes every still-open child of an aggregate whose worktree is clean.
	 * A child with uncommitted changes (or any other problem) is left open and listed with the reason — closing here
	 * never commits, stashes or discards anything on the user's behalf. Meant to run <em>after</em> the aggregate itself
	 * is closed, so its scheduler cannot start another child meanwhile.
	 */
	public ChildCloseResult closeChildren(UUID aggregateId) {
		List<String> closed = new ArrayList<>();
		List<KeptChild> kept = new ArrayList<>();
		String aggregateName = sessions.find(aggregateId).map(SessionEntity::name).orElse("its aggregate");
		for (SessionEntity child : sessions.findByParent(aggregateId)) {
			if (child.state() == SessionState.CLOSED) {
				continue;
			}
			try {
				close(child.id(), "fail", null);
				closed.add(child.name());
			} catch (RuntimeException e) {
				String reason = e instanceof DirtyWorktreeException dirty
						? dirty.dirtyFiles().size() + " file(s) with uncommitted changes"
						: (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
				kept.add(new KeptChild(child.id().toString(), child.name(), reason));
				// The aggregate's widget is gone the moment it closes, so an answer in its dialog would never be seen:
				// say it where the user will act on it, in the kept child's own transcript.
				record(child.id(), "warning", mapper.createObjectNode().put("message", "The aggregate \"" + aggregateName
						+ "\" was closed, but this session stays open: " + reason + ". Commit, stash or discard, then close it."));
			}
		}
		return new ChildCloseResult(closed, kept);
	}

	/** Best-effort: a failed graph-dir removal is logged inside, never blocks a close. */
	private void deleteGraph(UUID id) {
		if (graphify != null) {
			graphify.delete(id);
		}
	}

	private static void deleteRecursively(Path dir) {
		if (!Files.exists(dir)) {
			return;
		}
		try (var stream = Files.walk(dir)) {
			stream.sorted(Comparator.reverseOrder()).forEach(p -> {
				try {
					Files.deleteIfExists(p);
				} catch (IOException ignored) {
					// best-effort cleanup
				}
			});
		} catch (IOException e) {
			log.warn("could not clean up scratch dir {}: {}", dir, e.getMessage());
		}
	}

	// ------------------------------------------------------------------ sidecar event handling

	// package-private (not private): unit-tested directly — pending-permission tracking, phase 18
	void onSidecarEvent(UUID id, JsonNode event) {
		String type = event.path("type").asText("unknown");
		// tracked before the event is journaled/published, so nothing that reacts to it (a Slack click)
		// can arrive ahead of the bookkeeping
		if ("permission_request".equals(type)) {
			pendingPermissions.add(id, event.path("requestId").asText(""), event.path("toolName").asText(""), event.get("input"));
		} else if ("turn_complete".equals(type)) {
			pendingPermissions.clear(id); // whatever was outstanding died with the turn (an interrupt denies them)
		}
		if ("turn_complete".equals(type) && event instanceof ObjectNode turnComplete) {
			applyEstimatedCost(id, turnComplete);
		} else if ("turn_usage".equals(type) && event instanceof ObjectNode turnUsage) {
			applyLiveEstimate(id, turnUsage);
		}
		record(id, type, event);
		switch (type) {
			case "ready" -> {
				// the adapter accepts input from here on; system_init only arrives with the first turn
				sessions.updateCapabilities(id, event.get("capabilities"));
				synchronized (lock(id)) {
					if (sessions.get(id).state() == SessionState.STARTING) {
						becomeIdleAndDrainQueue(id);
					}
				}
			}
			case "system_init" -> {
				sessions.updateProviderSessionId(id, event.path("providerSessionId").asText());
				sessions.updateModel(id, event.path("model").asText());
				// system_init opens every turn. Arriving while IDLE, nobody sent a message: the
				// provider started the turn itself, e.g. to read a finished background task's
				// result (phase 25 step 4) — so the session is running again. Claude only: the Codex
				// adapter sends system_init once per thread, right after `ready` (often after the session
				// already went IDLE), so there it opens no turn and would pin the session in RUNNING.
				synchronized (lock(id)) {
					SessionEntity current = sessions.get(id);
					if (current.state() == SessionState.IDLE && "claude".equals(current.provider())) {
						transition(id, SessionState.RUNNING);
					}
				}
			}
			case "permission_request" -> {
				if (!autoApprovePlan(id, event) && !autoDeclineQuestion(id, event) && !autoApproveLoopTool(id, event) && !autoDenyForLoopReviewer(id, event)) {
					transition(id, SessionState.WAITING_INPUT);
				}
			}
			case "permission_mode_changed" -> sessions.updatePermissionMode(id, event.path("mode").asText());
			case "models_available" -> events.publishEvent(new ModelsReported(sessions.get(id).provider(),
					ModelProbeService.parseModels(event.path("models"))));
			case "model_changed" -> sessions.updateModel(id, event.path("model").asText());
			case "context_usage" -> sessions.updateContextUsage(id, event.path("tokens").asInt(), event.path("window").asInt());
			case "assistant_message" -> systemSessionService.onAssistantMessage(id, event.get("content"));
			case "background_tasks" -> {
				int count = event.path("tasks").size();
				if (count > 0) {
					backgroundTaskCounts.put(id, count);
				} else {
					backgroundTaskCounts.remove(id);
				}
			}
			case "turn_complete" -> {
				// drain first: best-effort housekeeping below must never be able to block it
				synchronized (lock(id)) {
					becomeIdleAndDrainQueue(id);
				}
				try {
					journal.deleteDeltasBefore(id, journal.lastSeq(id));
					autoTitleService.maybeAutoTitle(id);
					if (graphify != null) {
						graphify.refreshAfterTurn(sessions.get(id)); // decision 8: coalesced, non-blocking
					}
				} catch (RuntimeException e) {
					log.warn("post-turn housekeeping failed for {}: {}", id, e.getMessage());
				}
				systemSessionService.completeTurn(id);
			}
			case "error" -> {
				if (event.path("fatal").asBoolean(false)) {
					systemSessionService.failTurn(id, new IllegalStateException(event.path("message").asText("system session error")));
				}
			}
			default -> { /* journaled above; no state effect */ }
		}
	}

	// package-private (not private): unit-tested directly — see docs/plan/phase-9-production-hardening.md T2
	void onSidecarExit(UUID id, int code, List<String> stderrTail, boolean shutdownRequested) {
		pendingPermissions.clear(id);
		quietTurn.remove(id); // the turn it marked died with the process
		backgroundTaskCounts.remove(id); // they died with the process
		synchronized (lock(id)) {
			SessionEntity session = sessions.find(id).orElse(null);
			if (session == null) {
				return;
			}
			SessionState state = session.state();
			if (state == SessionState.CLOSING || state == SessionState.CLOSED || state == SessionState.FAILED) {
				return;
			}
			if (shutdownRequested) {
				return; // expected exit; the close flow owns the state
			}
			ObjectNode payload = mapper.createObjectNode()
					.put("message", "sidecar exited unexpectedly with code " + code)
					.put("fatal", true);
			payload.set("stderrTail", mapper.valueToTree(stderrTail));
			record(id, "error", payload);
			transition(id, SessionState.CRASHED);
			publishChildEnded(session, "crashed");
			systemSessionService.failTurn(id, new IllegalStateException("system session crashed (exit " + code + ")"));
		}
	}

	// ------------------------------------------------------------------ internals

	/** Package-private: also called by {@link SystemSessionService#createSystemSession}. */
	void spawn(SessionEntity session, boolean resume) {
		if (resume) {
			// wake / resume reuse the file written at creation, whose bearer token is stale after any backend restart
			// (it rotates unless ARTUS_TOKEN is pinned): without this the session's memory/review/orchestration tools 401
			writeMcpConfig(session);
		}
		String extraSystemPrompt = configFactory.extraSystemPrompt(session);
		sidecars.spawn(session, mcpConfigPath(session.id()), resume, extraSystemPrompt,
				event -> onSidecarEvent(session.id(), event),
				(handle, code) -> onSidecarExit(session.id(), code, handle.stderrTail(), handle.isShutdownRequested()));
	}

	/**
	 * Sends to the sidecar before journaling "sent" — if the handle is dead or the write
	 * fails, nothing is recorded and the caller can safely leave the message queued for a
	 * retry, rather than showing a transcript entry that was never actually delivered.
	 */
	private void dispatch(UUID id, String text) {
		sidecars.handle(id).send(mapper.createObjectNode()
				.put("type", "user_message").put("text", text).toString());
		record(id, "user_message", mapper.createObjectNode().put("text", text));
		transition(id, SessionState.RUNNING);
	}

	// package-private (not private): unit-tested directly — see docs/plan/phase-9-production-hardening.md T2
	void becomeIdleAndDrainQueue(UUID id) {
		if (isTerminal(sessions.get(id).state())) {
			// A concurrent close()/crash may have already finalized this session while its
			// current turn was still in flight — close() blocks on sidecars.terminate() for
			// up to ~7s while the sidecar finishes that turn before honoring the shutdown, so
			// a "turn_complete" for an already-CLOSED (worktree deleted) or CRASHED session is
			// a real sequence, not a bug at the call site. Don't resurrect it back to IDLE out
			// from under the close/crash — the caller still gets its result via completeTurn().
			return;
		}
		transition(id, SessionState.IDLE);
		boolean quiet = quietTurn.remove(id); // the turn that just ended was a Stop or a compaction (H5)
		if (pendingCompactAfterWake.remove(id)) {
			quietTurn.add(id);
			sidecars.handle(id).send(mapper.createObjectNode().put("type", "compact").toString());
			return; // its own turn_complete re-enters here to drain anything queued behind it
		}
		SessionEntity session = sessions.get(id);
		if (budgetExhausted(session)) {
			if (!sessions.queued(id).isEmpty()) {
				record(id, "budget_exhausted", budgetPayload(session));
			}
			return; // queued messages stay queued until the budget is raised
		}
		if (!quiet && sessions.peekQueue(id).isEmpty()) {
			events.publishEvent(new TurnSettled(id)); // phase 28: the review loop chases / parks its sessions on this
		}
		if (session.parentSessionId() != null && !quiet && sessions.peekQueue(id).isEmpty()) {
			// phase 27 track B: a child whose turn ended with nothing queued — did it report? (Not after a Stop or a
			// compaction: the user stopped it on purpose, and a compaction is not the child's work ending.)
			events.publishEvent(new ChildTurnSettled(id, session.parentSessionId()));
		}
		drainQueue(id);
	}

	/** Sends the oldest queued message, if any. Caller holds the session lock and the session is IDLE with a live sidecar. */
	private void drainQueue(UUID id) {
		// peek (not pop): only removed from the queue once dispatch actually succeeds, so a
		// dead sidecar handle or transient send failure can't silently drop the message
		sessions.peekQueue(id).ifPresent(next -> {
			try {
				dispatch(id, next.text());
			} catch (RuntimeException e) {
				record(id, "error", mapper.createObjectNode()
						.put("message", "failed to send queued message, will retry: " + e.getMessage())
						.put("fatal", false));
				return;
			}
			sessions.deleteQueued(id, next.pos());
			recordQueue(id);
		});
	}

	private static boolean isTerminal(SessionState state) {
		return state == SessionState.CLOSING || state == SessionState.CLOSED
				|| state == SessionState.CRASHED || state == SessionState.FAILED;
	}

	/**
	 * A provider whose adapter declares {@code reportsCostUsd: false} (Codex today — see
	 * docs/plan/phase-5.13-codex-provider.md Decision 2, generalized in
	 * docs/plan/phase-10-review-followups.md R1) always reports {@code costUsd: 0} in its
	 * {@code turn_complete}; this rewrites the journaled event's costUsd in place from the raw
	 * {@code usage} token counts against that provider's Settings-editable price table
	 * ({@link SettingsService#pricingFor}), so the cost budget guard and usage dashboard don't
	 * need to know the number is estimated. No-op for a provider that reports its own cost.
	 */
	private void applyEstimatedCost(UUID id, ObjectNode turnComplete) {
		SessionEntity session = sessions.find(id).orElse(null);
		if (session == null || catalog.get(session.provider()).reportsCostUsd()) {
			return;
		}
		try {
			JsonNode pricing = mapper.readTree(settings.pricingFor(session.provider()));
			BigDecimal estimated = CodexCostEstimator.estimate(pricing, turnComplete.path("model").asText(""),
					turnComplete.path("usage"));
			turnComplete.put("costUsd", estimated);
		} catch (RuntimeException e) {
			log.warn("cost estimate failed for session {}: {}", id, e.getMessage());
		}
	}

	/**
	 * Prices a {@code turn_usage} event's per-model token counts into {@code estimatedCostUsd}
	 * (phase 25 step 3) — the live, mid-turn "~$" the widget shows until {@code turn_complete}
	 * brings the real figure. Best effort: a broken price table only loses the estimate.
	 */
	private void applyLiveEstimate(UUID id, ObjectNode turnUsage) {
		SessionEntity session = sessions.find(id).orElse(null);
		if (session == null) {
			return;
		}
		try {
			JsonNode pricing = mapper.readTree(settings.pricingFor(session.provider()));
			turnUsage.put("estimatedCostUsd", TokenCostEstimator.estimate(pricing, turnUsage.path("byModel")));
		} catch (RuntimeException e) {
			log.warn("live cost estimate failed for session {}: {}", id, e.getMessage());
		}
	}

	/**
	 * Whether the session's provider still runs background work (a backgrounded subagent or shell
	 * command) — idle parking must not kill it; the provider starts a turn of its own when it ends.
	 */
	public boolean hasBackgroundTasks(UUID id) {
		return backgroundTaskCounts.containsKey(id);
	}

	/**
	 * Phase 27 track B decision 9: an aggregate's budget covers the whole tree (its own turns plus every child's);
	 * children carry no budget of their own and are stopped by their aggregate's. Everyone else owns their budget.
	 */
	private SessionEntity budgetOwner(SessionEntity session) {
		if (session.reviewOf() != null) {
			// phase 28 decision 15: a loop's reviewer is paid from its developer's budget
			return sessions.find(session.reviewOf()).orElse(session);
		}
		if (session.parentSessionId() == null) {
			return session;
		}
		return sessions.find(session.parentSessionId()).filter(SessionEntity::isAggregate).orElse(session);
	}

	private java.math.BigDecimal spentUnder(SessionEntity owner) {
		java.math.BigDecimal spent = journal.costToDate(owner.id());
		if (owner.isAggregate()) {
			for (SessionEntity child : sessions.findByParent(owner.id())) {
				spent = spent.add(journal.costToDate(child.id()));
			}
		}
		for (SessionEntity reviewer : sessions.findReviewersOf(owner.id())) {
			spent = spent.add(journal.costToDate(reviewer.id()));
		}
		return spent;
	}

	private boolean budgetExhausted(SessionEntity session) {
		SessionEntity owner = budgetOwner(session);
		return owner.costBudgetUsd() != null && spentUnder(owner).compareTo(owner.costBudgetUsd()) >= 0;
	}

	/** Tells {@link AggregateService} a child stopped for good; no-op for a session that is not a child. */
	private void publishChildEnded(SessionEntity session, String how) {
		if (session.parentSessionId() != null) {
			events.publishEvent(new ChildSessionEnded(session.id(), session.parentSessionId(), how));
		}
	}

	private void requireBudget(SessionEntity session) {
		if (budgetExhausted(session)) {
			record(session.id(), "budget_exhausted", budgetPayload(session));
			SessionEntity owner = budgetOwner(session);
			throw new IllegalStateException("cost budget exhausted ($" + owner.costBudgetUsd()
					+ (owner.id().equals(session.id()) ? "" : " for the whole aggregate \"" + owner.name() + "\"")
					+ "); raise the budget to continue");
		}
	}

	private ObjectNode budgetPayload(SessionEntity session) {
		SessionEntity owner = budgetOwner(session);
		return mapper.createObjectNode()
				.put("costBudgetUsd", owner.costBudgetUsd().toPlainString())
				.put("costToDate", spentUnder(owner).toPlainString());
	}

	/** Package-private: also called by {@link SystemSessionService#createSystemSession} and {@link SessionHousekeeping}. */
	void transition(UUID id, SessionState state) {
		transition(id, state, null);
	}

	/**
	 * {@code crashReason} only means something with CRASHED: a benign cause the dashboard shows
	 * differently from a real crash ({@link #CRASH_BACKEND_RESTART}). Journaled as the event's
	 * {@code reason}, so open tabs follow without a re-fetch.
	 */
	void transition(UUID id, SessionState state, String crashReason) {
		if (state == SessionState.CLOSED) {
			sessions.markClosed(id);
		} else {
			sessions.updateState(id, state, crashReason);
		}
		if (state == SessionState.CRASHED && CRASH_BACKEND_RESTART.equals(crashReason)) {
			// phase 27 track B: an interrupted child is resumable, not failed — but its aggregate should hear about it
			sessions.find(id).ifPresent(s -> publishChildEnded(s, "interrupted"));
		}
		ObjectNode event = mapper.createObjectNode().put("state", state.name());
		if (state == SessionState.CRASHED && crashReason != null) {
			event.put("reason", crashReason);
		}
		record(id, "state_changed", event);
		if (state == SessionState.WAITING_INPUT || state == SessionState.CRASHED) {
			noteChildAttention(id, state);
			unhide(id); // it needs the user now — hidden would mean nobody sees it
		} else if (state != SessionState.RUNNING) {
			childAttentionNoted.remove(id); // RUNNING keeps it: several prompts in one turn are one stall
		}
	}

	/**
	 * A review-loop reviewer works on its own and reports through a tool: with several tickets in flight its window is noise, so
	 * it starts hidden (reachable from the sidebar's "Hidden" section). It comes back by itself when it needs the user — a crash,
	 * or an approval prompt ({@link #transition}) — and the developer shows "reviewer needs you".
	 */
	static boolean startsHidden(SessionEntity entity) {
		return entity.reviewOf() != null || entity.triage(); // a router is shown on the ticket board, not the dashboard
	}

	/**
	 * Phase 25: keep a session off the dashboard (or bring it back). Nothing else about it changes —
	 * it still runs, parks, resumes and mirrors to Slack. Journaled so open tabs follow.
	 */
	public void setHidden(UUID id, boolean hidden) {
		SessionEntity session = sessions.get(id);
		if (session.hidden() == hidden) {
			return;
		}
		sessions.updateHidden(id, hidden);
		record(id, "visibility_changed", mapper.createObjectNode().put("hidden", hidden));
	}

	/** Brings a hidden session back onto the dashboard; no-op when it is not hidden. */
	public void unhide(UUID id) {
		sessions.find(id).filter(SessionEntity::hidden).ifPresent(s -> setHidden(id, false));
	}

	/** Called by idle parking once a session is PARKED: the "Hide sessions when they park" setting (phase 25). */
	void onParked(UUID id) {
		if (settings.current().hideOnPark()) {
			sessions.find(id).filter(s -> "user".equals(s.kind())).ifPresent(s -> setHidden(id, true));
		}
	}

	/**
	 * A spawned child that stops for a human (an approval prompt) or dies leaves its parent waiting
	 * on a report that may never come — say so on the parent's transcript (phase 25). A note only:
	 * nothing is sent to the parent's model, the human decides what to do.
	 */
	private void noteChildAttention(UUID childId, SessionState state) {
		SessionEntity child = sessions.find(childId).orElse(null);
		if (child != null && child.reviewOf() != null) {
			// phase 28 (found live): a loop reviewer asking for an approval (e.g. to run the tests) stalls the whole loop and
			// looks like "reviewing" forever — tell its developer, once per stall
			if (childAttentionNoted.put(childId, state) != state) {
				record(child.reviewOf(), "review_attention", mapper.createObjectNode()
						.put("reviewerId", childId.toString()).put("reviewerName", child.name()).put("state", state.name()));
			}
			return;
		}
		if (child == null || child.parentSessionId() == null
				// once reported, the parent no longer waits on it — the human is now driving the child
				|| journal.hasEventType(childId, "child_reported")
				// one note per stall: a child asking for several approvals in one turn is one stall
				|| childAttentionNoted.put(childId, state) == state) {
			return;
		}
		record(child.parentSessionId(), "child_attention", mapper.createObjectNode()
				.put("childId", childId.toString()).put("childName", child.name()).put("state", state.name()));
	}

	/** Journal + fan out. The journal assigns seq; subscribers see exactly what replay will. */
	private void record(UUID id, String type, JsonNode payload) {
		journalPublisher.record(id, type, payload);
	}

	private void recordQueue(UUID id) {
		ObjectNode payload = mapper.createObjectNode();
		payload.set("queued", mapper.valueToTree(sessions.queued(id)));
		record(id, "queue_updated", payload);
	}

	/** Sessions with a live sidecar right now (phase 29: auto mode keeps {@code reserveSlots} of the cap free for interactive work). */
	public long liveSessionCount() {
		return sessions.countByStates(List.copyOf(SessionState.LIVE));
	}

	public int maxSessions() {
		return props.maxSessions();
	}

	/** Of these sessions, how many are still open and have no pull request yet (phase 29's in-flight cap on auto sessions). */
	public long countOpenWithoutPr(java.util.Collection<UUID> ids) {
		return ids.stream().map(sessions::find).flatMap(java.util.Optional::stream)
				.filter(s -> s.state() != SessionState.CLOSED && s.state() != SessionState.CLOSING && s.state() != SessionState.FAILED
						&& (s.prUrl() == null || s.prUrl().isBlank()))
				.count();
	}

	/** True when no further user session may start right now (phase 27: the aggregate scheduler queues instead of failing). */
	public boolean atSessionLimit() {
		return sessions.countByStates(List.copyOf(SessionState.LIVE)) >= props.maxSessions();
	}

	/**
	 * Package-private: also called (standalone, no insert to pair it with) by {@link #resume}.
	 * The singleton system session is exempt — it's a single, always-needed, backend-managed
	 * resource (ticket import, commit-message drafting, service discovery, ...), not a slot
	 * competing with user sessions. Without this, reviving it after a crash/restart throws "max
	 * concurrent sessions reached" outright whenever the user already has the configured number
	 * of regular sessions open — i.e. during completely normal use.
	 *
	 * @throws SessionLimitException at the cap
	 */
	void enforceSessionLimit(String kind) {
		if ("system".equals(kind)) {
			return;
		}
		long live = sessions.countByStates(List.copyOf(SessionState.LIVE));
		if (live >= props.maxSessions()) {
			throw new SessionLimitException(props.maxSessions());
		}
	}

	/**
	 * Package-private: also called by {@link SystemSessionService#createSystemSession}. Checking
	 * the live-session count and inserting the new row must be atomic — otherwise two concurrent
	 * creates (7.4's spawn_child_session fans a parent out into several) can both read a count
	 * under the limit and both insert, overshooting it (docs/plan/phase-9-production-hardening.md
	 * O1). The lock only spans the count query + insert, not the rest of provisioning.
	 */
	void enforceSessionLimitAndInsert(SessionEntity entity) {
		synchronized (sessionLimitLock) {
			enforceSessionLimit(entity.kind());
			sessions.insert(entity);
		}
	}

	/** Snapshots a session's effective config into a new session on a new branch. */
	public SessionEntity duplicate(UUID sourceId, String branch, String name, boolean syncBaseBranch) {
		SessionEntity source = sessions.get(sourceId);
		if ("system".equals(source.kind())) {
			throw new IllegalArgumentException("cannot duplicate a system session");
		}
		ObjectNode overrides = configFactory.configOverridesFrom(source);
		// a duplicate is the same kind of session: keep its provider (configOverridesFrom leaves it out because a quick
		// session follows the default provider) — without it a Codex duplicate became a Claude session with a Codex model
		overrides.put("provider", source.provider());
		String sessionName = name != null && !name.isBlank() ? name : branch;
		// sessionType is identity, not tunable config (proposal 7) — carried explicitly here rather
		// than through configOverridesFrom, same as name/branch/repo; a duplicate of a review session
		// reviews the same branch/PR again
		return create(new CreateOptions(sessionName, branch, source.baseBranch(), source.repoPath(), null, overrides,
				null, syncBaseBranch).withSessionType(source.sessionType()).withPrUrl(source.prUrl()));
	}

	/**
	 * The most recently created non-system session's effective config, as an overrides object
	 * shaped for {@link #create}. Backs the "quick session" create flow (ticket + service only,
	 * everything else copied from whatever was last set up) — an empty object if there is no
	 * prior session yet (a session created from it then just gets ordinary provider defaults).
	 */
	public JsonNode lastSessionConfig() {
		return sessions.findAll().stream()
				.filter(s -> !"system".equals(s.kind()) && s.reviewOf() == null && !s.triage()) // a reviewer / router never seeds a quick session
				.findFirst()
				.<JsonNode>map(configFactory::configOverridesFrom)
				.orElseGet(mapper::createObjectNode);
	}

	/**
	 * Skills/agents symlinks and MCP artifacts must not pollute git status. {@code assetsRoot} is
	 * where {@link AssetProvisioningService#provision} actually materializes them — the worktree
	 * root for a polyrepo session, or its service subfolder for a monorepo one — so the written
	 * lines are relative to it, not always the bare {@code .claude/skills/} of before this phase
	 * (which they still are whenever {@code assetsRoot == worktree}, i.e. every polyrepo session).
	 * The pid file always lives at the worktree root regardless (see {@link
	 * de.pamir.agentic.ui.process.SidecarManager#pidFile}), so that line is never prefixed.
	 *
	 * <p>Also unconditionally lists {@code .serena/} and {@code .codegraph/} (at the same {@code
	 * assetsRoot}-relative prefix — both tools' project/index root is that same cwd) even for a
	 * session that never enables either, matching this method's existing precedent of always
	 * listing tool-generated paths regardless of whether this particular session uses them:
	 * harmless when the path never exists. Confirmed live (docs/plan/phase-12-linear-cache-serena-
	 * context.md Track B manual test) that Serena's own {@code .serena/.gitignore} (written inside
	 * that directory) does NOT keep the directory itself out of {@code git status} — only entries
	 * *inside* it — so this repo-level exclude line is required, not optional polish; codegraph's
	 * own {@code .gitignore} inside {@code .codegraph/} has the same limitation (docs/plan/
	 * phase-14-codegraph.md posture 4). Graphify (the third {@code codeIntel} tool) needs no line:
	 * its graph lives outside the worktree entirely (docs/plan/phase-13-graphify.md decision 6).
	 */
	private void excludeProvisionedAssets(Path worktree, Path assetsRoot) {
		try {
			var result = git.run(worktree, "rev-parse", "--git-path", "info/exclude");
			if (result.ok()) {
				Path exclude = Path.of(result.stdout());
				if (!exclude.isAbsolute()) {
					exclude = worktree.resolve(result.stdout());
				}
				Files.createDirectories(exclude.getParent());
				String rel = worktree.relativize(assetsRoot).toString();
				String prefix = rel.isEmpty() ? "" : rel + "/";
				Files.writeString(exclude,
						"\n" + prefix + ".claude/skills/\n" + prefix + ".claude/agents/\n" + prefix + ".serena/\n"
								+ prefix + ".codegraph/\n.artus.pid\n",
						StandardOpenOption.CREATE, StandardOpenOption.APPEND);
			}
		} catch (IOException e) {
			log.warn("could not write per-worktree exclude: {}", e.getMessage());
		}
	}

	/** Package-private: also called by {@link SystemSessionService#createSystemSession}. */
	void writeMcpConfig(SessionEntity session) {
		if (session.mcpConfig() == null || session.mcpConfig().isNull()) {
			return;
		}
		try {
			Path file = mcpConfigPath(session.id());
			Files.createDirectories(file.getParent());
			// re-stamp the live backend token: the persisted one is stale after any backend restart
			Files.writeString(file, configFactory.expandSecrets(configFactory.refreshManagedMcp(session.mcpConfig())).toString());
		} catch (IOException e) {
			throw new IllegalStateException("failed to write mcp config: " + e.getMessage(), e);
		}
	}

	private Path mcpConfigPath(UUID id) {
		return Path.of(props.worktreeRoot()).resolve(".mcp").resolve(id + ".json");
	}

	/** Package-private: also used by {@link SessionHousekeeping}'s parking tick. */
	Object lock(UUID id) {
		return locks.computeIfAbsent(id, k -> new Object());
	}

	/**
	 * Drops the per-session bookkeeping ({@code locks} here, plus the journal's own in-memory
	 * state) once a session is CLOSED and will never be touched again — otherwise both maps grow
	 * unbounded over the process lifetime (docs/plan/phase-10-review-followups.md R4). Called
	 * from inside the {@code synchronized (lock(id))} block that just performed the final CLOSED
	 * transition; removing the map entry here is safe even though the current thread still holds
	 * that object's monitor until the block exits.
	 */
	private void releaseSessionState(UUID id) {
		quietTurn.remove(id);
		locks.remove(id);
		journal.release(id);
	}

	/**
	 * Package-private: called by {@link SystemSessionService} after each completed system turn
	 * (phase 19 — fresh conversation per task). Terminates outside {@link #lock} (the dying
	 * sidecar's final events need it), then clears the provider session id and parks under it —
	 * nothing from the old process can land after the clear. Skips a session that is closing or
	 * already finished.
	 */
	void recycleSystemSession(SessionEntity session) {
		UUID id = session.id();
		sidecars.terminate(id);
		synchronized (lock(id)) {
			SessionState state = sessions.get(id).state();
			if (state == SessionState.CLOSING || state == SessionState.CLOSED || state == SessionState.FAILED) {
				return;
			}
			sessions.updateProviderSessionId(id, null);
			transition(id, SessionState.PARKED);
		}
	}

	/** Package-private: test-only visibility into R4's lock-release bookkeeping. */
	boolean hasLock(UUID id) {
		return locks.containsKey(id);
	}

	// ------------------------------------------------------------------ parking

	/**
	 * Phase 28 decision 13: a session waiting on a review gives its slot back at once instead of idling for the park timeout.
	 * No-op unless it is IDLE with a live sidecar, nothing queued and no background work.
	 */
	void parkIfIdle(UUID id) {
		synchronized (lock(id)) {
			SessionEntity session = sessions.find(id).orElse(null);
			if (session == null || session.state() != SessionState.IDLE || !sidecars.hasLiveHandle(id)
					|| hasBackgroundTasks(id) || !sessions.queued(id).isEmpty()) {
				return;
			}
			log.info("parking session {} while it waits for a review", id);
			transition(id, SessionState.PARKED);
			sidecars.terminate(id); // no onParked(): the loop's own parking must not hide the session (the user's hide-on-park is for idleness)
		}
	}

	/** Package-private: also called by {@link SystemSessionService#getOrCreateSystemSession}. */
	void wake(SessionEntity session) {
		log.info("waking parked session {}", session.id());
		transition(session.id(), SessionState.STARTING);
		try {
			spawn(session, true);
		} catch (RuntimeException e) {
			record(session.id(), "error", mapper.createObjectNode()
					.put("message", "wake failed: " + e.getMessage()).put("fatal", true));
			transition(session.id(), SessionState.CRASHED);
			throw e;
		}
		if (graphify != null) {
			graphify.ensureBuilt(session); // decision 11: READY iff the graph survived, else rebuild
		}
		if (codegraph != null) {
			codegraph.ensureIndexed(session);
		}
	}
}
