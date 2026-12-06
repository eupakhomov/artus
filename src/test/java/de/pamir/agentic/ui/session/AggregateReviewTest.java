package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.config.Settings;
import de.pamir.agentic.ui.config.SettingsService;
import de.pamir.agentic.ui.git.GitOpsService;
import de.pamir.agentic.ui.git.GitWorktreeService;
import de.pamir.agentic.ui.journal.JournalPublisher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Phase 28 track X: an aggregate's contract review (before a publisher's PR) and integration review (before any PR). */
class AggregateReviewTest {

	private static final String PR = "https://github.com/o/lib/pull/9";

	private final ObjectMapper mapper = new ObjectMapper();
	private final UUID aggId = UUID.randomUUID();
	private AggregateServiceTest.MemoryTasks tasks;
	private SessionRepository sessions;
	private SessionService sessionService;
	private AggregatePrService prs;
	private ReviewLoopService review;
	private GroupSnapshots snapshots;
	private AggregateService service;
	private SessionEntity aggregate;
	private final List<SessionEntity> children = new ArrayList<>();
	private final SnapshotSet someSet = new SnapshotSet(List.of(new SnapshotSet.Entry(SnapshotSet.CHANGE, "1-lib", "lib", "/eco/lib", "/eco/lib", null,
			"feat/lib", "main", "a".repeat(40), null, null)));

	private SessionEntity.Builder base(UUID id, String name) {
		return SessionEntity.builder().id(id).name(name).provider("claude").repoPath("/repo").branch("b").baseBranch("main")
				.worktreePath("/wt/" + id).state(SessionState.IDLE).kind("user").contextDirs(List.of()).allowedTools(List.of())
				.disallowedTools(List.of()).tools(List.of()).pluginDirs(List.of()).permissionMode("acceptEdits");
	}

	private JsonNode cfg(String json) {
		return mapper.readTree(json);
	}

	@BeforeEach
	void setUp() {
		tasks = new AggregateServiceTest.MemoryTasks();
		sessions = mock(SessionRepository.class);
		sessionService = mock(SessionService.class);
		when(sessionService.deliverOrHold(any(UUID.class), anyString())).thenReturn(true);
		GitOpsService gitOps = mock(GitOpsService.class);
		prs = mock(AggregatePrService.class);
		review = mock(ReviewLoopService.class);
		snapshots = mock(GroupSnapshots.class);
		when(snapshots.forContract(any(), any())).thenReturn(someSet);
		when(snapshots.forIntegration(any())).thenReturn(someSet);
		GitWorktreeService worktrees = mock(GitWorktreeService.class);
		SettingsService settings = mock(SettingsService.class);
		Settings current = mock(Settings.class);
		when(settings.current()).thenReturn(current);
		when(current.monorepoServiceGlobs()).thenReturn("");
		aggregate = base(aggId, "currency rollout").sessionType("aggregate").repoPath("(aggregate)").servicePath("/eco").ecosystemPath("/eco")
				.worktreePath("/scratch").reviewConfig(cfg("{\"self\":{\"enabled\":true,\"maxRounds\":2},\"openPr\":\"auto\",\"bot\":{\"enabled\":false},\"ci\":{\"fix\":false}}")).build();
		when(sessions.get(aggId)).thenAnswer(i -> aggregate);
		when(sessions.find(any(UUID.class))).thenAnswer(inv -> {
			UUID id = inv.getArgument(0);
			return id.equals(aggId) ? Optional.of(aggregate) : children.stream().filter(c -> c.id().equals(id)).findFirst();
		});
		when(worktrees.repoRootOf(any(Path.class))).thenAnswer(inv -> Optional.of(inv.getArgument(0)));
		when(worktrees.isKnownService(any(), any(), org.mockito.ArgumentMatchers.anyBoolean(), any(), any())).thenReturn(true);
		when(worktrees.defaultBranch(any())).thenReturn("main");
		when(sessionService.create(any())).thenAnswer(inv -> {
			SessionService.CreateOptions o = inv.getArgument(0);
			SessionEntity child = base(UUID.randomUUID(), o.name()).parentSessionId(o.parentSessionId()).servicePath(o.servicePath()).build();
			children.add(child);
			return child;
		});
		when(prs.openForTask(any(), any())).thenReturn(new AggregatePrService.PrResult("lib", "opened", PR, null));
		when(prs.openPrs(any(UUID.class), anyString(), any())).thenReturn(List.of(new AggregatePrService.PrResult("app", "opened", "https://github.com/o/app/pull/3", null)));
		service = new AggregateService(tasks, sessions, sessionService, worktrees, settings, memoryJournal(), mapper, null, null, gitOps, prs);
		service.setReviews(review, snapshots);
		service.setJournalStore(journalStore);
		service.runAsyncWith(Runnable::run);
	}

