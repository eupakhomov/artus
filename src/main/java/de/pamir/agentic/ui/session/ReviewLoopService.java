package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.config.SettingsService;
import de.pamir.agentic.ui.git.GitCommandRunner;
import de.pamir.agentic.ui.git.GitOpsService;
import de.pamir.agentic.ui.review.BotActivity;
import de.pamir.agentic.ui.review.BotProfile;
import de.pamir.agentic.ui.review.BotReviewDetector;
import de.pamir.agentic.ui.git.GitWorktreeService;
import de.pamir.agentic.ui.journal.JournalPublisher;
import de.pamir.agentic.ui.review.ReviewConfig;
import de.pamir.agentic.ui.review.ReviewRoundRepository;
import de.pamir.agentic.ui.review.ReviewRoundRepository.Round;
import de.pamir.agentic.ui.review.ReviewSettingsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Track R, stage A of docs/plan/phase-28-review-loops-and-ticket-board.md: a development session asks for a review of
 * its committed work ({@code request_review}); a reviewer session (one per loop, reused across rounds) reports through
 * {@code submit_review}; the findings go back to the developer as untrusted data; the cap or an approval ends the stage.
 *
 * <p>State lives in the DB ({@code session.review_state}, {@code review_round}) so a restart resumes where it was; a 30 s
 * tick drives whatever is waiting (a queued reviewer at the session cap, a reviewer interrupted by a restart). All
 * mutations of one loop run under that loop's lock; the event listeners hand off to a virtual thread first, because they
 * are invoked while a session lock is held and would otherwise deadlock against it.
 */
@Service
public class ReviewLoopService {

	private static final Logger log = LoggerFactory.getLogger(ReviewLoopService.class);

	public static final String SELF_QUEUED = "self_queued";
	public static final String SELF_REVIEWING = "self_reviewing";
	public static final String SELF_FIXING = "self_fixing";
	public static final String OPENING_PR = "opening_pr";
	public static final String WAITING_FOR_PR = "waiting_for_pr";
	/** Stage B: the PR is open; waiting for the bot's round and/or CI. */
	public static final String BOT_WAITING = "bot_waiting";
	public static final String BOT_FIXING = "bot_fixing";
	public static final String AWAITING_USER = "awaiting_user";
	public static final String STOPPED = "stopped";
	public static final String FAILED = "failed";
	public static final String DONE = "done";
	/** A coordinator between group reviews (phase 28 track X). */
	public static final String IDLE = "idle";

	static final Set<String> SEVERITIES = Set.of("blocker", "major", "minor", "nit");
	/**
	 * What a reviewer may run without a prompt (Claude's allowedTools syntax): reading code and history, nothing that writes.
	 * Prefix rules also accept flags, so the git forms are paired with {@link #REVIEWER_DENIED_TOOLS}; {@code rg} ({@code --pre}
	 * runs a program) and {@code git status}/{@code blame} (fsmonitor, textconv) are left out — the Grep tool covers searching.
	 */
	static final List<String> REVIEWER_READ_ONLY_TOOLS = List.of("Read", "Glob", "Grep",
			"Bash(git diff:*)", "Bash(git log:*)", "Bash(git show:*)", "Bash(git ls-files:*)", "Bash(git rev-parse:*)",
			"Bash(git merge-base:*)", "Bash(git cat-file:*)",
			"Bash(ls:*)", "Bash(cat:*)", "Bash(head:*)", "Bash(tail:*)", "Bash(wc:*)", "Bash(grep:*)");
	/**
	 * Denied even though the prefix above matches (deny wins): flags that write a file or run a configured program. Checked live
	 * with the claude CLI — {@code git diff --output=x} wrote the file under the allow rule alone and was blocked with this one.
	 */
	/** A snapshot-set reviewer has no repository: files, the precomputed diffs and nothing that runs git. */
	static final List<String> REVIEWER_SNAPSHOT_TOOLS = List.of("Read", "Glob", "Grep",
			"Bash(ls:*)", "Bash(cat:*)", "Bash(head:*)", "Bash(tail:*)", "Bash(wc:*)", "Bash(grep:*)");
	static final List<String> REVIEWER_DENIED_TOOLS = List.of("Bash(git * --output*)", "Bash(git * --ext-diff*)",
			"Bash(git * --textconv*)", "Bash(git * --no-index*)", "Bash(git * -O*)");
	static final int MAX_FINDINGS = 50;
	static final int MAX_TEXT = 4000;
	static final int MAX_SUMMARY = 8000;
	private static final String STAGE = ReviewRoundRepository.STAGE_SELF;

	private final SessionRepository sessions;
	private final ReviewRoundRepository rounds;
	private final SessionService sessionService;
	private final GitWorktreeService worktrees;
	private final GitCommandRunner git;
	private final JournalPublisher journal;
	private final ObjectMapper mapper;
	private final ProviderCatalog catalog;
	private final ReviewSettingsService reviewSettings;
	private final ReviewPrService prs;
	private final GitOpsService gitOps;
	private final SettingsService settings;
	private final Set<UUID> polling = ConcurrentHashMap.newKeySet();
	/** developer id → when Artus last pushed to the PR (CI grace period). */
	private final Map<UUID, java.time.Instant> pushedAt = new ConcurrentHashMap<>();
	private final Set<UUID> ciInactiveNoted = ConcurrentHashMap.newKeySet();
	static final java.time.Duration CI_GRACE = java.time.Duration.ofMinutes(15);
	static final int MAX_BOT_TEXT = 2000;
	static final int MAX_MESSAGE = 30000;
	static final int CI_LOG_PER_CHECK = 3000;
	static final int CI_LOG_TOTAL = 12000;
	/** Phase 28 track X: reviews of a group (aggregate / 7.4 parent) over exported snapshots; a helper of this service, not a bean. */
	final GroupReviews groups;
	private final org.springframework.context.ApplicationEventPublisher events;
	private final Set<UUID> opening = ConcurrentHashMap.newKeySet();
	private java.util.function.Consumer<Runnable> prKick = r -> Thread.startVirtualThread(r);

	private final Map<UUID, Object> locks = new ConcurrentHashMap<>();
	private final Set<UUID> advancing = ConcurrentHashMap.newKeySet();
	/** reviewer id → times it went idle in a round without reporting. */
	private final Map<UUID, Integer> reviewerSettles = new ConcurrentHashMap<>();
	/** developer id → reminders sent while it sat in self_fixing. */
	private final Map<UUID, Integer> developerReminders = new ConcurrentHashMap<>();
	/** reviewer id → resume attempts after a crash that was not a backend restart. */
	private final Map<UUID, Integer> reviewerResumes = new ConcurrentHashMap<>();
	private java.util.function.Consumer<Runnable> async = r -> Thread.startVirtualThread(r);

	public ReviewLoopService(SessionRepository sessions, ReviewRoundRepository rounds, SessionService sessionService,
							 GitWorktreeService worktrees, GitCommandRunner git, JournalPublisher journal, ObjectMapper mapper,
							 ProviderCatalog catalog, ReviewSettingsService reviewSettings, ReviewPrService prs, GitOpsService gitOps, SettingsService settings,
							 SnapshotMaterializer materializer, org.springframework.context.ApplicationEventPublisher events) {
		this.sessions = sessions;
		this.rounds = rounds;
		this.sessionService = sessionService;
		this.worktrees = worktrees;
		this.git = git;
		this.journal = journal;
		this.mapper = mapper;
		this.catalog = catalog;
		this.reviewSettings = reviewSettings;
		this.prs = prs;
		this.gitOps = gitOps;
		this.settings = settings;
		this.events = events;
		this.groups = new GroupReviews(this, sessions, rounds, sessionService, journal, mapper, materializer, events);
	}

	/** Phase 28 track X4: the 7.4 parent's group review. Resolved lazily — that service depends on this one. */
	private org.springframework.beans.factory.ObjectProvider<ParentReviewService> parents;

	@org.springframework.beans.factory.annotation.Autowired
	void setParents(org.springframework.beans.factory.ObjectProvider<ParentReviewService> parents) {
		this.parents = parents;
	}

	private ParentReviewService parentReviews() {
		return parents == null ? null : parents.getIfAvailable();
	}

	/**
	 * A 7.4 parent's group review ended: the parent's own pull request comes next (Artus opens it, or the user does — {@code openPr}); the
	 * children's were opened by {@link ParentReviewService} just before. Only a loop that is still idle after the review moves on.
	 */
	void proceedAfterGroupReview(UUID parentId, String reason) {
		synchronized (lock(parentId)) {
			SessionEntity dev = sessions.get(parentId);
			if (IDLE.equals(dev.reviewState())) {
				moveOn(dev, reason);
			}
		}
	}

	/** Starts a group review (the aggregate's entry point; a thin delegate so callers can be tested against a mock). */
	GroupReviews.Start startGroupReview(UUID coordinatorId, String stage, SnapshotSet set, String notes) {
		return groups.start(coordinatorId, stage, set, notes);
	}

