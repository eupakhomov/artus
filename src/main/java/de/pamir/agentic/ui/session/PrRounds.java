package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.config.SettingsService;
import de.pamir.agentic.ui.git.GitOpsService;
import de.pamir.agentic.ui.journal.JournalPublisher;
import de.pamir.agentic.ui.review.BotActivity;
import de.pamir.agentic.ui.review.BotOutputClassifier;
import de.pamir.agentic.ui.review.BotProfile;
import de.pamir.agentic.ui.review.BotReviewDetector;
import de.pamir.agentic.ui.review.ReviewConfig;
import de.pamir.agentic.ui.review.ReviewRoundRepository;
import de.pamir.agentic.ui.review.ReviewRoundRepository.Round;
import de.pamir.agentic.ui.review.ReviewSettingsService;
import de.pamir.agentic.ui.review.ReviewWait;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import static de.pamir.agentic.ui.session.ReviewLoopService.AWAITING_USER;
import static de.pamir.agentic.ui.session.ReviewLoopService.BOT_FIXING;
import static de.pamir.agentic.ui.session.ReviewLoopService.BOT_WAITING;
import static de.pamir.agentic.ui.session.ReviewLoopService.DONE;
import static de.pamir.agentic.ui.session.LoopState.clip;
import static de.pamir.agentic.ui.session.LoopState.describe;

/**
 * Stage B of a review loop (docs/plan/phase-28 proposals 17/17a): once the pull request exists, the PR bot's rounds and red CI go back to
 * the developer as untrusted data; its {@code request_review} makes Artus push the fixes (and post the bot's trigger comment), and the loop
 * is done when the bot has finished and CI is green.
 *
 * <p>Not a Spring bean: {@link ReviewLoopService} creates it; it works through the shared {@link LoopState} and {@link CommittedWork}
 * (the same arrangement as {@link GroupReviews}). The slow {@code gh}/{@code git push} calls run outside the loop lock; their results are applied under it, and only
 * if the loop is still where it was.
 */
final class PrRounds {

	private static final Logger log = LoggerFactory.getLogger(PrRounds.class);

	/** An empty check rollup counts as "no CI here" only after this long since the push (checks take a moment to register). */
	static final Duration CI_GRACE = Duration.ofMinutes(15);
	static final int MAX_BOT_TEXT = 2000;
	static final int MAX_MESSAGE = 30000;
	static final int CI_LOG_PER_CHECK = 3000;
	static final int CI_LOG_TOTAL = 12000;

	private final LoopState loopState;
	private final CommittedWork work;
	private final SessionRepository sessions;
	private final ReviewRoundRepository rounds;
	private final SessionService sessionService;
	private final JournalPublisher journal;
	private final ObjectMapper mapper;
	private final GitOpsService gitOps;
	private final ReviewSettingsService reviewSettings;
	private final SettingsService settings;

	/** Single flight of {@link #poll} per developer. */
	private final Set<UUID> polling = ConcurrentHashMap.newKeySet();
	/** Sessions whose fixes are being pushed right now (request_review, outside the loop lock). */
	private final Set<UUID> pushingFixes = ConcurrentHashMap.newKeySet();
	/**
	 * developer id → when Artus last pushed to the PR (CI grace period). After a restart the newest bot/CI round's start stands in for it
	 * (see {@link #ciAndDone}), so losing it is harmless.
	 */
	private final Map<UUID, Instant> pushedAt = new ConcurrentHashMap<>();
	/** Reads bot output that matches none of the profile's strict signals; null = unavailable (the profile's strategy decides). */
	private volatile BotOutputClassifier classifier;
	/** round id → the output last classified and what came out, so an unchanged bot text is not paid for every tick. */
	private final Map<UUID, Classified> classified = new ConcurrentHashMap<>();
	/** Rounds for which the bot's review limit was answered with the trigger comment already. */
	private final Set<UUID> retriggered = ConcurrentHashMap.newKeySet();

	private record Classified(int hash, BotOutputClassifier.Verdict verdict) {
	}

	void setClassifier(BotOutputClassifier classifier) {
		this.classifier = classifier;
	}

	/** "CI fixing is inactive" was said once for this loop. */
	private final Set<UUID> ciInactiveNoted = ConcurrentHashMap.newKeySet();

