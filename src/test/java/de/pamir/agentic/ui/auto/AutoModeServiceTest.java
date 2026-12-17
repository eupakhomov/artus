package de.pamir.agentic.ui.auto;

import de.pamir.agentic.ui.auto.TicketTriageRepository.Triage;
import de.pamir.agentic.ui.integration.LinearApiClient;
import de.pamir.agentic.ui.integration.LinearApiClient.TriageComment;
import de.pamir.agentic.ui.integration.LinearApiClient.TriageTicket;
import de.pamir.agentic.ui.integration.TicketLaunchRepository;
import de.pamir.agentic.ui.journal.EventJournal;
import de.pamir.agentic.ui.session.SessionRepository;
import de.pamir.agentic.ui.session.SessionService;
import de.pamir.agentic.ui.session.TriageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Phase 29 gate S: what the poller queues, and when it is allowed to start a router. */
class AutoModeServiceTest {

	private static final String ME = "u-me";
	private AutoSettingsService settings;
	private LinearApiClient linear;
	private TicketTriageRepository triage;
	private TriageService router;
	private SessionService sessionService;
	private SessionRepository sessions;
	private TicketLaunchRepository launches;
	private EventJournal journal;
	private AutoModeService service;

	@BeforeEach
	void setUp() {
		settings = mock(AutoSettingsService.class);
		linear = mock(LinearApiClient.class);
		triage = mock(TicketTriageRepository.class);
		router = mock(TriageService.class);
		sessionService = mock(SessionService.class);
		sessions = mock(SessionRepository.class);
		launches = mock(TicketLaunchRepository.class);
		journal = mock(EventJournal.class);
		service = new AutoModeService(settings, linear, triage, router, sessionService, sessions, launches, journal);
		when(sessionService.maxSessions()).thenReturn(4);
		when(sessions.findAll()).thenReturn(List.of());
		when(launches.pending()).thenReturn(List.of());
		when(sessions.findByTicketRefs(any())).thenReturn(List.of());
	}

	private AutoConfig config(AutoConfig.Limits limits) {
		AutoConfig d = AutoConfig.defaults();
		return new AutoConfig("shadow", List.of(new AutoConfig.Filter("PAY", null, List.of("artus"), List.of("unstarted"))), 10, d.rubric(), 0.75, d.router(),
				d.session(), d.linear(), limits);
	}

	private static TriageTicket ticket(String ref, String description, List<TriageComment> comments) {
		return new TriageTicket("id-" + ref, ref, "Title " + ref, description, null, "2026-12-15T10:00:00Z", "Todo", "unstarted", "t-1", "PAY", null, null,
				List.of("artus"), comments);
	}

	private static Triage row(String ref, String state, String hash) {
		return new Triage(ref, "id", "t", "T", hash, state, null, null, null, null, null, BigDecimal.ZERO, null, Instant.now(), Instant.now());
	}

	// ------------------------------------------------------------------ polling

	@Test
	void aPollQueuesNewTicketsAndRequeuesChangedOnesAndLeavesTheRestAlone() {
		TriageTicket fresh = ticket("PAY-1", "new", List.of());
		TriageTicket changed = ticket("PAY-2", "edited description", List.of());
		TriageTicket same = ticket("PAY-3", "unchanged", List.of());
		TriageTicket answered = ticket("PAY-4", "d", List.of(new TriageComment("c", "bob", "Bob", "2026-12-15T11:00:00Z", "X is Y")));
		when(linear.listByFilter(any(), any(), any(), any())).thenReturn(new LinearApiClient.Listing(ME, List.of(fresh, changed, same, answered)));
		when(triage.find("PAY-2")).thenReturn(Optional.of(row("PAY-2", "needs_info", "old-hash")));
		when(triage.find("PAY-3")).thenReturn(Optional.of(row("PAY-3", "ready", TriageDecisions.contentHash(same, ME))));
		when(triage.find("PAY-4")).thenReturn(Optional.of(row("PAY-4", "needs_info", TriageDecisions.contentHash(ticket("PAY-4", "d", List.of()), ME))));
		when(triage.requeue(anyString(), anyString(), anyString(), anyString())).thenReturn(true);

		service.poll(config(AutoConfig.defaults().limits()));

		verify(triage).insertQueued(eq("PAY-1"), eq("id-PAY-1"), eq("t-1"), eq("Title PAY-1"), anyString());
		verify(triage).requeue(eq("PAY-2"), anyString(), anyString(), eq("needs_info"));
		verify(triage).requeue(eq("PAY-4"), anyString(), anyString(), eq("needs_info")); // someone answered the questions
		verify(triage, never()).insertQueued(eq("PAY-3"), any(), any(), any(), any());
		verify(triage, times(1)).insertQueued(anyString(), any(), any(), any(), any());
		verify(triage, times(2)).requeue(anyString(), anyString(), anyString(), anyString());
	}