	/** The stage of the newest round of this coordinator ({@code I}, {@code K:<task>}, {@code A}…), or null. */
	String latestStage(UUID coordinatorId) {
		return rounds.latestAny(coordinatorId).map(Round::stage).orElse(null);
	}

	/** Runs {@code r} the way the listeners' hand-off does (a virtual thread; inline in tests). */
	void async(Runnable r) {
		async.accept(r);
	}

	void forgetReviewerSettles(UUID reviewerId) {
		reviewerSettles.remove(reviewerId);
	}

	/** Test hook: run the listeners' hand-off inline. */
	void runAsyncWith(java.util.function.Consumer<Runnable> executor) {
		this.async = executor;
	}

	/** Test hook: how the slow "open the PR" step is started (production: its own virtual thread). */
	void runPrWith(java.util.function.Consumer<Runnable> executor) {
		this.prKick = executor;
	}

	Object lock(UUID devId) {
		return locks.computeIfAbsent(devId, k -> new Object());
	}

	// ------------------------------------------------------------------ developer side

	/**
	 * {@code request_review}: "my committed work is ready for the next review". The backend decides what that means from
	 * the loop state; the returned text tells the agent what happens next (and to end its turn).
	 */
	public String requestReview(UUID devId, String notes) {
		synchronized (lock(devId)) {
			SessionEntity dev = sessions.get(devId);
			requireLoopSession(dev);
			String state = dev.reviewState();
			if (BOT_FIXING.equals(state)) {
				return requestBotRound(dev, notes);
			}
			ParentReviewService parentReview = parentReviews();
			if (parentReview != null && parentReview.applies(dev)) {
				return parentReview.request(dev, notes); // a 7.4 parent: one review over its own change and its children's
			}
			if (state != null && !SELF_FIXING.equals(state)) {
				throw new IllegalStateException("a review is already in progress (" + describe(state) + ") — end your turn and wait for its result");
			}
			Path worktree = Path.of(dev.worktreePath());
			String head = requireCommitted(dev);
			if (state == null && !ReviewConfig.selfEnabled(dev.reviewConfig())) {
				return moveOn(dev, "no self-review is configured"); // bot / CI only: "my work is ready" = open the PR
			}
			String mergeBase = mergeBase(worktree, dev.baseBranch());
			if (count(worktree, mergeBase + ".." + head) == 0) {
				throw new IllegalStateException("there is nothing to review: no commits on this branch beyond " + dev.baseBranch());
			}
			int maxRounds = dev.reviewConfig().path("self").path("maxRounds").asInt(ReviewConfig.DEFAULT_SELF_ROUNDS);
			Optional<Round> previous = rounds.latest(devId, STAGE);
			if (previous.isPresent()) {
				Round prev = previous.get();
				if (ReviewRoundRepository.QUEUED.equals(prev.state()) || ReviewRoundRepository.REVIEWING.equals(prev.state())
						|| ReviewRoundRepository.HELD.equals(prev.state())) {
					throw new IllegalStateException("round " + prev.round() + " is still in progress — end your turn and wait");
				}
				if (head.equals(prev.headSha())) {
					recordAnswer(prev, notes);
					return moveOn(dev, "nothing new was committed since round " + prev.round() + " — treating the outstanding findings as declined");
				}
				if ("approve".equals(prev.verdict())) {
					recordAnswer(prev, notes);
					return moveOn(dev, "the reviewer approved round " + prev.round());
				}
				if (prev.round() >= maxRounds) {
					recordAnswer(prev, notes);
					return moveOn(dev, "round cap reached (" + maxRounds + ")");
				}
			}
			int number = previous.map(r -> r.round() + 1).orElse(1);
			ArrayNode snapshots = mapper.createArrayNode();
			snapshots.addObject().put("sessionId", dev.id().toString())
					.put("service", Path.of(dev.servicePath()).getFileName().toString())
					.put("repo", dev.repoPath()).put("sha", head).put("path", dev.worktreePath());
			Round round = rounds.insert(devId, STAGE, number, head, snapshots, clip(notes, MAX_SUMMARY));
			setState(dev, SELF_QUEUED, number, maxRounds);
			journal.record(devId, "review_requested", mapper.createObjectNode().put("stage", STAGE).put("round", number)
					.put("sha", head).put("notes", clip(notes, MAX_SUMMARY) == null ? "" : clip(notes, MAX_SUMMARY)));
			developerReminders.remove(devId);
			async.accept(() -> advance(devId));
			return "Review round " + number + " of " + maxRounds + " requested for commit " + head.substring(0, 8)
					+ ". END YOUR TURN NOW — the findings arrive as a new message (or nothing arrives if the reviewer approves). "
					+ "Do not keep working on this branch meanwhile.";
		}
	}

	private void recordAnswer(Round prev, String notes) {
		if (notes != null && !notes.isBlank()) {
			rounds.setAnswer(prev.id(), clip(notes.strip(), MAX_SUMMARY));
		}
	}

	/**
	 * A PR was opened for this session by someone else (the aggregate's PR step, phase 28 track X): from here the loop is stage B —
	 * the PR bot and/or CI, answered through {@code request_review}. No-op for a session without those configured.
	 */
	public void startStageB(UUID devId) {
		synchronized (lock(devId)) {
			SessionEntity dev = sessions.get(devId);
			if (dev.reviewConfig() == null || !(ReviewConfig.botEnabled(dev.reviewConfig()) || ReviewConfig.ciFix(dev.reviewConfig()))) {
				return;
			}
			if (dev.prUrl() == null || dev.prUrl().isBlank()) {
				throw new IllegalStateException("session has no pull request yet");
			}
			if (dev.reviewState() != null && !Set.of(DONE, STOPPED, FAILED).contains(dev.reviewState())) {
				return; // already running
			}
			setState(dev, BOT_WAITING, 0, maxRounds(dev));
			pushedAt.put(devId, java.time.Instant.now());
			parkWhenIdle(devId);
		}
	}

	/** The user's "Request review now" (works with the loop off: the stored block, else the Settings defaults). */
	public String start(UUID devId) {
		synchronized (lock(devId)) {
			SessionEntity dev = sessions.get(devId);
			if (!SessionEntity.SESSION_TYPE_DEVELOPMENT.equals(dev.sessionType()) || dev.reviewOf() != null || dev.parentSessionId() != null) {
				throw new IllegalArgumentException("only a standalone development session has a review loop");
			}
			if (!ReviewConfig.selfEnabled(dev.reviewConfig())) {
				ObjectNode block = dev.reviewConfig() instanceof ObjectNode existing ? existing.deepCopy()
						: (reviewSettings.defaults() instanceof ObjectNode d && !d.isEmpty() ? d.deepCopy() : mapper.createObjectNode());
				ObjectNode self = block.has("self") && block.get("self") instanceof ObjectNode o ? o : block.putObject("self");
				self.put("enabled", true);
				sessionService.updateReviewConfigUnchecked(devId, block);
			}
			return requestReview(devId, null);
		}
	}

	/** ⋯ → "Continue review loop": {@code request_review} on the developer's behalf, once it sits in self_fixing. */
	public String continueLoop(UUID devId) {
		SessionEntity dev = sessions.get(devId);
		if (AWAITING_USER.equals(dev.reviewState())) {
			return retry(devId);
		}
		if (!SELF_FIXING.equals(dev.reviewState())) {
			throw new IllegalStateException("the review loop is " + describe(dev.reviewState()) + " — nothing to continue");
		}
		return requestReview(devId, null);
	}

	/** After a failed push / PR creation: try the pull request step again. A held round is released, not retried. */
	public String retry(UUID devId) {
		synchronized (lock(devId)) {
			SessionEntity dev = sessions.get(devId);
			if (!AWAITING_USER.equals(dev.reviewState())) {
				throw new IllegalStateException("the review loop is " + describe(dev.reviewState()) + " — nothing to retry");
			}
			if (rounds.findHeld(devId).isPresent()) {
				throw new IllegalStateException("a review round is held for your decision — release or skip it");
			}
			Round timedOut = rounds.listStage(devId, ReviewRoundRepository.STAGE_BOT).stream()
					.filter(r -> ReviewRoundRepository.TIMEOUT.equals(r.state())).reduce((a, b) -> b).orElse(null);
			if (timedOut != null && dev.prUrl() != null) {
				BotProfile profile = botProfile(dev);
				if (profile != null && profile.triggerComment() != null && ("comment".equals(profile.rerun()) || "comment".equals(profile.firstRound()))) {
					gitOps.commentOnPr(Path.of(dev.worktreePath()), dev.prUrl(), profile.triggerComment());
					journal.record(devId, "bot_review_triggered", mapper.createObjectNode().put("comment", profile.triggerComment()));
				}
				rounds.restart(timedOut.id(), java.time.Instant.now().minusSeconds(5));
				setState(dev, BOT_WAITING, timedOut.round(), 0);
				return "waiting for the bot again";
			}
			if (dev.prUrl() != null && ciActive(dev) && "FAILURE".equals(dev.prCheckStatus()) && ciRoundCount(devId) >= ciMax(dev)) {
				throw new IllegalStateException("CI is still failing after " + ciMax(dev) + " fix round(s) — fix it yourself, then Stop the loop");
			}
			setState(dev, OPENING_PR, 0, maxRounds(dev));
			prKick.accept(() -> openPr(devId));
			return "retrying the pull request";
		}
	}