	/** The aggregate's own journal, kept in memory so the summary markers can be read back (restart safety). */
	private final List<de.pamir.agentic.ui.journal.EventJournal.JournalEvent> events = new java.util.ArrayList<>();
	private final de.pamir.agentic.ui.journal.EventJournal journalStore = mock(de.pamir.agentic.ui.journal.EventJournal.class);

	private JournalPublisher memoryJournal() {
		JournalPublisher publisher = mock(JournalPublisher.class);
		when(publisher.record(eq(aggId), anyString(), any())).thenAnswer(inv -> {
			var e = new de.pamir.agentic.ui.journal.EventJournal.JournalEvent(events.size() + 1, java.time.Instant.now(), inv.getArgument(1), inv.getArgument(2));
			events.add(e);
			return e;
		});
		when(journalStore.lastEventOfType(eq(aggId), anyString())).thenAnswer(inv -> events.stream()
				.filter(e -> e.type().equals(inv.getArgument(1))).reduce((a, b) -> b));
		when(journalStore.hasEventsAfter(eq(aggId), org.mockito.ArgumentMatchers.anyLong(), any())).thenAnswer(inv -> {
			long after = inv.getArgument(1);
			java.util.Collection<String> types = inv.getArgument(2);
			return events.stream().anyMatch(e -> e.seq() > after && types.contains(e.type()));
		});
		return publisher;
	}

	private AggregateTask row(String key) {
		return tasks.rows.stream().filter(t -> t.key().equals(key)).findFirst().orElseThrow();
	}

	private static AggregateService.PlanTask lib(boolean publishes) {
		return new AggregateService.PlanTask("lib", "/eco/lib", "feat/lib", "do lib", List.of(), publishes, null);
	}

	private static AggregateService.PlanTask app() {
		return new AggregateService.PlanTask("app", "/eco/app", "feat/app", "do app", List.of("lib"), false, null);
	}

	private AggregateService.Handover done() {
		return new AggregateService.Handover("done", "Added the field", List.of("lib-client"), "Order.currency", null, "green");
	}

	// ---- contract review of a publisher

	@Test
	void aPublisherThatReportsDoneIsReviewedAgainstItsConsumersBeforeItsPrOpens() {
		service.plan(aggId, List.of(lib(true), app()));
		service.onChildReported(row("lib").childId(), done());

		assertThat(row("lib").state()).isEqualTo(AggregateTask.IN_REVIEW);
		verify(review).startGroupReview(eq(aggId), eq("K:lib"), eq(someSet), org.mockito.ArgumentMatchers.contains("do lib"));
		verify(prs, never()).openForTask(any(), any());
		assertThat(row("app").state()).isEqualTo(AggregateTask.WAITING); // dependents wait for the publish chain, as before
	}

	@Test
	void anApprovedContractReviewLetsThePublishChainGoOn() {
		service.plan(aggId, List.of(lib(true), app()));
		service.onChildReported(row("lib").childId(), done());

		service.onGroupReviewFinished(new GroupReviewFinished(aggId, "K:lib", true, "approved in round 1", null));

		assertThat(row("lib").state()).isEqualTo(AggregateTask.AWAITING_MERGE);
		verify(prs).openForTask(any(), any());
	}

