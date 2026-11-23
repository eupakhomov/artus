package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.config.Settings;
import de.pamir.agentic.ui.config.SettingsService;
import de.pamir.agentic.ui.git.GitOpsService;
import de.pamir.agentic.ui.git.GitOpsService.MergeCommitChecks;
import de.pamir.agentic.ui.git.GitOpsService.PrCheckResult;
import de.pamir.agentic.ui.git.GitOpsService.PrCheckStatus;
import de.pamir.agentic.ui.git.GitOpsService.PublishChecks;
import de.pamir.agentic.ui.git.GitWorktreeService;
import de.pamir.agentic.ui.journal.JournalPublisher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The publish chain of a {@code publishes} task (docs/plan/phase-27-docker-and-aggregate-sessions.md decision 5a). */
class AggregatePublishChainTest {

	private static final String PR = "https://github.com/o/lib/pull/9";

	private final ObjectMapper mapper = new ObjectMapper();
	private final UUID aggId = UUID.randomUUID();
	private AggregateServiceTest.MemoryTasks tasks;
	private SessionRepository sessions;
	private SessionService sessionService;
	private GitOpsService gitOps;
	private AggregatePrService prs;
	private JournalPublisher journal;
	private AggregateService service;
	private final List<SessionEntity> children = new ArrayList<>();
	private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-11-21T10:00:00Z"));

	private SessionEntity.Builder base(UUID id, String name) {
		return SessionEntity.builder().id(id).name(name).provider("claude").repoPath("/repo").branch("b").baseBranch("main")
				.worktreePath("/wt/" + id).state(SessionState.IDLE).kind("user").contextDirs(List.of()).allowedTools(List.of())
				.disallowedTools(List.of()).tools(List.of()).pluginDirs(List.of()).permissionMode("acceptEdits");
	}

	@BeforeEach
	void setUp() {
		tasks = new AggregateServiceTest.MemoryTasks();
		sessions = mock(SessionRepository.class);
		sessionService = mock(SessionService.class);
		when(sessionService.deliverOrHold(any(UUID.class), anyString())).thenReturn(true); // delivered (H4 holds are tested in SessionService)
		gitOps = mock(GitOpsService.class);
		prs = mock(AggregatePrService.class);
		journal = mock(JournalPublisher.class);
		GitWorktreeService worktrees = mock(GitWorktreeService.class);
		SettingsService settings = mock(SettingsService.class);
		Settings current = mock(Settings.class);
		when(settings.current()).thenReturn(current);
		when(current.monorepoServiceGlobs()).thenReturn("");
		SessionEntity aggregate = base(aggId, "currency rollout").sessionType("aggregate").repoPath("(aggregate)").servicePath("/eco")
				.ecosystemPath("/eco").worktreePath("/scratch").build();
		when(sessions.get(aggId)).thenReturn(aggregate);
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
		service = new AggregateService(tasks, sessions, sessionService, worktrees, settings, journal, mapper, null, null, gitOps, prs);
		service.runAsyncWith(Runnable::run);
		service.useClock(now::get);
	}

	private static AggregateService.PlanTask lib(boolean publishes) {
		return new AggregateService.PlanTask("lib", "/eco/lib", "feat/lib", "do lib", List.of(), publishes, null);
	}

	private static AggregateService.PlanTask app() {
		return new AggregateService.PlanTask("app", "/eco/app", "feat/app", "do app", List.of("lib"), false, null);
	}

	private AggregateTask row(String key) {
		return tasks.rows.stream().filter(t -> t.key().equals(key)).findFirst().orElseThrow();
	}

	private AggregateService.Handover done(String... artifacts) {
		return new AggregateService.Handover("done", "Added the field", List.of(artifacts), "Order.currency", null, "green");
	}

	/** Plan lib(publishes) -> app, report lib done, run the push; leaves lib in awaiting_merge. */
	private UUID libAwaitingMerge(String... artifacts) {
		service.plan(aggId, List.of(lib(true), app()));
		UUID libChild = row("lib").childId();
		service.onChildReported(libChild, done(artifacts));
		return libChild;
	}