	public void stop(UUID devId) {
		synchronized (lock(devId)) {
			SessionEntity dev = sessions.get(devId);
			if (dev.reviewState() == null || Set.of(STOPPED, DONE, FAILED).contains(dev.reviewState())) {
				throw new IllegalStateException("there is no running review loop");
			}
			rounds.latestAny(devId).filter(r -> Set.of(ReviewRoundRepository.QUEUED, ReviewRoundRepository.REVIEWING,
					ReviewRoundRepository.HELD).contains(r.state())).ifPresent(r -> rounds.finish(r.id(), ReviewRoundRepository.STOPPED));
			rounds.listStage(devId, ReviewRoundRepository.STAGE_BOT).stream().filter(r -> ReviewRoundRepository.WAITING.equals(r.state()))
					.forEach(r -> rounds.finish(r.id(), ReviewRoundRepository.STOPPED));
			setState(dev, STOPPED, 0, 0);
			closeReviewers(devId);
		}
	}

	// ------------------------------------------------------------------ reviewer side

	public record FindingInput(String severity, String path, Integer line, String body, String service) {
		public FindingInput(String severity, String path, Integer line, String body) {
			this(severity, path, line, body, null);
		}
	}

	/** {@code submit_review}: the reviewer's one write path. */
	public String submitReview(UUID reviewerId, String verdict, String summary, List<FindingInput> findingInputs) {
		SessionEntity reviewer = sessions.get(reviewerId);
		if (reviewer.reviewOf() == null) {
			throw new IllegalStateException("submit_review is only usable from a loop reviewer session");
		}
		UUID devId = reviewer.reviewOf();
		synchronized (lock(devId)) {
			Round round = rounds.findReviewing(reviewerId).orElseThrow(() -> new IllegalStateException(
					"no review round is waiting for your report (already submitted?)"));
			String v = verdict == null ? "" : verdict.strip().toLowerCase(java.util.Locale.ROOT);
			if (!v.equals("approve") && !v.equals("changes_requested")) {
				throw new IllegalArgumentException("verdict must be 'approve' or 'changes_requested'");
			}
			List<FindingInput> inputs = findingInputs == null ? List.of() : findingInputs;
			if (inputs.size() > MAX_FINDINGS) {
				throw new IllegalArgumentException("at most " + MAX_FINDINGS + " findings per round — keep the most important");
			}
			ArrayNode findings = mapper.createArrayNode();
			int n = 0;
			for (FindingInput f : inputs) {
				String severity = f.severity() == null ? "" : f.severity().strip().toLowerCase(java.util.Locale.ROOT);
				if (!SEVERITIES.contains(severity)) {
					throw new IllegalArgumentException("finding severity must be one of " + SEVERITIES);
				}
				if (f.body() == null || f.body().isBlank()) {
					throw new IllegalArgumentException("every finding needs a body");
				}
				n++;
				String service = groups.checkedService(round, f);
				ObjectNode node = findings.addObject().put("id", "R" + round.round() + "-" + n).put("severity", severity)
						.put("path", clip(f.path() == null ? "" : f.path().strip(), 500)).put("body", clip(f.body().strip(), MAX_TEXT));
				if (f.line() != null && f.line() > 0) {
					node.put("line", f.line());
				}
				if (service != null) {
					node.put("service", service);
				}
			}
			if ("approve".equals(v) && java.util.stream.StreamSupport.stream(findings.spliterator(), false).anyMatch(f -> Set.of("blocker", "major").contains(f.path("severity").asText()))) {
				throw new IllegalArgumentException("approve cannot carry blocker or major findings — use changes_requested");
			}
			String text = clip(summary == null ? "" : summary.strip(), MAX_SUMMARY);
			rounds.complete(round.id(), v, text, findings);
			ObjectNode payload = mapper.createObjectNode().put("stage", round.stage()).put("round", round.round()).put("verdict", v)
					.put("summary", text).put("reviewerId", reviewerId.toString());
			payload.set("findings", findings);
			journal.record(devId, "review_completed", payload);
			journal.record(reviewerId, "review_completed", payload);
			reviewerSettles.remove(reviewerId);
			settleRound(sessions.get(devId), rounds.get(round.id()));
			return "Review round " + round.round() + " submitted (" + v + ", " + findings.size() + " finding(s)). You are done "
					+ "for now — end your turn; you may be asked to re-review after the developer's fixes.";
		}
	}

	/** What a round's verdict does (docs/plan/phase-28 proposal 12a). Caller holds the loop lock. */
	private void settleRound(SessionEntity dev, Round round) {
		if (GroupReviews.isGroupStage(round.stage())) {
			groups.settle(dev, round);
			return;
		}
		int maxRounds = maxRounds(dev);
		boolean approve = "approve".equals(round.verdict());
		boolean noFindings = round.findings().isEmpty();
		if (!SELF_REVIEWING.equals(dev.reviewState())) {
			return; // stopped / closed while the reviewer worked: the result is journaled, nothing more to do
		}
		if (approve && noFindings) {
			moveOn(dev, "the reviewer approved round " + round.round() + " with no findings");
			return;
		}
		if (dev.reviewConfig().path("pauseBeforeFix").asBoolean(false)) {
			rounds.hold(round.id(), round.findings());
			setState(dev, AWAITING_USER, round.round(), maxRounds);
			journal.record(dev.id(), "review_held", mapper.createObjectNode().put("stage", STAGE).put("round", round.round()));
			return;
		}
		deliverFindings(dev, round, round.findings());
	}

	private void deliverFindings(SessionEntity dev, Round round, JsonNode findings) {
		int maxRounds = maxRounds(dev);
		boolean approve = "approve".equals(round.verdict());
		boolean last = round.round() >= maxRounds;
		StringBuilder body = new StringBuilder("verdict: ").append(round.verdict()).append("\nsummary: ").append(round.summary());
		for (JsonNode f : findings) {
			body.append("\n- [").append(f.path("id").asText()).append("] ").append(f.path("severity").asText()).append(' ')
					.append(f.path("path").asText());
			if (f.hasNonNull("line")) {
				body.append(':').append(f.path("line").asInt());
			}
			body.append(" — ").append(f.path("body").asText());
		}
		String instructions;
		if (approve) {
			instructions = "The reviewer APPROVED; these remaining findings are optional. Fix any you agree with, commit, then call "
					+ "request_review (no further review round follows — it just moves on to the pull request).";
		} else if (last) {
			instructions = "This was the LAST review round. Fix what is valid, commit, then call request_review: it will not start "
					+ "another review, it moves on to the pull request. In `notes` say which finding ids you fixed and which you "
					+ "declined, with a reason — that goes into the PR description.";
		} else {
			instructions = "Fix what is valid, commit, then call request_review again. In `notes` say which finding ids you fixed "
					+ "and which you declined, with a reason.";
		}
		String message = "[review] Round " + round.round() + " of " + maxRounds + " by the reviewer:\n"
				+ Untrusted.wrap("review-findings", "round " + round.round(), "the reviewer model", body.toString())
				+ "\n" + instructions;
		setState(dev, SELF_FIXING, round.round(), maxRounds);
		developerReminders.remove(dev.id());
		try {
			sessionService.unhide(dev.id());
			if (!sessionService.deliverOrHold(dev.id(), message)) {
				journal.record(dev.id(), "warning", mapper.createObjectNode().put("message",
						"review findings are waiting in this session's queue — delivered when it is resumed or its budget is raised"));
			}
		} catch (RuntimeException e) {
			log.warn("session {}: could not deliver review findings: {}", dev.id(), e.getMessage());
		}
	}