	@Test
	void aCappedContractReviewKeepsItsOutstandingFindingsForThePrDescription() {
		service.plan(aggId, List.of(lib(true), app()));
		service.onChildReported(row("lib").childId(), done());
		JsonNode outstanding = mapper.readTree("[{\"id\":\"R2-1\",\"service\":\"lib\",\"severity\":\"major\",\"body\":\"currency is now required\"}]");

		service.onGroupReviewFinished(new GroupReviewFinished(aggId, "K:lib", false, "round cap reached (2)", outstanding));

		assertThat(row("lib").state()).isEqualTo(AggregateTask.AWAITING_MERGE);
		assertThat(row("lib").handover().path("reviewOutstanding").get(0).path("id").asText()).isEqualTo("R2-1");
		assertThat(AggregatePrService.body(aggregate, row("lib"), null, null)).contains("Cross-service review — not re-reviewed", "R2-1", "currency is now required");
	}

	@Test
	void theAggregateCanSendTheFindingsBackAndTheNextReportStartsTheNextRound() {
		service.plan(aggId, List.of(lib(true), app()));
		service.onChildReported(row("lib").childId(), done());
		assertThat(service.reopenForMessage(aggId, "lib")).contains("reopened");
		assertThat(row("lib").state()).isEqualTo(AggregateTask.RUNNING);

		service.onChildReported(row("lib").childId(), done()); // the fix, reported again

		assertThat(row("lib").state()).isEqualTo(AggregateTask.IN_REVIEW);
		verify(review, times(2)).startGroupReview(eq(aggId), eq("K:lib"), any(), anyString());
	}

	@Test
	void aPublisherWithoutAReviewBlockGoesStraightToItsPrAsBefore() {
		aggregate = aggregate.toBuilder().reviewConfig(null).build();
		service.plan(aggId, List.of(lib(true), app()));
		service.onChildReported(row("lib").childId(), done());
		assertThat(row("lib").state()).isEqualTo(AggregateTask.AWAITING_MERGE);
		verify(review, never()).startGroupReview(any(), anyString(), any(), any());
	}

	@Test
	void anInReviewTaskWhoseReviewerSlotWasBusyIsRetriedByTheTick() {
		service.plan(aggId, List.of(lib(true), app()));
		service.onChildReported(row("lib").childId(), done());
		org.mockito.Mockito.clearInvocations(review);

		aggregate = aggregate.toBuilder().reviewState(ReviewLoopService.SELF_REVIEWING).build();
		service.tick();
		verify(review, never()).startGroupReview(any(), anyString(), any(), any()); // a review is running: leave it

		aggregate = aggregate.toBuilder().reviewState(ReviewLoopService.IDLE).build();
		service.tick();
		verify(review).startGroupReview(eq(aggId), eq("K:lib"), any(), anyString());
	}

	@Test
	void aTaskInReviewTellsItsChildThatItIsWaitingNotThatItIsBeingPublished() {
		service.plan(aggId, List.of(lib(true), app()));
		service.onChildReported(row("lib").childId(), done());
		assertThat(service.reportProblem(row("lib").childId())).contains("in review").doesNotContain("publishing");
	}

	// ---- integration review

	private void planAndFinishApp() {
		service.plan(aggId, List.of(new AggregateService.PlanTask("lib", "/eco/lib", "feat/lib", "do lib", List.of(), false, null),
				new AggregateService.PlanTask("app", "/eco/app", "feat/app", "do app", List.of("lib"), false, null)));
		service.onChildReported(row("lib").childId(), done());
		service.schedule(aggId);
		service.onChildReported(row("app").childId(), new AggregateService.Handover("done", "app done", List.of(), null, null, "green"));
	}