	private void ci(PrCheckStatus status) {
		when(gitOps.checkPrStatus(any(), eq(PR))).thenReturn(new PrCheckResult(status, "sha"));
	}

	private void publishRun(PublishChecks status, String url) {
		when(gitOps.mergeCommitChecks(any(), eq(PR))).thenReturn(new MergeCommitChecks(status, url));
	}

	private ObjectNode lastTaskEvent(String key) {
		ArgumentCaptor<ObjectNode> cap = ArgumentCaptor.forClass(ObjectNode.class);
		verify(journal, org.mockito.Mockito.atLeastOnce()).record(eq(aggId), eq("aggregate_task_changed"), cap.capture());
		return cap.getAllValues().stream().filter(p -> key.equals(p.path("key").asText())).reduce((a, b) -> b).orElseThrow();
	}

	// ------------------------------------------------------------------ the happy path

	@Test
	void aPublishingTaskIsNotDoneWhenItsChildReports_ItPushesAndWaitsForTheMerge() {
		libAwaitingMerge("orders-client");

		AggregateTask lib = row("lib");
		assertThat(lib.state()).isEqualTo("awaiting_merge");
		assertThat(lib.handover().path("prUrl").asText()).isEqualTo(PR);
		verify(prs).openForTask(any(), any());
		assertThat(row("app").state()).isEqualTo("waiting");                 // its dependent must NOT start on an unpublished artifact
		verify(sessionService, times(1)).create(any());
		assertThat(lastTaskEvent("lib").path("prUrl").asText()).isEqualTo(PR);
		assertThat(lastTaskEvent("lib").path("artifacts").get(0).asText()).isEqualTo("orders-client");
	}

	@Test
	void theFullChain_CiGreenAsksToMerge_MergeThenPublishRun_ThenTheVersion_ThenTheDependentStartsWithIt() {
		libAwaitingMerge("orders-client");

		ci(PrCheckStatus.PENDING);
		service.publishTick();
		assertThat(row("lib").state()).isEqualTo("awaiting_merge");

		ci(PrCheckStatus.SUCCESS);
		service.publishTick();
		assertThat(lastTaskEvent("lib").path("needsYou").asBoolean()).isTrue();
		assertThat(lastTaskEvent("lib").path("summary").asText()).contains("ready to merge", PR, "1 task(s) wait on it");
		service.publishTick();                                                // a second tick must not repeat the notice
		verify(journal, times(1)).record(eq(aggId), eq("aggregate_task_changed"),
				org.mockito.ArgumentMatchers.argThat((ObjectNode p) -> p.path("summary").asText("").contains("ready to merge")));

		ci(PrCheckStatus.MERGED);                                             // the user merged on GitHub
		publishRun(PublishChecks.PENDING, null);
		service.publishTick();
		assertThat(row("lib").state()).isEqualTo("publishing");

		publishRun(PublishChecks.SUCCESS, "https://github.com/o/lib/actions/runs/1");
		service.publishTick();
		assertThat(row("lib").state()).isEqualTo("awaiting_version");
		assertThat(lastTaskEvent("lib").path("needsYou").asBoolean()).isTrue();
		assertThat(row("app").state()).isEqualTo("waiting");

		service.submitVersions(aggId, "lib", Map.of("orders-client", "2.4.0"));

		assertThat(row("lib").state()).isEqualTo("done");
		assertThat(row("app").state()).isEqualTo("running");                  // started now, by the scheduler
		String kickoff = ((SessionService.CreateOptions) captureCreates().get(1)).overrides().path("kickoffPrompt").asText();
		assertThat(kickoff).contains("published versions (use exactly these): orders-client 2.4.0", "pull request: " + PR);
	}

