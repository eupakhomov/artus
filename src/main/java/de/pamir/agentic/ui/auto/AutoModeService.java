package de.pamir.agentic.ui.auto;

import de.pamir.agentic.ui.auto.TicketTriageRepository.Triage;
import de.pamir.agentic.ui.auto.TriageDecisions.Action;
import de.pamir.agentic.ui.integration.LinearApiClient;
import de.pamir.agentic.ui.integration.LinearApiClient.LinearApiException;
import de.pamir.agentic.ui.integration.LinearApiClient.TriageTicket;
import de.pamir.agentic.ui.integration.TicketLaunchRepository;
import de.pamir.agentic.ui.journal.EventJournal;
import de.pamir.agentic.ui.session.SessionEntity;
import de.pamir.agentic.ui.session.SessionRepository;
import de.pamir.agentic.ui.session.SessionService;
import de.pamir.agentic.ui.session.SessionState;
import de.pamir.agentic.ui.session.TriageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Auto mode's poller (docs/plan/phase-29-auto-mode.md proposals 11, 12 and 18). Every minute: tidy up routers; and while the mode is not
 * {@code off}, poll Linear every {@code pollMinutes}, queue tickets that are new or changed, and start routers for queued ones while there
 * is room, budget and no other router doing the same work. Gate S (shadow) stops at the verdict: nothing is written to Linear and no
 * session other than a router is created.
 */
@Service
public class AutoModeService {

	private static final Logger log = LoggerFactory.getLogger(AutoModeService.class);

	/** What the board's banner and the Settings dialog show. */
	public record Status(String mode, List<String> problems, Instant lastPollAt, String lastPollError, int lastPollTickets, BigDecimal spentToday,
						 double dailyBudgetUsd, boolean budgetReached, int queued, int triaging, String paused) {
	}

	private final AutoSettingsService settings;
	private final LinearApiClient linear;
	private final TicketTriageRepository triage;
	private final TriageService router;
	private final SessionService sessionService;
	private final SessionRepository sessions;
	private final TicketLaunchRepository launches;
	private final EventJournal journal;
	private final AtomicBoolean running = new AtomicBoolean();
	private volatile Instant lastPollAt;
	private volatile String lastPollError;
	private volatile int lastPollTickets;
	private volatile String lastProblems = "";

	public AutoModeService(AutoSettingsService settings, LinearApiClient linear, TicketTriageRepository triage, TriageService router,
						   SessionService sessionService, SessionRepository sessions, TicketLaunchRepository launches, EventJournal journal) {
		this.settings = settings;
		this.linear = linear;
		this.triage = triage;
		this.router = router;
		this.sessionService = sessionService;
		this.sessions = sessions;
		this.launches = launches;
		this.journal = journal;
	}

	// ------------------------------------------------------------------ the tick

	@Scheduled(fixedDelay = 60_000, initialDelay = 30_000)
	public void tick() {
		if (!running.compareAndSet(false, true)) {
			return;
		}
		try {
			router.reconcile(); // always: a router left over from before the mode was switched off is still closed properly
			AutoConfig config = settings.current();
			if (!config.enabled()) {
				return;
			}
			List<String> problems = settings.view().problems();
			if (!problems.isEmpty()) {
				String joined = String.join("; ", problems);
				if (!joined.equals(lastProblems)) {
					log.warn("auto mode is on but cannot run: {}", joined);
					lastProblems = joined;
				}
				return;
			}
			lastProblems = "";
			if (pollDue(config)) {
				poll(config);
			}
			startRouters(config);
			actOnVerdicts(config);
		} catch (RuntimeException e) {
			log.warn("auto mode pass failed: {}", e.getMessage());
		} finally {
			running.set(false);
		}
	}

	/** Fetches the filters' tickets and queues the ones that are new or changed. Public for the board's "poll now". */
	public void pollNow() {
		AutoConfig config = settings.current();
		if (!config.enabled()) {
			throw new IllegalStateException("auto mode is off");
		}
		poll(config);
		Thread.ofVirtual().name("auto-start").start(this::tick);
	}

