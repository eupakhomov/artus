package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.config.Settings;
import de.pamir.agentic.ui.config.SettingsService;
import de.pamir.agentic.ui.git.GitCommandRunner;
import de.pamir.agentic.ui.git.GitOpsService;
import de.pamir.agentic.ui.git.GitWorktreeService;
import de.pamir.agentic.ui.journal.JournalPublisher;
import de.pamir.agentic.ui.review.ReviewSettingsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.context.ApplicationEventPublisher;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Phase 28 track X: one reviewer over several services' exported snapshots, findings routed through the coordinator. */
class GroupReviewTest {

	private final ObjectMapper mapper = new ObjectMapper();
	private static final String S_ORDERS1 = "1111111111111111111111111111111111111111";
	private static final String S_BILLING1 = "2222222222222222222222222222222222222222";
	private static final String S_ORDERS2 = "3333333333333333333333333333333333333333";

	private SessionEntity agg;
	private SessionEntity reviewer;
	private boolean reviewerCreated;
	private SessionRepository sessions;
	private ReviewLoopServiceTest.MemoryRounds rounds;
	private SessionService sessionService;
	private SnapshotMaterializer materializer;
	private ApplicationEventPublisher events;
	private ReviewLoopService loop;

	private static SnapshotSet.Entry change(String folder, String service, String sha, String sessionId) {
		return new SnapshotSet.Entry(SnapshotSet.CHANGE, folder, service, "/eco/" + service, "/eco/" + service, null, "feat/x", "main", sha, sessionId, null);
	}

	private SnapshotSet set(String ordersSha) {
		return new SnapshotSet(List.of(change("1-orders", "orders", ordersSha, UUID.randomUUID().toString()),
				change("2-billing", "billing", S_BILLING1, UUID.randomUUID().toString()),
				new SnapshotSet.Entry(SnapshotSet.CONTEXT, "3-lib", "lib", "/eco/lib", "/eco/lib", null, "main", "main", "4444444444444444444444444444444444444444", null, "merged")));
	}

	@BeforeEach
	void setUp() {
		agg = SessionEntity.builder().id(UUID.randomUUID()).name("rollout").provider("claude").repoPath("(aggregate)").branch("-").baseBranch("-")
				.worktreePath("/wt/agg").sessionType("aggregate").kind("user").state(SessionState.IDLE).permissionMode("default")
				.childConfig(mapper.readTree("{\"dockerEnabled\":false}"))
				.reviewConfig(mapper.readTree("{\"self\":{\"enabled\":true,\"maxRounds\":2},\"openPr\":\"auto\",\"bot\":{\"enabled\":false},\"ci\":{\"fix\":false},\"pauseBeforeFix\":false}")).build();
		reviewer = SessionEntity.builder().id(UUID.randomUUID()).name("review: rollout").provider("claude").repoPath(SessionEntity.SNAPSHOT_SET_REPO)
				.branch("snapshots").baseBranch("-").worktreePath("/wt/rv").sessionType("review").kind("user").state(SessionState.IDLE).reviewOf(agg.id()).build();
		reviewerCreated = false;
		sessions = mock(SessionRepository.class);
		when(sessions.get(any())).thenAnswer(i -> i.getArgument(0).equals(agg.id()) ? agg : reviewer);
		when(sessions.find(any())).thenAnswer(i -> Optional.ofNullable(i.getArgument(0).equals(agg.id()) ? agg : (reviewerCreated && i.getArgument(0).equals(reviewer.id()) ? reviewer : null)));
		Mockito.doAnswer(i -> {
			agg = agg.toBuilder().reviewState(i.getArgument(1)).build();
			return null;
		}).when(sessions).updateReviewState(any(), any());
		when(sessions.findReviewersOf(any())).thenAnswer(i -> reviewerCreated ? List.of(reviewer) : List.of());
		rounds = new ReviewLoopServiceTest.MemoryRounds(mapper);
		sessionService = mock(SessionService.class);
		Mockito.doAnswer(i -> {
			reviewerCreated = true;
			return reviewer;
		}).when(sessionService).create(any());
		materializer = mock(SnapshotMaterializer.class);
		events = mock(ApplicationEventPublisher.class);
		GitCommandRunner git = new GitCommandRunner();
		SettingsService settings = mock(SettingsService.class);
		when(settings.current()).thenReturn(mock(Settings.class));
		loop = new ReviewLoopService(sessions, rounds, sessionService, new GitWorktreeService(git), git, mock(JournalPublisher.class), mapper,
				ProviderCatalog.fixedForTest(java.util.Map.of("claude", new ProviderCapabilities(List.of("default", "acceptEdits"), true, true, true, true,
						true, true, true, true, true, true, true, List.of(), true, true, true, "claude-code"))),
				mock(ReviewSettingsService.class), mock(ReviewPrService.class), mock(GitOpsService.class), settings, materializer, events);
		loop.runAsyncWith(Runnable::run);
		loop.runPrWith(Runnable::run);
	}