	/** The user releases a held round: the (possibly trimmed or edited) findings are what the developer receives. */
	public void release(UUID devId, int roundNumber, JsonNode edited) {
		synchronized (lock(devId)) {
			SessionEntity dev = sessions.get(devId);
			Round round = rounds.findHeld(devId).filter(r -> r.round() == roundNumber).orElseThrow(
					() -> new IllegalStateException("round " + roundNumber + " is not held"));
			JsonNode list = edited != null && edited.isArray() ? edited : round.heldFindings();
			ArrayNode clean = mapper.createArrayNode();
			Set<String> known = new java.util.HashSet<>();
			round.heldFindings().forEach(f -> known.add(f.path("id").asText()));
			for (JsonNode f : list) {
				if (!known.contains(f.path("id").asText())) {
					throw new IllegalArgumentException("unknown finding id " + f.path("id").asText());
				}
				ObjectNode copy = (ObjectNode) f.deepCopy();
				copy.put("body", clip(copy.path("body").asText(), MAX_TEXT));
				clean.add(copy);
			}
			rounds.release(round.id(), clean);
			journal.record(devId, "review_released", mapper.createObjectNode().put("stage", round.stage()).put("round", roundNumber)
					.put("delivered", clean.size()));
			boolean stageA = STAGE.equals(round.stage());
			if (GroupReviews.isGroupStage(round.stage())) {
				if (clean.isEmpty()) {
					groups.finish(dev, round.stage(), "the user skipped round " + roundNumber, false, null);
				} else {
					groups.deliver(dev, rounds.get(round.id()), clean);
				}
				return;
			}
			if (clean.isEmpty()) {
				if (stageA) {
					moveOn(dev, "the user skipped round " + roundNumber);
				} else {
					setState(dev, BOT_WAITING, roundNumber, 0); // skipped: the loop carries on (CI / done check)
				}
				return;
			}
			if (stageA) {
				deliverFindings(dev, rounds.get(round.id()), clean);
			} else {
				sendStageBFindings(dev, rounds.get(round.id()), clean);
			}
		}
	}

	// ------------------------------------------------------------------ driving the loop

	/** Starts (or retries starting) the reviewer of a queued round. Single flight per developer. */
	void advance(UUID devId) {
		if (!advancing.add(devId)) {
			return;
		}
		try {
			synchronized (lock(devId)) {
				SessionEntity dev = sessions.find(devId).orElse(null);
				if (dev == null || !SELF_QUEUED.equals(dev.reviewState())) {
					return;
				}
				Round round = rounds.latestAny(devId).filter(r -> ReviewRoundRepository.QUEUED.equals(r.state())).orElse(null);
				if (round == null) {
					return;
				}
				if (GroupReviews.isGroupStage(round.stage())) {
					groups.startReviewer(dev, round);
				} else {
					startReviewer(dev, round);
				}
			}
		} finally {
			advancing.remove(devId);
		}
	}

	private void startReviewer(SessionEntity dev, Round round) {
		Path devTree = Path.of(dev.worktreePath());
		String mergeBase = mergeBase(devTree, dev.baseBranch());
		Round previous = round.round() > 1 ? rounds.find(dev.id(), STAGE, round.round() - 1).orElse(null) : null;
		SessionEntity reviewer = reusableReviewer(dev);
		try {
			if (reviewer != null) {
				git.runOrThrow(Path.of(reviewer.worktreePath()), "reset", "--hard", round.headSha());
				git.runOrThrow(Path.of(reviewer.worktreePath()), "clean", "-fd");
				boolean ancestor = previous != null && git.run(devTree, "merge-base", "--is-ancestor", previous.headSha(), round.headSha()).ok();
				sessionService.deliverOrHold(reviewer.id(), followUpPrompt(dev, round, previous, mergeBase, ancestor));
			} else {
				reviewer = createReviewer(dev, round, mergeBase);
			}
		} catch (IllegalStateException e) {
			if (e.getMessage() != null && e.getMessage().contains("max concurrent sessions")) {
				return; // no free slot yet: stays queued, the tick retries
			}
			failRound(dev, round, "the reviewer could not be started: " + e.getMessage());
			return;
		} catch (RuntimeException e) {
			failRound(dev, round, "the reviewer could not be started: " + e.getMessage());
			return;
		}
		rounds.markReviewing(round.id(), reviewer.id());
		setState(dev, SELF_REVIEWING, round.round(), maxRounds(dev));
		reviewerSettles.remove(reviewer.id());
		parkWhenIdle(dev.id());
	}

	private SessionEntity createReviewer(SessionEntity dev, Round round, String mergeBase) {
		ObjectNode overrides = reviewerOverrides(dev, false, firstPrompt(dev, round, mergeBase));
		JsonNode self = dev.reviewConfig().path("self");
		UUID templateId = self.hasNonNull("templateId") ? UUID.fromString(self.get("templateId").asText()) : null;
		SessionService.CreateOptions options = new SessionService.CreateOptions("review: " + dev.name(), dev.branch(), dev.baseBranch(),
				dev.repoPath(), templateId, overrides, null, false)
				.withSessionType("review").withReviewOf(dev.id(), round.headSha());
		if (dev.rawServicePath() != null) {
			options = options.withServicePath(dev.rawServicePath());
		}
		return sessionService.create(options);
	}

	/**
	 * What a reviewer of {@code subject} is created with (provider/model/effort/permission from {@code review.self}, the subject's
	 * ecosystem/Docker/env, no Slack/reflection/code intelligence, an unattended read-only toolset).
	 *
	 * @param snapshotSet true for a reviewer over exported snapshots: no repository, so no git in its allow-list at all
	 */
	ObjectNode reviewerOverrides(SessionEntity subject, boolean snapshotSet, String kickoffPrompt) {
		JsonNode self = subject.reviewConfig().path("self");
		String provider = self.hasNonNull("provider") ? self.get("provider").asText() : subject.provider();
		ObjectNode overrides = mapper.createObjectNode().put("provider", provider);
		if (self.hasNonNull("model")) {
			overrides.put("model", self.get("model").asText());
		}
		if (self.hasNonNull("effort")) {
			overrides.put("effort", self.get("effort").asText());
		}
		String mode = self.hasNonNull("permissionMode") ? self.get("permissionMode").asText() : subject.permissionMode();
		overrides.put("permissionMode", catalog.get(provider).permissionModes().contains(mode) ? mode : "default");
		if (subject.ecosystemPath() != null) {
			overrides.put("ecosystemPath", subject.ecosystemPath());
		} else {
			overrides.putNull("ecosystemPath");
		}
		if (!subject.contextDirs().isEmpty()) {
			overrides.set("contextDirs", mapper.valueToTree(subject.contextDirs()));
		}
		if (subject.envVars() != null && !subject.envVars().isNull()) {
			overrides.set("envVars", subject.envVars());
		}
		Boolean docker = subject.dockerEnabled();
		String image = subject.dockerImage();
		if (subject.isAggregate() && subject.childConfig() != null) {
			// an aggregate itself runs on the host; its Docker choice lives in childConfig and is what its reviewer follows
			docker = subject.childConfig().path("dockerEnabled").asBoolean(false);
			image = subject.childConfig().hasNonNull("dockerImage") ? subject.childConfig().get("dockerImage").asText() : null;
		}
		overrides.put("dockerEnabled", docker);
		if (docker && image != null) {
			overrides.put("dockerImage", image);
		}
		if (catalog.get(provider).supports("allowedTools")) {
			// found in the first live run: a reviewer in acceptEdits asked for approval of `cat`/`git diff`, and nobody is there
			// to answer in an unattended loop. Pre-approve the read-only inspection set (anything else still prompts).
			overrides.set("allowedTools", mapper.valueToTree(snapshotSet ? REVIEWER_SNAPSHOT_TOOLS : REVIEWER_READ_ONLY_TOOLS));
			// an explicit list replaces the default block list, so the defaults (web, notebook) are repeated here
			List<String> denied = new ArrayList<>(SessionConfigFactory.DEFAULT_DISALLOWED_TOOLS);
			if (!snapshotSet) {
				denied.addAll(REVIEWER_DENIED_TOOLS);
			}
			overrides.set("disallowedTools", mapper.valueToTree(denied));
		}
		overrides.put("slackEnabled", false); // the reviewer posts nothing of its own (decision 21)
		overrides.put("reflectionEnabled", false);
		overrides.put("codeIntelEnabled", false);
		overrides.put("kickoffPrompt", kickoffPrompt);
		return overrides;
	}

	private String firstPrompt(SessionEntity dev, Round round, String mergeBase) {
		return "Review the work of the developer session \"" + dev.name() + "\" (branch `" + dev.branch() + "`, base `" + dev.baseBranch()
				+ "`). Your worktree is a detached checkout of its committed HEAD " + round.headSha() + ". Review exactly the range "
				+ "`git diff " + mergeBase + ".." + round.headSha() + "` (and `git log` for the commits). Round 1 of "
				+ maxRounds(dev) + ".\n" + notesBlock(round) + "\nWhen done, call submit_review (sessionId " + "<yours, see your system prompt>"
				+ ").";
	}