	@Test
	void versionsTypedInWhileCiStillRunsAreKept_SoTheTaskCompletesTheMomentCiIsGreen() {
		libAwaitingMerge("orders-client");
		service.submitVersions(aggId, "lib", Map.of("orders-client", "2.4.0"));   // before the merge
		assertThat(row("lib").state()).isEqualTo("awaiting_merge");

		ci(PrCheckStatus.MERGED);
		publishRun(PublishChecks.SUCCESS, null);
		service.publishTick();                                                   // merged -> publishing
		service.publishTick();                                                   // publishing -> CI green -> done, no prompt

		assertThat(row("lib").state()).isEqualTo("done");
		assertThat(row("app").state()).isEqualTo("running");
	}

	@Test
	void aTaskWithoutListedArtifactsIsAskedForASingleVersion() {
		libAwaitingMerge();                                                      // no artifacts named
		assertThat(AggregateService.requiredVersions(row("lib").handover())).containsExactly("version");
		ci(PrCheckStatus.MERGED);
		publishRun(PublishChecks.SUCCESS, null);
		service.publishTick();
		service.publishTick();
		assertThat(row("lib").state()).isEqualTo("awaiting_version");

		service.submitVersions(aggId, "lib", Map.of("version", "7"));
		assertThat(row("lib").state()).isEqualTo("done");
	}

	// ------------------------------------------------------------------ things going wrong

	@Test
	void aTaskLeftInPushingByARestartIsPickedUpByTheTick() {
		// H2: the async push never ran (the backend died first) — the row says pushing, nothing would ever move it
		service.runAsyncWith(task -> { });
		libAwaitingMerge("x");
		assertThat(row("lib").state()).isEqualTo("pushing");
		verify(prs, never()).openForTask(any(), any());

		AggregateService restarted = new AggregateService(tasks, sessions, sessionService, mock(GitWorktreeService.class),
				mock(SettingsService.class), journal, mapper, null, null, gitOps, prs);
		restarted.publishTick();
		assertThat(row("lib").state()).isEqualTo("awaiting_merge");
		assertThat(row("lib").handover().path("prUrl").asText()).isEqualTo(PR);
	}

	@Test
	void theTickNeverOpensASecondPrWhileTheReportsPushIsInFlight() {
		java.util.List<Runnable> pending = new ArrayList<>();
		service.runAsyncWith(pending::add);                                      // the report's push is "still running"
		libAwaitingMerge("x");
		service.publishTick();
		verify(prs, never()).openForTask(any(), any());                          // claimed by the report's run
		pending.forEach(Runnable::run);
		verify(prs, times(1)).openForTask(any(), any());
		assertThat(row("lib").state()).isEqualTo("awaiting_merge");
	}

	@Test
	void anExceptionWhileOpeningThePrBlocksTheTaskInsteadOfLeavingItInPushing() {
		when(prs.openForTask(any(), any())).thenThrow(new IllegalStateException("worktree vanished"));
		libAwaitingMerge("x");
		assertThat(row("lib").state()).isEqualTo("blocked");
		assertThat(row("lib").handover().path("summary").asText()).contains("worktree vanished");
		verify(sessionService).deliverOrHold(eq(aggId), org.mockito.ArgumentMatchers.contains("worktree vanished"));
	}

	@Test
	void aVersionTypedInWhileTheTickWaitsForGhSurvivesTheTicksWrite() {
		// H3: the tick read the row, then gh took seconds — the user saved a version meanwhile
		libAwaitingMerge("orders-client");
		ci(PrCheckStatus.MERGED);
		service.publishTick();                                                  // -> publishing
		when(gitOps.mergeCommitChecks(any(), eq(PR))).thenAnswer(inv -> {
			service.submitVersions(aggId, "lib", Map.of("orders-client", "2.5.0"));
			return new MergeCommitChecks(PublishChecks.NONE, null);
		});
		service.publishTick();
		assertThat(row("lib").handover().path("versions").path("orders-client").asText()).isEqualTo("2.5.0");
		assertThat(row("lib").handover().path("noCheckTicks").asInt()).isEqualTo(1);
	}