	private GroupReviews.Start startI(SnapshotSet s) {
		return loop.groups.start(agg.id(), GroupReviews.STAGE_INTEGRATION, s, "the task: rename amountCents to amount");
	}

	private ReviewLoopService.FindingInput finding(String service, String sev, String path, String body) {
		return new ReviewLoopService.FindingInput(sev, path, 3, body, service);
	}

	private JsonNode lastFindings() {
		return rounds.rows.get(rounds.rows.size() - 1).findings();
	}

	@Test
	void startingARoundCreatesOneReviewerOverTheExportedSnapshotsWithNoGitToolsAndTheServiceNames() {
		assertThat(startI(set(S_ORDERS1))).isEqualTo(GroupReviews.Start.STARTED);

		assertThat(rounds.rows.get(0).stage()).isEqualTo("I");
		assertThat(rounds.rows.get(0).state()).isEqualTo("reviewing");
		assertThat(agg.reviewState()).isEqualTo(ReviewLoopService.SELF_REVIEWING);
		ArgumentCaptor<SessionService.CreateOptions> o = ArgumentCaptor.forClass(SessionService.CreateOptions.class);
		verify(sessionService).create(o.capture());
		assertThat(o.getValue().reviewOf()).isEqualTo(agg.id());
		assertThat(o.getValue().snapshotSet().changes()).extracting(SnapshotSet.Entry::service).containsExactly("orders", "billing");
		assertThat(o.getValue().sessionType()).isEqualTo("review");
		String tools = o.getValue().overrides().path("allowedTools").toString();
		assertThat(tools).contains("Read", "Bash(ls:*)").doesNotContain("git");
		String prompt = o.getValue().overrides().path("kickoffPrompt").asText();
		assertThat(prompt).contains("Integration review", "orders", "billing", "cross-service", "changes/1-orders.diff", "context/3-lib", "rename amountCents");
	}

	@Test
	void everyFindingMustNameAKnownServiceOrCrossService() {
		startI(set(S_ORDERS1));
		assertThatThrownBy(() -> loop.submitReview(reviewer.id(), "changes_requested", "x", List.of(finding(null, "major", "A", "b"))))
				.hasMessageContaining("service").hasMessageContaining("orders, billing, cross-service");
		assertThatThrownBy(() -> loop.submitReview(reviewer.id(), "changes_requested", "x", List.of(finding("shipping", "major", "A", "b"))))
				.hasMessageContaining("service");
		assertThat(rounds.rows.get(0).state()).isEqualTo("reviewing"); // a bad report changed nothing
	}

	@Test
	void findingsGoToTheCoordinatorGroupedByServiceWithTheCrossServiceOnesFirst() {
		startI(set(S_ORDERS1));
		loop.submitReview(reviewer.id(), "changes_requested", "the seam is broken", List.of(
				finding("billing", "minor", "src/Billing.java", "log line"),
				finding("cross-service", "blocker", "", "orders sends cents, billing reads euros"),
				finding("orders", "major", "src/Orders.java", "missing test")));

		assertThat(agg.reviewState()).isEqualTo(ReviewLoopService.SELF_FIXING);
		ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
		verify(sessionService).deliverOrHold(eq(agg.id()), text.capture());
		String m = text.getValue();
		assertThat(m).contains("Integration review, round 1 of 2", "<<<review-findings", "message_child", "next review round starts by itself");
		assertThat(m.indexOf("### cross-service")).isLessThan(m.indexOf("### billing"));
		assertThat(m.indexOf("### billing")).isLessThan(m.indexOf("### orders")); // order of first appearance after cross-service
		assertThat(m).contains("[R1-2] blocker", "orders sends cents, billing reads euros", "src/Billing.java:3");
		assertThat(lastFindings().get(1).path("service").asText()).isEqualTo("cross-service");
	}