	PrRounds(LoopState loopState, CommittedWork work, SessionRepository sessions, ReviewRoundRepository rounds, SessionService sessionService,
			 JournalPublisher journal, ObjectMapper mapper, GitOpsService gitOps, ReviewSettingsService reviewSettings, SettingsService settings) {
		this.loopState = loopState;
		this.work = work;
		this.sessions = sessions;
		this.rounds = rounds;
		this.sessionService = sessionService;
		this.journal = journal;
		this.mapper = mapper;
		this.gitOps = gitOps;
		this.reviewSettings = reviewSettings;
		this.settings = settings;
	}

	/** Artus pushed to the PR just now (or the PR was just opened): CI's grace period starts here. */
	void markPushed(UUID devId) {
		pushedAt.put(devId, Instant.now());
	}

	/** The loop ended or starts over: drop what is remembered about it. */
	void forget(UUID devId) {
		pushedAt.remove(devId);
		ciInactiveNoted.remove(devId);
		classified.clear();
		retriggered.clear();
	}

	/**
	 * Commits the agent made while the loop waited for the user (it answered findings, but its {@code request_review} had no effect in
	 * awaiting_user) are pushed before the bot is asked again — otherwise it would review the old head. Null when there is nothing new,
	 * the worktree is dirty (the user's call) or the push failed (journaled; the retry then goes on with the old head).
	 */
	private String pushCommittedFixes(SessionEntity dev) {
		try {
			String head = work.requireCommitted(dev);
			if (head.equals(dev.prHeadSha())) {
				return null;
			}
			gitOps.push(Path.of(dev.worktreePath()), dev.branch());
			head = work.requireCommitted(dev); // the push may have rebased onto newer remote commits
			sessions.attachPr(dev.id(), dev.prUrl(), head);
			pushedAt.put(dev.id(), Instant.now());
			journal.record(dev.id(), "review_fixes_pushed", mapper.createObjectNode().put("sha", head));
			return head;
		} catch (RuntimeException e) {
			journal.record(dev.id(), "warning", mapper.createObjectNode().put("message", "did not push the agent's commits on Retry: " + e.getMessage()));
			return null;
		}
	}

	/**
	 * Retry from awaiting_user for a stage-B reason: re-trigger a bot that timed out, or refuse while CI is still red at its cap. Null when
	 * neither applies (the caller retries the pull request step). Caller holds the loop lock.
	 */
	String retry(SessionEntity dev) {
		UUID devId = dev.id();
		Round timedOut = rounds.listStage(devId, ReviewRoundRepository.STAGE_BOT).stream()
				.filter(r -> ReviewRoundRepository.TIMEOUT.equals(r.state())).reduce((a, b) -> b).orElse(null);
		if (timedOut != null && dev.prUrl() != null) {
			BotProfile profile = botProfile(dev);
			String pushedHead = pushCommittedFixes(dev);
			if (profile != null && profile.triggerComment() != null && ("comment".equals(profile.rerun()) || "comment".equals(profile.firstRound()))) {
				gitOps.commentOnPr(Path.of(dev.worktreePath()), dev.prUrl(), profile.triggerComment());
				journal.record(devId, "bot_review_triggered", mapper.createObjectNode().put("comment", profile.triggerComment()));
			}
			if (pushedHead != null) {
				// the bot reviews the new commit: a round of its own, so CI/bot results are tied to the right head
				rounds.insertWaiting(devId, timedOut.round() + 1, pushedHead, Instant.now().minusSeconds(5));
				loopState.set(dev, BOT_WAITING, timedOut.round() + 1, 0);
				return "pushed the agent's new commit and waiting for the bot";
			}
			// same head: keep the round's original window, so an answer the bot gave earlier for this commit (which an earlier
			// reading did not recognise) still counts instead of being cut off by the retry
			rounds.restart(timedOut.id(), timedOut.startedAt());
			loopState.set(dev, BOT_WAITING, timedOut.round(), 0);
			return "waiting for the bot again";
		}
		if (dev.prUrl() != null && ciActive(dev) && "FAILURE".equals(dev.prCheckStatus()) && ciRoundCount(devId) >= ciMax(dev)) {
			throw new IllegalStateException("CI is still failing after " + ciMax(dev) + " fix round(s) — fix it yourself, then Stop the loop");
		}
		return null;
	}