	private String followUpPrompt(SessionEntity dev, Round round, Round previous, String mergeBase, boolean ancestor) {
		StringBuilder sb = new StringBuilder("Round ").append(round.round()).append(" of ").append(maxRounds(dev))
				.append(". Your checkout now is the developer's new HEAD ").append(round.headSha()).append(". ");
		if (ancestor) {
			sb.append("Review what changed since your last round: `git diff ").append(previous.headSha()).append("..").append(round.headSha())
					.append("`, and check whether your earlier findings were addressed.");
		} else {
			sb.append("The developer rewrote history (amend/rebase), so the previous range no longer exists: do a FULL re-review of `git diff ")
					.append(mergeBase).append("..").append(round.headSha()).append("`.");
		}
		if (previous != null && previous.findings() != null && !previous.findings().isEmpty()) {
			sb.append("\nYour previous findings: ");
			previous.findings().forEach(f -> sb.append("[").append(f.path("id").asText()).append("] ").append(f.path("path").asText()).append("; "));
		}
		sb.append('\n').append(notesBlock(round)).append("\nReport with submit_review again.");
		return sb.toString();
	}

	private static String notesBlock(Round round) {
		return round.notes() == null || round.notes().isBlank() ? ""
				: "The developer's notes for this round:\n" + Untrusted.wrap("developer-notes", "round " + round.round(),
				"the developer agent", round.notes());
	}

	SessionEntity reusableReviewer(SessionEntity dev) {
		List<SessionEntity> all = sessions.findReviewersOf(dev.id());
		for (int i = all.size() - 1; i >= 0; i--) {
			SessionState s = all.get(i).state();
			if (s != SessionState.CLOSED && s != SessionState.CLOSING && s != SessionState.FAILED && s != SessionState.CRASHED) {
				return all.get(i);
			}
		}
		return null;
	}

	/** The reviewer could not do its round: tell the developer and move on as if the cap were reached. Caller holds the lock. */
	void failRound(SessionEntity dev, Round round, String why) {
		if (GroupReviews.isGroupStage(round.stage())) {
			groups.roundFailed(dev, round, why);
			return;
		}
		rounds.finish(round.id(), ReviewRoundRepository.FAILED);
		journal.record(dev.id(), "warning", mapper.createObjectNode().put("message", "review round " + round.round() + " failed: " + why));
		String result = moveOn(dev, "round " + round.round() + " failed (" + why + ")");
		try {
			sessionService.deliverOrHold(dev.id(), "[review] The review could not be completed: " + why + ". " + result);
		} catch (RuntimeException e) {
			log.warn("session {}: could not report the failed review round: {}", dev.id(), e.getMessage());
		}
	}

	/** End of stage A (decision 4): the PR comes next — opened by Artus ({@code auto}) or by someone else ({@code manual}). */
	private String moveOn(SessionEntity dev, String reason) {
		boolean auto = !"manual".equals(dev.reviewConfig().path("openPr").asText("auto"));
		setState(dev, auto ? OPENING_PR : WAITING_FOR_PR, 0, maxRounds(dev));
		closeReviewers(dev.id());
		if (auto) {
			prKick.accept(() -> openPr(dev.id()));
		}
		return "The self-review is finished (" + reason + "). " + (auto ? "Artus opens the pull request next." : "Open the pull request yourself when ready.")
				+ " End your turn — nothing more is needed for the review.";
	}

	/**
	 * Stage A → PR (R3): push the branch and open the pull request, or just push new commits when one exists already.
	 * The slow part (git push, gh, a draft turn) runs outside the loop lock; the result is applied only if the loop is
	 * still waiting for it. A failure parks the loop in awaiting_user with the reason ("Retry" / "Stop").
	 */
	void openPr(UUID devId) {
		if (!opening.add(devId)) {
			return;
		}
		try {
			SessionEntity dev = sessions.find(devId).orElse(null);
			if (dev == null || !OPENING_PR.equals(dev.reviewState())) {
				return;
			}
			ReviewPrService.Outcome outcome;
			try {
				outcome = prs.openOrPush(dev);
			} catch (RuntimeException e) {
				synchronized (lock(devId)) {
					SessionEntity now = sessions.get(devId);
					if (OPENING_PR.equals(now.reviewState())) {
						setState(now, AWAITING_USER, 0, maxRounds(now));
						journal.record(devId, "warning", mapper.createObjectNode().put("message",
								"the review loop could not open the pull request: " + e.getMessage() + " — fix it, then use ⋯ → Continue review loop"));
					}
				}
				return;
			}
			synchronized (lock(devId)) {
				SessionEntity now = sessions.get(devId);
				if (OPENING_PR.equals(now.reviewState())) {
					journal.record(devId, "review_pr_opened", mapper.createObjectNode().put("url", outcome.url()).put("opened", outcome.opened()));
					afterPr(now);
				}
			}
		} finally {
			opening.remove(devId);
		}
	}

	/** The PR exists: stage B (bot / CI fixing) is next when it is configured (R4), otherwise the loop is done. */
	private void afterPr(SessionEntity dev) {
		boolean stageB = ReviewConfig.botEnabled(dev.reviewConfig()) || ReviewConfig.ciFix(dev.reviewConfig());
		setState(dev, stageB ? BOT_WAITING : DONE, 0, maxRounds(dev));
		ParentReviewService parentReview = parentReviews();
		if (parentReview != null) {
			async.accept(() -> parentReview.linkChildren(dev)); // a parent's PR exists: the children's descriptions list it
		}
		if (stageB) {
			pushedAt.put(dev.id(), java.time.Instant.now());
			parkWhenIdle(dev.id()); // a session waiting for the bot / CI gives its slot back
		}
	}

	void closeReviewers(UUID devId) {
		for (SessionEntity reviewer : sessions.findReviewersOf(devId)) {
			if (reviewer.state() == SessionState.CLOSED || reviewer.state() == SessionState.CLOSING) {
				continue;
			}
			async.accept(() -> {
				try {
					sessionService.close(reviewer.id(), "discard", null);
				} catch (RuntimeException e) {
					log.warn("review loop {}: could not close reviewer {}: {}", devId, reviewer.id(), e.getMessage());
				}
			});
		}
	}

	// ------------------------------------------------------------------ events and the tick

	@EventListener
	public void onTurnSettled(TurnSettled event) {
		async.accept(() -> {
			try {
				turnSettled(event.sessionId());
			} catch (RuntimeException e) {
				log.warn("review loop: turn-settled handling failed for {}: {}", event.sessionId(), e.getMessage());
			}
		});
	}

	void turnSettled(UUID id) {
		SessionEntity s = sessions.find(id).orElse(null);
		if (s == null) {
			return;
		}
		if (s.reviewOf() != null) {
			reviewerSettled(s);
		} else if (s.reviewState() != null) {
			developerSettled(s);
		}
	}

	private void reviewerSettled(SessionEntity reviewer) {
		UUID devId = reviewer.reviewOf();
		synchronized (lock(devId)) {
			Round round = rounds.findReviewing(reviewer.id()).orElse(null);
			if (round == null) {
				sessionService.parkIfIdle(reviewer.id()); // reported (or nothing asked): give the slot back
				return;
			}
			int times = reviewerSettles.merge(reviewer.id(), 1, Integer::sum);
			if (times == 1) {
				try {
					sessionService.sendUserMessage(reviewer.id(), "You went idle without calling submit_review. Report your review "
							+ "now with submit_review (verdict, summary, findings) — it is the only way your result reaches the developer.");
					journal.record(reviewer.id(), "warning", mapper.createObjectNode().put("message", "went idle without reporting — reminded to call submit_review"));
				} catch (RuntimeException e) {
					log.warn("review loop {}: could not remind reviewer {}: {}", devId, reviewer.id(), e.getMessage());
				}
			} else {
				SessionEntity dev = sessions.get(devId);
				failRound(dev, round, "the reviewer finished twice without submitting a review");
			}
		}
	}

	private void developerSettled(SessionEntity dev) {
		String state = dev.reviewState();
		if (SELF_QUEUED.equals(state) || SELF_REVIEWING.equals(state) || BOT_WAITING.equals(state)) {
			sessionService.parkIfIdle(dev.id()); // decision 13: a session waiting for a review gives its slot back
		} else if ((SELF_FIXING.equals(state) && !dev.isAggregate() && !GroupReviews.isGroupStage(latestStage(dev.id()))) || BOT_FIXING.equals(state)) {
			// an aggregate routes findings itself; a parent in a group review is waiting for its children, not silent
			synchronized (lock(dev.id())) {
				if (developerReminders.merge(dev.id(), 1, Integer::sum) == 1) {
					try {
						sessionService.sendUserMessage(dev.id(), "[review] You ended your turn without calling request_review. Commit your "
								+ "fixes and call request_review — or say why you are not changing anything.");
					} catch (RuntimeException e) {
						log.warn("review loop {}: could not remind the developer: {}", dev.id(), e.getMessage());
					}
				} else if (developerReminders.get(dev.id()) == 2) {
					journal.record(dev.id(), "warning", mapper.createObjectNode().put("message",
							"the review loop is waiting for the developer — send a message, or use ⋯ → Continue review loop"));
				}
			}
		}
	}