	@Test
	void whenEveryTaskIsDoneTheServicesAreReviewedTogetherInsteadOfWakingTheAggregate() {
		planAndFinishApp();

		verify(review).startGroupReview(eq(aggId), eq("I"), eq(someSet), org.mockito.ArgumentMatchers.contains("do app"));
		verify(sessionService, never()).deliverOrHold(eq(aggId), org.mockito.ArgumentMatchers.contains("every task is done"));
		verify(prs, never()).openPrs(any(UUID.class), anyString(), any());
	}

	@Test
	void afterTheIntegrationReviewArtusOpensThePrsAndThenAsksForTheSummary() {
		planAndFinishApp();

		service.onGroupReviewFinished(new GroupReviewFinished(aggId, "I", true, "approved in round 1", null));

		verify(prs).openPrs(aggId, "currency rollout", null);
		ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
		verify(sessionService, atLeastOnce()).deliverOrHold(eq(aggId), text.capture());
		assertThat(text.getAllValues().get(text.getAllValues().size() - 1)).contains("every task is done", "integration review: approved in round 1",
				"opened the pull requests", "pull/3", "record_summary");
	}

	@Test
	void aCappedIntegrationReviewHandsItsOutstandingFindingsToThePrDescriptions() {
		planAndFinishApp();
		JsonNode outstanding = mapper.readTree("[{\"id\":\"R2-1\",\"service\":\"cross-service\",\"severity\":\"blocker\",\"body\":\"cents vs euros\"}]");

		service.onGroupReviewFinished(new GroupReviewFinished(aggId, "I", false, "round cap reached (2)", outstanding));

		verify(prs).openPrs(aggId, "currency rollout", outstanding);
	}

	@Test
	void openPrManualLeavesThePrsToTheUserAndStillAsksForTheSummary() {
		aggregate = aggregate.toBuilder().reviewConfig(cfg("{\"self\":{\"enabled\":true,\"maxRounds\":2},\"openPr\":\"manual\"}")).build();
		planAndFinishApp();
		service.onGroupReviewFinished(new GroupReviewFinished(aggId, "I", true, "approved", null));

		verify(prs, never()).openPrs(any(UUID.class), anyString(), any());
		verify(sessionService, atLeastOnce()).deliverOrHold(eq(aggId), org.mockito.ArgumentMatchers.contains("every task is done"));
	}

	@Test
	void theSummaryWaitsForTheChildrensPrBotLoopsAndTheLastOneToEndReleasesIt() {
		aggregate = aggregate.toBuilder().reviewConfig(cfg("{\"self\":{\"enabled\":true,\"maxRounds\":2},\"openPr\":\"auto\",\"bot\":{\"enabled\":true,\"profile\":\"p\"}}")).build();
		planAndFinishApp();
		// the app child's PR opened and its loop started
		SessionEntity appChild = children.stream().filter(c -> c.id().equals(row("app").childId())).findFirst().orElseThrow();
		children.replaceAll(c -> c.id().equals(appChild.id()) ? c.toBuilder().reviewState(ReviewLoopService.BOT_WAITING).build() : c);

		service.onGroupReviewFinished(new GroupReviewFinished(aggId, "I", true, "approved", null));
		verify(sessionService, never()).deliverOrHold(eq(aggId), org.mockito.ArgumentMatchers.contains("every task is done")); // loops still running

		children.replaceAll(c -> c.id().equals(appChild.id()) ? c.toBuilder().reviewState(ReviewLoopService.DONE).build() : c);
		service.onReviewLoopEnded(new ReviewLoopEnded(appChild.id(), aggId, "done"));

		ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
		verify(sessionService, atLeastOnce()).deliverOrHold(eq(aggId), text.capture());
		assertThat(text.getValue()).contains("every task is done", "Every child's PR-bot / CI loop has ended");
	}

