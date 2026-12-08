package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.journal.JournalPublisher;
import de.pamir.agentic.ui.review.ReviewConfig;
import de.pamir.agentic.ui.review.ReviewRoundRepository;
import de.pamir.agentic.ui.review.ReviewRoundRepository.Round;
import org.springframework.context.ApplicationEventPublisher;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static de.pamir.agentic.ui.session.ReviewLoopService.BOT_FIXING;
import static de.pamir.agentic.ui.session.ReviewLoopService.BOT_WAITING;
import static de.pamir.agentic.ui.session.ReviewLoopService.DONE;
import static de.pamir.agentic.ui.session.ReviewLoopService.FAILED;
import static de.pamir.agentic.ui.session.ReviewLoopService.STOPPED;

/**
 * The state every part of a review loop shares (phase 28): the per-loop lock, the one way the loop's state changes ({@link #set} —
 * persisted, journaled, its end announced), the hand-off off the lock, and what is remembered in memory about a running loop.
 * {@link ReviewLoopService} (self-review), {@link GroupReviews} (cross-service reviews) and {@link PrRounds} (PR bot / CI) all work
 * through this instead of through each other.
 *
 * <p>Locking: everything that changes a loop runs under {@link #lock} of its developer / coordinator; event listeners hand off with
 * {@link #async} first, because they are invoked while a session lock is held and would otherwise deadlock against it.
 */
final class LoopState {

	/** A loop in one of these is over; the next request (agent or user) starts a new one. */
	private static final Set<String> ENDED = Set.of(DONE, STOPPED, FAILED);
	static final int MAX_SUMMARY = 8000;

	private final SessionRepository sessions;
	private final ReviewRoundRepository rounds;
	private final SessionService sessionService;
	private final JournalPublisher journal;
	private final ObjectMapper mapper;
	private final ApplicationEventPublisher events;

	private final Map<UUID, Object> locks = new ConcurrentHashMap<>();
	/** developer id → reminders sent while it sat in a fixing state without calling request_review. */
	private final Map<UUID, Integer> reminders = new ConcurrentHashMap<>();
	/** Whatever else keeps per-loop memory registers here and is told when a loop ends or starts over. */
	private final List<Consumer<UUID>> forgetters = new CopyOnWriteArrayList<>();
	private Consumer<Runnable> async = Thread::startVirtualThread;

	LoopState(SessionRepository sessions, ReviewRoundRepository rounds, SessionService sessionService, JournalPublisher journal,
			  ObjectMapper mapper, ApplicationEventPublisher events) {
		this.sessions = sessions;
		this.rounds = rounds;
		this.sessionService = sessionService;
		this.journal = journal;
		this.mapper = mapper;
		this.events = events;
	}

	// ------------------------------------------------------------------ locking and hand-off

	Object lock(UUID loopId) {
		return locks.computeIfAbsent(loopId, k -> new Object());
	}

	/** Runs {@code r} off the caller's locks (a virtual thread; inline in tests). */
	void async(Runnable r) {
		async.accept(r);
	}

	/** Test hook: run the hand-off inline. */
	void runAsyncWith(Consumer<Runnable> executor) {
		this.async = executor;
	}

	/** A session that waits on a review gives its slot back as soon as its turn has ended (decision 13). */
	void parkWhenIdle(UUID sessionId) {
		async(() -> sessionService.parkIfIdle(sessionId));
	}

	// ------------------------------------------------------------------ the loop's state

	/** The one way a loop's state changes: persisted, journaled ({@code review_loop_changed}), and its end announced. */
	void set(SessionEntity dev, String state, int round, int maxRounds) {
		sessions.updateReviewState(dev.id(), state);
		if (ended(state)) {
			forget(dev.id());
			ReviewLoopEnded ended = new ReviewLoopEnded(dev.id(), dev.parentSessionId(), state);
			async(() -> events.publishEvent(ended)); // off this lock: an aggregate's listener takes its own
		}
		journal.record(dev.id(), "review_loop_changed", mapper.createObjectNode().put("state", state).put("stage", stageOf(dev.id(), state))
				.put("round", round).put("maxRounds", maxRounds));
	}

	/**
	 * A new loop after an ended one: the old rounds are archived (they stay in the history, but no longer count for caps, "nothing new =
	 * declined" or round numbers) and the state is cleared. Caller holds the loop lock.
	 */
	SessionEntity startOver(SessionEntity dev) {
		rounds.archiveLoop(dev.id());
		sessions.updateReviewState(dev.id(), null);
		forget(dev.id());
		journal.record(dev.id(), "review_loop_changed", mapper.createObjectNode().putNull("state").put("stage", ReviewRoundRepository.STAGE_SELF)
				.put("round", 0).put("maxRounds", maxRounds(dev)));
		return sessions.get(dev.id());
	}

	/** The stage a state belongs to, for the journal: B while waiting on / fixing the PR bot or CI, else the current loop's newest round. */
	private String stageOf(UUID devId, String state) {
		if (BOT_WAITING.equals(state) || BOT_FIXING.equals(state)) {
			return ReviewRoundRepository.STAGE_BOT;
		}
		return rounds.latestAny(devId).map(Round::stage).orElse(ReviewRoundRepository.STAGE_SELF);
	}

	/** The developer's answer to a round's findings (the notes of the request that ended it) — it goes into the PR description. */
	void recordAnswer(Round round, String notes) {
		if (notes != null && !notes.isBlank()) {
			rounds.setAnswer(round.id(), clip(notes.strip(), MAX_SUMMARY));
		}
	}

	// ------------------------------------------------------------------ what is remembered in memory

	/** One more reminder for a developer that ended its turn while fixing; returns how many it has had in this round. */
	int remind(UUID devId) {
		return reminders.merge(devId, 1, Integer::sum);
	}

	/** Whether this developer has already been reminded (in this run) — the first-review reminder is sent once. */
	boolean reminded(UUID devId) {
		return reminders.containsKey(devId);
	}

	/** A fix round started or was answered: the reminder count starts over. */
	void resetReminders(UUID devId) {
		reminders.remove(devId);
	}

	/** {@code forgetter} is called with the loop's id whenever a loop ends or starts over. */
	void onForget(Consumer<UUID> forgetter) {
		forgetters.add(forgetter);
	}

	private void forget(UUID devId) {
		reminders.remove(devId);
		forgetters.forEach(f -> f.accept(devId));
	}

	// ------------------------------------------------------------------ shared rules

	static boolean ended(String state) {
		return state != null && ENDED.contains(state);
	}

	static int maxRounds(SessionEntity dev) {
		return dev.reviewConfig().path("self").path("maxRounds").asInt(ReviewConfig.DEFAULT_SELF_ROUNDS);
	}

	/** Who may call {@code request_review}: a developer with a loop configured (a child only to answer its own PR's bot / CI findings). */
	static void requireLoopSession(SessionEntity dev) {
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

	static String clip(String text, int max) {
		return text == null ? null : text.length() <= max ? text : text.substring(0, max) + "…";
	}

	static String describe(String state) {
		return state == null ? "not started" : state.replace('_', ' ');
	}
}