	void parkWhenIdle(UUID devId) {
		async.accept(() -> sessionService.parkIfIdle(devId));
	}

	@EventListener
	public void onSessionClosed(SessionClosed event) {
		async.accept(() -> {
			try {
				sessionClosed(event);
			} catch (RuntimeException e) {
				log.warn("review loop: close handling failed for {}: {}", event.sessionId(), e.getMessage());
			}
		});
	}

	void sessionClosed(SessionClosed event) {
		if (event.reviewOf() != null) {
			synchronized (lock(event.reviewOf())) {
				SessionEntity dev = sessions.find(event.reviewOf()).orElse(null);
				Round round = rounds.latestAny(event.reviewOf()).orElse(null);
				if (dev != null && round != null && ReviewRoundRepository.REVIEWING.equals(round.state())
						&& event.sessionId().equals(round.reviewerSessionId()) && SELF_REVIEWING.equals(dev.reviewState())) {
					failRound(dev, round, "the reviewer session was closed");
				}
			}
			return;
		}
		SessionEntity dev = sessions.find(event.sessionId()).orElse(null);
		if (dev != null && dev.reviewState() != null) {
			synchronized (lock(dev.id())) {
				closeReviewers(dev.id());
			}
		}
	}

	@Scheduled(fixedDelay = 30_000)
	void tick() {
		try {
			for (SessionEntity dev : sessions.findByReviewState(List.of(SELF_QUEUED, SELF_REVIEWING, OPENING_PR, WAITING_FOR_PR, BOT_WAITING))) {
				if (dev.state() == SessionState.CLOSED || dev.state() == SessionState.CLOSING || dev.state() == SessionState.FAILED) {
					synchronized (lock(dev.id())) {
						setState(dev, STOPPED, 0, 0); // the developer is gone: nothing left to drive
						closeReviewers(dev.id());
					}
					continue;
				}
				switch (dev.reviewState()) {
					case SELF_QUEUED -> advance(dev.id());
					case SELF_REVIEWING -> checkReviewer(dev);
					case OPENING_PR -> prKick.accept(() -> openPr(dev.id()));
					case BOT_WAITING -> prKick.accept(() -> pollStageB(dev.id()));
					default -> watchForPr(dev);
				}
			}
		} catch (RuntimeException e) {
			log.warn("review loop tick failed: {}", e.getMessage());
		}
	}

	/** openPr: manual — somebody else (the Git panel, the agent) opened the PR; the loop carries on from there. */
	private void watchForPr(SessionEntity dev) {
		if (dev.prUrl() == null || dev.prUrl().isBlank()) {
			return;
		}
		synchronized (lock(dev.id())) {
			SessionEntity now = sessions.get(dev.id());
			if (WAITING_FOR_PR.equals(now.reviewState()) && now.prUrl() != null) {
				journal.record(dev.id(), "review_pr_opened", mapper.createObjectNode().put("url", now.prUrl()).put("opened", false));
				afterPr(now);
			}
		}
	}

	/** A reviewer a restart interrupted is resumed; one that is gone for good fails its round. */
	private void checkReviewer(SessionEntity dev) {
		synchronized (lock(dev.id())) {
			SessionEntity fresh = sessions.get(dev.id());
			Round round = rounds.latestAny(dev.id()).filter(r -> ReviewRoundRepository.REVIEWING.equals(r.state())).orElse(null);
			if (!SELF_REVIEWING.equals(fresh.reviewState()) || round == null || round.reviewerSessionId() == null) {
				return;
			}
			SessionEntity reviewer = sessions.find(round.reviewerSessionId()).orElse(null);
			if (reviewer == null || reviewer.state() == SessionState.CLOSED || reviewer.state() == SessionState.FAILED) {
				failRound(fresh, round, "the reviewer session is gone");
			} else if (reviewer.state() == SessionState.CRASHED) {
				// Found live: stopping the backend SIGTERMs the sidecars, which then look like a plain crash (no reason) after the
				// restart. A reviewer is cheap to resume, so a crash gets one retry (a restart-caused one any number: it may only be
				// waiting for a free slot); the conversation is resumed, so it is told to carry on — the round request it already got
				// would not make it act again by itself.
				boolean restart = SessionService.CRASH_BACKEND_RESTART.equals(reviewer.crashReason());
				if (restart || reviewerResumes.merge(reviewer.id(), 1, Integer::sum) <= 1) {
					try {
						sessionService.resume(reviewer.id());
						sessionService.deliverOrHold(reviewer.id(), "[review] Your session was interrupted and has been resumed. If you have "
								+ "not yet submitted this round's review, finish it now and call submit_review (verdict, summary, findings); "
								+ "if you already did, just end your turn.");
					} catch (RuntimeException e) {
						log.debug("review loop {}: reviewer resume deferred: {}", dev.id(), e.getMessage()); // e.g. at the cap: retry next tick
					}
				} else {
					failRound(fresh, round, "the reviewer session crashed again after being resumed");
				}
			}
		}
	}


	/** Refuses a dirty worktree (file list in the error) and returns the HEAD commit. */
	private String requireCommitted(SessionEntity dev) {
		Path worktree = Path.of(dev.worktreePath());
		List<String> dirty = worktrees.dirtyFiles(worktree);
		if (!dirty.isEmpty()) {
			throw new IllegalStateException("you have uncommitted changes — the review sees committed work only. Commit "
					+ "them, then call request_review again. Uncommitted: "
					+ String.join(", ", dirty.size() > 15 ? dirty.subList(0, 15) : dirty)
					+ (dirty.size() > 15 ? " … (+" + (dirty.size() - 15) + " more)" : ""));
		}
		return git.runOrThrow(worktree, "rev-parse", "HEAD").stdout().strip();
	}

	// ------------------------------------------------------------------ stage B: the PR bot and CI

	/** {@code request_review} after bot / CI findings: push the fixes, re-trigger the bot if the profile needs it, wait again. */
	private String requestBotRound(SessionEntity dev, String notes) {
		Path worktree = Path.of(dev.worktreePath());
		String head = requireCommitted(dev);
		Round last = lastDelivered(dev.id());
		if (head.equals(dev.prHeadSha())) {
			if (last != null) {
				recordAnswer(last, notes);
			}
			setState(dev, DONE, 0, 0);
			return "Nothing new was committed since the last findings — treating them as declined. The review loop is finished.";
		}
		gitOps.push(worktree, dev.branch());
		sessions.attachPr(dev.id(), dev.prUrl(), head); // new head: the CI status goes back to PENDING
		pushedAt.put(dev.id(), java.time.Instant.now());
		if (last != null) {
			recordAnswer(last, notes);
		}
		StringBuilder what = new StringBuilder("Artus pushed your commits to the pull request.");
		BotProfile profile = botProfile(dev);
		List<Round> botRounds = rounds.listStage(dev.id(), ReviewRoundRepository.STAGE_BOT);
		int maxBot = dev.reviewConfig().path("bot").path("maxRounds").asInt(ReviewConfig.DEFAULT_BOT_ROUNDS);
		if (profile != null && last != null && ReviewRoundRepository.STAGE_BOT.equals(last.stage())
				&& !"none".equals(profile.rerun()) && botRounds.size() < maxBot) {
			if ("comment".equals(profile.rerun())) {
				gitOps.commentOnPr(worktree, dev.prUrl(), profile.triggerComment());
				journal.record(dev.id(), "bot_review_triggered", mapper.createObjectNode().put("comment", profile.triggerComment()));
				what.append(" Posted \"").append(profile.triggerComment()).append("\" to trigger the next bot round.");
			}
			rounds.insertWaiting(dev.id(), botRounds.size() + 1, head, java.time.Instant.now().minusSeconds(5)); // 5 s of clock-skew slack
		}
		setState(dev, BOT_WAITING, botRounds.size(), maxBot);
		parkWhenIdle(dev.id());
		return what + " END YOUR TURN — further findings (bot or CI) arrive as a new message.";
	}

	private BotProfile botProfile(SessionEntity dev) {
		return ReviewConfig.botEnabled(dev.reviewConfig())
				? reviewSettings.profile(dev.reviewConfig().path("bot").path("profile").asText("")).orElse(null) : null;
	}

	/** CI fixing is active when configured and the PR-check poller is on (otherwise nothing would ever report). */
	private boolean ciActive(SessionEntity dev) {
		if (!ReviewConfig.ciFix(dev.reviewConfig())) {
			return false;
		}
		if (!settings.current().prChecksEnabled()) {
			if (ciInactiveNoted.add(dev.id())) {
				journal.record(dev.id(), "warning", mapper.createObjectNode().put("message",
						"CI fixing is inactive: Settings → PR checks is off, so nothing reports the CI status"));
			}
			return false;
		}
		return true;
	}

