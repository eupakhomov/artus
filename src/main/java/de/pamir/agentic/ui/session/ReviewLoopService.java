package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.config.SettingsService;
import de.pamir.agentic.ui.git.GitCommandRunner;
import de.pamir.agentic.ui.git.GitOpsService;
import de.pamir.agentic.ui.git.GitWorktreeService;
import de.pamir.agentic.ui.journal.JournalPublisher;
import de.pamir.agentic.ui.review.ReviewConfig;
import de.pamir.agentic.ui.review.ReviewRoundRepository;
import de.pamir.agentic.ui.review.ReviewRoundRepository.Round;
import de.pamir.agentic.ui.review.ReviewSettingsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.stream.StreamSupport;

/**
 * Track R, stage A of docs/plan/phase-28-review-loops-and-ticket-board.md: a development session asks for a review of
 * its committed work ({@code request_review}); a reviewer session (one per loop, reused across rounds) reports through
 * {@code submit_review}; the findings go back to the developer as untrusted data; the cap or an approval ends the stage.
 *
 * <p>State lives in the DB ({@code session.review_state}, {@code review_round}) so a restart resumes where it was; a 30 s
 * tick drives whatever is waiting (a queued reviewer at the session cap, a reviewer interrupted by a restart).
 *
 * <p>The parts: this service is the public entry point (tools, REST, events, the tick) and runs the self-review; {@link GroupReviews}
 * runs cross-service reviews and {@link PrRounds} the PR bot / CI rounds. All three work through the shared {@link LoopState} (the
 * per-loop lock, every state change, the hand-off off the lock, per-loop memory), {@link Reviewers} (the reviewer sessions) and
 * {@link CommittedWork} (the git checks) — none of them calls back into another.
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
	static final int MAX_FINDINGS = 50;
	static final int MAX_TEXT = 4000;
	private static final String STAGE = ReviewRoundRepository.STAGE_SELF;

	private final SessionRepository sessions;
	private final ReviewRoundRepository rounds;
	private final SessionService sessionService;
	private final JournalPublisher journal;
	private final ObjectMapper mapper;
	private final ProviderCatalog catalog;
	private final ReviewSettingsService reviewSettings;
	private final ReviewPrService prs;
	/** Phase 28 track X: reviews of a group (aggregate / 7.4 parent) over exported snapshots; a helper of this service, not a bean. */
	final GroupReviews groups;
	/** Stage B — the PR bot and CI rounds once the pull request exists; a helper of this service, not a bean. */
	private final PrRounds prRounds;
	/** The lock, state changes and per-loop memory shared with {@link #groups} and {@link #prRounds}. */
	final LoopState loopState;
	/** The reviewer sessions of every kind of round. */
	final Reviewers reviewers;
	private final CommittedWork work;
	private final Set<UUID> opening = ConcurrentHashMap.newKeySet();
	private Consumer<Runnable> prKick = r -> Thread.startVirtualThread(r);
	private final Set<UUID> advancing = ConcurrentHashMap.newKeySet();

	public ReviewLoopService(SessionRepository sessions, ReviewRoundRepository rounds, SessionService sessionService,
							 GitWorktreeService worktrees, GitCommandRunner git, JournalPublisher journal, ObjectMapper mapper,
							 ProviderCatalog catalog, ReviewSettingsService reviewSettings, ReviewPrService prs, GitOpsService gitOps, SettingsService settings,
							 SnapshotMaterializer materializer, ApplicationEventPublisher events) {
		this.sessions = sessions;
		this.rounds = rounds;
		this.sessionService = sessionService;
		this.journal = journal;
		this.mapper = mapper;
		this.catalog = catalog;
		this.reviewSettings = reviewSettings;
		this.prs = prs;
		this.loopState = new LoopState(sessions, rounds, sessionService, journal, mapper, events);
		this.reviewers = new Reviewers(sessions, sessionService, catalog, mapper, loopState);
		this.work = new CommittedWork(worktrees, git);
		this.groups = new GroupReviews(loopState, reviewers, this::advance, sessions, rounds, sessionService, journal, mapper, materializer, events);
		this.prRounds = new PrRounds(loopState, work, sessions, rounds, sessionService, journal, mapper, gitOps, reviewSettings, settings);
		loopState.onForget(prRounds::forget);
	}

	/** Reads bot output that matches no strict signal of the profile; optional (tests, or no system session). */
	@org.springframework.beans.factory.annotation.Autowired(required = false)
	void setBotClassifier(de.pamir.agentic.ui.review.BotOutputClassifier classifier) {
		prRounds.setClassifier(classifier);
	}

	/** Phase 28 track X4: the 7.4 parent's group review. Resolved lazily — that service depends on this one. */
	private ObjectProvider<ParentReviewService> parents;

	@Autowired
	void setParents(ObjectProvider<ParentReviewService> parents) {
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
		synchronized (loopState.lock(parentId)) {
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

	/** Test hook: run the listeners' hand-off inline. */
	void runAsyncWith(Consumer<Runnable> executor) {
		loopState.runAsyncWith(executor);
	}

	/** Test hook: how the slow "open the PR" step is started (production: its own virtual thread). */
	void runPrWith(Consumer<Runnable> executor) {
		this.prKick = executor;
	}

	// ------------------------------------------------------------------ developer side

	/**
	 * {@code request_review}: "my committed work is ready for the next review". The backend decides what that means from
	 * the loop state; the returned text tells the agent what happens next (and to end its turn).
	 */
	public String requestReview(UUID devId, String notes) {
		if (BOT_FIXING.equals(sessions.get(devId).reviewState())) {
			return prRounds.requestBotRound(devId, notes); // pushes: the slow part runs outside the loop lock
		}
		synchronized (loopState.lock(devId)) {
			SessionEntity dev = sessions.get(devId);
			LoopState.requireLoopSession(dev);
			if (LoopState.ended(dev.reviewState())) {
				dev = loopState.startOver(dev); // the last loop finished, was stopped or failed: this request begins a new one
			}
			String state = dev.reviewState();
			if (BOT_FIXING.equals(state)) {
				return prRounds.requestBotRound(devId, notes); // reached bot_fixing meanwhile (re-entrant: the lock is ours)
			}
			ParentReviewService parentReview = parentReviews();
			if (parentReview != null && parentReview.applies(dev)) {
				return parentReview.request(dev, notes); // a 7.4 parent: one review over its own change and its children's
			}
			if (state != null && !SELF_FIXING.equals(state)) {
				throw new IllegalStateException("a review is already in progress (" + LoopState.describe(state) + ") — end your turn and wait for its result");
			}
			Path worktree = Path.of(dev.worktreePath());
			String head = work.requireCommitted(dev);
			if (state == null && !ReviewConfig.selfEnabled(dev.reviewConfig())) {
				return moveOn(dev, "no self-review is configured"); // bot / CI only: "my work is ready" = open the PR
			}
			String mergeBase = work.mergeBase(worktree, dev.baseBranch());
			if (work.count(worktree, mergeBase + ".." + head) == 0) {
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
					loopState.recordAnswer(prev, notes);
					return moveOn(dev, "nothing new was committed since round " + prev.round() + " — treating the outstanding findings as declined");
				}
				if ("approve".equals(prev.verdict())) {
					loopState.recordAnswer(prev, notes);
					return moveOn(dev, "the reviewer approved round " + prev.round());
				}
				if (prev.round() >= maxRounds) {
					loopState.recordAnswer(prev, notes);
					return moveOn(dev, "round cap reached (" + maxRounds + ")");
				}
			}
			int number = previous.map(r -> r.round() + 1).orElse(1);
			ArrayNode snapshots = mapper.createArrayNode();
			snapshots.addObject().put("sessionId", dev.id().toString())
					.put("service", Path.of(dev.servicePath()).getFileName().toString())
					.put("repo", dev.repoPath()).put("sha", head).put("path", dev.worktreePath());
			Round round = rounds.insert(devId, STAGE, number, head, snapshots, LoopState.clip(notes, LoopState.MAX_SUMMARY));
			loopState.set(dev, SELF_QUEUED, number, maxRounds);
			journal.record(devId, "review_requested", mapper.createObjectNode().put("stage", STAGE).put("round", number)
					.put("sha", head).put("notes", LoopState.clip(notes, LoopState.MAX_SUMMARY) == null ? "" : LoopState.clip(notes, LoopState.MAX_SUMMARY)));
			loopState.resetReminders(devId);
			loopState.async(() -> advance(devId));
			return "Review round " + number + " of " + maxRounds + " requested for commit " + head.substring(0, 8)
					+ ". END YOUR TURN NOW — the findings arrive as a new message (or nothing arrives if the reviewer approves). "
					+ "Do not keep working on this branch meanwhile.";
		}
	}

	/**
	 * A PR was opened for this session by someone else (the aggregate's PR step, phase 28 track X): from here the loop is stage B —
	 * the PR bot and/or CI, answered through {@code request_review}. No-op for a session without those configured.
	 */
	public void startStageB(UUID devId) {
		synchronized (loopState.lock(devId)) {
			SessionEntity dev = sessions.get(devId);
			if (dev.reviewConfig() == null || !(ReviewConfig.botEnabled(dev.reviewConfig()) || ReviewConfig.ciFix(dev.reviewConfig()))) {
				return;
			}
			if (dev.prUrl() == null || dev.prUrl().isBlank()) {
				throw new IllegalStateException("session has no pull request yet");
			}
			if (dev.reviewState() != null && !LoopState.ended(dev.reviewState())) {
				return; // already running
			}
			if (LoopState.ended(dev.reviewState())) {
				dev = loopState.startOver(dev);
			}
			loopState.set(dev, BOT_WAITING, 0, LoopState.maxRounds(dev));
			prRounds.markPushed(devId);
			loopState.parkWhenIdle(devId);
		}
	}

	/** The user's "Request review now" (works with the loop off: the stored block, else the Settings defaults). */
	public String start(UUID devId) {
		synchronized (loopState.lock(devId)) {
			SessionEntity dev = sessions.get(devId);
			if (AWAITING_USER.equals(dev.reviewState())) {
				return retry(devId); // the loop waits for the user (a failed round, a timed-out bot): "review now" = try again
			}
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

	/**
	 * ⋯ → "Continue review loop": {@code request_review} on the developer's behalf while it is fixing findings (self-review, or the PR
	 * bot's / CI's — then Artus pushes what was committed), or a retry while the loop waits for the user.
	 */
	public String continueLoop(UUID devId) {
		SessionEntity dev = sessions.get(devId);
		if (AWAITING_USER.equals(dev.reviewState())) {
			return retry(devId);
		}
		if (!SELF_FIXING.equals(dev.reviewState()) && !BOT_FIXING.equals(dev.reviewState())) {
			throw new IllegalStateException("the review loop is " + LoopState.describe(dev.reviewState()) + " — nothing to continue");
		}
		return requestReview(devId, null);
	}

	/** After a failed push / PR creation: try the pull request step again. A held round is released, not retried. */
	public String retry(UUID devId) {
		synchronized (loopState.lock(devId)) {
			SessionEntity dev = sessions.get(devId);
			if (!AWAITING_USER.equals(dev.reviewState())) {
				throw new IllegalStateException("the review loop is " + LoopState.describe(dev.reviewState()) + " — nothing to retry");
			}
			if (rounds.findHeld(devId).isPresent()) {
				throw new IllegalStateException("a review round is held for your decision — release or skip it");
			}
			Round failed = rounds.latestAny(devId).filter(r -> ReviewRoundRepository.FAILED.equals(r.state())).orElse(null);
			if (failed != null) {
				return retryFailedRound(dev, failed);
			}
			String stageB = prRounds.retry(dev);
			if (stageB != null) {
				return stageB;
			}
			loopState.set(dev, OPENING_PR, 0, LoopState.maxRounds(dev));
			prKick.accept(() -> openPr(devId));
			return "retrying the pull request";
		}
	}

	public void stop(UUID devId) {
		synchronized (loopState.lock(devId)) {
			SessionEntity dev = sessions.get(devId);
			if (dev.reviewState() == null || LoopState.ended(dev.reviewState())) {
				throw new IllegalStateException("there is no running review loop");
			}
			Round latest = rounds.latestAny(devId).orElse(null);
			boolean groupReviewRunning = latest != null && groupReviewInProgress(dev.reviewState(), latest);
			if (latest != null && Set.of(ReviewRoundRepository.QUEUED, ReviewRoundRepository.REVIEWING, ReviewRoundRepository.HELD).contains(latest.state())) {
				rounds.finish(latest.id(), ReviewRoundRepository.STOPPED);
			}
			if (groupReviewRunning) {
				// a coordinator's review: what waits on it (a publish chain, the pull requests) must not stall — it goes on without it
				groups.stoppedByUser(dev, latest.stage());
				return;
			}
			rounds.listStage(devId, ReviewRoundRepository.STAGE_BOT).stream().filter(r -> ReviewRoundRepository.WAITING.equals(r.state()))
					.forEach(r -> rounds.finish(r.id(), ReviewRoundRepository.STOPPED));
			loopState.set(dev, STOPPED, 0, 0);
			reviewers.closeAll(devId);
		}
	}

	/**
	 * Whether a coordinator's group review is still under way (queued, reviewing, its findings being routed, or waiting for the user
	 * after a failed / held round) — Stop then means "carry on without it". Once the review has ended and the loop moved on (to the
	 * pull request, stage B), Stop is an ordinary stop: found live, a Stop in {@code waiting_for_pr} re-announced the finished review.
	 */
	private static boolean groupReviewInProgress(String state, Round latest) {
		if (!GroupReviews.isGroupStage(latest.stage())) {
			return false;
		}
		if (AWAITING_USER.equals(state)) {
			return ReviewRoundRepository.FAILED.equals(latest.state()) || ReviewRoundRepository.HELD.equals(latest.state());
		}
		return SELF_QUEUED.equals(state) || SELF_REVIEWING.equals(state) || SELF_FIXING.equals(state);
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
		synchronized (loopState.lock(devId)) {
			Round round = rounds.findReviewing(reviewerId).orElseThrow(() -> new IllegalStateException(
					"no review round is waiting for your report (already submitted?)"));
			String v = verdict == null ? "" : verdict.strip().toLowerCase(Locale.ROOT);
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
				String severity = f.severity() == null ? "" : f.severity().strip().toLowerCase(Locale.ROOT);
				if (!SEVERITIES.contains(severity)) {
					throw new IllegalArgumentException("finding severity must be one of " + SEVERITIES);
				}
				if (f.body() == null || f.body().isBlank()) {
					throw new IllegalArgumentException("every finding needs a body");
				}
				n++;
				String service = groups.checkedService(round, f);
				ObjectNode node = findings.addObject().put("id", "R" + round.round() + "-" + n).put("severity", severity)
						.put("path", LoopState.clip(f.path() == null ? "" : f.path().strip(), 500)).put("body", LoopState.clip(f.body().strip(), MAX_TEXT));
				if (f.line() != null && f.line() > 0) {
					node.put("line", f.line());
				}
				if (service != null) {
					node.put("service", service);
				}
			}
			if ("approve".equals(v) && StreamSupport.stream(findings.spliterator(), false).anyMatch(f -> Set.of("blocker", "major").contains(f.path("severity").asText()))) {
				throw new IllegalArgumentException("approve cannot carry blocker or major findings — use changes_requested");
			}
			String text = LoopState.clip(summary == null ? "" : summary.strip(), LoopState.MAX_SUMMARY);
			rounds.complete(round.id(), v, text, findings);
			ObjectNode payload = mapper.createObjectNode().put("stage", round.stage()).put("round", round.round()).put("verdict", v)
					.put("summary", text).put("reviewerId", reviewerId.toString());
			payload.set("findings", findings);
			journal.record(devId, "review_completed", payload);
			journal.record(reviewerId, "review_completed", payload);
			reviewers.resetSilence(reviewerId);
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
		int maxRounds = LoopState.maxRounds(dev);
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
			loopState.set(dev, AWAITING_USER, round.round(), maxRounds);
			journal.record(dev.id(), "review_held", mapper.createObjectNode().put("stage", STAGE).put("round", round.round()));
			return;
		}
		deliverFindings(dev, round, round.findings());
	}

	private void deliverFindings(SessionEntity dev, Round round, JsonNode findings) {
		int maxRounds = LoopState.maxRounds(dev);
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
		loopState.set(dev, SELF_FIXING, round.round(), maxRounds);
		loopState.resetReminders(dev.id());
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
		synchronized (loopState.lock(devId)) {
			SessionEntity dev = sessions.get(devId);
			Round round = rounds.findHeld(devId).filter(r -> r.round() == roundNumber).orElseThrow(
					() -> new IllegalStateException("round " + roundNumber + " is not held"));
			JsonNode list = edited != null && edited.isArray() ? edited : round.heldFindings();
			ArrayNode clean = mapper.createArrayNode();
			Set<String> known = new HashSet<>();
			round.heldFindings().forEach(f -> known.add(f.path("id").asText()));
			for (JsonNode f : list) {
				if (!known.contains(f.path("id").asText())) {
					throw new IllegalArgumentException("unknown finding id " + f.path("id").asText());
				}
				ObjectNode copy = (ObjectNode) f.deepCopy();
				copy.put("body", LoopState.clip(copy.path("body").asText(), MAX_TEXT));
				clean.add(copy);
			}
			boolean stageA = STAGE.equals(round.stage());
			boolean stageB = !stageA && !GroupReviews.isGroupStage(round.stage());
			// a skipped PR-bot / CI round keeps what it held, marked skipped: the failing CI of this head counts as handed over (it is
			// neither collected again every tick nor waited for — the user chose to go on with it)
			rounds.release(round.id(), stageB && clean.isEmpty() ? skipped(round.heldFindings()) : clean);
			journal.record(devId, "review_released", mapper.createObjectNode().put("stage", round.stage()).put("round", roundNumber)
					.put("delivered", clean.size()));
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
					loopState.set(dev, BOT_WAITING, roundNumber, 0); // skipped: the loop carries on (the bot's next round / the done check)
				}
				return;
			}
			if (stageA) {
				deliverFindings(dev, rounds.get(round.id()), clean);
			} else {
				prRounds.sendStageBFindings(dev, rounds.get(round.id()), clean);
			}
		}
	}

	private ArrayNode skipped(JsonNode held) {
		ArrayNode out = mapper.createArrayNode();
		held.forEach(f -> out.add(((ObjectNode) f.deepCopy()).put("skipped", true)));
		return out;
	}

	// ------------------------------------------------------------------ driving the loop

	/** Starts (or retries starting) the reviewer of a queued round. Single flight per developer. */
	void advance(UUID devId) {
		if (!advancing.add(devId)) {
			return;
		}
		try {
			synchronized (loopState.lock(devId)) {
				SessionEntity dev = sessions.find(devId).orElse(null);
				if (dev == null || !SELF_QUEUED.equals(dev.reviewState())) {
					return;
				}
				Round round = rounds.latestAny(devId).filter(r -> ReviewRoundRepository.QUEUED.equals(r.state())).orElse(null);
				if (round == null) {
					return;
				}
				boolean group = GroupReviews.isGroupStage(round.stage());
				try {
					if (group) {
						groups.startReviewer(dev, round);
					} else {
						startReviewer(dev, round);
					}
				} catch (SessionLimitException e) {
					if (group) {
						groups.noFreeSlot(dev); // the group's own idle sessions must not hold the slot its reviewer is waiting for
					}
					// no free slot yet: the round stays queued, the tick retries
				} catch (RuntimeException e) {
					failRound(dev, round, "the reviewer could not be started: " + e.getMessage());
				}
			}
		} finally {
			advancing.remove(devId);
		}
	}

	private void startReviewer(SessionEntity dev, Round round) {
		Path devTree = Path.of(dev.worktreePath());
		String mergeBase = work.mergeBase(devTree, dev.baseBranch());
		Round previous = round.round() > 1 ? rounds.find(dev.id(), STAGE, round.round() - 1).orElse(null) : null;
		SessionEntity reviewer = reviewers.reusable(dev);
		if (reviewer != null) {
			work.moveSnapshot(Path.of(reviewer.worktreePath()), round.headSha());
			boolean ancestor = previous != null && work.isAncestor(devTree, previous.headSha(), round.headSha());
			sessionService.deliverOrHold(reviewer.id(), followUpPrompt(dev, round, previous, mergeBase, ancestor));
		} else {
			reviewer = createReviewer(dev, round, mergeBase);
		}
		rounds.markReviewing(round.id(), reviewer.id());
		loopState.set(dev, SELF_REVIEWING, round.round(), LoopState.maxRounds(dev));
		reviewers.resetSilence(reviewer.id());
		loopState.parkWhenIdle(dev.id());
	}

	private SessionEntity createReviewer(SessionEntity dev, Round round, String mergeBase) {
		ObjectNode overrides = reviewers.overrides(dev, false, firstPrompt(dev, round, mergeBase));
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

	private String firstPrompt(SessionEntity dev, Round round, String mergeBase) {
		return "Review the work of the developer session \"" + dev.name() + "\" (branch `" + dev.branch() + "`, base `" + dev.baseBranch()
				+ "`). Your worktree is a detached checkout of its committed HEAD " + round.headSha() + ". Review exactly the range "
				+ "`git diff " + mergeBase + ".." + round.headSha() + "` (and `git log` for the commits). Round 1 of "
				+ LoopState.maxRounds(dev) + ".\n" + dodBlock(dev) + notesBlock(round) + "\nWhen done, call submit_review (sessionId " + "<yours, see your system prompt>"
				+ ").";
	}

	/** The ticket's definition of done (phase 29), as reviewer criteria; empty for a session that has none. */
	private static String dodBlock(SessionEntity dev) {
		String block = de.pamir.agentic.ui.auto.Dod.reviewBlock(dev.dod());
		return block.isEmpty() ? "" : block + "\n";
	}

	private String followUpPrompt(SessionEntity dev, Round round, Round previous, String mergeBase, boolean ancestor) {
		StringBuilder sb = new StringBuilder("Round ").append(round.round()).append(" of ").append(LoopState.maxRounds(dev))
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
		sb.append('\n').append(dodBlock(dev)).append(notesBlock(round)).append("\nReport with submit_review again.");
		return sb.toString();
	}

	private static String notesBlock(Round round) {
		return round.notes() == null || round.notes().isBlank() ? ""
				: "The developer's notes for this round:\n" + Untrusted.wrap("developer-notes", "round " + round.round(),
				"the developer agent", round.notes());
	}

	/**
	 * The reviewer could not do its round (it never started, went silent twice, crashed again, was closed). Self-review and group reviews
	 * alike: the work does <em>not</em> go on unreviewed by itself — the loop waits for the user. ⋯ → Continue retries the same round
	 * ({@link #retryFailedRound}); ⋯ → Stop ends a self-review loop (the PR is then yours to open) or lets a group carry on without its
	 * review. Caller holds the loop lock.
	 */
	void failRound(SessionEntity dev, Round round, String why) {
		rounds.finish(round.id(), ReviewRoundRepository.FAILED);
		rounds.setSummary(round.id(), why);
		reviewers.closeAll(dev.id());
		loopState.set(dev, AWAITING_USER, round.round(), LoopState.maxRounds(dev));
		boolean group = GroupReviews.isGroupStage(round.stage());
		String what = group ? GroupReviews.label(round.stage()) + " review" : "Self-review";
		journal.record(dev.id(), "warning", mapper.createObjectNode().put("message", what + " round " + round.round() + " failed: " + why
				+ " — ⋯ → Continue review loop retries it, ⋯ → Stop review loop "
				+ (group ? "carries on without the review" : "ends the loop (open the pull request yourself)")));
		try {
			sessionService.unhide(dev.id());
		} catch (RuntimeException e) {
			log.debug("session {}: could not unhide: {}", dev.id(), e.getMessage());
		}
	}

	/** Continue after a failed round: the same round (same commits, same number) is queued again. Caller holds the loop lock. */
	private String retryFailedRound(SessionEntity dev, Round failed) {
		if (!rounds.requeue(failed.id())) {
			throw new IllegalStateException("round " + failed.round() + " is no longer failed");
		}
		loopState.set(dev, SELF_QUEUED, failed.round(), LoopState.maxRounds(dev));
		loopState.async(() -> advance(dev.id()));
		return "retrying " + (GroupReviews.isGroupStage(failed.stage()) ? GroupReviews.label(failed.stage()).toLowerCase(Locale.ROOT) + " review" : "self-review")
				+ " round " + failed.round();
	}

	/** End of stage A (decision 4): the PR comes next — opened by Artus ({@code auto}) or by someone else ({@code manual}). */
	private String moveOn(SessionEntity dev, String reason) {
		boolean auto = !"manual".equals(dev.reviewConfig().path("openPr").asText("auto"));
		loopState.set(dev, auto ? OPENING_PR : WAITING_FOR_PR, 0, LoopState.maxRounds(dev));
		reviewers.closeAll(dev.id());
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
				synchronized (loopState.lock(devId)) {
					SessionEntity now = sessions.get(devId);
					if (OPENING_PR.equals(now.reviewState())) {
						loopState.set(now, AWAITING_USER, 0, LoopState.maxRounds(now));
						journal.record(devId, "warning", mapper.createObjectNode().put("message",
								"the review loop could not open the pull request: " + e.getMessage() + " — fix it, then use ⋯ → Continue review loop"));
					}
				}
				return;
			}
			synchronized (loopState.lock(devId)) {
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
		loopState.set(dev, stageB ? BOT_WAITING : DONE, 0, LoopState.maxRounds(dev));
		ParentReviewService parentReview = parentReviews();
		if (parentReview != null) {
			loopState.async(() -> parentReview.linkChildren(dev)); // a parent's PR exists: the children's descriptions list it
		}
		if (stageB) {
			prRounds.markPushed(dev.id());
			loopState.parkWhenIdle(dev.id()); // a session waiting for the bot / CI gives its slot back
		}
	}

	// ------------------------------------------------------------------ events and the tick

	@EventListener
	public void onTurnSettled(TurnSettled event) {
		loopState.async(() -> {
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
		} else {
			neverRequestedSettled(s);
		}
	}

	/**
	 * A review-enabled development session that ended a turn with committed work on its branch but never called
	 * {@code request_review} (found live: it committed, summarised and asked the human to review). Nothing else starts the loop in that
	 * case, so remind it ONCE (per backend run) — the later turns are the user's. Quiet for a session that is not a loop developer or has
	 * nothing committed beyond its base (a question, an exploration).
	 */
	private void neverRequestedSettled(SessionEntity dev) {
		if (dev.isAggregate() || dev.parentSessionId() != null || "system".equals(dev.kind()) || dev.reviewConfig() == null
				|| dev.reviewConfig().isNull() || dev.worktreePath() == null) {
			return;
		}
		var cfg = dev.reviewConfig();
		if (!(ReviewConfig.selfEnabled(cfg) || ReviewConfig.botEnabled(cfg) || ReviewConfig.ciFix(cfg))) {
			return;
		}
		synchronized (loopState.lock(dev.id())) {
			if (sessions.get(dev.id()).reviewState() != null || loopState.reminded(dev.id())) {
				return;
			}
			try {
				Path worktree = Path.of(dev.worktreePath());
				if (work.count(worktree, work.mergeBase(worktree, dev.baseBranch()) + "..HEAD") == 0) {
					return;
				}
			} catch (RuntimeException e) {
				log.debug("review loop {}: no first-review reminder: {}", dev.id(), e.getMessage());
				return;
			}
			loopState.remind(dev.id());
			try {
				sessionService.sendUserMessage(dev.id(), "[review] You ended your turn without calling request_review. This session has automated "
						+ "review switched on: the review is NOT something to hand to the user. If everything is committed, call request_review now "
						+ "with sessionId=" + dev.id() + " (and `notes` on what to look at) — Artus runs the reviewer, then pushes and opens the pull "
						+ "request. If something is still uncommitted, commit it first. If the work is not finished, carry on and call it when it is. "
						+ "Then END YOUR TURN.");
				journal.record(dev.id(), "warning", mapper.createObjectNode().put("message",
						"ended the turn with committed work but without request_review — reminded to start the automated review"));
			} catch (RuntimeException e) {
				log.warn("review loop {}: could not send the first-review reminder: {}", dev.id(), e.getMessage());
			}
		}
	}

	private void reviewerSettled(SessionEntity reviewer) {
		UUID devId = reviewer.reviewOf();
		synchronized (loopState.lock(devId)) {
			Round round = rounds.findReviewing(reviewer.id()).orElse(null);
			if (round == null) {
				sessionService.parkIfIdle(reviewer.id()); // reported (or nothing asked): give the slot back
				return;
			}
			// a provider that refuses the turn (spend cap, auth, outage) would refuse the reminder too: say why instead of nudging
			Optional<String> refused = ProviderFailure.describe(journal.lastOfType(reviewer.id(), "turn_complete"), journal.lastOfType(reviewer.id(), "error"));
			if (refused.isPresent()) {
				failRound(sessions.get(devId), round, "the reviewer's " + reviewer.provider() + " session was refused by its provider — " + refused.get());
				return;
			}
			int times = reviewers.settledSilently(reviewer.id());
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
			synchronized (loopState.lock(dev.id())) {
				int reminders = loopState.remind(dev.id());
				if (reminders == 1) {
					try {
						sessionService.sendUserMessage(dev.id(), "[review] You ended your turn without calling request_review — the loop only "
								+ "moves on when you call it. If you changed something: commit, then call request_review. If you are changing "
								+ "NOTHING (the findings are already addressed, stale or wrong): still call request_review, with `notes` saying "
								+ "why; nothing new committed means you decline them and the loop moves on. Explaining it in text alone does not end the review.");
					} catch (RuntimeException e) {
						log.warn("review loop {}: could not remind the developer: {}", dev.id(), e.getMessage());
					}
				} else if (reminders == 2 && !declineWhenNothingNew(dev)) {
					journal.record(dev.id(), "warning", mapper.createObjectNode().put("message",
							"the review loop is waiting for the developer — send a message, or use ⋯ → Continue review loop"));
				}
			}
		}
	}

	/**
	 * The developer ended its turn twice without {@code request_review}. When its worktree is clean and HEAD is the commit the findings
	 * were about, it changed nothing — which is exactly "declined everything" — so the loop moves on as if it had called the tool, instead
	 * of waiting for a human to press Continue. Anything else (uncommitted or newer commits) stays with the user: an agent that fixed
	 * something and could not report it (a dead MCP server) must not have its work pushed on a guess. Caller holds the loop lock.
	 */
	private boolean declineWhenNothingNew(SessionEntity dev) {
		try {
			String head = work.requireCommitted(dev); // throws on a dirty worktree
			boolean nothingNew = BOT_FIXING.equals(dev.reviewState())
					? head.equals(dev.prHeadSha())
					: rounds.latest(dev.id(), STAGE).map(r -> head.equals(r.headSha())).orElse(false);
			if (!nothingNew) {
				return false;
			}
			journal.record(dev.id(), "warning", mapper.createObjectNode().put("message",
					"the developer ended its turn twice without calling request_review and committed nothing new — treated as declining the findings"));
			requestReview(dev.id(), "(automatic) the developer ended its turn without calling request_review and changed nothing, "
					+ "which means it declines the findings. Its last message in the session explains why.");
			return true;
		} catch (RuntimeException e) {
			log.debug("review loop {}: no automatic decline: {}", dev.id(), e.getMessage());
			return false;
		}
	}

	@EventListener
	public void onSessionClosed(SessionClosed event) {
		loopState.async(() -> {
			try {
				sessionClosed(event);
			} catch (RuntimeException e) {
				log.warn("review loop: close handling failed for {}: {}", event.sessionId(), e.getMessage());
			}
		});
	}

	void sessionClosed(SessionClosed event) {
		reviewers.closed(event.sessionId());
		if (event.reviewOf() != null) {
			synchronized (loopState.lock(event.reviewOf())) {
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
			synchronized (loopState.lock(dev.id())) {
				reviewers.closeAll(dev.id());
			}
		}
	}

	@Scheduled(fixedDelay = 30_000)
	void tick() {
		try {
			for (SessionEntity dev : sessions.findByReviewState(List.of(SELF_QUEUED, SELF_REVIEWING, OPENING_PR, WAITING_FOR_PR, BOT_WAITING))) {
				if (dev.state() == SessionState.CLOSED || dev.state() == SessionState.CLOSING || dev.state() == SessionState.FAILED) {
					synchronized (loopState.lock(dev.id())) {
						loopState.set(dev, STOPPED, 0, 0); // the developer is gone: nothing left to drive
						reviewers.closeAll(dev.id());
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
		synchronized (loopState.lock(dev.id())) {
			SessionEntity now = sessions.get(dev.id());
			if (WAITING_FOR_PR.equals(now.reviewState()) && now.prUrl() != null) {
				journal.record(dev.id(), "review_pr_opened", mapper.createObjectNode().put("url", now.prUrl()).put("opened", false));
				afterPr(now);
			}
		}
	}

	/** A reviewer a restart interrupted is resumed; one that is gone for good fails its round. */
	private void checkReviewer(SessionEntity dev) {
		synchronized (loopState.lock(dev.id())) {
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
				if (restart || reviewers.resumedAfterCrash(reviewer.id()) <= 1) {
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


	// ------------------------------------------------------------------ stage B: the PR bot and CI (PrRounds)

	/** One poll of a loop in bot_waiting (the tick's entry point; see {@link PrRounds#poll}). */
	void pollStageB(UUID devId) {
		prRounds.poll(devId);
	}

	// ------------------------------------------------------------------ helpers

	/** REST view: the loop state and its rounds. */
	public ObjectNode view(UUID devId) {
		SessionEntity dev = sessions.get(devId);
		ObjectNode out = mapper.createObjectNode();
		out.put("state", dev.reviewState());
		out.set("config", dev.reviewConfig());
		if (BOT_WAITING.equals(dev.reviewState())) {
			out.put("waitingOn", prRounds.waitingOn(dev));
		}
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