	@Test
	void anApprovalWithNoFindingsEndsTheReviewClosesTheReviewerAndAnnouncesIt() {
		startI(set(S_ORDERS1));
		loop.submitReview(reviewer.id(), "approve", "the services agree", List.of());

		assertThat(agg.reviewState()).isEqualTo(ReviewLoopService.IDLE);
		verify(sessionService).close(reviewer.id(), "discard", null);
		verify(sessionService, never()).deliverOrHold(eq(agg.id()), any());
		var event = ArgumentCaptor.forClass(GroupReviewFinished.class);
		verify(events).publishEvent(event.capture());
		assertThat(event.getValue().approved()).isTrue();
		assertThat(event.getValue().stage()).isEqualTo("I");
		assertThat(event.getValue().coordinatorId()).isEqualTo(agg.id());
	}

	@Test
	void approveWithRemarksIsDeliveredAsOptionalAndTheReviewIsOverAtOnce() {
		startI(set(S_ORDERS1));
		loop.submitReview(reviewer.id(), "approve", "fine", List.of(finding("orders", "nit", "A", "rename")));

		ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
		verify(sessionService).deliverOrHold(eq(agg.id()), text.capture());
		assertThat(text.getValue()).contains("APPROVED").contains("optional");
		var event = ArgumentCaptor.forClass(GroupReviewFinished.class);
		verify(events).publishEvent(event.capture());
		assertThat(event.getValue().approved()).isTrue();
		assertThat(event.getValue().outstanding()).hasSize(1);
	}

	@Test
	void roundTwoReusesTheReviewerRefreshesItsExportsAndAnUnchangedSetEndsTheReview() {
		startI(set(S_ORDERS1));
		loop.submitReview(reviewer.id(), "changes_requested", "x", List.of(finding("orders", "major", "A", "b")));
		Mockito.clearInvocations(sessionService, materializer);

		assertThat(startI(set(S_ORDERS2))).isEqualTo(GroupReviews.Start.STARTED); // orders moved to a new commit
		verify(sessionService, never()).create(any());
		verify(materializer).materialize(any(SnapshotSet.class), eq(Path.of("/wt/rv")));
		ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
		verify(sessionService).deliverOrHold(eq(reviewer.id()), text.capture());
		assertThat(text.getValue()).contains("Round 2 of 2", "orders at 3333333333", "[R1-1] orders");
		assertThat(rounds.rows.get(1).round()).isEqualTo(2);
		assertThat(rounds.rows.get(1).reviewerSessionId()).isEqualTo(reviewer.id());

		loop.submitReview(reviewer.id(), "changes_requested", "still", List.of(finding("orders", "major", "A", "b2")));
		Mockito.clearInvocations(events);
		// the same commits again: the findings of round 2 count as declined
		assertThat(startI(set(S_ORDERS2))).isEqualTo(GroupReviews.Start.FINISHED);
		var event = ArgumentCaptor.forClass(GroupReviewFinished.class);
		verify(events).publishEvent(event.capture());
		assertThat(event.getValue().approved()).isFalse();
		assertThat(event.getValue().reason()).contains("nothing changed");
		assertThat(event.getValue().outstanding().get(0).path("id").asText()).isEqualTo("R2-1");
	}

	@Test
	void theRoundCapEndsTheReviewWithTheLastFindingsOutstandingForThePrDescriptions() {
		startI(set(S_ORDERS1));
		loop.submitReview(reviewer.id(), "changes_requested", "x", List.of(finding("orders", "major", "A", "b")));
		startI(set(S_ORDERS2));
		loop.submitReview(reviewer.id(), "changes_requested", "last", List.of(finding("billing", "major", "B", "c")));
		ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
		verify(sessionService, Mockito.times(2)).deliverOrHold(eq(agg.id()), text.capture());
		assertThat(text.getAllValues().get(1)).contains("LAST review round");
		Mockito.clearInvocations(events);

		// the children fixed things again — a third round is not allowed
		String third = "5555555555555555555555555555555555555555";
		assertThat(startI(set(third))).isEqualTo(GroupReviews.Start.FINISHED);
		var event = ArgumentCaptor.forClass(GroupReviewFinished.class);
		verify(events).publishEvent(event.capture());
		assertThat(event.getValue().reason()).contains("round cap reached (2)");
		assertThat(event.getValue().outstanding().get(0).path("service").asText()).isEqualTo("billing");
		assertThat(rounds.rows).hasSize(2);
	}

