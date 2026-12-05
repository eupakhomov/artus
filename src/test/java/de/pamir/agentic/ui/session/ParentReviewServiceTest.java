package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.git.GitOpsService;
import de.pamir.agentic.ui.git.GitWorktreeService;
import de.pamir.agentic.ui.journal.EventJournal;
import de.pamir.agentic.ui.journal.JournalPublisher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Phase 28 track X, step X4: a 7.4 parent as a lightweight coordinator (gate, group review, message_child, PRs). */
class ParentReviewServiceTest {

	private final ObjectMapper mapper = new ObjectMapper();
	private SessionRepository sessions;
	private GitWorktreeService worktrees;
	private GitOpsService gitOps;
	private GroupSnapshots snapshots;
	private ReviewLoopService loop;
	private SessionService sessionService;
	private EventJournal store;
	private JournalPublisher journal;
	private ParentReviewService service;
	private SessionEntity parent;
	private SessionEntity child;

	private final SnapshotSet set = new SnapshotSet(List.of(new SnapshotSet.Entry(SnapshotSet.CHANGE, "1-orders", "orders", "/eco/orders", "/eco/orders",
			null, "feat/x", "main", "a".repeat(40), null, null)));

	@BeforeEach
	void setUp() {
		sessions = mock(SessionRepository.class);
		worktrees = mock(GitWorktreeService.class);
		gitOps = mock(GitOpsService.class);
		snapshots = mock(GroupSnapshots.class);
		loop = mock(ReviewLoopService.class);
		sessionService = mock(SessionService.class);
		store = mock(EventJournal.class);
		journal = mock(JournalPublisher.class);
		service = new ParentReviewService(sessions, worktrees, gitOps, snapshots, loop, sessionService, store, journal, mapper);
		parent = SessionEntity.builder().id(UUID.randomUUID()).name("rollout").provider("claude").repoPath("/eco/orders").servicePath("/eco/orders")
				.branch("feat/x").baseBranch("main").worktreePath("/wt/parent").sessionType("development").kind("user").state(SessionState.IDLE)
				.reviewConfig(mapper.readTree("{\"self\":{\"enabled\":true,\"maxRounds\":2},\"openPr\":\"auto\",\"bot\":{\"enabled\":true},\"ci\":{\"fix\":false}}")).build();
		child = SessionEntity.builder().id(UUID.randomUUID()).name("billing: feat/y").provider("claude").repoPath("/eco/billing").servicePath("/eco/billing")
				.branch("feat/y").baseBranch("main").worktreePath("/wt/child").sessionType("development").kind("user").state(SessionState.IDLE)
				.parentSessionId(parent.id()).build();
		when(sessions.find(parent.id())).thenAnswer(i -> Optional.of(parent));
		when(sessions.findByParent(parent.id())).thenAnswer(i -> List.of(child));
		when(worktrees.dirtyFiles(any())).thenReturn(List.of());
		when(store.lastEventOfType(eq(child.id()), eq("parent_message"))).thenReturn(Optional.empty());
		when(store.hasEventsAfter(eq(child.id()), anyLong(), anyList())).thenReturn(true);
		when(snapshots.forParent(any(), any())).thenReturn(set);
		when(loop.startGroupReview(any(), anyString(), any(), any())).thenReturn(GroupReviews.Start.STARTED);
	}

	@Test
	void aSelfReviewingSessionWithOpenChildrenGetsAGroupReviewAndOneWithoutDoesNot() {
		assertThat(service.applies(parent)).isTrue();
		when(sessions.findByParent(parent.id())).thenReturn(List.of());
		assertThat(service.applies(parent)).isFalse();
		when(sessions.findByParent(parent.id())).thenReturn(List.of(child.toBuilder().state(SessionState.CLOSED).build()));
		assertThat(service.applies(parent)).isFalse(); // a closed child is not reviewed
		when(sessions.findByParent(parent.id())).thenReturn(List.of(child));
		assertThat(service.applies(parent.toBuilder().reviewConfig(mapper.readTree("{\"self\":{\"enabled\":false},\"bot\":{\"enabled\":true}}")).build())).isFalse();
		assertThat(service.applies(parent.toBuilder().reviewState("bot_waiting").build())).isFalse();
		assertThat(service.applies(parent.toBuilder().reviewState("self_fixing").build())).isTrue();
	}

