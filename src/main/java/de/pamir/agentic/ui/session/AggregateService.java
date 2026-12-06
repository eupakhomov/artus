package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.config.SettingsService;
import de.pamir.agentic.ui.git.GitOpsService;
import de.pamir.agentic.ui.review.ReviewConfig;
import de.pamir.agentic.ui.git.GitWorktreeService;
import de.pamir.agentic.ui.journal.EventJournal;
import de.pamir.agentic.ui.journal.EventJournal.JournalEvent;
import de.pamir.agentic.ui.journal.JournalPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * The backend side of aggregate sessions (docs/plan/phase-27-docker-and-aggregate-sessions.md track B): stores the
 * approved plan, starts child tasks when their dependencies are done, collects structured handovers and wakes the
 * aggregate when something needs its judgment (a task blocked/failed, or every task done). The scheduler lives here,
 * not in the model: an aggregate may park while its children work, and a backend restart loses nothing
 * ({@code aggregate_task} holds the state; {@link #tick} picks waiting tasks up again).
 */
@Service
public class AggregateService {

	private static final Logger log = LoggerFactory.getLogger(AggregateService.class);

	private static final Pattern KEY = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,39}");
	private static final Pattern BRANCH = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._/-]{0,119}");
	public static final Set<String> STATUSES = Set.of("done", "blocked", "failed");

	/**
	 * One task as proposed in {@code plan_children}. {@code supersedes} (S4, optional) names a failed/blocked task this one
	 * replaces — that task is dropped by the same approval.
	 */
	public record PlanTask(String key, String servicePath, String branch, String prompt, List<String> dependsOn,
						   boolean publishes, String model, String supersedes) {
		public PlanTask {
			dependsOn = dependsOn == null ? List.of() : List.copyOf(dependsOn);
			supersedes = supersedes == null || supersedes.isBlank() ? null : supersedes.strip();
		}

		public PlanTask(String key, String servicePath, String branch, String prompt, List<String> dependsOn,
						boolean publishes, String model) {
			this(key, servicePath, branch, prompt, dependsOn, publishes, model, null);
		}
	}

	/** The structured result a child reports (decision 5). */
	public record Handover(String status, String summary, List<String> artifacts, String contractChanges,
						   String openIssues, String testStatus) {
		public Handover {
			artifacts = artifacts == null ? List.of() : List.copyOf(artifacts);
		}
	}

	/**
	 * What {@link #validatePlan} decided: tasks to insert/replace, not-yet-started ones the new plan left out (deleted), and
	 * failed/blocked ones it takes out of the plan (key -> the task that supersedes it, or "" for a plain drop).
	 */
	record PlanDiff(List<PlanTask> upsert, List<String> dropWaiting, Map<String, String> dropStarted) {
		PlanDiff(List<PlanTask> upsert, List<String> dropWaiting) {
			this(upsert, dropWaiting, Map.of());
		}
	}

	private final AggregateTaskRepository tasks;
	private final SessionRepository sessions;
	private final SessionService sessionService;
	private final GitWorktreeService worktrees;
	private final SettingsService settings;
	private final JournalPublisher journal;
	private final ObjectMapper mapper;
	/** Null in unit tests built without it: the default cap applies. */
	private final OrchestrationSettingsService limits;
	/** Null in unit tests built without it: a silent child then gets a plain "never reported" handover. */
	private final HandoffService handoff;
	/** Publish chain (decision 5a). Null in tests built without them: a {@code publishes} task then simply completes. */
	private final GitOpsService gitOps;
	private final AggregatePrService prs;
	private java.util.function.Supplier<java.time.Instant> clock = java.time.Instant::now;
	/** How many times each running child settled (went idle) without reporting: 1st = nudge, 2nd = automatic handover. */
	private final Map<UUID, Integer> settles = new ConcurrentHashMap<>();
	/** Runs the slow automatic handover off the child's session lock; replaced by a direct call in unit tests. */
	private java.util.function.Consumer<Runnable> async = task -> de.pamir.agentic.ui.concurrent.FireAndForget.run(
			"aggregate-handover", log, "automatic handover failed", task);
	private final Map<UUID, Object> locks = new ConcurrentHashMap<>();
	/** Phase 28 track X: group reviews (contract / integration) and the children's PR-bot loops. Null in unit tests built without them. */
	private ReviewLoopService review;
	private GroupSnapshots groupSnapshots;
	/**
	 * Journal markers that make "the summary waits for the children's PR-bot / CI loops" survive a restart: {@code summary_deferred}
	 * (payload: the preface to send) is released by the first {@code summary_requested} after it.
	 */
	static final String SUMMARY_DEFERRED = "summary_deferred";
	static final String SUMMARY_REQUESTED = "summary_requested";
	/** Reads those markers back; null in unit tests built without it (then nothing is deferred across a restart). */
	private EventJournal journalStore;

	@org.springframework.beans.factory.annotation.Autowired
	void setReviews(ReviewLoopService review, GroupSnapshots groupSnapshots) {
		this.review = review;
		this.groupSnapshots = groupSnapshots;
	}

	@org.springframework.beans.factory.annotation.Autowired(required = false)
	void setJournalStore(EventJournal journalStore) {
		this.journalStore = journalStore;
	}

	/** Aggregates already woken for "everything is done" — cleared when the plan changes. */
	private final Set<UUID> summaryRequested = ConcurrentHashMap.newKeySet();

	public AggregateService(AggregateTaskRepository tasks, SessionRepository sessions, SessionService sessionService,
							GitWorktreeService worktrees, SettingsService settings, JournalPublisher journal,
							ObjectMapper mapper) {
		this(tasks, sessions, sessionService, worktrees, settings, journal, mapper, null);
	}

	public AggregateService(AggregateTaskRepository tasks, SessionRepository sessions, SessionService sessionService,
							GitWorktreeService worktrees, SettingsService settings, JournalPublisher journal,
							ObjectMapper mapper, OrchestrationSettingsService limits) {
		this(tasks, sessions, sessionService, worktrees, settings, journal, mapper, limits, null);
	}

	public AggregateService(AggregateTaskRepository tasks, SessionRepository sessions, SessionService sessionService,
							GitWorktreeService worktrees, SettingsService settings, JournalPublisher journal,
							ObjectMapper mapper, OrchestrationSettingsService limits, HandoffService handoff) {
		this(tasks, sessions, sessionService, worktrees, settings, journal, mapper, limits, handoff, null, null);
	}

	@org.springframework.beans.factory.annotation.Autowired
	public AggregateService(AggregateTaskRepository tasks, SessionRepository sessions, SessionService sessionService,
							GitWorktreeService worktrees, SettingsService settings, JournalPublisher journal,
							ObjectMapper mapper, OrchestrationSettingsService limits, HandoffService handoff,
							GitOpsService gitOps, AggregatePrService prs) {
		this.gitOps = gitOps;
		this.prs = prs;
		this.handoff = handoff;
		this.limits = limits;
		this.tasks = tasks;
		this.sessions = sessions;
		this.sessionService = sessionService;
		this.worktrees = worktrees;
		this.settings = settings;
		this.journal = journal;
		this.mapper = mapper;
	}

	// ------------------------------------------------------------------ plan

	/**
	 * Stores the (approved) plan and starts whatever is ready. The list is the complete desired plan: tasks that have
	 * not started are replaced or dropped, tasks that started stay as they are (and may be repeated unchanged).
	 */
	public List<AggregateTask> plan(UUID aggregateId, List<PlanTask> proposed) {
		return plan(aggregateId, proposed, List.of());
	}

	/** @param drop failed/blocked tasks to take out of the plan (S4) — approved together with the rest of the plan */
	public List<AggregateTask> plan(UUID aggregateId, List<PlanTask> proposed, List<String> drop) {
		SessionEntity aggregate = requireAggregate(aggregateId);
		synchronized (lock(aggregateId)) {
			List<AggregateTask> existing = tasks.findByAggregate(aggregateId);
			PlanDiff diff = validatePlan(proposed, drop, existing, limits == null ? OrchestrationSettingsService.DEFAULT_MAX_CHILDREN : limits.maxChildren());
			checkServices(aggregate, diff.upsert());
			checkBranchesOfDropped(diff, existing);
			diff.dropStarted().forEach((key, by) -> {
				ObjectNode patch = mapper.createObjectNode();
				if (by.isEmpty()) {
					patch.putNull("droppedBy");
				} else {
					patch.put("droppedBy", by);
				}
				if (tasks.markDropped(aggregateId, key, patch)) {
					publishTask(aggregateId, key, AggregateTask.DROPPED, null,
							by.isEmpty() ? "dropped from the plan" : "superseded by task \"" + by + "\"");
				}
			});
			for (PlanTask t : diff.upsert()) {
				tasks.upsertWaiting(new AggregateTask(aggregateId, t.key(), t.servicePath(), t.branch(), t.prompt(),
						t.dependsOn(), t.publishes(), t.model(), AggregateTask.WAITING, null, null));
			}
			diff.dropWaiting().forEach(key -> tasks.deleteWaiting(aggregateId, key));
			summaryRequested.remove(aggregateId);
			ObjectNode payload = mapper.createObjectNode();
			payload.set("tasks", mapper.valueToTree(tasks.findByAggregate(aggregateId).stream().map(this::view).toList()));
			journal.record(aggregateId, "aggregate_plan", payload);
		}
		schedule(aggregateId);
		return tasks.findByAggregate(aggregateId);
	}

	/**
	 * Pure plan validation (unit-tested): keys, branches, dependencies (known, no cycles), the cap, and that an
	 * amendment never rewrites a task that already started.
	 */
	static PlanDiff validatePlan(List<PlanTask> proposed, List<AggregateTask> existing, int maxTasks) {
		return validatePlan(proposed, List.of(), existing, maxTasks);
	}

	static PlanDiff validatePlan(List<PlanTask> proposed, List<String> drop, List<AggregateTask> existing, int maxTasks) {
		if (proposed == null || proposed.isEmpty()) {
			throw new IllegalArgumentException("the plan has no tasks");
		}
		Map<String, AggregateTask> existingByKey = new LinkedHashMap<>();
		existing.forEach(t -> existingByKey.put(t.key(), t));
		Map<String, PlanTask> byKey = new LinkedHashMap<>();
		for (PlanTask t : proposed) {
			if (t.key() == null || !KEY.matcher(t.key()).matches()) {
				throw new IllegalArgumentException("task key '" + t.key() + "' must be 1-40 letters, digits, '-' or '_'");
			}
			if (byKey.put(t.key(), t) != null) {
				throw new IllegalArgumentException("duplicate task key '" + t.key() + "'");
			}
			if (t.servicePath() == null || t.servicePath().isBlank()) {
				throw new IllegalArgumentException("task '" + t.key() + "': servicePath is required");
			}
			if (t.branch() == null || !BRANCH.matcher(t.branch()).matches() || t.branch().contains("..")
					|| t.branch().endsWith("/") || t.branch().endsWith(".lock")) {
				throw new IllegalArgumentException("task '" + t.key() + "': '" + t.branch() + "' is not a valid branch name");
			}
			if (t.prompt() == null || t.prompt().isBlank()) {
				throw new IllegalArgumentException("task '" + t.key() + "': prompt is required");
			}
		}
		// S4: started tasks leaving the plan — an explicit drop, or one a proposed task supersedes
		Map<String, AggregateTask> existingByKeyAll = new LinkedHashMap<>();
		existing.forEach(t -> existingByKeyAll.put(t.key(), t));
		Map<String, String> dropStarted = new LinkedHashMap<>();
		for (String key : drop == null ? List.<String>of() : drop) {
			dropStarted.put(requireDroppable(key, existingByKeyAll, byKey, "drop"), "");
		}
		for (PlanTask t : proposed) {
			if (t.supersedes() != null) {
				if (t.supersedes().equals(t.key())) {
					throw new IllegalArgumentException("task '" + t.key() + "' cannot supersede itself — give the replacement a new key");
				}
				String old = dropStarted.put(requireDroppable(t.supersedes(), existingByKeyAll, byKey, "supersede"), t.key());
				if (old != null && !old.isEmpty()) {
					throw new IllegalArgumentException("task '" + t.supersedes() + "' is superseded twice (by '" + old + "' and '" + t.key() + "')");
				}
			}
		}
		// the complete graph after this plan: every proposed task, plus started ones the proposal did not repeat
		Map<String, List<String>> deps = new LinkedHashMap<>();
		Map<String, String> serviceBranch = new LinkedHashMap<>();
		Set<String> gone = new LinkedHashSet<>(dropStarted.keySet()); // dropped now or earlier: not part of the graph
		List<String> dropWaiting = new ArrayList<>();
		for (AggregateTask old : existing) {
			PlanTask again = byKey.get(old.key());
			if (AggregateTask.DROPPED.equals(old.state())) {
				if (again != null) {
					throw new IllegalArgumentException("task '" + old.key() + "' was dropped — give its replacement a new key");
				}
				gone.add(old.key());
			} else if (dropStarted.containsKey(old.key())) {
				// leaving the plan with this approval
			} else if (old.started()) {
				if (again != null && (!again.servicePath().equals(old.servicePath()) || !again.branch().equals(old.branch())
						|| !again.dependsOn().equals(old.dependsOn()) || again.supersedes() != null)) {
					throw new IllegalArgumentException("task '" + old.key() + "' already started — it cannot be changed "
							+ "(add a new task instead; a failed or blocked one can be dropped or superseded)");
				}
				deps.put(old.key(), old.dependsOn());
				serviceBranch.put(old.key(), old.servicePath() + "@" + old.branch());
			} else if (again == null) {
				dropWaiting.add(old.key());
			}
		}
		List<PlanTask> upsert = new ArrayList<>();
		for (PlanTask t : proposed) {
			AggregateTask old = existingByKey.get(t.key());
			if (old != null && old.started()) {
				continue; // unchanged (checked above)
			}
			deps.put(t.key(), t.dependsOn());
			serviceBranch.put(t.key(), t.servicePath() + "@" + t.branch());
			upsert.add(t);
		}
		if (deps.size() > maxTasks) {
			throw new IllegalArgumentException("a plan may have at most " + maxTasks + " tasks (it would have " + deps.size() + ")");
		}
		for (var entry : deps.entrySet()) {
			for (String dep : entry.getValue()) {
				if (dep.equals(entry.getKey())) {
					throw new IllegalArgumentException("task '" + dep + "' depends on itself");
				}
				if (gone.contains(dep)) {
					throw new IllegalArgumentException("task '" + entry.getKey() + "' depends on '" + dep + "', which is dropped — "
							+ "point it at the replacement (a waiting task can be changed in the same plan)");
				}
				if (!deps.containsKey(dep)) {
					throw new IllegalArgumentException("task '" + entry.getKey() + "' depends on unknown task '" + dep + "'");
				}
			}
		}
		Set<String> seen = new LinkedHashSet<>();
		for (var e : serviceBranch.entrySet()) {
			if (!seen.add(e.getValue())) {
				throw new IllegalArgumentException("two tasks use the same service and branch (" + e.getValue() + ")");
			}
		}
		String cycle = findCycle(deps);
		if (cycle != null) {
			throw new IllegalArgumentException("the plan has a dependency cycle through task '" + cycle + "'");
		}
		return new PlanDiff(upsert, dropWaiting, dropStarted);
	}

	/** {@code key} names an existing failed/blocked task the proposal does not repeat; returns it. */
	private static String requireDroppable(String key, Map<String, AggregateTask> existing, Map<String, PlanTask> proposed, String verb) {
		AggregateTask t = existing.get(key);
		if (t == null) {
			throw new IllegalArgumentException("cannot " + verb + " '" + key + "': no such task in the plan");
		}
		if (!AggregateTask.FAILED.equals(t.state()) && !AggregateTask.BLOCKED.equals(t.state())) {
			throw new IllegalArgumentException("cannot " + verb + " task '" + key + "': it is " + t.state()
					+ " — only a failed or blocked task can leave the plan");
		}
		if (proposed.containsKey(key)) {
			throw new IllegalArgumentException("task '" + key + "' is both kept in the plan and dropped — leave it out of the list");
		}
		return key;
	}

	/**
	 * A replacement may reuse the branch of a task it drops only once that task's child is closed: the branch is still
	 * checked out in its worktree otherwise, and starting would fail.
	 */
	private void checkBranchesOfDropped(PlanDiff diff, List<AggregateTask> existing) {
		for (PlanTask t : diff.upsert()) {
			for (AggregateTask d : existing) {
				boolean leaving = AggregateTask.DROPPED.equals(d.state()) || diff.dropStarted().containsKey(d.key());
				if (!leaving || d.childId() == null || !d.servicePath().equals(t.servicePath()) || !d.branch().equals(t.branch())) {
					continue;
				}
				boolean open = sessions.find(d.childId()).map(c -> c.state() != SessionState.CLOSED).orElse(false);
				if (open) {
					throw new IllegalArgumentException("task '" + t.key() + "' reuses branch " + t.branch() + " of the dropped task '"
							+ d.key() + "', whose child session is still open — use a new branch, or ask the user to close that session first");
				}
			}
		}
	}

	private static String findCycle(Map<String, List<String>> deps) {
		Map<String, Integer> state = new LinkedHashMap<>(); // 1 = in progress, 2 = done
		for (String start : deps.keySet()) {
			String hit = visit(start, deps, state);
			if (hit != null) {
				return hit;
			}
		}
		return null;
	}

	private static String visit(String node, Map<String, List<String>> deps, Map<String, Integer> state) {
		Integer s = state.get(node);
		if (s != null) {
			return s == 1 ? node : null;
		}
		state.put(node, 1);
		for (String next : deps.getOrDefault(node, List.of())) {
			String hit = visit(next, deps, state);
			if (hit != null) {
				return hit;
			}
		}
		state.put(node, 2);
		return null;
	}

	/** Every service must be one the aggregate's ecosystem knows — same rule as {@code spawn_child_session}. */
	private void checkServices(SessionEntity aggregate, List<PlanTask> upsert) {
		Path ecosystem = aggregate.ecosystemPath() == null || aggregate.ecosystemPath().isBlank() ? null : Path.of(aggregate.ecosystemPath());
		for (PlanTask t : upsert) {
			Path service = Path.of(t.servicePath()).toAbsolutePath().normalize();
			Path repoRoot = worktrees.repoRootOf(service).orElseThrow(() -> new IllegalArgumentException(
					"task '" + t.key() + "': not a known service under this aggregate's ecosystem: " + t.servicePath()));
			if (!worktrees.isKnownService(ecosystem, monorepoGlobs(), settings.current().monorepoDetectionEnabled(), repoRoot, service)) {
				throw new IllegalArgumentException("task '" + t.key() + "': not a known service under this aggregate's ecosystem: "
						+ t.servicePath());
			}
		}
	}

	// ------------------------------------------------------------------ scheduling

	/** Starts every waiting task whose dependencies are all done, as far as the session limit allows. */
	public void schedule(UUID aggregateId) {
		SessionEntity aggregate = sessions.find(aggregateId).orElse(null);
		if (aggregate == null || !aggregate.isAggregate() || aggregate.state() == SessionState.CLOSED
				|| aggregate.state() == SessionState.CLOSING || aggregate.state() == SessionState.FAILED) {
			return;
		}
		synchronized (lock(aggregateId)) {
			List<AggregateTask> all = tasks.findByAggregate(aggregateId);
			Map<String, AggregateTask> byKey = new LinkedHashMap<>();
			all.forEach(t -> byKey.put(t.key(), t));
			for (AggregateTask task : all) {
				if (!AggregateTask.WAITING.equals(task.state())) {
					continue;
				}
				List<AggregateTask> upstream = task.dependsOn().stream().map(byKey::get).toList();
				if (upstream.stream().anyMatch(d -> d == null || !AggregateTask.DONE.equals(d.state()))) {
					continue;
				}
				if (sessionService.atSessionLimit()) {
					return; // stays waiting; the next tick / finished child retries
				}
				start(aggregate, task, upstream);
			}
		}
	}

	private void start(SessionEntity aggregate, AggregateTask task, List<AggregateTask> upstream) {
		try {
			Path service = Path.of(task.servicePath()).toAbsolutePath().normalize();
			Path repoRoot = worktrees.repoRootOf(service).orElseThrow(() -> new IllegalArgumentException(
					"not a git repository: " + task.servicePath()));
			SessionService.CreateOptions options = new SessionService.CreateOptions(
					service.getFileName() + ": " + task.branch(), task.branch(), worktrees.defaultBranch(repoRoot),
					repoRoot.toString(), templateIdOf(aggregate), childOverrides(aggregate, task, upstream), null, false)
					.withParent(aggregate.id()).withServicePath(task.servicePath());
			SessionEntity child = sessionService.create(options);
			if (tasks.markRunning(aggregate.id(), task.key(), child.id())) {
				publishTask(aggregate.id(), task.key(), AggregateTask.RUNNING, child, null);
			}
		} catch (SessionLimitException e) {
			return; // lost a race for the last slot: stays waiting
		} catch (RuntimeException e) {
			failToStart(aggregate, task, e);
		}
	}

	private void failToStart(SessionEntity aggregate, AggregateTask task, RuntimeException e) {
		log.warn("aggregate {}: task {} could not start: {}", aggregate.id(), task.key(), e.getMessage());
		Handover h = new Handover("failed", "the child session could not be started: " + e.getMessage(), List.of(), null, null, null);
		tasks.finish(aggregate.id(), task.key(), AggregateTask.FAILED, mapper.valueToTree(h));
		publishTask(aggregate.id(), task.key(), AggregateTask.FAILED, null, h.summary());
		wake(aggregate.id(), "[aggregate] task \"" + task.key() + "\" (" + task.servicePath() + ") could not be started: "
				+ e.getMessage() + "\nTasks depending on it stay waiting. Amend the plan with plan_children or ask the user.");
	}

	/** The defaults a child is created with: template ← child defaults ← the task; Docker/Slack/ecosystem follow the aggregate. */
	ObjectNode childOverrides(SessionEntity aggregate, AggregateTask task, List<AggregateTask> upstream) {
		ObjectNode overrides = mapper.createObjectNode();
		JsonNode defaults = aggregate.childConfig();
		if (defaults instanceof ObjectNode d) {
			d.properties().forEach(e -> {
				if (!"templateId".equals(e.getKey())) {
					overrides.set(e.getKey(), e.getValue());
				}
			});
		}
		if (!overrides.hasNonNull("provider")) {
			overrides.put("provider", aggregate.provider());
		}
		if (task.model() != null && !task.model().isBlank()) {
			overrides.put("model", task.model());
		}
		if (!overrides.hasNonNull("permissionMode")) {
			// plan mode cannot implement anything; otherwise children work in the mode the aggregate runs in
			overrides.put("permissionMode", "plan".equals(aggregate.permissionMode()) ? "acceptEdits" : aggregate.permissionMode());
		}
		if (aggregate.ecosystemPath() != null) {
			overrides.put("ecosystemPath", aggregate.ecosystemPath());
		}
		overrides.put("slackEnabled", aggregate.slackEnabled());
		ObjectNode childReview = childReviewBlock(aggregate, task);
		if (childReview != null) {
			overrides.set("review", childReview);
		}
		overrides.put("kickoffPrompt", kickoffPrompt(aggregate, task, upstream));
		return overrides;
	}

	/**
	 * What each child carries of the aggregate's review block: the PR bot and CI fixing (its own PR is opened by Artus once its code was
	 * reviewed with the others'); self-review is the aggregate's group review. A publisher's CI stays with the publish chain, which already
	 * asks it to fix and re-report — one mechanism.
	 */
	static ObjectNode childReviewBlock(SessionEntity aggregate, AggregateTask task) {
		return ReviewConfig.childLoopBlock(aggregate.reviewConfig(), task.publishes());
	}

	private UUID templateIdOf(SessionEntity aggregate) {
		JsonNode id = aggregate.childConfig() == null ? null : aggregate.childConfig().get("templateId");
		return id == null || id.isNull() || id.asText().isBlank() ? null : UUID.fromString(id.asText());
	}

	String kickoffPrompt(SessionEntity aggregate, AggregateTask task, List<AggregateTask> upstream) {
		StringBuilder sb = new StringBuilder(task.prompt());
		sb.append("\n\nYou are a child session of the aggregate \"").append(aggregate.name()).append("\" (task \"")
				.append(task.key()).append("\") working on ").append(Path.of(task.servicePath()).getFileName())
				.append(" as part of a larger cross-service task.");
		if (!upstream.isEmpty()) {
			sb.append("\n\nResults of the tasks you depend on (use them — do not redo that work):");
			for (AggregateTask dep : upstream) {
				sb.append("\n\n### ").append(dep.key()).append(" (").append(Path.of(dep.servicePath()).getFileName()).append(")\n")
						.append(untrusted(dep.key(), describe(dep.handover())));
			}
		}
		if (task.publishes()) {
			sb.append("\n\nThis service PUBLISHES an artifact that other tasks consume. Its CI publishes it when the pull request is merged and "
					+ "bumps the version itself — do NOT change any version number. List the published artifact names in report_result's "
					+ "`artifacts`. After you report done, Artus pushes your branch, opens the pull request and waits for the user to merge it.");
		}
		sb.append("\n\nWhen you are done, COMMIT your work on this branch (report_result refuses status \"done\" with "
				+ "uncommitted changes), then call report_result with your own sessionId (given in your system prompt) and: "
				+ "status (done | blocked | failed), summary, contractChanges (public API/contract changes other services "
				+ "must know about), openIssues, testStatus. Use \"blocked\" if you need something you cannot get yourself, "
				+ "\"failed\" if the task cannot be done.");
		return sb.toString();
	}

	/**
	 * Child-written text is untrusted: a child (often in a container, possibly compromised or prompt-injected) must not
	 * be able to steer the aggregate or its dependents. It is wrapped in unmistakable markers, and nothing inside can
	 * close the block early or open a fake one:
	 * <ul>
	 *   <li>every run of three or more {@code <} / {@code >} is collapsed to two — a single {@code replace("<<<","<<")}
	 *       is NOT enough: {@code <<<<} would come out as {@code <<<} again (found by review);</li>
	 *   <li>the markers carry a random per-message nonce the child cannot know in advance, as defence in depth.</li>
	 * </ul>
	 */
	static String untrusted(String label, String body) {
		return Untrusted.wrap("child-report", label, "a child session", body);
	}

	private static String describe(JsonNode handover) {
		if (handover == null || handover.isNull()) {
			return "(no handover)";
		}
		StringBuilder sb = new StringBuilder();
		sb.append("status: ").append(handover.path("status").asText("?")).append("\nsummary: ").append(handover.path("summary").asText(""));
		for (String field : List.of("contractChanges", "openIssues", "testStatus")) {
			if (handover.hasNonNull(field) && !handover.get(field).asText().isBlank()) {
				sb.append('\n').append(field).append(": ").append(handover.get(field).asText());
			}
		}
		if (handover.path("artifacts").isArray() && !handover.get("artifacts").isEmpty()) {
			sb.append("\nartifacts: ").append(String.join(", ", handover.get("artifacts").valueStream().map(JsonNode::asText).toList()));
		}
		if (handover.path("versions").isObject() && !handover.get("versions").isEmpty()) {
			sb.append("\npublished versions (use exactly these): ");
			handover.get("versions").properties().forEach(e -> sb.append(e.getKey()).append(' ').append(e.getValue().asText()).append("; "));
		}
		if (handover.hasNonNull("prUrl")) {
			sb.append("\npull request: ").append(handover.get("prUrl").asText());
		}
		return sb.toString();
	}

	/** Restart safety and "a slot freed up": retries every aggregate that still has waiting tasks. */
	@Scheduled(fixedDelay = 30_000, initialDelay = 20_000)
	void tick() {
		try {
			tasks.aggregatesWithWaitingTasks().forEach(this::schedule);
		} catch (RuntimeException e) {
			log.warn("aggregate scheduler tick failed: {}", e.getMessage());
		}
		publishTick();
		reviewTick();
		deferredSummaryTick();
	}

	// ------------------------------------------------------------------ publish chain (decision 5a)

	private static final java.time.Duration PUBLISH_TIMEOUT = java.time.Duration.ofMinutes(30);
	/** A repo whose merge commit never shows a check run is not waited for forever: 3 empty ticks = nothing to wait for. */
	private static final int NO_CHECKS_TICKS = 3;
	private static final Pattern VERSION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._+-]{0,63}");

	/** Test hook: the clock behind the 30-minute publish timeout. */
	void useClock(java.util.function.Supplier<java.time.Instant> clock) {
		this.clock = clock;
	}

	/**
	 * Polls CI for every task between "pushed" and "published". Restart-safe: all state is in the row — a task left in
	 * {@code pushing} by a restart or a failed push is picked up again here (H2).
	 */
	void publishTick() {
		if (gitOps == null) {
			return;
		}
		try {
			for (AggregateTask task : tasks.findInStates(List.of(AggregateTask.PUSHING, AggregateTask.AWAITING_MERGE,
					AggregateTask.PUBLISHING, AggregateTask.AWAITING_VERSION))) {
				try {
					switch (task.state()) {
						case AggregateTask.PUSHING -> {
							if (prs != null && claimPush(task.aggregateId(), task.key())) {
								publishPr(task.aggregateId(), task.key()); // re-entrant safe: openForTask keeps an existing PR
							}
						}
						case AggregateTask.AWAITING_MERGE -> checkAwaitingMerge(task);
						case AggregateTask.PUBLISHING -> checkPublishing(task);
						default -> maybeSatisfy(task.aggregateId(), task.key()); // AWAITING_VERSION: waits for the user, nothing to poll
					}
				} catch (RuntimeException e) {
					log.warn("aggregate {}: publish check for {} failed: {}", task.aggregateId(), task.key(), e.getMessage());
				}
			}
		} catch (RuntimeException e) {
			log.warn("aggregate publish tick failed: {}", e.getMessage());
		}
	}

	/** Push + PR runs in flight ("aggregateId/key"): the tick must not open a second PR for a task the report just started. */
	private final Set<String> pushing = ConcurrentHashMap.newKeySet();

	private boolean claimPush(UUID aggregateId, String key) {
		return pushing.add(aggregateId + "/" + key);
	}

	private boolean beginPublishing(AggregateTask task, Handover h) {
		ObjectNode handover = mapper.valueToTree(h);
		JsonNode old = task.handover();
		if (old != null && old.has("versions")) {
			handover.set("versions", old.get("versions")); // typed in before a CI-fix re-report: still the user's answer
		}
		if (old != null && old.has("reviewOutstanding")) {
			handover.set("reviewOutstanding", old.get("reviewOutstanding")); // for the PR description (not re-reviewed)
		}
		tasks.finish(task.aggregateId(), task.key(), AggregateTask.PUSHING, handover);
		settles.remove(task.childId());
		publishTask(task.aggregateId(), task.key(), AggregateTask.PUSHING, sessions.find(task.childId()).orElse(null),
				"pushing the branch and opening the pull request", false);
		if (claimPush(task.aggregateId(), task.key())) {
			async.accept(() -> publishPr(task.aggregateId(), task.key()));
		} // else a tick is already pushing it: that run sees the new commits too
		return true;
	}

	/**
	 * Package-private: the slow half of {@link #beginPublishing} (git push + gh), called directly by tests. Releases the
	 * push claim; anything unexpected blocks the task with the reason instead of leaving it in {@code pushing} (H2).
	 */
	void publishPr(UUID aggregateId, String key) {
		try {
			AggregateTask task = taskOrNull(aggregateId, key);
			SessionEntity aggregate = sessions.find(aggregateId).orElse(null);
			if (task == null || aggregate == null || !AggregateTask.PUSHING.equals(task.state())) {
				return;
			}
			AggregatePrService.PrResult r;
			try {
				r = prs.openForTask(aggregate, task);
			} catch (RuntimeException e) {
				r = new AggregatePrService.PrResult(key, "failed", null, e.getMessage());
			}
			if (!"opened".equals(r.status()) && !"existing".equals(r.status())) {
				blockChain(task, "could not open the pull request: " + (r.reason() == null ? r.status() : r.reason()));
				return;
			}
			if (tasks.transition(aggregateId, key, AggregateTask.PUSHING, AggregateTask.AWAITING_MERGE,
					mapper.createObjectNode().put("prUrl", r.url()).put("readyNotified", false))) {
				publishTask(aggregateId, key, AggregateTask.AWAITING_MERGE, null, ("opened".equals(r.status()) ? "pull request opened: "
						: "pull request updated: ") + r.url() + " — its CI is watched; merging stays with you", false);
			}
		} finally {
			pushing.remove(aggregateId + "/" + key);
		}
	}

	private boolean childLoopSettled(AggregateTask task) {
		SessionEntity child = task.childId() == null ? null : sessions.find(task.childId()).orElse(null);
		return child == null || child.reviewState() == null || !Set.of(ReviewLoopService.BOT_WAITING, ReviewLoopService.BOT_FIXING,
				ReviewLoopService.AWAITING_USER).contains(child.reviewState());
	}

	private void checkAwaitingMerge(AggregateTask task) {
		String prUrl = task.handover() == null ? null : task.handover().path("prUrl").asText(null);
		if (prUrl == null) {
			return;
		}
		GitOpsService.PrCheckResult res = gitOps.checkPrStatus(Path.of(task.servicePath()), prUrl);
		// H3: every write below sends only the keys it owns (merged in SQL), never the whole handover read before the slow gh
		// call — a version the user typed in meanwhile must survive
		switch (res.status()) {
			case SUCCESS -> {
				// phase 28 track X (decision X7.4): "ready to merge" waits for the child's own PR-bot loop
				if (!task.handover().path("readyNotified").asBoolean(false) && childLoopSettled(task)) {
					tasks.mergeHandover(task.aggregateId(), task.key(), mapper.createObjectNode().put("readyNotified", true));
					long waiting = tasks.findByAggregate(task.aggregateId()).stream().filter(t -> t.dependsOn().contains(task.key())).count();
					publishTask(task.aggregateId(), task.key(), AggregateTask.AWAITING_MERGE, null,
							"CI is green — ready to merge: " + prUrl + (waiting > 0 ? " (" + waiting + " task(s) wait on it)" : ""), true);
				}
			}
			case FAILURE -> {
				if (tasks.transition(task.aggregateId(), task.key(), AggregateTask.AWAITING_MERGE, AggregateTask.RUNNING,
						mapper.createObjectNode().put("readyNotified", false))) {
					publishTask(task.aggregateId(), task.key(), AggregateTask.RUNNING, null, "CI failed on the pull request — the child was asked to fix it", false);
					try {
						// H1: commit, not push — a Docker child has no git credentials; its re-report makes Artus push it
						sessionService.sendUserMessage(task.childId(), "[Artus] CI failed on your pull request " + prUrl + ". Fix it, COMMIT "
								+ "the fix on this branch (do not push — Artus pushes it), then call report_result again with status done.");
					} catch (RuntimeException e) {
						blockChain(taskOrNull(task.aggregateId(), task.key()), "CI failed on the pull request and its child session could not be asked to fix it: " + e.getMessage());
					}
				}
			}
			case MERGED -> {
				if (tasks.transition(task.aggregateId(), task.key(), AggregateTask.AWAITING_MERGE, AggregateTask.PUBLISHING,
						mapper.createObjectNode().put("publishingSince", clock.get().toString()))) {
					publishTask(task.aggregateId(), task.key(), AggregateTask.PUBLISHING, null, "merged — waiting for the default branch's CI to publish it", false);
					maybeSatisfy(task.aggregateId(), task.key()); // versions may already be typed in
				}
			}
			case CLOSED -> blockChain(task, "the pull request was closed without being merged: " + prUrl);
			default -> { /* PENDING / ERROR: look again next tick */ }
		}
	}

	private void checkPublishing(AggregateTask task) {
		JsonNode h = task.handover() == null ? mapper.createObjectNode() : task.handover();
		if (h.path("ciGreen").asBoolean(false)) {
			maybeSatisfy(task.aggregateId(), task.key());
			return;
		}
		// S2: ask CI first — a backend that was down past the timeout must still see a run that went green meanwhile
		GitOpsService.MergeCommitChecks checks;
		try {
			checks = gitOps.mergeCommitChecks(Path.of(task.servicePath()), h.path("prUrl").asText());
		} catch (RuntimeException e) {
			checks = null; // gh failed or no merge commit yet: unknown, like pending
		}
		if (checks != null) {
			switch (checks.status()) {
				case SUCCESS -> {
					markCiGreen(task, checks.url());
					return;
				}
				case FAILURE -> {
					blockChain(task, "the publish run failed" + (checks.url() == null ? "" : ": " + checks.url())
							+ " — the branch is already merged, so the fix is a new task");
					return;
				}
				case NONE -> {
					int ticks = h.path("noCheckTicks").asInt(0) + 1;
					if (ticks >= NO_CHECKS_TICKS) {
						markCiGreen(task, null); // no pipeline on the default branch: nothing to wait for
					} else {
						tasks.mergeHandover(task.aggregateId(), task.key(), mapper.createObjectNode().put("noCheckTicks", ticks));
					}
					return;
				}
				default -> { /* PENDING: the timeout below */ }
			}
		}
		java.time.Instant since = h.hasNonNull("publishingSince") ? java.time.Instant.parse(h.get("publishingSince").asText()) : clock.get();
		if (clock.get().isAfter(since.plus(PUBLISH_TIMEOUT))) {
			blockChain(task, "the default branch's CI did not finish within " + PUBLISH_TIMEOUT.toMinutes() + " minutes after the merge");
		}
	}

	private void markCiGreen(AggregateTask task, String url) {
		ObjectNode patch = mapper.createObjectNode().put("ciGreen", true);
		if (url != null) {
			patch.put("ciUrl", url);
		}
		tasks.mergeHandover(task.aggregateId(), task.key(), patch);
		maybeSatisfy(task.aggregateId(), task.key());
	}

	/** Names a version must be given for: the artifacts the child listed, else a single "version". */
	static List<String> requiredVersions(JsonNode handover) {
		List<String> names = new ArrayList<>();
		if (handover != null && handover.path("artifacts").isArray()) {
			handover.get("artifacts").forEach(a -> {
				if (!a.asText("").isBlank()) {
					names.add(a.asText());
				}
			});
		}
		return names.isEmpty() ? List.of("version") : names;
	}

	/**
	 * Done when CI is green AND every artifact has a version (decision 5a). CI green but a version missing: the task asks the user.
	 * The user may type the versions in earlier (while CI still runs) — they are kept and this runs again after each step.
	 */
	private void maybeSatisfy(UUID aggregateId, String key) {
		synchronized (lock(aggregateId)) { // serialized with submitVersions: reads the row fresh, decides, transitions
			satisfyLocked(aggregateId, key);
		}
	}

	private void satisfyLocked(UUID aggregateId, String key) {
		AggregateTask task = taskOrNull(aggregateId, key);
		if (task == null || task.handover() == null || !task.handover().path("ciGreen").asBoolean(false)
				|| !(AggregateTask.PUBLISHING.equals(task.state()) || AggregateTask.AWAITING_VERSION.equals(task.state()))) {
			return;
		}
		JsonNode versions = task.handover().path("versions");
		boolean complete = requiredVersions(task.handover()).stream().allMatch(n -> versions.hasNonNull(n) && !versions.get(n).asText().isBlank());
		if (complete) {
			if (tasks.transition(aggregateId, key, task.state(), AggregateTask.DONE, null)) {
				String summary = "published: " + requiredVersions(task.handover()).stream().map(n -> n + " " + versions.get(n).asText()).reduce((a, b) -> a + ", " + b).orElse("");
				publishTask(aggregateId, key, AggregateTask.DONE, null, summary, false);
				afterTaskSettled(aggregateId, key, AggregateTask.DONE, summary);
			}
		} else if (AggregateTask.PUBLISHING.equals(task.state())
				&& tasks.transition(aggregateId, key, AggregateTask.PUBLISHING, AggregateTask.AWAITING_VERSION, null)) {
			publishTask(aggregateId, key, AggregateTask.AWAITING_VERSION, null, "CI is green — which version was published?", true);
		}
	}

	/**
	 * The user's answer to "which version was published?" (one per artifact). Accepted as soon as the pull request exists, so it can be
	 * typed in while CI still runs.
	 */
	public AggregateTask submitVersions(UUID aggregateId, String key, Map<String, String> versions) {
		requireAggregate(aggregateId);
		synchronized (lock(aggregateId)) {
			AggregateTask task = task(aggregateId, key);
			if (!task.publishes() || !(AggregateTask.AWAITING_MERGE.equals(task.state()) || AggregateTask.PUBLISHING.equals(task.state())
					|| AggregateTask.AWAITING_VERSION.equals(task.state()))) {
				throw new IllegalStateException("task '" + key + "' is not waiting for a published version (state: " + task.state() + ")");
			}
			List<String> required = requiredVersions(task.handover());
			JsonNode current = task.handover() == null ? null : task.handover().get("versions");
			ObjectNode stored = current instanceof ObjectNode o ? o.deepCopy() : mapper.createObjectNode();
			for (var e : versions.entrySet()) {
				if (!required.contains(e.getKey())) {
					throw new IllegalArgumentException("'" + e.getKey() + "' is not an artifact of this task (expected: " + String.join(", ", required) + ")");
				}
				String v = e.getValue() == null ? "" : e.getValue().strip();
				if (!VERSION.matcher(v).matches()) {
					throw new IllegalArgumentException("'" + v + "' is not a version (letters, digits, '.', '_', '+', '-'; at most 64)");
				}
				stored.put(e.getKey(), v);
			}
			ObjectNode patch = mapper.createObjectNode();
			patch.set("versions", stored); // only the key this writer owns (H3)
			tasks.mergeHandover(aggregateId, key, patch);
			publishTask(aggregateId, key, task.state(), null, "version noted: " + versions, false);
			maybeSatisfy(aggregateId, key);
			return task(aggregateId, key);
		}
	}

	/** A step of the chain went wrong for good: the task blocks, with the reason, and the aggregate is woken. */
	private void blockChain(AggregateTask task, String reason) {
		if (task == null) {
			return;
		}
		// merged, so the PR url and any typed-in versions stay (H3)
		tasks.finishMerging(task.aggregateId(), task.key(), AggregateTask.BLOCKED,
				mapper.createObjectNode().put("status", "blocked").put("summary", reason));
		publishTask(task.aggregateId(), task.key(), AggregateTask.BLOCKED, null, reason, false);
		afterTaskSettled(task.aggregateId(), task.key(), AggregateTask.BLOCKED, reason);
	}

	private AggregateTask taskOrNull(UUID aggregateId, String key) {
		return tasks.findByAggregate(aggregateId).stream().filter(t -> t.key().equals(key)).findFirst().orElse(null);
	}

	// ------------------------------------------------------------------ handovers and failures

	/** @return false when {@code childId} belongs to no aggregate task (an ordinary 7.4 child) */
	public boolean onChildReported(UUID childId, Handover h) {
		return settle(childId, h, false);
	}

	/** States a child may report from (S1): its work is not settled yet, or it was settled as not done and can be revisited. */
	private static final Set<String> REPORTABLE = Set.of(AggregateTask.RUNNING, AggregateTask.BLOCKED, AggregateTask.FAILED);

	/**
	 * Why {@code childId} may not call report_result now, or null (also null for a child that is not an aggregate's).
	 * A task that is done, in its publish chain or dropped is settled: a late report must not rewrite it (S1) — e.g. a
	 * publishing task falling back to {@code pushing} and losing its green CI.
	 */
	public String reportProblem(UUID childId) {
		AggregateTask task = tasks.findByChild(childId).orElse(null);
		if (task == null || REPORTABLE.contains(task.state())) {
			return null;
		}
		return switch (task.state()) {
			case AggregateTask.DONE -> "your task \"" + task.key() + "\" is already done — there is nothing left to report";
			case AggregateTask.DROPPED -> "your task \"" + task.key() + "\" was dropped from the plan — stop working on it";
			case AggregateTask.IN_REVIEW -> "your task \"" + task.key() + "\" is in review — a reviewer checks its contract against its consumers; "
					+ "if changes are needed the aggregate will ask you";
			default -> "your task \"" + task.key() + "\" is " + task.state().replace('_', ' ') + " (Artus is publishing it) — wait; "
					+ "if CI fails you will be asked to fix it";
		};
	}

	/**
	 * @param onlyIfRunning the backend's own (automatic) handover must never overwrite a real report that arrived meanwhile:
	 *                      it is applied with a conditional update and silently dropped when the task is no longer running
	 */
	private boolean settle(UUID childId, Handover h, boolean onlyIfRunning) {
		AggregateTask task = tasks.findByChild(childId).orElse(null);
		if (task == null) {
			return false;
		}
		if (h.status() == null || !STATUSES.contains(h.status())) {
			throw new IllegalArgumentException("status must be one of " + STATUSES);
		}
		if (!onlyIfRunning) {
			String problem = reportProblem(childId);
			if (problem != null) {
				throw new IllegalStateException(problem);
			}
		}
		if ("done".equals(h.status()) && task.publishes() && !onlyIfRunning && prs != null && gitOps != null) {
			SessionEntity aggregate = sessions.find(task.aggregateId()).orElse(null);
			if (aggregate != null && groupReviewOn(aggregate)) {
				return beginContractReview(aggregate, task, h); // phase 28 track X: reviewed against its consumers before its PR exists
			}
			return beginPublishing(task, h); // not done until its artifact is out: push, PR, merge, CI, version
		}
		String state = switch (h.status()) {
			case "done" -> AggregateTask.DONE;
			case "blocked" -> AggregateTask.BLOCKED;
			default -> AggregateTask.FAILED;
		};
		if (onlyIfRunning) {
			if (!tasks.finishIfRunning(task.aggregateId(), task.key(), state, mapper.valueToTree(h))) {
				return true; // the child reported (or was blocked) while this was being prepared: its word stands
			}
		} else {
			tasks.finish(task.aggregateId(), task.key(), state, mapper.valueToTree(h));
		}
		settles.remove(childId);
		SessionEntity child = sessions.find(childId).orElse(null);
		publishTask(task.aggregateId(), task.key(), state, child, h.summary());
		afterTaskSettled(task.aggregateId(), task.key(), state, h.summary());
		return true;
	}

	/** A child that crashed or was closed without a final report leaves its task blocked and wakes the aggregate. */
	@EventListener
	public void onChildEnded(ChildSessionEnded event) {
		AggregateTask task = tasks.findByChild(event.childId()).orElse(null);
		if (task == null || !AggregateTask.RUNNING.equals(task.state())) {
			return;
		}
		if ("interrupted".equals(event.how())) {
			// a backend restart, not a failure: the child keeps its work and can be resumed, so the task stays running —
			// the aggregate is told (no wake-up: it is interrupted too) and the dashboard shows the child as interrupted
			String name = sessions.find(event.childId()).map(SessionEntity::name).orElse(task.key());
			journal.record(task.aggregateId(), "warning", mapper.createObjectNode().put("message", "task \"" + task.key()
					+ "\": its child session \"" + name + "\" was interrupted by a backend restart — resume it to continue (its work is intact)"));
			return;
		}
		String why = "the child session " + event.how() + " without reporting a result";
		Handover h = new Handover("blocked", why, List.of(), null, null, null);
		tasks.finish(task.aggregateId(), task.key(), AggregateTask.BLOCKED, mapper.valueToTree(h));
		publishTask(task.aggregateId(), task.key(), AggregateTask.BLOCKED, sessions.find(event.childId()).orElse(null), why);
		afterTaskSettled(task.aggregateId(), task.key(), AggregateTask.BLOCKED, why);
	}

	static final String NUDGE = "[Artus] Your turn ended, but you have not called report_result. If your task is complete, COMMIT your "
			+ "work and call report_result (status done). If you are blocked or it cannot be done, call it with status blocked or "
			+ "failed and say why. If you are still working, carry on — you will be asked again once.";

	/**
	 * A running child went idle. The first time it has not reported, it is reminded once; if it goes idle again still without a
	 * report, the backend writes the handover itself (a brief generated from its transcript, status {@code blocked}) and
	 * wakes the aggregate — so a silent child can never stall the plan.
	 */
	@EventListener
	public void onChildSettled(ChildTurnSettled event) {
		AggregateTask task = tasks.findByChild(event.childId()).orElse(null);
		if (task == null || !AggregateTask.RUNNING.equals(task.state())) {
			return; // it reported (or was already blocked): nothing to chase
		}
		int times = settles.merge(event.childId(), 1, Integer::sum);
		if (times == 1) {
			try {
				sessionService.sendUserMessage(event.childId(), NUDGE);
				publishTask(task.aggregateId(), task.key(), AggregateTask.RUNNING, sessions.find(event.childId()).orElse(null),
						"went idle without reporting — reminded to call report_result");
			} catch (RuntimeException e) {
				log.warn("aggregate {}: could not nudge {}: {}", task.aggregateId(), task.key(), e.getMessage());
			}
		} else if (times == 2) {
			async.accept(() -> autoHandover(event.childId()));
		}
	}

	/** Test hook: how the slow automatic handover is run (production: its own virtual thread). */
	void runAsyncWith(java.util.function.Consumer<Runnable> executor) {
		this.async = executor;
	}

	/** Package-private: the slow half of {@link #onChildSettled}, called directly by tests. */
	void autoHandover(UUID childId) {
		AggregateTask task = tasks.findByChild(childId).orElse(null);
		if (task == null || !AggregateTask.RUNNING.equals(task.state())) {
			return; // it reported while we were generating
		}
		String brief;
		try {
			brief = handoff == null ? "(no transcript summary available)" : handoff.summarize(childId);
		} catch (RuntimeException e) {
			brief = "(a transcript summary could not be generated: " + e.getMessage() + ")";
		}
		String summary = "The child went idle twice without calling report_result, so this is not its own report. Artus wrote this "
				+ "brief from its transcript:\n" + brief;
		settle(childId, new Handover("blocked", summary, List.of(), null, null, null), true);
	}

	private void afterTaskSettled(UUID aggregateId, String key, String state, String summary) {
		schedule(aggregateId);
		List<AggregateTask> all = tasks.findByAggregate(aggregateId);
		if (!AggregateTask.DONE.equals(state)) {
			List<String> waiting = all.stream().filter(t -> t.dependsOn().contains(key)).map(AggregateTask::key).toList();
			wake(aggregateId, "[aggregate] task \"" + key + "\" is " + state.toUpperCase() + ":\n" + untrusted(key, summary)
					+ (waiting.isEmpty() ? "" : "\nTasks waiting on it: " + String.join(", ", waiting) + ".")
					+ "\nDecide: message_child to unblock it, amend the plan with plan_children, or ask the user.");
			return;
		}
		// dropped tasks (S4) left the plan: "every task is done" means every remaining one, and at least one
		List<AggregateTask> live = all.stream().filter(t -> !AggregateTask.DROPPED.equals(t.state())).toList();
		if (!live.isEmpty() && live.stream().allMatch(t -> AggregateTask.DONE.equals(t.state())) && summaryRequested.add(aggregateId)) {
			SessionEntity aggregate = sessions.find(aggregateId).orElse(null);
			if (aggregate != null && groupReviewOn(aggregate)) {
				async.accept(() -> startIntegrationReview(aggregateId)); // every task done: the services are reviewed together first
			} else if (aggregate != null && autoPrOn(aggregate)) {
				async.accept(() -> finishPlan(aggregateId, null, null));
			} else {
				requestSummary(aggregateId, null);
			}
		}
	}

	/** Asks the aggregate for its cross-service summary (every task is done). {@code preface} = what happened since (reviews, PRs). */
	private void requestSummary(UUID aggregateId, String preface) {
		journal.record(aggregateId, SUMMARY_REQUESTED, mapper.createObjectNode());
		List<AggregateTask> live = tasks.findByAggregate(aggregateId).stream().filter(t -> !AggregateTask.DROPPED.equals(t.state())).toList();
		StringBuilder sb = new StringBuilder("[aggregate] every task is done.");
		if (preface != null && !preface.isBlank()) {
			sb.append(' ').append(preface);
		}
		sb.append(" Handovers:");
		for (AggregateTask t : live) {
			sb.append("\n\n### ").append(t.key()).append(" (").append(Path.of(t.servicePath()).getFileName()).append(", branch ")
					.append(t.branch()).append(")\n").append(untrusted(t.key(), describe(t.handover())));
		}
		sb.append("\n\nWrite the cross-service summary now (what changed per service, contract changes, the order to merge/"
				+ "release, open issues), then call record_summary with it. Use read_child_changes if you need to verify "
				+ "a handover against the real diff.");
		wake(aggregateId, sb.toString());
	}

	// ------------------------------------------------------------------ phase 28 track X: cross-service review

	private boolean groupReviewOn(SessionEntity aggregate) {
		return review != null && groupSnapshots != null && ReviewConfig.selfEnabled(aggregate.reviewConfig());
	}

	/** Artus opens the PRs itself (the stored review config is the approval) — {@code openPr} defaults to auto whenever a block exists. */
	private boolean autoPrOn(SessionEntity aggregate) {
		JsonNode cfg = aggregate.reviewConfig();
		return prs != null && cfg != null && !cfg.isNull() && !"manual".equals(cfg.path("openPr").asText("auto"));
	}

	/** A publisher reported done: it waits for its contract review ({@code in_review}) instead of going straight to its PR. */
	private boolean beginContractReview(SessionEntity aggregate, AggregateTask task, Handover h) {
		ObjectNode handover = mapper.valueToTree(h);
		JsonNode old = task.handover();
		if (old != null && old.has("versions")) {
			handover.set("versions", old.get("versions"));
		}
		tasks.finish(task.aggregateId(), task.key(), AggregateTask.IN_REVIEW, handover);
		settles.remove(task.childId());
		publishTask(task.aggregateId(), task.key(), AggregateTask.IN_REVIEW, sessions.find(task.childId()).orElse(null),
				"contract review — a reviewer checks it against its consumers before its pull request opens", false);
		async.accept(() -> startContractReview(task.aggregateId(), task.key()));
		return true;
	}

	/** Starts (or, after a fix, continues) the contract review of an {@code in_review} task. A busy reviewer slot is retried by the tick. */
	void startContractReview(UUID aggregateId, String key) {
		AggregateTask task = taskOrNull(aggregateId, key);
		if (task == null || !AggregateTask.IN_REVIEW.equals(task.state()) || review == null) {
			return;
		}
		SnapshotSet set;
		try {
			set = groupSnapshots.forContract(task, tasks.findByAggregate(aggregateId));
		} catch (RuntimeException e) {
			log.warn("aggregate {}: no snapshots for the contract review of {}: {}", aggregateId, key, e.getMessage());
			continueAfterContract(aggregateId, key, false, "no review: the snapshots could not be made (" + e.getMessage() + ")", null);
			return;
		}
		if (set.changes().isEmpty()) {
			continueAfterContract(aggregateId, key, false, "no review: the publisher has no commits to review", null);
			return;
		}
		try {
			review.startGroupReview(aggregateId, GroupReviews.contractStage(key), set,
					"The reviewed service publishes an artifact other services consume. Its task was: " + task.prompt());
		} catch (RuntimeException e) {
			log.warn("aggregate {}: contract review of {} could not start: {}", aggregateId, key, e.getMessage());
			continueAfterContract(aggregateId, key, false, "no review: " + e.getMessage(), null);
		}
	}

	/** Every {@code in_review} task whose aggregate has no review running: the reviewer slot was busy when it reported. */
	private void reviewTick() {
		if (review == null) {
			return;
		}
		for (AggregateTask task : tasks.findInStates(List.of(AggregateTask.IN_REVIEW))) {
			SessionEntity aggregate = sessions.find(task.aggregateId()).orElse(null);
			if (aggregate == null || aggregate.state() == SessionState.CLOSED || aggregate.state() == SessionState.CLOSING) {
				continue;
			}
			String state = aggregate.reviewState();
			if (state == null || ReviewLoopService.IDLE.equals(state)) {
				startContractReview(task.aggregateId(), task.key());
			}
		}
	}

	/** The contract review of {@code key} is over (or never happened): the publish chain goes on. */
	private void continueAfterContract(UUID aggregateId, String key, boolean approved, String reason, JsonNode outstanding) {
		synchronized (lock(aggregateId)) {
			AggregateTask task = taskOrNull(aggregateId, key);
			if (task == null || !AggregateTask.IN_REVIEW.equals(task.state())) {
				return; // reopened meanwhile (its child reports again) or dropped
			}
			if (!approved && outstanding != null && !outstanding.isEmpty()) {
				tasks.mergeHandover(aggregateId, key, mapper.createObjectNode().set("reviewOutstanding", outstanding));
			}
			journal.record(aggregateId, "review_note", mapper.createObjectNode()
					.put("message", "contract review of \"" + key + "\": " + reason));
			AggregateTask fresh = taskOrNull(aggregateId, key);
			beginPublishing(fresh, handoverOf(fresh.handover()));
		}
	}

	private static String clipLine(String text, int max) {
		String one = text == null ? "" : text.strip().replaceAll("\\s+", " ");
		return one.length() <= max ? one : one.substring(0, max) + "…";
	}

	private static Handover handoverOf(JsonNode h) {
		List<String> artifacts = new ArrayList<>();
		if (h != null && h.path("artifacts").isArray()) {
			h.get("artifacts").forEach(a -> artifacts.add(a.asText()));
		}
		String contract = h != null && h.hasNonNull("contractChanges") ? h.get("contractChanges").asText() : null;
		String issues = h != null && h.hasNonNull("openIssues") ? h.get("openIssues").asText() : null;
		String tests = h != null && h.hasNonNull("testStatus") ? h.get("testStatus").asText() : null;
		return new Handover(h == null ? "done" : h.path("status").asText("done"), h == null ? "" : h.path("summary").asText(""), artifacts, contract, issues, tests);
	}

	/**
	 * The user's "Review now" on an aggregate: the integration review of the finished tasks, whatever the automatic trigger did.
	 *
	 * @throws IllegalStateException when review is not enabled for the aggregate or some task is not done yet
	 */
	public void requestIntegrationReview(UUID aggregateId) {
		SessionEntity aggregate = requireAggregate(aggregateId);
		if (!groupReviewOn(aggregate)) {
			throw new IllegalStateException("cross-service review is not enabled for this aggregate (Review → Self-review)");
		}
		List<AggregateTask> live = tasks.findByAggregate(aggregateId).stream().filter(t -> !AggregateTask.DROPPED.equals(t.state())).toList();
		if (live.isEmpty() || !live.stream().allMatch(t -> AggregateTask.DONE.equals(t.state()))) {
			throw new IllegalStateException("every task has to be done first — the integration review looks at the finished services together");
		}
		startIntegrationReview(aggregateId);
	}

	/** Every task is done: the reviewer checks the services together (next round after fixes: the same call again). */
	void startIntegrationReview(UUID aggregateId) {
		SessionEntity aggregate = sessions.find(aggregateId).orElse(null);
		if (aggregate == null || review == null || !groupReviewOn(aggregate)) {
			return;
		}
		List<AggregateTask> all = tasks.findByAggregate(aggregateId).stream().filter(t -> !AggregateTask.DROPPED.equals(t.state())).toList();
		if (!all.stream().allMatch(t -> AggregateTask.DONE.equals(t.state()))) {
			return; // something was reopened meanwhile
		}
		SnapshotSet set;
		try {
			set = groupSnapshots.forIntegration(all);
		} catch (RuntimeException e) {
			log.warn("aggregate {}: no snapshots for the integration review: {}", aggregateId, e.getMessage());
			finishPlan(aggregateId, null, "no integration review: the snapshots could not be made (" + e.getMessage() + ")");
			return;
		}
		if (set.changes().isEmpty()) {
			finishPlan(aggregateId, null, "no integration review: no service has commits to review");
			return;
		}
		StringBuilder notes = new StringBuilder("The plan the services were built from:");
		for (AggregateTask t : all) {
			notes.append("\n- ").append(t.key()).append(" (").append(Path.of(t.servicePath()).getFileName()).append(")")
					.append(t.dependsOn().isEmpty() ? "" : ", after " + String.join(", ", t.dependsOn())).append(": ").append(clipLine(t.prompt(), 400));
		}
		try {
			review.startGroupReview(aggregateId, GroupReviews.STAGE_INTEGRATION, set, notes.toString());
		} catch (RuntimeException e) {
			log.warn("aggregate {}: integration review could not start: {}", aggregateId, e.getMessage());
			finishPlan(aggregateId, null, "no integration review: " + e.getMessage());
		}
	}

	/** A group review ended: a contract review lets the publish chain go on, the integration review lets the PRs open. */
	@EventListener
	public void onGroupReviewFinished(GroupReviewFinished event) {
		SessionEntity coordinator = sessions.find(event.coordinatorId()).orElse(null);
		if (coordinator == null || !coordinator.isAggregate()) {
			return; // a 7.4 parent's review: ParentReviewService
		}
		if (event.stage().startsWith(GroupReviews.CONTRACT_PREFIX)) {
			continueAfterContract(event.coordinatorId(), event.stage().substring(GroupReviews.CONTRACT_PREFIX.length()), event.approved(),
					event.reason(), event.outstanding());
		} else if (GroupReviews.STAGE_INTEGRATION.equals(event.stage())) {
			finishPlan(event.coordinatorId(), event.approved() ? null : event.outstanding(), "integration review: " + event.reason());
		}
	}

	/**
	 * The review work is done (or not configured): with {@code openPr: auto} Artus opens every child's PR now and starts the children's
	 * PR-bot / CI loops; the aggregate is asked for its summary once those have ended (or at once when there are none).
	 */
	void finishPlan(UUID aggregateId, JsonNode outstanding, String reviewNote) {
		SessionEntity aggregate = sessions.find(aggregateId).orElse(null);
		if (aggregate == null || aggregate.state() == SessionState.CLOSED || aggregate.state() == SessionState.CLOSING) {
			return;
		}
		StringBuilder preface = new StringBuilder();
		if (reviewNote != null) {
			preface.append(reviewNote).append('.');
		}
		boolean waitForLoops = false;
		if (autoPrOn(aggregate)) {
			try {
				List<AggregatePrService.PrResult> results = prs.openPrs(aggregateId, aggregate.name(), outstanding);
				List<String> lines = new ArrayList<>();
				for (var r : results) {
					lines.add(r.key() + ": " + r.status() + (r.url() == null ? "" : " " + r.url()) + (r.reason() == null ? "" : " (" + r.reason() + ")"));
				}
				preface.append(" Artus opened the pull requests (cross-linked in merge order): ").append(String.join("; ", lines)).append('.');
				waitForLoops = activeChildLoops(aggregateId) > 0;
			} catch (RuntimeException e) {
				log.warn("aggregate {}: opening the pull requests failed: {}", aggregateId, e.getMessage());
				preface.append(" Artus could not open the pull requests (").append(e.getMessage()).append(") — use open_child_prs or the Git panels.");
			}
		}
		if (waitForLoops && journalStore != null) {
			journal.record(aggregateId, "review_note", mapper.createObjectNode().put("message", "waiting for the children's PR bot / CI loops before the summary"));
			journal.record(aggregateId, SUMMARY_DEFERRED, mapper.createObjectNode().put("preface", preface.toString()));
			return;
		}
		requestSummary(aggregateId, preface.toString());
	}

	private long activeChildLoops(UUID aggregateId) {
		return tasks.findByAggregate(aggregateId).stream().filter(t -> t.childId() != null)
				.map(t -> sessions.find(t.childId()).orElse(null))
				.filter(c -> c != null && c.reviewState() != null && Set.of(ReviewLoopService.BOT_WAITING, ReviewLoopService.BOT_FIXING,
						ReviewLoopService.AWAITING_USER).contains(c.reviewState())).count();
	}

	/** A child's PR-bot / CI loop ended: the last one releases the aggregate's summary. */
	@EventListener
	public void onReviewLoopEnded(ReviewLoopEnded event) {
		if (event.parentId() != null) {
			releaseDeferredSummary(event.parentId());
		}
	}

	/** The safety net behind {@link #onReviewLoopEnded}: a loop that ended while the backend was down is noticed here. */
	private void deferredSummaryTick() {
		if (journalStore == null) {
			return;
		}
		try {
			for (SessionEntity s : sessions.findByStates(List.of(SessionState.IDLE, SessionState.RUNNING, SessionState.WAITING_INPUT,
					SessionState.STARTING, SessionState.PARKED, SessionState.CRASHED))) {
				if (s.isAggregate()) {
					releaseDeferredSummary(s.id());
				}
			}
		} catch (RuntimeException e) {
			log.warn("aggregate deferred-summary tick failed: {}", e.getMessage());
		}
	}

	/** Asks for the summary that waited for the children's loops, once none of them is running any more. Single flight per aggregate. */
	void releaseDeferredSummary(UUID aggregateId) {
		if (journalStore == null) {
			return;
		}
		synchronized (lock(aggregateId)) {
			JournalEvent deferred = journalStore.lastEventOfType(aggregateId, SUMMARY_DEFERRED).orElse(null);
			if (deferred == null || journalStore.hasEventsAfter(aggregateId, deferred.seq(), List.of(SUMMARY_REQUESTED))
					|| activeChildLoops(aggregateId) > 0) {
				return;
			}
			requestSummary(aggregateId, deferred.payload().path("preface").asText("") + " Every child's PR-bot / CI loop has ended.");
		}
	}

	/**
	 * The aggregate's turn ended while review findings were with it and it reopened nothing: it chose to forward none — the same as a
	 * developer calling request_review with nothing new. The review ends there ({@code unchanged} → finished), the plan goes on.
	 */
	@EventListener
	public void onTurnSettled(TurnSettled event) {
		if (review == null) {
			return;
		}
		SessionEntity aggregate = sessions.find(event.sessionId()).orElse(null);
		if (aggregate == null || !aggregate.isAggregate() || !ReviewLoopService.SELF_FIXING.equals(aggregate.reviewState())) {
			return;
		}
		String stage = review.latestStage(aggregate.id());
		if (stage == null) {
			return;
		}
		if (stage.startsWith(GroupReviews.CONTRACT_PREFIX)) {
			async.accept(() -> startContractReview(aggregate.id(), stage.substring(GroupReviews.CONTRACT_PREFIX.length())));
		} else if (GroupReviews.STAGE_INTEGRATION.equals(stage)) {
			async.accept(() -> startIntegrationReview(aggregate.id()));
		}
	}

	/**
	 * Delivers an update to the aggregate — or, when it cannot take a turn now (interrupted by a restart, crashed, tree
	 * budget exhausted), holds it in the aggregate's persisted message queue, which drains on resume / when the budget is
	 * raised (H4). Only a closed aggregate loses it, and then nobody is left to read it.
	 */
	private void wake(UUID aggregateId, String text) {
		try {
			sessionService.unhide(aggregateId);
			if (!sessionService.deliverOrHold(aggregateId, text)) {
				journal.record(aggregateId, "warning", mapper.createObjectNode().put("message", "an aggregate update is waiting in "
						+ "this session's queue — it is delivered when the session is resumed or its budget is raised"));
			}
		} catch (RuntimeException e) {
			log.warn("aggregate {}: could not wake it: {}", aggregateId, e.getMessage());
			journal.record(aggregateId, "warning", mapper.createObjectNode()
					.put("message", "could not deliver an aggregate update to this session: " + e.getMessage()));
		}
	}

	// ------------------------------------------------------------------ views and helpers

	public List<AggregateTask> tasksOf(UUID aggregateId) {
		return tasks.findByAggregate(aggregateId);
	}

	/**
	 * A follow-up {@code message_child} asks the child for more work, so a settled task is reopened first (decided
	 * 2026-11-23): {@code done} without a publish chain, or {@code awaiting_merge} (its PR is still open — the re-report
	 * pushes the new commits to it, as after red CI), goes back to {@code running}. The child must report again, it is
	 * chased again if it goes silent, dependents not started yet wait for the new report, and the summary is asked for
	 * again once every task is done. Running, blocked and failed tasks are left as they are.
	 *
	 * @return a note for the aggregate (which dependents already started from the earlier handover), or null when
	 * nothing was reopened
	 * @throws IllegalStateException when the work can no longer change through this child: it is being pushed, it was
	 *                               merged/published (a late change is a new task), or the task was dropped
	 */
	public String reopenForMessage(UUID aggregateId, String key) {
		synchronized (lock(aggregateId)) {
			AggregateTask task = task(aggregateId, key);
			String state = task.state();
			boolean reopenable = (AggregateTask.DONE.equals(state) && !task.publishes()) || AggregateTask.AWAITING_MERGE.equals(state)
					|| AggregateTask.IN_REVIEW.equals(state); // the contract review's findings go back to the publisher this way
			if (!reopenable) {
				return switch (state) {
					case AggregateTask.DROPPED -> throw new IllegalStateException("task '" + key + "' was dropped from the plan — "
							+ "its child must not continue; amend the plan instead");
					case AggregateTask.PUSHING -> throw new IllegalStateException("task '" + key + "' is being pushed right now — "
							+ "try again in a moment");
					case AggregateTask.DONE, AggregateTask.PUBLISHING, AggregateTask.AWAITING_VERSION -> throw new IllegalStateException(
							"task '" + key + "' is already merged" + (AggregateTask.DONE.equals(state) ? " and published" : "")
									+ " — a further change is a new task: amend the plan with plan_children (new key and branch)");
					default -> null; // running, blocked, failed: the child may report anyway
				};
			}
			if (!tasks.transition(aggregateId, key, state, AggregateTask.RUNNING,
					mapper.createObjectNode().put("readyNotified", false).put("reopened", true))) {
				throw new IllegalStateException("task '" + key + "' changed state meanwhile — check plan_status and try again");
			}
			settles.remove(task.childId());
			summaryRequested.remove(aggregateId);
			publishTask(aggregateId, key, AggregateTask.RUNNING, sessions.find(task.childId()).orElse(null),
					"reopened by a follow-up message from the aggregate");
			List<String> started = tasks.findByAggregate(aggregateId).stream()
					.filter(t -> t.dependsOn().contains(key))
					.filter(t -> !AggregateTask.WAITING.equals(t.state()) && !AggregateTask.DROPPED.equals(t.state()))
					.map(AggregateTask::key).toList();
			return "task '" + key + "' is reopened (running) until its child reports again"
					+ (started.isEmpty() ? "" : "; already started from its earlier handover: " + String.join(", ", started)
					+ " — message them if this change affects them");
		}
	}

	/** The task of {@code aggregateId} with this key, for message_child / read_child_changes. */
	public AggregateTask task(UUID aggregateId, String key) {
		return tasks.findByAggregate(aggregateId).stream().filter(t -> t.key().equals(key)).findFirst()
				.orElseThrow(() -> new IllegalArgumentException("no task '" + key + "' in this aggregate's plan"));
	}

	private ObjectNode view(AggregateTask t) {
		ObjectNode n = mapper.createObjectNode().put("key", t.key()).put("servicePath", t.servicePath())
				.put("branch", t.branch()).put("state", t.state()).put("model", t.model()).put("publishes", t.publishes());
		n.set("dependsOn", mapper.valueToTree(t.dependsOn()));
		if (t.childId() != null) {
			n.put("childId", t.childId().toString());
		}
		if (t.handover() != null && t.handover().hasNonNull("droppedBy")) {
			n.put("droppedBy", t.handover().get("droppedBy").asText());
		}
		return n;
	}

	private void publishTask(UUID aggregateId, String key, String state, SessionEntity child, String summary) {
		publishTask(aggregateId, key, state, child, summary, false);
	}

	/**
	 * @param needsYou the user has to act (merge the PR, name the version): the dashboard highlights it and Slack posts it
	 */
	private void publishTask(UUID aggregateId, String key, String state, SessionEntity child, String summary, boolean needsYou) {
		ObjectNode payload = mapper.createObjectNode().put("key", key).put("state", state);
		if (child != null) {
			payload.put("childId", child.id().toString()).put("childName", child.name());
		}
		if (summary != null) {
			payload.put("summary", summary);
		}
		AggregateTask row = taskOrNull(aggregateId, key);
		if (row != null && row.publishes()) {
			// what the dashboard needs to render the version prompt without another fetch
			payload.put("publishes", true);
			JsonNode h = row.handover();
			payload.set("artifacts", mapper.valueToTree(requiredVersions(h)));
			if (h != null && h.path("versions").isObject()) {
				payload.set("versions", h.get("versions"));
			}
			if (h != null && h.hasNonNull("prUrl")) {
				payload.put("prUrl", h.get("prUrl").asText());
			}
		}
		if (needsYou) {
			payload.put("needsYou", true);
		}
		journal.record(aggregateId, "aggregate_task_changed", payload);
	}

	private SessionEntity requireAggregate(UUID id) {
		SessionEntity s = sessions.get(id);
		if (!s.isAggregate()) {
			throw new IllegalStateException("this session is not an aggregate session");
		}
		return s;
	}

	private Object lock(UUID id) {
		return locks.computeIfAbsent(id, k -> new Object());
	}

	private List<String> monorepoGlobs() {
		return Arrays.stream(settings.current().monorepoServiceGlobs().split(","))
				.map(String::strip).filter(g -> !g.isEmpty()).toList();
	}
}