	/**
	 * Gate A: in {@code auto} mode every verdict is acted on once without a click — questions are posted, a {@code ready} ticket whose
	 * confidence reaches the threshold is launched, anything less sure waits for the board (and says so). Each verdict (router run) is
	 * handled once, whatever the outcome: a failure leaves a note and the board's buttons, it is not retried in a loop.
	 */
	void actOnVerdicts(AutoConfig config) {
		if (!AutoConfig.AUTO.equals(config.mode()) || actions == null) {
			return;
		}
		for (Triage row : triage.inState(TicketTriageRepository.NEEDS_INFO)) {
			if (row.hasUnactedVerdict()) {
				triage.markActed(row.ticketRef(), row.runCount());
				try {
					actions.postQuestions(row.ticketRef());
				} catch (RuntimeException e) {
					triage.setNote(row.ticketRef(), "auto: could not post the questions — " + e.getMessage());
					log.warn("auto mode: could not post questions on {}: {}", row.ticketRef(), e.getMessage());
				}
			}
		}
		for (Triage row : triage.inState(TicketTriageRepository.READY)) {
			if (!row.hasUnactedVerdict()) {
				continue;
			}
			triage.markActed(row.ticketRef(), row.runCount());
			double confidence = row.verdict() == null ? 0 : row.verdict().path("confidence").asDouble(0);
			if (confidence < config.confidence()) {
				String why = String.format(Locale.ROOT, "auto: confidence %.0f%% is below the %.0f%% threshold — waiting for you to press Start",
						confidence * 100, config.confidence() * 100);
				triage.setNote(row.ticketRef(), why);
				actions.say(row.ticketRef(), why);
				continue;
			}
			try {
				actions.start(row.ticketRef(), false);
			} catch (RuntimeException e) {
				triage.setNote(row.ticketRef(), "auto: could not start — " + e.getMessage());
				log.warn("auto mode: could not start {}: {}", row.ticketRef(), e.getMessage());
			}
		}
	}

	/**
	 * Switching to {@code auto} must not launch what was triaged while the mode was shadow or approve — those verdicts were shown to a human
	 * who did not press Start. Only verdicts that arrive while auto mode is on are acted on without a click.
	 */
	@org.springframework.context.event.EventListener
	void onModeChanged(AutoModeChanged change) {
		if (AutoConfig.AUTO.equals(change.to())) {
			int n = 0;
			for (Triage row : triage.all()) {
				if (row.hasUnactedVerdict()) {
					triage.markActed(row.ticketRef(), row.runCount());
					n++;
				}
			}
			log.info("auto mode switched on: {} earlier verdict(s) are left to the board, only new ones are acted on", n);
		}
	}

	private AutoActions actions;

	@org.springframework.beans.factory.annotation.Autowired(required = false)
	void setActions(AutoActions actions) {
		this.actions = actions;
	}

	private boolean pollDue(AutoConfig config) {
		return lastPollAt == null || Instant.now().isAfter(lastPollAt.plusSeconds(config.pollMinutes() * 60L));
	}

	synchronized void poll(AutoConfig config) {
		try {
			List<TriageTicket> found = fetch(config);
			String viewer = viewerId;
			Set<String> busy = refsWithSessionOrLaunch(found);
			int queued = 0;
			for (TriageTicket t : found) {
				String ref = t.identifier().toUpperCase(Locale.ROOT);
				Triage existing = triage.find(ref).orElse(null);
				Action action = TriageDecisions.decide(existing, t, viewer, busy.contains(ref));
				String hash = TriageDecisions.contentHash(t, viewer);
				if (action == Action.QUEUE) {
					triage.insertQueued(ref, t.linearId(), t.teamId(), t.title(), hash);
					queued++;
				} else if (action == Action.REQUEUE && triage.requeue(ref, t.title(), hash, existing.state())) {
					queued++;
				}
			}
			lastPollAt = Instant.now();
			lastPollError = null;
			lastPollTickets = found.size();
			if (queued > 0) {
				log.info("auto mode: {} ticket(s) matched, {} queued for triage", found.size(), queued);
			}
		} catch (LinearApiException e) {
			lastPollAt = Instant.now(); // a failing Linear is retried at the next interval, not every minute
			lastPollError = e.getMessage();
			log.warn("auto mode: could not poll Linear: {}", e.getMessage());
		}
	}

	private volatile String viewerId;