	@Test
	void requestReviewIsRefusedUntilEveryChildHasReported() {
		when(store.hasEventsAfter(eq(child.id()), anyLong(), anyList())).thenReturn(false);

		assertThatThrownBy(() -> service.request(parent, null)).isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("billing: feat/y").hasMessageContaining("has not reported yet");
		verify(loop, never()).startGroupReview(any(), anyString(), any(), any());
	}

	@Test
	void aMessageToAChildMakesItsEarlierReportStale() {
		when(store.lastEventOfType(eq(child.id()), eq("parent_message"))).thenReturn(Optional.of(new EventJournal.JournalEvent(7, Instant.now(), "parent_message", null)));
		when(store.hasEventsAfter(child.id(), 7L, List.of("child_reported"))).thenReturn(false);

		assertThat(service.gate(parent, List.of(child))).singleElement().asString().contains("has not reported since your last message");
		when(store.hasEventsAfter(child.id(), 7L, List.of("child_reported"))).thenReturn(true);
		assertThat(service.gate(parent, List.of(child))).isEmpty();
	}

	@Test
	void theGateListsDirtyWorktreesAndChildrenStillWorking() {
		when(worktrees.dirtyFiles(java.nio.file.Path.of("/wt/parent"))).thenReturn(List.of("A.java"));
		when(worktrees.dirtyFiles(java.nio.file.Path.of("/wt/child"))).thenReturn(List.of("b.js"));
		assertThat(service.gate(parent, List.of(child))).hasSize(2).anyMatch(p -> p.contains("you have uncommitted changes (A.java)"))
				.anyMatch(p -> p.contains("billing: feat/y") && p.contains("uncommitted changes (b.js)"));

		SessionEntity busy = child.toBuilder().state(SessionState.RUNNING).build();
		assertThat(service.gate(parent, List.of(busy))).anyMatch(p -> p.contains("is still working (running)"));
	}

	@Test
	void whenTheGatePassesOneReviewCoversTheParentAndItsChildren() {
		String text = service.request(parent, "look at the seam");

		verify(snapshots).forParent(eq(parent), eq(List.of(child)));
		verify(loop).startGroupReview(eq(parent.id()), eq("I"), eq(set), eq("look at the seam"));
		assertThat(text).contains("END YOUR TURN").contains("1 child session");
	}

	@Test
	void aBusyReviewIsAnErrorAndAFinishedOneSaysSo() {
		when(loop.startGroupReview(any(), anyString(), any(), any())).thenReturn(GroupReviews.Start.BUSY);
		assertThatThrownBy(() -> service.request(parent, null)).hasMessageContaining("already in progress");
		when(loop.startGroupReview(any(), anyString(), any(), any())).thenReturn(GroupReviews.Start.FINISHED);
		assertThat(service.request(parent, null)).contains("finished");
	}

	@Test
	void messageChildDeliversWithAParentPrefixAndMarksTheEarlierReportStale() {
		when(sessionService.deliverOrHold(any(UUID.class), anyString())).thenReturn(true);

		String result = service.messageChild(parent, "billing", "use totalCents");

		verify(journal).record(eq(child.id()), eq("parent_message"), any());
		org.mockito.ArgumentCaptor<String> text = org.mockito.ArgumentCaptor.forClass(String.class);
		verify(sessionService).deliverOrHold(eq(child.id()), text.capture());
		assertThat(text.getValue()).startsWith("[message from parent \"rollout\"]: use totalCents").contains("report_result");
		assertThat(result).contains("billing: feat/y");
	}

	@Test
	void aChildIsFoundByIdNameOrServiceFolderAndAmbiguityIsAnError() {
		assertThat(service.messageChild(parent, child.id().toString(), "x")).contains("sent");
		assertThat(service.messageChild(parent, "billing: feat/y", "x")).contains("sent");
		assertThatThrownBy(() -> service.messageChild(parent, "nope", "x")).hasMessageContaining("no open child matches");
		SessionEntity twin = child.toBuilder().id(UUID.randomUUID()).name("billing: feat/z").build();
		when(sessions.findByParent(parent.id())).thenReturn(List.of(child, twin));
		assertThatThrownBy(() -> service.messageChild(parent, "billing", "x")).hasMessageContaining("matches 2 children");
		assertThatThrownBy(() -> service.messageChild(parent.toBuilder().parentSessionId(UUID.randomUUID()).build(), "billing", "x"))
				.hasMessageContaining("only a session that spawned children");
	}