	@Test
	void aSecondStartWhileAReviewIsRunningIsBusyAndAReviewNeedsTheConfig() {
		startI(set(S_ORDERS1));
		assertThat(startI(set(S_ORDERS2))).isEqualTo(GroupReviews.Start.BUSY);
		assertThat(rounds.rows).hasSize(1);

		agg = agg.toBuilder().reviewConfig(mapper.readTree("{\"self\":{\"enabled\":false}}")).build();
		assertThatThrownBy(() -> loop.groups.start(agg.id(), "I", set(S_ORDERS1), null)).hasMessageContaining("not enabled");
		assertThatThrownBy(() -> loop.groups.start(agg.id(), "I", new SnapshotSet(List.of()), null)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void contractReviewsHaveTheirOwnRoundNumberingAndCap() {
		loop.groups.start(agg.id(), GroupReviews.contractStage("lib"), set(S_ORDERS1), null);
		loop.submitReview(reviewer.id(), "approve", "ok", List.of());
		assertThat(rounds.rows.get(0).stage()).isEqualTo("K:lib");
		// a later integration review starts at round 1 again, on its own stage
		startI(set(S_ORDERS1));
		assertThat(rounds.rows.get(1).stage()).isEqualTo("I");
		assertThat(rounds.rows.get(1).round()).isEqualTo(1);
		assertThat(GroupReviews.isGroupStage("K:lib")).isTrue();
		assertThat(GroupReviews.isGroupStage("A")).isFalse();
		assertThat(GroupReviews.label("K:lib")).isEqualTo("Contract (task \"lib\")");
	}

	@Test
	void pauseBeforeFixHoldsAGroupRoundAndTheReleaseDeliversOrSkips() {
		agg = agg.toBuilder().reviewConfig(mapper.readTree("{\"self\":{\"enabled\":true,\"maxRounds\":2},\"pauseBeforeFix\":true}")).build();
		startI(set(S_ORDERS1));
		loop.submitReview(reviewer.id(), "changes_requested", "x", List.of(finding("orders", "major", "A", "keep"), finding("billing", "minor", "B", "drop")));
		assertThat(agg.reviewState()).isEqualTo(ReviewLoopService.AWAITING_USER);
		verify(sessionService, never()).deliverOrHold(eq(agg.id()), any());

		loop.release(agg.id(), 1, mapper.createArrayNode().add(rounds.rows.get(0).heldFindings().get(0)));
		ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
		verify(sessionService).deliverOrHold(eq(agg.id()), text.capture());
		assertThat(text.getValue()).contains("keep").doesNotContain("drop");
		assertThat(agg.reviewState()).isEqualTo(ReviewLoopService.SELF_FIXING);
	}

	@Test
	void aFailedRoundWaitsForTheUserInsteadOfLettingTheWorkThroughUnreviewed() {
		startI(set(S_ORDERS1));
		loop.turnSettled(reviewer.id()); // reminded
		loop.turnSettled(reviewer.id()); // gave up

		assertThat(rounds.rows.get(0).state()).isEqualTo("failed");
		assertThat(agg.reviewState()).isEqualTo(ReviewLoopService.AWAITING_USER);
		verify(events, never()).publishEvent(any(GroupReviewFinished.class)); // no PRs, no publish chain on its own

		assertThat(loop.continueLoop(agg.id())).contains("retrying"); // Continue: the same round again (same commits, same number)
		assertThat(rounds.rows).hasSize(1);
		assertThat(rounds.rows.get(0).state()).isIn("queued", "reviewing");
	}

	@Test
	void stoppingAFailedGroupReviewCarriesOnWithoutIt() {
		startI(set(S_ORDERS1));
		loop.turnSettled(reviewer.id());
		loop.turnSettled(reviewer.id());

		loop.stop(agg.id());

		var event = ArgumentCaptor.forClass(GroupReviewFinished.class);
		verify(events).publishEvent(event.capture());
		assertThat(event.getValue().approved()).isFalse();
		assertThat(event.getValue().reason()).contains("stopped by the user");
		assertThat(agg.reviewState()).isEqualTo(ReviewLoopService.IDLE);
	}

	@Test
	void stopAfterTheGroupReviewEndedIsAnOrdinaryStopAndDoesNotReannounceTheReview() {
		startI(set(S_ORDERS1));
		loop.submitReview(reviewer.id(), "approve", "fine", List.of()); // the review ends: GroupReviewFinished once
		agg = agg.toBuilder().reviewState(ReviewLoopService.WAITING_FOR_PR).build(); // what a 7.4 parent moves on to (openPr: manual)
		Mockito.clearInvocations(events);

		loop.stop(agg.id());

		assertThat(agg.reviewState()).isEqualTo(ReviewLoopService.STOPPED);
		verify(events, never()).publishEvent(any(GroupReviewFinished.class));
	}

	@Test
	void anAggregateWaitingOnAReviewIsParkedButNeverChasedWhileItRoutesTheFindings() {
		startI(set(S_ORDERS1));
		loop.turnSettled(agg.id());
		verify(sessionService, Mockito.atLeastOnce()).parkIfIdle(agg.id());

		loop.submitReview(reviewer.id(), "changes_requested", "x", List.of(finding("orders", "major", "A", "b")));
		Mockito.clearInvocations(sessionService);
		loop.turnSettled(agg.id()); // self_fixing: the aggregate is working through message_child, it is not asked to call anything
		verify(sessionService, never()).sendUserMessage(eq(agg.id()), any());
	}

	@Test
	void anAggregatesReviewerFollowsItsDockerChoice() {
		agg = agg.toBuilder().childConfig(mapper.readTree("{\"dockerEnabled\":true,\"dockerImage\":\"img:1\"}")).build();
		startI(set(S_ORDERS1));
		ArgumentCaptor<SessionService.CreateOptions> o = ArgumentCaptor.forClass(SessionService.CreateOptions.class);
		verify(sessionService).create(o.capture());
		assertThat(o.getValue().overrides().path("dockerEnabled").asBoolean()).isTrue();
		assertThat(o.getValue().overrides().path("dockerImage").asText()).isEqualTo("img:1");
	}

	@Test
	void whileTheReviewerWaitsForASlotTheCoordinatorAndItsIdleChildrenGiveTheirSlotsBack() {
		SessionEntity childA = SessionEntity.builder().id(UUID.randomUUID()).name("orders").provider("claude").repoPath("/eco/orders").branch("b").baseBranch("main")
				.worktreePath("/wt/a").state(SessionState.IDLE).parentSessionId(agg.id()).build();
		SessionEntity childB = childA.toBuilder().id(UUID.randomUUID()).name("billing").build();
		when(sessions.findByParent(agg.id())).thenReturn(List.of(childA, childB));
		Mockito.doThrow(new SessionLimitException(4)).when(sessionService).create(any());

		startI(set(S_ORDERS1));

		assertThat(rounds.rows.get(0).state()).isEqualTo("queued"); // waiting for a slot, not failed
		verify(sessionService, Mockito.atLeastOnce()).parkIfIdle(agg.id());
		verify(sessionService, Mockito.atLeastOnce()).parkIfIdle(childA.id());
		verify(sessionService, Mockito.atLeastOnce()).parkIfIdle(childB.id());
	}

	@Test
	void aFailedRoundCanBeRetriedWithTheSameCommitsAndDoesNotCountTowardTheCap() {
		startI(set(S_ORDERS1));
		loop.turnSettled(reviewer.id());
		loop.turnSettled(reviewer.id()); // the reviewer never reported: round 1 failed
		assertThat(rounds.rows.get(0).state()).isEqualTo("failed");
		Mockito.clearInvocations(events);

		assertThat(startI(set(S_ORDERS1))).isEqualTo(GroupReviews.Start.STARTED); // same commits: a retry, not "nothing changed"
		assertThat(rounds.rows.get(1).round()).isEqualTo(2);
		loop.submitReview(reviewer.id(), "changes_requested", "x", List.of(finding("orders", "major", "A", "b")));
		// round 3 is allowed: only one round was ever reviewed, the cap is 2
		assertThat(startI(set(S_ORDERS2))).isEqualTo(GroupReviews.Start.STARTED);
		assertThat(rounds.rows.get(2).round()).isEqualTo(3);
	}
}