	private Round lastDelivered(UUID devId) {
		return java.util.stream.Stream.concat(rounds.listStage(devId, ReviewRoundRepository.STAGE_BOT).stream(),
						rounds.listStage(devId, ReviewRoundRepository.STAGE_CI).stream())
				.filter(r -> ReviewRoundRepository.COMPLETED.equals(r.state()) && r.findings() != null && !r.findings().isEmpty())
				.max(java.util.Comparator.comparing(Round::startedAt)).orElse(null);
	}

	/** One poll of a loop in bot_waiting. Single flight; the slow gh calls run outside the loop lock. */
	void pollStageB(UUID devId) {
		if (!polling.add(devId)) {
			return;
		}
		try {
			SessionEntity dev = sessions.find(devId).orElse(null);
			if (dev == null || !BOT_WAITING.equals(dev.reviewState()) || dev.prUrl() == null || dev.prUrl().isBlank()) {
				return;
			}
			Path worktree = Path.of(dev.worktreePath());
			GitOpsService.PrLive live;
			try {
				live = gitOps.prLive(worktree, dev.prUrl());
			} catch (RuntimeException e) {
				log.debug("review loop {}: PR status unavailable, retrying next tick: {}", devId, e.getMessage());
				return;
			}
			if (!"OPEN".equals(live.state())) {
				synchronized (lock(devId)) {
					SessionEntity now = sessions.get(devId);
					if (BOT_WAITING.equals(now.reviewState())) {
						rounds.listStage(devId, ReviewRoundRepository.STAGE_BOT).stream().filter(r -> ReviewRoundRepository.WAITING.equals(r.state()))
								.forEach(r -> rounds.finish(r.id(), ReviewRoundRepository.STOPPED));
						journal.record(devId, "review_pr_opened", mapper.createObjectNode().put("url", now.prUrl()).put("state", live.state()));
						setState(now, DONE, 0, 0);
					}
				}
				return;
			}
			boolean bot = ReviewConfig.botEnabled(dev.reviewConfig());
			BotProfile profile = botProfile(dev);
			if (bot && profile == null) {
				awaitUser(dev, "the configured bot profile no longer exists (Settings → Review) — restore it, then Retry");
				return;
			}
			List<Round> botRounds = rounds.listStage(devId, ReviewRoundRepository.STAGE_BOT);
			Round waiting = botRounds.stream().filter(r -> ReviewRoundRepository.WAITING.equals(r.state())).findFirst().orElse(null);
			if (bot && botRounds.isEmpty()) {
				java.time.Instant started = live.createdAt(); // an on_open bot can answer before this row exists
				if ("comment".equals(profile.firstRound())) {
					gitOps.commentOnPr(worktree, dev.prUrl(), profile.triggerComment());
					journal.record(devId, "bot_review_triggered", mapper.createObjectNode().put("comment", profile.triggerComment()));
					started = java.time.Instant.now().minusSeconds(5);
				}
				waiting = rounds.insertWaiting(devId, 1, live.headSha(), started);
			}
			if (waiting != null) {
				BotActivity activity = gitOps.botActivity(worktree, dev.prUrl());
				boolean checkDone = "check_run".equals(profile.doneSignal())
						&& gitOps.checkRunCompleted(worktree, dev.prUrl(), waiting.headSha(), profile.checkRunName());
				BotReviewDetector.Detection detection = BotReviewDetector.detect(profile, waiting.startedAt(), java.time.Instant.now(), activity, checkDone);
				switch (detection.status()) {
					case WAITING, QUIET -> {
						return;
					}
					case TIMEOUT -> {
						synchronized (lock(devId)) {
							if (BOT_WAITING.equals(sessions.get(devId).reviewState())) {
								rounds.finish(waiting.id(), ReviewRoundRepository.TIMEOUT);
								awaitUser(sessions.get(devId), "the PR bot (" + profile.name() + ") did not answer within " + profile.timeoutMinutes()
										+ " minutes — Retry re-triggers it, or Stop the loop");
							}
						}
						return;
					}
					case CLEAN -> {
						synchronized (lock(devId)) {
							if (BOT_WAITING.equals(sessions.get(devId).reviewState())) {
								rounds.completeBot(waiting.id(), mapper.createArrayNode(), "the bot found nothing");
								journal.record(devId, "review_completed", mapper.createObjectNode().put("stage", "B").put("round", waiting.round())
										.put("summary", "the bot found nothing").set("findings", mapper.createArrayNode()));
							}
						}
					}
					case READY -> {
						botRoundReady(dev, waiting, detection, live);
						return;
					}
				}
			}
			ciAndDone(sessions.get(devId), live, bot);
		} catch (RuntimeException e) {
			log.warn("review loop {}: stage B poll failed: {}", devId, e.getMessage());
		} finally {
			polling.remove(devId);
		}
	}

	private void botRoundReady(SessionEntity dev, Round round, BotReviewDetector.Detection detection, GitOpsService.PrLive live) {
		ArrayNode findings = mapper.createArrayNode();
		for (BotReviewDetector.Finding f : detection.findings()) {
			ObjectNode n = findings.addObject().put("id", f.id()).put("severity", "unknown").put("source", "bot")
					.put("body", clip(f.body(), MAX_BOT_TEXT));
			if (f.path() != null) {
				n.put("path", f.path());
			}
			if (f.line() != null) {
				n.put("line", f.line());
			}
		}
		SessionEntity fresh = sessions.get(dev.id());
		boolean ciIncluded = false;
		if (ciActive(fresh) && "FAILURE".equals(fresh.prCheckStatus()) && !ciDelivered(fresh) && ciRoundCount(fresh.id()) < ciMax(fresh)) {
			// CI already failed when the bot's round is collected: both go back in ONE message
			ciIncluded = addCiFindings(fresh, findings);
		}
		synchronized (lock(dev.id())) {
			SessionEntity now = sessions.get(dev.id());
			if (!BOT_WAITING.equals(now.reviewState())) {
				return;
			}
			rounds.completeBot(round.id(), findings, "the PR bot reported " + detection.findings().size() + " item(s)");
			ObjectNode payload = mapper.createObjectNode().put("stage", "B").put("round", round.round())
					.put("summary", "the PR bot reported " + detection.findings().size() + " item(s)");
			payload.set("findings", findings);
			journal.record(dev.id(), "review_completed", payload);
			if (ciIncluded) {
				journal.record(dev.id(), "ci_failure_delivered", mapper.createObjectNode().put("round", round.round()).put("sha", now.prHeadSha()));
			}
			deliverStageB(now, rounds.get(round.id()), findings);
		}
	}

	/** Appends the failing checks (name, link, log tail) as {@code source: ci} findings; false when none could be collected. */
	private boolean addCiFindings(SessionEntity dev, ArrayNode findings) {
		List<GitOpsService.FailedCheck> failed;
		try {
			failed = gitOps.failedChecks(Path.of(dev.worktreePath()), dev.prUrl(), CI_LOG_PER_CHECK, CI_LOG_TOTAL);
		} catch (RuntimeException e) {
			log.warn("review loop {}: could not collect the failing checks: {}", dev.id(), e.getMessage());
			return false;
		}
		if (failed.isEmpty()) {
			return false;
		}
		int n = 0;
		for (GitOpsService.FailedCheck c : failed) {
			n++;
			findings.addObject().put("id", "ci-" + n).put("severity", "unknown").put("source", "ci").put("head", dev.prHeadSha())
					.put("path", c.name()).put("body", (c.url() == null ? "" : c.url() + "\n") + c.logTail());
		}
		return true;
	}

	private int ciMax(SessionEntity dev) {
		return dev.reviewConfig().path("ci").path("maxRounds").asInt(ReviewConfig.DEFAULT_CI_ROUNDS);
	}

	private List<Round> stageBRounds(UUID devId) {
		List<Round> all = new ArrayList<>(rounds.listStage(devId, ReviewRoundRepository.STAGE_BOT));
		all.addAll(rounds.listStage(devId, ReviewRoundRepository.STAGE_CI));
		return all;
	}

	private static boolean hasCi(Round r) {
		if (r.findings() == null) {
			return false;
		}
		for (JsonNode f : r.findings()) {
			if ("ci".equals(f.path("source").asText())) {
				return true;
			}
		}
		return false;
	}

	private int ciRoundCount(UUID devId) {
		return (int) stageBRounds(devId).stream().filter(ReviewLoopService::hasCi).count();
	}

	/** Failures of this head were already sent to the developer (a pending fix is not a new failure). */
	private boolean ciDelivered(SessionEntity dev) {
		for (Round r : stageBRounds(dev.id())) {
			if (r.findings() == null) {
				continue;
			}
			for (JsonNode f : r.findings()) {
				if ("ci".equals(f.path("source").asText()) && java.util.Objects.equals(f.path("head").asText(null), dev.prHeadSha())) {
					return true;
				}
			}
		}
		return false;
	}