	@Test
	void afterTheReviewTheChildrensPrsAreOpenedAndTheirBotLoopsStartedThenTheParentMovesOn() {
		when(gitOps.status(any(), eq("main"))).thenReturn(new GitOpsService.GitStatus("feat/y", List.of(), null, 0, 0, 2));
		when(gitOps.createPullRequest(any(), eq("feat/y"), anyString(), anyString())).thenReturn("https://github.com/o/billing/pull/3");
		when(gitOps.headSha(any())).thenReturn("b".repeat(40));

		service.onGroupReviewFinished(new GroupReviewFinished(parent.id(), "I", true, "approved in round 1", null));

		verify(gitOps).createPullRequest(eq(java.nio.file.Path.of("/wt/child")), eq("feat/y"), eq("rollout (billing)"), anyString());
		verify(sessions).attachPr(child.id(), "https://github.com/o/billing/pull/3", "b".repeat(40));
		verify(loop).startStageB(child.id());
		verify(loop).proceedAfterGroupReview(eq(parent.id()), anyString());
	}

	@Test
	void withManualPrsNothingIsOpenedButTheParentStillMovesOn() {
		SessionEntity manual = parent.toBuilder().reviewConfig(mapper.readTree("{\"self\":{\"enabled\":true},\"openPr\":\"manual\"}")).build();
		when(sessions.find(parent.id())).thenAnswer(i -> Optional.of(manual));

		service.onGroupReviewFinished(new GroupReviewFinished(parent.id(), "I", false, "round cap reached (2)", mapper.createArrayNode()));

		verify(gitOps, never()).createPullRequest(any(), anyString(), anyString(), anyString());
		verify(loop).proceedAfterGroupReview(eq(parent.id()), anyString());
	}

	@Test
	void aChildWithNoCommitsGetsNoPrAndOneFailureDoesNotStopTheNext() {
		SessionEntity other = child.toBuilder().id(UUID.randomUUID()).name("ui: feat/y").servicePath("/eco/ui").repoPath("/eco/ui").worktreePath("/wt/ui").build();
		when(sessions.findByParent(parent.id())).thenReturn(List.of(child, other));
		when(gitOps.status(eq(java.nio.file.Path.of("/wt/child")), anyString())).thenReturn(new GitOpsService.GitStatus("feat/y", List.of(), null, 0, 0, 0));
		when(gitOps.status(eq(java.nio.file.Path.of("/wt/ui")), anyString())).thenReturn(new GitOpsService.GitStatus("feat/y", List.of(), null, 0, 0, 1));
		when(gitOps.createPullRequest(any(), anyString(), anyString(), anyString())).thenThrow(new IllegalStateException("gh down"));
		List<String> report = new java.util.ArrayList<>();

		var urls = service.openChildPrs(parent, null, report);

		assertThat(urls).isEmpty();
		assertThat(report).anyMatch(l -> l.startsWith("billing: skipped")).anyMatch(l -> l.startsWith("ui: failed (gh down)"));
		verify(loop, never()).startStageB(any());
	}

	@Test
	void theParentsPrBodyListsTheChildrensPrsAndTheirsListTheParent() {
		SessionEntity withPr = child.toBuilder().prUrl("https://github.com/o/billing/pull/3").build();
		when(sessions.findByParent(parent.id())).thenReturn(List.of(withPr));
		SessionEntity parentWithPr = parent.toBuilder().prUrl("https://github.com/o/orders/pull/8").build();
		when(sessions.find(parent.id())).thenAnswer(i -> Optional.of(parentWithPr));
		assertThat(service.relatedSection(parent)).contains("billing — https://github.com/o/billing/pull/3");

		service.linkChildren(parent);

		org.mockito.ArgumentCaptor<String> body = org.mockito.ArgumentCaptor.forClass(String.class);
		verify(gitOps).editPullRequestBody(eq(java.nio.file.Path.of("/wt/child")), eq("https://github.com/o/billing/pull/3"), body.capture());
		assertThat(body.getValue()).contains("https://github.com/o/orders/pull/8").contains("(parent)").contains("← this PR");
	}
}