	@Test
	void aDeferredSummaryIsReleasedByTheTickAfterARestartAndOnlyOnce() {
		aggregate = aggregate.toBuilder().reviewConfig(cfg("{\"self\":{\"enabled\":true,\"maxRounds\":2},\"openPr\":\"auto\",\"bot\":{\"enabled\":true,\"profile\":\"p\"}}")).build();
		planAndFinishApp();
		SessionEntity appChild = children.stream().filter(c -> c.id().equals(row("app").childId())).findFirst().orElseThrow();
		children.replaceAll(c -> c.id().equals(appChild.id()) ? c.toBuilder().reviewState(ReviewLoopService.BOT_WAITING).build() : c);
		service.onGroupReviewFinished(new GroupReviewFinished(aggId, "I", true, "approved", null));
		verify(sessionService, never()).deliverOrHold(eq(aggId), org.mockito.ArgumentMatchers.contains("every task is done"));

		// the child's loop ended while the backend was down: no event arrives, and a fresh service has nothing in memory
		children.replaceAll(c -> c.id().equals(appChild.id()) ? c.toBuilder().reviewState(ReviewLoopService.DONE).build() : c);
		when(sessions.findByStates(any())).thenReturn(List.of(aggregate));
		service.tick();
		service.tick();

		verify(sessionService, org.mockito.Mockito.times(1)).deliverOrHold(eq(aggId), org.mockito.ArgumentMatchers.contains("Every child's PR-bot / CI loop has ended"));
	}

	@Test
	void anAggregateThatForwardedNothingEndsTheReviewAnAggregateThatReopenedATaskDoesNot() {
		planAndFinishApp();
		aggregate = aggregate.toBuilder().reviewState(ReviewLoopService.SELF_FIXING).build();
		when(review.latestStage(aggId)).thenReturn("I");
		org.mockito.Mockito.clearInvocations(review);

		service.onTurnSettled(new TurnSettled(aggId)); // its turn ended, every task is still done: "declined everything"
		verify(review).startGroupReview(eq(aggId), eq("I"), any(), anyString()); // same commits → the review finishes itself

		org.mockito.Mockito.clearInvocations(review);
		service.reopenForMessage(aggId, "app"); // it forwarded a finding: the round waits for the child
		service.onTurnSettled(new TurnSettled(aggId));
		verify(review, never()).startGroupReview(any(), anyString(), any(), any());
	}

	// ---- what the children carry

	@Test
	void childrenCarryTheBotAndCiPartOfTheBlockWithSelfReviewOffAndAPublishersCiLeftToTheChain() {
		SessionEntity agg = aggregate.toBuilder().reviewConfig(cfg("{\"self\":{\"enabled\":true,\"maxRounds\":2},\"openPr\":\"auto\",\"bot\":{\"enabled\":true,\"profile\":\"p\",\"maxRounds\":2},"
				+ "\"ci\":{\"fix\":true,\"maxRounds\":3},\"pauseBeforeFix\":true}")).build();
		AggregateTask publisher = new AggregateTask(aggId, "lib", "/eco/lib", "f", "p", List.of(), true, null, "waiting", null, null);
		AggregateTask plain = new AggregateTask(aggId, "app", "/eco/app", "f", "p", List.of(), false, null, "waiting", null, null);

		var forPublisher = AggregateService.childReviewBlock(agg, publisher);
		var forPlain = AggregateService.childReviewBlock(agg, plain);

		assertThat(forPublisher.path("self").path("enabled").asBoolean(true)).isFalse();
		assertThat(forPublisher.path("ci").path("fix").asBoolean(true)).isFalse(); // the publish chain already asks for CI fixes
		assertThat(forPublisher.path("bot").path("enabled").asBoolean()).isTrue();
		assertThat(forPlain.path("ci").path("fix").asBoolean()).isTrue();
		assertThat(forPlain.path("pauseBeforeFix").asBoolean()).isTrue();
		assertThat(AggregateService.childReviewBlock(agg.toBuilder().reviewConfig(cfg("{\"self\":{\"enabled\":true}}")).build(), plain)).isNull();
	}
}