	/**
	 * {@code request_review} after bot / CI findings: push the fixes, re-trigger the bot if the profile needs it, wait again. The push and
	 * the trigger comment are network calls, so they run outside the loop lock (single flight per session); the loop is only advanced if it
	 * is still waiting for these fixes once the push is done.
	 */
	String requestBotRound(UUID devId, String notes) {
		if (!pushingFixes.add(devId)) {
			throw new IllegalStateException("your previous request_review is still pushing — end your turn and wait");
		}
		try {
			SessionEntity dev = sessions.get(devId);
			LoopState.requireLoopSession(dev);
			Path worktree = Path.of(dev.worktreePath());
			String head = work.requireCommitted(dev);
			boolean nothingNew = head.equals(dev.prHeadSha());
			if (!nothingNew) {
				gitOps.push(worktree, dev.branch()); // a failure reaches the agent; the loop stays in bot_fixing, so it can simply retry
				head = work.requireCommitted(dev); // the push may have rebased onto newer remote commits: HEAD is a new commit now
			}
			BotProfile profile = botProfile(dev);
			boolean trigger;
			StringBuilder what;
			synchronized (loopState.lock(devId)) {
				dev = sessions.get(devId);
				if (!BOT_FIXING.equals(dev.reviewState())) {
					return "The review loop is " + describe(dev.reviewState()) + " now" + (nothingNew ? "" : " (your commits were pushed)")
							+ " — nothing more to do for it. End your turn.";
				}
				Round last = lastDelivered(devId);
				if (last != null) {
					loopState.recordAnswer(last, notes);
				}
				if (nothingNew) {
					// declining the bot's findings must not skip a CI result that has not come in (or is red): wait for CI
					// like after a push — the poller then delivers a failure that needs a code fix, reports a vulnerability gate, or finishes
					if (ciActive(dev) && !"SUCCESS".equals(dev.prCheckStatus())) {
						loopState.set(dev, BOT_WAITING, lastRoundNumber(devId), 0);
						loopState.parkWhenIdle(devId);
						return "Nothing new was committed since the last findings — treating them as declined. CI has not passed yet ("
								+ (dev.prCheckStatus() == null ? "pending" : dev.prCheckStatus().toLowerCase(java.util.Locale.ROOT))
								+ "), so Artus keeps watching it and writes to you only if a check needs a code change. END YOUR TURN.";
					}
					loopState.set(dev, DONE, 0, 0);
					return "Nothing new was committed since the last findings — treating them as declined. The review loop is finished.";
				}
				sessions.attachPr(devId, dev.prUrl(), head); // new head: the CI status goes back to PENDING
				pushedAt.put(devId, Instant.now());
				what = new StringBuilder("Artus pushed your commits to the pull request.");
				List<Round> botRounds = rounds.listStage(devId, ReviewRoundRepository.STAGE_BOT);
				int maxBot = dev.reviewConfig().path("bot").path("maxRounds").asInt(ReviewConfig.DEFAULT_BOT_ROUNDS);
				boolean nextRound = profile != null && last != null && ReviewRoundRepository.STAGE_BOT.equals(last.stage())
						&& !"none".equals(profile.rerun()) && botRounds.size() < maxBot;
				trigger = nextRound && "comment".equals(profile.rerun());
				if (nextRound) {
					rounds.insertWaiting(devId, botRounds.size() + 1, head, Instant.now().minusSeconds(5)); // 5 s of clock-skew slack
				}
				loopState.set(dev, BOT_WAITING, botRounds.size(), maxBot);
			}
			if (trigger) {
				try {
					gitOps.commentOnPr(worktree, dev.prUrl(), profile.triggerComment());
					journal.record(devId, "bot_review_triggered", mapper.createObjectNode().put("comment", profile.triggerComment()));
					what.append(" Posted \"").append(profile.triggerComment()).append("\" to trigger the next bot round.");
				} catch (RuntimeException e) {
					// the round is recorded: without the comment it times out and the user's Retry posts it again
					journal.record(devId, "warning", mapper.createObjectNode().put("message",
							"could not post the bot trigger comment: " + e.getMessage() + " — the round times out; Retry posts it again"));
				}
			}
			loopState.parkWhenIdle(devId);
			return what + " END YOUR TURN — further findings (bot or CI) arrive as a new message.";
		} finally {
			pushingFixes.remove(devId);
		}
	}