	@Test
	void aTicketWithAnOpenSessionOrALaunchInFlightIsNotTriaged() {
		TriageTicket a = ticket("PAY-1", "d", List.of());
		TriageTicket b = ticket("PAY-2", "d", List.of());
		when(linear.listByFilter(any(), any(), any(), any())).thenReturn(new LinearApiClient.Listing(ME, List.of(a, b)));
		var open = de.pamir.agentic.ui.session.SessionEntity.builder().id(java.util.UUID.randomUUID()).name("s").ticketRef("pay-1")
				.state(de.pamir.agentic.ui.session.SessionState.IDLE).build();
		when(sessions.findByTicketRefs(any())).thenReturn(List.of(open));
		var launch = new TicketLaunchRepository.Launch(java.util.UUID.randomUUID(), "PAY-2", "t", null, List.of(), null, null, null, null,
				new ObjectMapper().createObjectNode(), null, "queued", null, null, null, Instant.now(), Instant.now());
		when(launches.pending()).thenReturn(List.of(launch));

		service.poll(config(AutoConfig.defaults().limits()));

		verify(triage, never()).insertQueued(anyString(), any(), any(), any(), any());
	}

	@Test
	void aFailingLinearIsRememberedAndNotFatal() {
		when(linear.listByFilter(any(), any(), any(), any())).thenThrow(new LinearApiClient.LinearApiException("Linear API returned HTTP 502", false));
		when(settings.current()).thenReturn(config(AutoConfig.defaults().limits()));
		when(settings.view()).thenReturn(new AutoSettingsService.View(config(AutoConfig.defaults().limits()), List.of(), List.of()));
		when(triage.count(anyString())).thenReturn(0);

		service.poll(config(AutoConfig.defaults().limits()));

		AutoModeService.Status status = service.status();
		assertThat(status.lastPollError()).contains("502");
		assertThat(status.lastPollAt()).isNotNull();
	}

	// ------------------------------------------------------------------ starting routers

	@Test
	void routersStartWhileThereIsRoomAndNeverTakeTheReservedSlot() {
		AutoConfig cfg = config(new AutoConfig.Limits(5, 60.0, 1, 3));
		when(triage.count("triaging")).thenReturn(0);
		when(triage.inState("queued")).thenReturn(List.of(row("PAY-1", "queued", "h"), row("PAY-2", "queued", "h"), row("PAY-3", "queued", "h")));
		when(router.start(any())).thenReturn(true);
		// 4 sessions allowed, 1 reserved: a router may start while fewer than 3 are live — two are, so exactly one starts
		var live = new java.util.concurrent.atomic.AtomicLong(2);
		when(sessionService.liveSessionCount()).thenAnswer(i -> live.get());
		when(router.start(any())).thenAnswer(i -> {
			live.incrementAndGet();
			return true;
		});

		service.startRouters(cfg);

		verify(router, times(1)).start(any());
	}

	@Test
	void atMostMaxInFlightRoutersRunAtOnce() {
		AutoConfig cfg = config(new AutoConfig.Limits(2, 60.0, 0, 3));
		when(triage.count("triaging")).thenReturn(1);
		when(triage.inState("queued")).thenReturn(List.of(row("PAY-1", "queued", "h"), row("PAY-2", "queued", "h")));
		when(router.start(any())).thenReturn(true);
		when(sessionService.liveSessionCount()).thenReturn(0L);

		service.startRouters(cfg);

		verify(router, times(1)).start(any());
	}

	@Test
	void aFullHouseStopsTheRoundWithoutFailingAnything() {
		AutoConfig cfg = config(new AutoConfig.Limits(5, 60.0, 0, 3));
		when(triage.count("triaging")).thenReturn(0);
		when(triage.inState("queued")).thenReturn(List.of(row("PAY-1", "queued", "h"), row("PAY-2", "queued", "h")));
		when(router.start(any())).thenReturn(false); // the cap was hit after all
		when(sessionService.liveSessionCount()).thenReturn(0L);

		service.startRouters(cfg);

		verify(router, times(1)).start(any());
	}

	@Test
	void theDailyBudgetStopsNewRoutersAndCountsRunningOnes() {
		AutoConfig cfg = config(new AutoConfig.Limits(5, 1.0, 0, 3));
		var routerSession = de.pamir.agentic.ui.session.SessionEntity.builder().id(java.util.UUID.randomUUID()).name("triage PAY-9")
				.sessionType("triage").createdAt(Instant.now()).build();
		when(sessions.findAll()).thenReturn(List.of(routerSession));
		when(journal.costToDate(routerSession.id())).thenReturn(new BigDecimal("1.25"));
		when(triage.inState("queued")).thenReturn(List.of(row("PAY-1", "queued", "h")));
		when(sessionService.liveSessionCount()).thenReturn(0L);

		service.startRouters(cfg);

		verify(router, never()).start(any());
		assertThat(service.budgetReached(cfg)).isTrue();
	}