	/** Every ticket any filter matches, once. */
	private List<TriageTicket> fetch(AutoConfig config) {
		Map<String, TriageTicket> byRef = new LinkedHashMap<>();
		for (AutoConfig.Filter f : config.filters()) {
			LinearApiClient.Listing listing = linear.listByFilter(f.team(), f.project(), f.labels(), f.states());
			viewerId = listing.viewerId();
			for (TriageTicket t : listing.tickets()) {
				byRef.putIfAbsent(t.identifier().toUpperCase(Locale.ROOT), t);
			}
		}
		return new ArrayList<>(byRef.values());
	}

	/** What the filters would pick up right now, without queueing anything (Settings → "Test filters"). */
	public LinearApiClient.Listing preview() {
		AutoConfig config = settings.current();
		if (config.filters().isEmpty()) {
			throw new IllegalStateException("no filter is configured yet");
		}
		List<TriageTicket> tickets = fetch(config);
		return new LinearApiClient.Listing(viewerId, tickets);
	}

	/** Tickets of {@code found} that already have a non-closed session or a launch in flight: auto mode does not start them a second time. */
	private Set<String> refsWithSessionOrLaunch(List<TriageTicket> found) {
		List<String> refs = found.stream().map(t -> t.identifier().toUpperCase(Locale.ROOT)).toList();
		Set<String> busy = new java.util.HashSet<>();
		if (refs.isEmpty()) {
			return busy;
		}
		for (SessionEntity s : sessions.findByTicketRefs(refs)) {
			if (s.state() != SessionState.CLOSED) {
				busy.add(s.ticketRef().toUpperCase(Locale.ROOT));
			}
		}
		launches.pending().stream().filter(l -> !TicketLaunchRepository.FAILED.equals(l.state()))
				.forEach(l -> busy.add(l.ticketRef().toUpperCase(Locale.ROOT)));
		return busy;
	}

	// ------------------------------------------------------------------ starting routers

	void startRouters(AutoConfig config) {
		if (budgetReached(config)) {
			return;
		}
		if (launches.countQueuedAuto() >= config.limits().queueLimit()) {
			return; // enough verdicts are already waiting for a session slot: a fresher one would only go stale
		}
		int active = triage.count(TicketTriageRepository.TRIAGING);
		for (Triage row : triage.inState(TicketTriageRepository.QUEUED)) {
			// a router is a session: it never takes the slots kept free for interactive work, and at most maxInFlight run at once
			if (active >= config.limits().routers()
					|| sessionService.liveSessionCount() >= sessionService.maxSessions() - config.limits().reserveSlots()) {
				return;
			}
			if (!router.start(row)) {
				return; // the global cap was hit after all: the rest wait their turn
			}
			active++;
		}
	}

	// ------------------------------------------------------------------ budget and status

	/** Router cost since local midnight: every router session created today, running ones included (the journal has the cost as it is spent). */
	BigDecimal spentToday() {
		Instant midnight = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant();
		BigDecimal spent = BigDecimal.ZERO;
		for (SessionEntity s : sessions.findAll()) {
			if (s.triage() && s.createdAt() != null && !s.createdAt().isBefore(midnight)) {
				spent = spent.add(journal.costToDate(s.id()));
			}
		}
		return spent;
	}

	boolean budgetReached(AutoConfig config) {
		return spentToday().doubleValue() >= config.limits().dailyBudgetUsd();
	}

	public Status status() {
		AutoConfig config = settings.current();
		BigDecimal spent = spentToday();
		boolean reached = spent.doubleValue() >= config.limits().dailyBudgetUsd();
		List<String> problems = settings.view().problems();
		String paused = !config.enabled() ? null : !problems.isEmpty() ? "cannot run: " + problems.get(0)
				: reached ? "daily budget reached — no new triage until midnight" : null;
		return new Status(config.mode(), problems, lastPollAt, lastPollError, lastPollTickets, spent, config.limits().dailyBudgetUsd(), reached,
				triage.count(TicketTriageRepository.QUEUED), triage.count(TicketTriageRepository.TRIAGING), paused);
	}

	// ------------------------------------------------------------------ the board's actions

	public void retriage(String ticketRef) {
		if (!triage.reset(ticketRef.toUpperCase(Locale.ROOT))) {
			throw new IllegalStateException("only a settled ticket can be triaged again");
		}
		Thread.ofVirtual().name("auto-start").start(this::tick);
	}

	public void skip(String ticketRef) {
		if (!triage.skip(ticketRef.toUpperCase(Locale.ROOT))) {
			throw new IllegalStateException("the ticket is being triaged right now — wait for the verdict");
		}
	}
}