	/** What a loop in bot_waiting waits on ("bot: done (found nothing) · CI: running"), for the review panel and the ticket board. */
	String waitingOn(SessionEntity dev) {
		boolean ciTracked = ReviewConfig.ciFix(dev.reviewConfig()) && settings.current().prChecksEnabled();
		return ReviewWait.describe(rounds.listStage(dev.id(), ReviewRoundRepository.STAGE_BOT), ReviewConfig.botEnabled(dev.reviewConfig()),
				ciTracked, dev.prCheckStatus());
	}

	private int lastRoundNumber(UUID devId) {
		return rounds.listStage(devId, ReviewRoundRepository.STAGE_BOT).size();
	}

	BotProfile botProfile(SessionEntity dev) {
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
		return Stream.concat(rounds.listStage(devId, ReviewRoundRepository.STAGE_BOT).stream(),
						rounds.listStage(devId, ReviewRoundRepository.STAGE_CI).stream())
				.filter(r -> ReviewRoundRepository.COMPLETED.equals(r.state()) && r.findings() != null && !r.findings().isEmpty())
				.max(Comparator.comparing(Round::startedAt)).orElse(null);
	}

	/** One poll of a loop in bot_waiting. Single flight; the slow gh calls run outside the loop lock. */
	void poll(UUID devId) {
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
				synchronized (loopState.lock(devId)) {
					SessionEntity now = sessions.get(devId);
					if (BOT_WAITING.equals(now.reviewState())) {
						rounds.listStage(devId, ReviewRoundRepository.STAGE_BOT).stream().filter(r -> ReviewRoundRepository.WAITING.equals(r.state()))
								.forEach(r -> rounds.finish(r.id(), ReviewRoundRepository.STOPPED));
						journal.record(devId, "review_pr_opened", mapper.createObjectNode().put("url", now.prUrl()).put("state", live.state()));
						loopState.set(now, DONE, 0, 0);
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
				Instant started = live.createdAt(); // an on_open bot can answer before this row exists
				if ("comment".equals(profile.firstRound())) {
					gitOps.commentOnPr(worktree, dev.prUrl(), profile.triggerComment());
					journal.record(devId, "bot_review_triggered", mapper.createObjectNode().put("comment", profile.triggerComment()));
					started = Instant.now().minusSeconds(5);
				}
				waiting = rounds.insertWaiting(devId, 1, live.headSha(), started);
			}
			if (waiting != null) {
				BotActivity activity = gitOps.botActivity(worktree, dev.prUrl());
				boolean checkDone = "check_run".equals(profile.doneSignal())
						&& gitOps.checkRunCompleted(worktree, dev.prUrl(), waiting.headSha(), profile.checkRunName());
				BotReviewDetector.Detection detection = BotReviewDetector.detect(profile, waiting.startedAt(), Instant.now(), activity, checkDone);
				if (detection.status() == BotReviewDetector.Status.UNCERTAIN) {
					detection = resolveUncertain(dev, profile, waiting, detection, worktree);
				}
				switch (detection.status()) {
					case WAITING, QUIET, UNCERTAIN -> {
						return;
					}
					case TIMEOUT -> {
						synchronized (loopState.lock(devId)) {
							if (BOT_WAITING.equals(sessions.get(devId).reviewState())) {
								rounds.finish(waiting.id(), ReviewRoundRepository.TIMEOUT);
								awaitUser(sessions.get(devId), "the PR bot (" + profile.name() + ") did not answer within " + profile.timeoutMinutes()
										+ " minutes — Retry re-triggers it, or Stop the loop");
							}
						}
						return;
					}
					case CLEAN -> {
						synchronized (loopState.lock(devId)) {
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

	/**
	 * The bot wrote something and went quiet, but not in a shape the profile knows: ask the classifier what it means. Unavailable or
	 * failing → the profile strategy's reading (findings = a round with findings, none = keep waiting until the timeout).
	 * Returns WAITING / TIMEOUT / READY / CLEAN.
	 */
	private BotReviewDetector.Detection resolveUncertain(SessionEntity dev, BotProfile profile, Round round, BotReviewDetector.Detection d, Path worktree) {
		BotOutputClassifier.Verdict verdict = null;
		BotOutputClassifier c = classifier;
		if (c != null && d.texts() != null) {
			Classified cached = classified.get(round.id());
			if (cached != null && cached.hash() == d.texts().hashCode()) {
				verdict = cached.verdict();
			} else {
				try {
					verdict = c.classify(profile.name(), round.headSha(), d.texts());
					classified.put(round.id(), new Classified(d.texts().hashCode(), verdict));
					journal.record(dev.id(), "bot_output_classified", mapper.createObjectNode().put("round", round.round())
							.put("state", verdict.state().name().toLowerCase(java.util.Locale.ROOT)).put("findings", verdict.findings().size()));
				} catch (RuntimeException e) {
					log.warn("review loop {}: could not classify the bot's output, using the profile strategy: {}", dev.id(), e.getMessage());
				}
			}
		}
		if (verdict == null) {
			if (!d.findings().isEmpty()) {
				return new BotReviewDetector.Detection(BotReviewDetector.Status.READY, d.findings());
			}
			return new BotReviewDetector.Detection(d.timedOut() ? BotReviewDetector.Status.TIMEOUT : BotReviewDetector.Status.WAITING, List.of());
		}
		switch (verdict.state()) {
			case FINISHED -> {
				return verdict.findings().isEmpty()
						? new BotReviewDetector.Detection(BotReviewDetector.Status.CLEAN, List.of())
						: new BotReviewDetector.Detection(BotReviewDetector.Status.READY, verdict.findings());
			}
			case ALREADY_REVIEWED -> {
				// "this commit already has a review — wait for it to finish": a review of this head exists or is running, and its result
				// arrives as an edit of the bot's summary (read again then); asking once more only buys the same answer
				return new BotReviewDetector.Detection(d.timedOut() ? BotReviewDetector.Status.TIMEOUT : BotReviewDetector.Status.WAITING, List.of());
			}
			case LIMIT_REACHED -> {
				boolean canAsk = profile.triggerComment() != null && ("comment".equals(profile.rerun()) || "comment".equals(profile.firstRound()));
				if (canAsk && retriggered.add(round.id())) {
					gitOps.commentOnPr(worktree, dev.prUrl(), profile.triggerComment());
					journal.record(dev.id(), "bot_review_triggered", mapper.createObjectNode().put("comment", profile.triggerComment())
							.put("reason", "the bot said its review limit was reached"));
					rounds.restart(round.id(), Instant.now().minusSeconds(5));
					return new BotReviewDetector.Detection(BotReviewDetector.Status.WAITING, List.of());
				}
				synchronized (loopState.lock(dev.id())) {
					if (BOT_WAITING.equals(sessions.get(dev.id()).reviewState())) {
						rounds.finish(round.id(), ReviewRoundRepository.TIMEOUT);
						awaitUser(sessions.get(dev.id()), "the PR bot (" + profile.name() + ") says its review limit is reached"
								+ (canAsk ? " (the trigger comment was already tried)" : "") + " — ask for a review on the PR yourself, then Retry, or Stop the loop");
					}
				}
				return new BotReviewDetector.Detection(BotReviewDetector.Status.WAITING, List.of());
			}
			default -> {
				return new BotReviewDetector.Detection(d.timedOut() ? BotReviewDetector.Status.TIMEOUT : BotReviewDetector.Status.WAITING, List.of());
			}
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
			// CI already failed when the bot's round is collected: both go back in ONE message (a vulnerability gate is left to
			// the report-only path that runs once the agent has answered the bot)
			CiFailures failed = failedChecks(fresh);
			if (failed != null && !failed.actionable().isEmpty()) {
				addCiFindings(fresh, failed.actionable(), findings);
				ciIncluded = true;
			}
		}
		synchronized (loopState.lock(dev.id())) {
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

	/** The failing checks, split by whether the agent can fix them with a code change. */
	private record CiFailures(List<GitOpsService.FailedCheck> actionable, List<GitOpsService.FailedCheck> reportOnly) {
		boolean empty() {
			return actionable.isEmpty() && reportOnly.isEmpty();
		}
	}

	/** The PR's failing checks with log tails; null when they could not be collected (look again next tick). */
	private CiFailures failedChecks(SessionEntity dev) {
		List<GitOpsService.FailedCheck> failed;
		try {
			failed = gitOps.failedChecks(Path.of(dev.worktreePath()), dev.prUrl(), CI_LOG_PER_CHECK, CI_LOG_TOTAL);
		} catch (RuntimeException e) {
			log.warn("review loop {}: could not collect the failing checks: {}", dev.id(), e.getMessage());
			return null;
		}
		List<String> fragments = ReviewConfig.reportOnlyChecks(dev.reviewConfig());
		List<GitOpsService.FailedCheck> actionable = new ArrayList<>();
		List<GitOpsService.FailedCheck> reportOnly = new ArrayList<>();
		for (GitOpsService.FailedCheck c : failed) {
			(ReviewConfig.isReportOnly(c.name(), fragments) ? reportOnly : actionable).add(c);
		}
		return new CiFailures(actionable, reportOnly);
	}

	/** Appends the actionable failing checks (name, link, log tail) as {@code source: ci} findings. */
	private void addCiFindings(SessionEntity dev, List<GitOpsService.FailedCheck> actionable, ArrayNode findings) {
		int n = 0;
		for (GitOpsService.FailedCheck c : actionable) {
			n++;
			findings.addObject().put("id", "ci-" + n).put("severity", "unknown").put("source", "ci").put("head", dev.prHeadSha())
					.put("path", c.name()).put("body", (c.url() == null ? "" : c.url() + "\n") + c.logTail());
		}
	}

	/**
	 * Only vulnerability / compliance gates are red: nothing here is fixed by editing this change, so the agent is told to report them
	 * and stop, and the loop is finished — the failure is the user's to act on. Delivered once (the loop ends here).
	 */
	private void reportOnlyAndFinish(SessionEntity dev, List<GitOpsService.FailedCheck> reportOnly) {
		String names = reportOnly.stream().map(GitOpsService.FailedCheck::name).distinct().collect(java.util.stream.Collectors.joining(", "));
		synchronized (loopState.lock(dev.id())) {
			SessionEntity now = sessions.get(dev.id());
			if (!BOT_WAITING.equals(now.reviewState())) {
				return;
			}
			journal.record(dev.id(), "ci_report_only", mapper.createObjectNode().put("checks", names).put("sha", now.prHeadSha()));
			journal.record(dev.id(), "warning", mapper.createObjectNode().put("message", "CI check(s) failed that code changes do not fix: " + names
					+ " (vulnerability / compliance gate) — reported to the agent, the review loop is finished. Look at the check before merging."));
			loopState.set(now, DONE, 0, 0);
		}
		StringBuilder logs = new StringBuilder();
		for (GitOpsService.FailedCheck c : reportOnly) {
			logs.append("- ").append(c.name()).append(c.url() == null ? "" : " — " + c.url()).append('\n').append(c.logTail()).append('\n');
		}
		String text = "[review] CI failed on a check that is not fixed by changing this change: " + names + ". It is a security / compliance gate "
				+ "(for example a vulnerability scan), not a defect in your code. Do NOT change code or dependencies for it and do NOT call "
				+ "request_review. In your final message tell the user: which check failed, the pull request link, and what the log says (CVE ids, "
				+ "severities, affected packages if it names them) so they can decide. Then stop.\n"
				+ Untrusted.wrap("ci-failure", "head " + shortSha(dev.prHeadSha()), "the CI logs (they may quote text from the code under test)", logs.toString());
		try {
			sessionService.unhide(dev.id());
			sessionService.deliverOrHold(dev.id(), text.length() <= MAX_MESSAGE ? text : text.substring(0, MAX_MESSAGE) + "…");
		} catch (RuntimeException e) {
			log.warn("session {}: could not deliver the report-only CI message: {}", dev.id(), e.getMessage());
		}
	}

	private static String shortSha(String sha) {
		return sha == null ? "?" : sha.substring(0, Math.min(8, sha.length()));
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
		return (int) stageBRounds(devId).stream().filter(PrRounds::hasCi).count();
	}

	/** Failures of this head were already sent to the developer (a pending fix is not a new failure). */
	private boolean ciDelivered(SessionEntity dev) {
		for (Round r : stageBRounds(dev.id())) {
			if (r.findings() == null) {
				continue;
			}
			for (JsonNode f : r.findings()) {
				if ("ci".equals(f.path("source").asText()) && Objects.equals(f.path("head").asText(null), dev.prHeadSha())) {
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
		// in bot_waiting, a failure of this head that was already handed over means the user skipped it (a delivered one moves the loop
		// to bot_fixing, and the fix is a new head): it counts as settled rather than being collected again or waited on forever
		boolean ciSkipped = ci && "FAILURE".equals(status) && ciDelivered(dev);
		if (ci && "FAILURE".equals(status) && !ciSkipped) {
			CiFailures failed = failedChecks(dev);
			if (failed == null || failed.empty()) {
				return; // nothing to report yet (checks still settling): look again next tick
			}
			if (failed.actionable().isEmpty()) {
				reportOnlyAndFinish(dev, failed.reportOnly());
				return;
			}
			if (ciRoundCount(dev.id()) >= ciMax(dev)) {
				awaitUser(dev, "CI is still failing after " + ciMax(dev) + " fix round(s) — fix it yourself, then Stop the loop (or Retry)");
				return;
			}
			ArrayNode findings = mapper.createArrayNode();
			addCiFindings(dev, failed.actionable(), findings);
			synchronized (loopState.lock(dev.id())) {
				SessionEntity now = sessions.get(dev.id());
				if (!BOT_WAITING.equals(now.reviewState())) {
					return;
				}
				int number = rounds.listStage(dev.id(), ReviewRoundRepository.STAGE_CI).size() + 1;
				Round round = rounds.insertCompleted(dev.id(), ReviewRoundRepository.STAGE_CI, number, now.prHeadSha(), findings, "failing CI checks");
				journal.record(dev.id(), "ci_failure_delivered", mapper.createObjectNode().put("round", number).put("sha", now.prHeadSha()));
				if (!failed.reportOnly().isEmpty()) {
					journal.record(dev.id(), "warning", mapper.createObjectNode().put("message", "also failing, not sent to the agent (vulnerability / compliance gate): "
							+ failed.reportOnly().stream().map(GitOpsService.FailedCheck::name).distinct().collect(java.util.stream.Collectors.joining(", "))));
				}
				deliverStageB(now, round, findings);
			}
			return;
		}
		boolean botFinished = !bot || !rounds.listStage(dev.id(), ReviewRoundRepository.STAGE_BOT).isEmpty()
				&& rounds.listStage(dev.id(), ReviewRoundRepository.STAGE_BOT).stream().noneMatch(r -> ReviewRoundRepository.WAITING.equals(r.state()));
		// when the current head was pushed: remembered in memory, and — surviving a backend restart (found live) — the start of the
		// newest bot/CI round, which Artus opens right after pushing
		Instant since = pushedAt.getOrDefault(dev.id(), live.createdAt());
		for (Round r : stageBRounds(dev.id())) {
			if (r.startedAt() != null && r.startedAt().isAfter(since)) {
				since = r.startedAt();
			}
		}
		// the poller reports an empty rollup as PENDING too, so a repo without checks would never finish: once the grace period is
		// over, PENDING counts as settled only if GitHub really has no check on the PR — CI that is just slow is waited for
		boolean ciSettled = !ci || ciSkipped || "SUCCESS".equals(status)
				|| ("PENDING".equals(status) && Instant.now().isAfter(since.plus(CI_GRACE)) && !hasChecks(dev));
		if (botFinished && ciSettled) {
			synchronized (loopState.lock(dev.id())) {
				SessionEntity now = sessions.get(dev.id());
				if (BOT_WAITING.equals(now.reviewState())) {
					loopState.set(now, DONE, 0, 0);
				}
			}
		}
	}

	/** True when any check reported on the PR; an unanswerable question counts as "has checks" (keep waiting, ask next tick). */
	private boolean hasChecks(SessionEntity dev) {
		try {
			return gitOps.hasChecks(Path.of(dev.worktreePath()), dev.prUrl());
		} catch (RuntimeException e) {
			log.debug("review loop {}: could not list the PR's checks: {}", dev.id(), e.getMessage());
			return true;
		}
	}

	/** Bot and/or CI findings reach the developer (or wait for the user's release). Caller holds the loop lock. */
	private void deliverStageB(SessionEntity dev, Round round, ArrayNode findings) {
		if (dev.reviewConfig().path("pauseBeforeFix").asBoolean(false)) {
			rounds.hold(round.id(), findings);
			loopState.set(dev, AWAITING_USER, round.round(), 0);
			journal.record(dev.id(), "review_held", mapper.createObjectNode().put("stage", round.stage()).put("round", round.round()));
			return;
		}
		sendStageBFindings(dev, round, findings);
	}

	void sendStageBFindings(SessionEntity dev, Round round, JsonNode findings) {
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
		loopState.set(dev, BOT_FIXING, round.round(), 0);
		loopState.resetReminders(dev.id());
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
		synchronized (loopState.lock(dev.id())) {
			loopState.set(dev, AWAITING_USER, 0, 0);
			journal.record(dev.id(), "warning", mapper.createObjectNode().put("message", "review loop: " + why));
		}
	}
}