	// ------------------------------------------------------------------ gate A: acting without a click

	private AutoConfig autoConfig(double confidence) {
		AutoConfig d = AutoConfig.defaults();
		return new AutoConfig("auto", d.filters(), 10, d.rubric(), confidence, d.router(), d.session(), d.linear(), d.limits());
	}

	private Triage verdictRow(String ref, String state, double confidence, int runs, int acted) {
		var mapper = new tools.jackson.databind.json.JsonMapper();
		var verdict = mapper.createObjectNode().put("confidence", confidence);
		var runList = mapper.createArrayNode();
		for (int i = 0; i < runs; i++) {
			runList.addObject().put("state", state);
		}
		return new Triage(ref, "id", "t", "T", "h", state, verdict, null, null, null, null, BigDecimal.ZERO, runList, Instant.now(), Instant.now(), acted);
	}

	@Test
	void autoModePostsQuestionsAndStartsConfidentTicketsAndMarksEachVerdictActedOnce() {
		AutoActions actions = mock(AutoActions.class);
		service.setActions(actions);
		when(triage.inState("needs_info")).thenReturn(List.of(verdictRow("PAY-1", "needs_info", 0.5, 1, 0)));
		when(triage.inState("ready")).thenReturn(List.of(verdictRow("PAY-2", "ready", 0.9, 1, 0)));

		service.actOnVerdicts(autoConfig(0.75));

		verify(actions).postQuestions("PAY-1");
		verify(actions).start("PAY-2", false);
		verify(triage).markActed("PAY-1", 1);
		verify(triage).markActed("PAY-2", 1);
	}

	@Test
	void aReadyTicketBelowTheThresholdWaitsForTheBoardAndSaysWhy() {
		AutoActions actions = mock(AutoActions.class);
		service.setActions(actions);
		when(triage.inState("needs_info")).thenReturn(List.of());
		when(triage.inState("ready")).thenReturn(List.of(verdictRow("PAY-2", "ready", 0.6, 1, 0)));

		service.actOnVerdicts(autoConfig(0.75));

		verify(actions, never()).start(anyString(), org.mockito.ArgumentMatchers.anyBoolean());
		verify(triage).setNote(eq("PAY-2"), org.mockito.ArgumentMatchers.contains("below the 75% threshold"));
		verify(triage).markActed("PAY-2", 1);
	}

	@Test
	void aVerdictThatWasAlreadyActedOnIsLeftAloneAndOtherModesNeverAct() {
		AutoActions actions = mock(AutoActions.class);
		service.setActions(actions);
		when(triage.inState("needs_info")).thenReturn(List.of(verdictRow("PAY-1", "needs_info", 0.5, 2, 2)));
		when(triage.inState("ready")).thenReturn(List.of(verdictRow("PAY-2", "ready", 0.9, 1, 1)));
		service.actOnVerdicts(autoConfig(0.75));
		verify(actions, never()).postQuestions(anyString());
		verify(actions, never()).start(anyString(), org.mockito.ArgumentMatchers.anyBoolean());

		when(triage.inState("ready")).thenReturn(List.of(verdictRow("PAY-3", "ready", 0.9, 1, 0)));
		service.actOnVerdicts(config(AutoConfig.defaults().limits())); // mode shadow
		verify(actions, never()).start(anyString(), org.mockito.ArgumentMatchers.anyBoolean());
	}

	@Test
	void aFailedActionLeavesANoteAndIsNotRetriedInALoop() {
		AutoActions actions = mock(AutoActions.class);
		service.setActions(actions);
		org.mockito.Mockito.doThrow(new IllegalStateException("Linear refused: 403")).when(actions).postQuestions("PAY-1");
		when(triage.inState("needs_info")).thenReturn(List.of(verdictRow("PAY-1", "needs_info", 0.5, 1, 0)));
		when(triage.inState("ready")).thenReturn(List.of());

		service.actOnVerdicts(autoConfig(0.75));

		verify(triage).markActed("PAY-1", 1);
		verify(triage).setNote(eq("PAY-1"), org.mockito.ArgumentMatchers.contains("could not post the questions"));
	}

	@Test
	void switchingToAutoLeavesEarlierVerdictsToTheBoard() {
		when(triage.all()).thenReturn(List.of(verdictRow("PAY-1", "ready", 0.9, 2, 1), verdictRow("PAY-2", "ready", 0.9, 1, 1)));

		service.onModeChanged(new AutoModeChanged("approve", "auto"));

		verify(triage).markActed("PAY-1", 2);
		verify(triage, never()).markActed(eq("PAY-2"), org.mockito.ArgumentMatchers.anyInt());
		service.onModeChanged(new AutoModeChanged("auto", "off"));
		verify(triage, times(1)).markActed(eq("PAY-1"), org.mockito.ArgumentMatchers.anyInt());
	}
}