	@Test
	void aRunThatWentGreenWhileTheBackendWasDownPastTheTimeoutIsNotBlocked() {
		// S2: ask CI before applying the 30-minute timeout
		libAwaitingMerge("x");
		ci(PrCheckStatus.MERGED);
		service.publishTick();                                                  // -> publishing
		now.set(now.get().plusSeconds(3 * 3600));                               // the backend was down for hours
		publishRun(PublishChecks.SUCCESS, "https://github.com/o/lib/actions/runs/7");
		service.publishTick();
		assertThat(row("lib").state()).isEqualTo("awaiting_version");
	}

	@Test
	void aLateReportWhilePublishingIsRefusedAndChangesNothing() {
		// S1: it would have sent the task back to pushing and lost its green CI
		UUID libChild = libAwaitingMerge("x");
		ci(PrCheckStatus.MERGED);
		publishRun(PublishChecks.SUCCESS, null);
		service.publishTick();
		service.publishTick();
		assertThat(row("lib").state()).isEqualTo("awaiting_version");
		assertThatThrownBy(() -> service.onChildReported(libChild, done("x")))
				.isInstanceOf(IllegalStateException.class).hasMessageContaining("awaiting version");
		assertThat(row("lib").state()).isEqualTo("awaiting_version");
		assertThat(row("lib").handover().path("ciGreen").asBoolean()).isTrue();
	}


	@Test
	void aFailedPushOrPrBlocksTheTaskAndWakesTheAggregate() {
		when(prs.openForTask(any(), any())).thenReturn(new AggregatePrService.PrResult("lib", "failed", null, "gh pr create failed: no auth"));
		libAwaitingMerge("x");

		assertThat(row("lib").state()).isEqualTo("blocked");
		verify(sessionService).deliverOrHold(eq(aggId), org.mockito.ArgumentMatchers.contains("could not open the pull request: gh pr create failed: no auth"));
		assertThat(row("app").state()).isEqualTo("waiting");
	}

	@Test
	void failingCiOnThePrSendsTheChildBackToFixIt_AndItsNextReportRunsTheChainAgain() {
		UUID libChild = libAwaitingMerge("orders-client");
		service.submitVersions(aggId, "lib", Map.of("orders-client", "2.4.0"));

		ci(PrCheckStatus.FAILURE);
		service.publishTick();

		assertThat(row("lib").state()).isEqualTo("running");
		verify(sessionService).sendUserMessage(eq(libChild), org.mockito.ArgumentMatchers.contains("CI failed on your pull request " + PR));
		// H1: a Docker child cannot push — it is told to commit, and its re-report makes Artus push
		verify(sessionService).sendUserMessage(eq(libChild), org.mockito.ArgumentMatchers.contains("do not push"));
		verify(sessionService, never()).deliverOrHold(eq(aggId), anyString());   // the child is trusted to fix it first

		service.onChildReported(libChild, done("orders-client"));                  // fixed and reported again
		assertThat(row("lib").state()).isEqualTo("awaiting_merge");
		assertThat(row("lib").handover().path("versions").path("orders-client").asText()).isEqualTo("2.4.0");   // the answer survives
	}

	@Test
	void aClosedUnmergedPrBlocksTheTask() {
		libAwaitingMerge("x");
		ci(PrCheckStatus.CLOSED);
		service.publishTick();
		assertThat(row("lib").state()).isEqualTo("blocked");
		verify(sessionService).deliverOrHold(eq(aggId), org.mockito.ArgumentMatchers.contains("closed without being merged"));
	}

	@Test
	void aFailedPublishRunBlocksTheTaskBecauseTheBranchIsAlreadyMerged() {
		libAwaitingMerge("x");
		ci(PrCheckStatus.MERGED);
		publishRun(PublishChecks.FAILURE, "https://github.com/o/lib/actions/runs/5");
		service.publishTick();
		service.publishTick();
		assertThat(row("lib").state()).isEqualTo("blocked");
		verify(sessionService).deliverOrHold(eq(aggId), org.mockito.ArgumentMatchers.contains("the fix is a new task"));
	}