	/** No bot round is waiting: red CI goes back to the developer; otherwise the loop is done once bot and CI are. */
	private void ciAndDone(SessionEntity dev, GitOpsService.PrLive live, boolean bot) {
		boolean ci = ciActive(dev);
		String status = dev.prCheckStatus();
		if (ci && "FAILURE".equals(status)) {
			if (ciDelivered(dev)) {
				return; // already sent; the fix has not been pushed yet
			}
			if (ciRoundCount(dev.id()) >= ciMax(dev)) {
				awaitUser(dev, "CI is still failing after " + ciMax(dev) + " fix round(s) — fix it yourself, then Stop the loop (or Retry)");
				return;
			}
			ArrayNode findings = mapper.createArrayNode();
			if (!addCiFindings(dev, findings)) {
				return; // nothing to report yet (checks still settling): look again next tick
			}
			synchronized (lock(dev.id())) {
				SessionEntity now = sessions.get(dev.id());
				if (!BOT_WAITING.equals(now.reviewState())) {
					return;
				}
				int number = rounds.listStage(dev.id(), ReviewRoundRepository.STAGE_CI).size() + 1;
				Round round = rounds.insertCompleted(dev.id(), ReviewRoundRepository.STAGE_CI, number, now.prHeadSha(), findings, "failing CI checks");
				journal.record(dev.id(), "ci_failure_delivered", mapper.createObjectNode().put("round", number).put("sha", now.prHeadSha()));
				deliverStageB(now, round, findings);
			}
			return;
		}
		boolean botFinished = !bot || !rounds.listStage(dev.id(), ReviewRoundRepository.STAGE_BOT).isEmpty()
				&& rounds.listStage(dev.id(), ReviewRoundRepository.STAGE_BOT).stream().noneMatch(r -> ReviewRoundRepository.WAITING.equals(r.state()));
		// when the current head was pushed: remembered in memory, and — surviving a backend restart (found live) — the start of the
		// newest bot/CI round, which Artus opens right after pushing
		java.time.Instant since = pushedAt.getOrDefault(dev.id(), live.createdAt());
		for (Round r : stageBRounds(dev.id())) {
			if (r.startedAt() != null && r.startedAt().isAfter(since)) {
				since = r.startedAt();
			}
		}
		// an empty rollup is "pending" forever, so a repo without checks would never finish: after a grace period it counts as settled
		boolean ciSettled = !ci || "SUCCESS".equals(status)
				|| ("PENDING".equals(status) && java.time.Instant.now().isAfter(since.plus(CI_GRACE)));
		if (botFinished && ciSettled) {
			synchronized (lock(dev.id())) {
				SessionEntity now = sessions.get(dev.id());
				if (BOT_WAITING.equals(now.reviewState())) {
					setState(now, DONE, 0, 0);
				}
			}
		}
	}

	/** Bot and/or CI findings reach the developer (or wait for the user's release). Caller holds the loop lock. */
	private void deliverStageB(SessionEntity dev, Round round, ArrayNode findings) {
		if (dev.reviewConfig().path("pauseBeforeFix").asBoolean(false)) {
			rounds.hold(round.id(), findings);
			setState(dev, AWAITING_USER, round.round(), 0);
			journal.record(dev.id(), "review_held", mapper.createObjectNode().put("stage", round.stage()).put("round", round.round()));
			return;
		}
		sendStageBFindings(dev, round, findings);
	}

	private void sendStageBFindings(SessionEntity dev, Round round, JsonNode findings) {
		StringBuilder bot = new StringBuilder();
		StringBuilder ci = new StringBuilder();
		for (JsonNode f : findings) {
			StringBuilder target = "ci".equals(f.path("source").asText()) ? ci : bot;
			target.append("- [").append(f.path("id").asText()).append("] ");
			if (f.hasNonNull("path")) {
				target.append(f.path("path").asText());
				if (f.hasNonNull("line")) {
					target.append(':').append(f.path("line").asInt());
				}
				target.append(" — ");
			}
			target.append(f.path("body").asText()).append('\n');
		}
		StringBuilder message = new StringBuilder("[review] ");
		if (bot.length() > 0) {
			message.append("The pull request bot left comments:\n")
					.append(Untrusted.wrap("bot-review", "round " + round.round(), "the PR bot", Untrusted.defangMentions(bot.toString())));
		}
		if (ci.length() > 0) {
			message.append(bot.length() > 0 ? "\n" : "CI is failing on the pull request:\n")
					.append(bot.length() > 0 ? "CI is also failing:\n" : "")
					.append(Untrusted.wrap("ci-failure", "head " + (dev.prHeadSha() == null ? "?" : dev.prHeadSha().substring(0, Math.min(8, dev.prHeadSha().length()))),
							"the CI logs (they may quote text from the code under test)", ci.toString()));
		}
		message.append("\nFix what is valid, commit, then call request_review: Artus pushes your commits")
				.append(bot.length() > 0 ? " and asks the bot for another round" : "")
				.append(". In `notes` say which finding ids you declined, with a reason.");
		String text = message.length() <= MAX_MESSAGE ? message.toString() : message.substring(0, MAX_MESSAGE) + "…";
		setState(dev, BOT_FIXING, round.round(), 0);
		developerReminders.remove(dev.id());
		try {
			sessionService.unhide(dev.id());
			if (!sessionService.deliverOrHold(dev.id(), text)) {
				journal.record(dev.id(), "warning", mapper.createObjectNode().put("message",
						"review findings are waiting in this session's queue — delivered when it is resumed or its budget is raised"));
			}
		} catch (RuntimeException e) {
			log.warn("session {}: could not deliver the stage B findings: {}", dev.id(), e.getMessage());
		}
	}

	private void awaitUser(SessionEntity dev, String why) {
		synchronized (lock(dev.id())) {
			setState(dev, AWAITING_USER, 0, 0);
			journal.record(dev.id(), "warning", mapper.createObjectNode().put("message", "review loop: " + why));
		}
	}

	// ------------------------------------------------------------------ helpers

	private void requireLoopSession(SessionEntity dev) {
		if (dev.reviewOf() != null) {
			throw new IllegalStateException("request_review is for the developer session, not a reviewer");
		}
		if (dev.parentSessionId() != null && !BOT_FIXING.equals(dev.reviewState())) {
			throw new IllegalStateException("child sessions are not reviewed on their own — their coordinator's review covers them; "
					+ "report your result with report_result (request_review is only for answering the PR bot's or CI's findings)");
		}
		if (dev.reviewConfig() == null || dev.reviewConfig().isNull()) {
			throw new IllegalStateException("no review loop is configured for this session");
		}
	}

	void setState(SessionEntity dev, String state, int round, int maxRounds) {
		sessions.updateReviewState(dev.id(), state);
		if (DONE.equals(state) || STOPPED.equals(state) || FAILED.equals(state)) {
			ReviewLoopEnded ended = new ReviewLoopEnded(dev.id(), dev.parentSessionId(), state);
			async.accept(() -> events.publishEvent(ended)); // off this lock: an aggregate's listener takes its own
		}
		journal.record(dev.id(), "review_loop_changed", mapper.createObjectNode().put("state", state).put("stage", STAGE)
				.put("round", round).put("maxRounds", maxRounds));
	}

	static int maxRounds(SessionEntity dev) {
		return dev.reviewConfig().path("self").path("maxRounds").asInt(ReviewConfig.DEFAULT_SELF_ROUNDS);
	}

	private String mergeBase(Path worktree, String base) {
		for (String ref : List.of(base, "origin/" + base)) {
			var r = git.run(worktree, "merge-base", ref, "HEAD");
			if (r.ok() && !r.stdout().isBlank()) {
				return r.stdout().strip();
			}
		}
		throw new IllegalStateException("cannot find the merge base with " + base + " — is the base branch present?");
	}

	private long count(Path worktree, String range) {
		return Long.parseLong(git.runOrThrow(worktree, "rev-list", "--count", range).stdout().strip());
	}

	static String clip(String text, int max) {
		return text == null ? null : text.length() <= max ? text : text.substring(0, max) + "…";
	}

	static String describe(String state) {
		return state == null ? "not started" : state.replace('_', ' ');
	}

	/** REST view: the loop state and its rounds. */
	public ObjectNode view(UUID devId) {
		SessionEntity dev = sessions.get(devId);
		ObjectNode out = mapper.createObjectNode();
		out.put("state", dev.reviewState());
		out.set("config", dev.reviewConfig());
		ArrayNode list = out.putArray("rounds");
		for (Round r : rounds.list(devId)) {
			ObjectNode n = list.addObject().put("stage", r.stage()).put("round", r.round()).put("state", r.state())
					.put("sha", r.headSha()).put("verdict", r.verdict()).put("summary", r.summary())
					.put("reviewerId", r.reviewerSessionId() == null ? null : r.reviewerSessionId().toString());
			n.put("answer", r.answer());
			n.set("findings", r.findings());
			n.set("heldFindings", r.heldFindings());
		}
		return out;
	}
}