	@Test
	void aPublishRunThatNeverFinishesBlocksAfterThirtyMinutes() {
		libAwaitingMerge("x");
		ci(PrCheckStatus.MERGED);
		publishRun(PublishChecks.PENDING, null);
		service.publishTick();
		service.publishTick();
		assertThat(row("lib").state()).isEqualTo("publishing");

		now.set(now.get().plusSeconds(29 * 60));
		service.publishTick();
		assertThat(row("lib").state()).isEqualTo("publishing");

		now.set(now.get().plusSeconds(2 * 60));
		service.publishTick();
		assertThat(row("lib").state()).isEqualTo("blocked");
		verify(sessionService).deliverOrHold(eq(aggId), org.mockito.ArgumentMatchers.contains("did not finish within 30 minutes"));
	}

	@Test
	void aRepoWithoutAPipelineOnTheDefaultBranchIsNotWaitedForForever() {
		libAwaitingMerge("x");
		ci(PrCheckStatus.MERGED);
		publishRun(PublishChecks.NONE, null);
		service.publishTick();   // merged -> publishing
		service.publishTick();   // no runs, 1
		service.publishTick();   // 2
		assertThat(row("lib").state()).isEqualTo("publishing");
		service.publishTick();   // 3: nothing to wait for -> ask for the version
		assertThat(row("lib").state()).isEqualTo("awaiting_version");
	}

	@Test
	void aTransientGhFailureIsRetriedNextTickInsteadOfBlockingAnything() {
		libAwaitingMerge("x");
		ci(PrCheckStatus.MERGED);
		when(gitOps.mergeCommitChecks(any(), eq(PR))).thenThrow(new IllegalStateException("the PR has no merge commit yet"))
				.thenReturn(new MergeCommitChecks(PublishChecks.SUCCESS, null));
		service.publishTick();   // -> publishing
		service.publishTick();   // gh failed: still publishing
		assertThat(row("lib").state()).isEqualTo("publishing");
		service.publishTick();   // recovered
		assertThat(row("lib").state()).isEqualTo("awaiting_version");
	}

	// ------------------------------------------------------------------ versions input

	@Test
	void versionsAreValidatedAndOnlyAcceptedWhileTheChainIsRunning() {
		libAwaitingMerge("orders-client");
		assertThatThrownBy(() -> service.submitVersions(aggId, "lib", Map.of("nope", "1.0"))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not an artifact");
		assertThatThrownBy(() -> service.submitVersions(aggId, "lib", Map.of("orders-client", "1.0; rm -rf /"))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not a version");
		assertThatThrownBy(() -> service.submitVersions(aggId, "lib", Map.of("orders-client", " "))).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> service.submitVersions(aggId, "app", Map.of("version", "1"))).isInstanceOf(IllegalStateException.class).hasMessageContaining("not waiting");
		assertThatThrownBy(() -> service.submitVersions(aggId, "ghost", Map.of("version", "1"))).isInstanceOf(IllegalArgumentException.class);
		service.submitVersions(aggId, "lib", Map.of("orders-client", " 2.4.0-rc.1+build5 "));
		assertThat(row("lib").handover().path("versions").path("orders-client").asText()).isEqualTo("2.4.0-rc.1+build5");
	}

	@Test
	void anOrdinaryTaskIsUnaffectedByTheChain() {
		service.plan(aggId, List.of(lib(false), app()));
		service.onChildReported(row("lib").childId(), done());
		assertThat(row("lib").state()).isEqualTo("done");
		assertThat(row("app").state()).isEqualTo("running");
		verify(prs, never()).openForTask(any(), any());
	}

	@Test
	void theChildOfAPublishingTaskIsToldNotToBumpTheVersion() {
		service.plan(aggId, List.of(lib(true), app()));
		String kickoff = ((SessionService.CreateOptions) captureCreates().get(0)).overrides().path("kickoffPrompt").asText();
		assertThat(kickoff).contains("PUBLISHES an artifact", "do NOT change any version number", "`artifacts`");
	}

	private List<Object> captureCreates() {
		ArgumentCaptor<SessionService.CreateOptions> cap = ArgumentCaptor.forClass(SessionService.CreateOptions.class);
		verify(sessionService, org.mockito.Mockito.atLeastOnce()).create(cap.capture());
		return new ArrayList<>(cap.getAllValues());
	}
}
