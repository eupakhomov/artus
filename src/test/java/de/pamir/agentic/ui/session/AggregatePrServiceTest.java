package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.git.GitOpsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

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

class AggregatePrServiceTest {

	private final ObjectMapper mapper = new ObjectMapper();
	private final UUID aggId = UUID.randomUUID();
	private AggregateServiceTest.MemoryTasks tasks;
	private SessionRepository sessions;
	private GitOpsService gitOps;
	private AggregatePrService service;
	private SessionEntity aggregate;

	private SessionEntity child(String name, String prUrl, SessionState state) {
		return SessionEntity.builder().id(UUID.randomUUID()).name(name).provider("claude").repoPath("/eco/" + name).servicePath("/eco/" + name)
				.branch("feat/" + name).baseBranch("main").worktreePath("/wt/" + name).state(state).kind("user").parentSessionId(aggId)
				.contextDirs(List.of()).allowedTools(List.of()).disallowedTools(List.of()).tools(List.of()).pluginDirs(List.of())
				.prUrl(prUrl).build();
	}

	/** A DONE task on a fresh child, with the given report. */
	private AggregateTask done(String key, String service, SessionEntity child, String summary, String... deps) throws Exception {
		AggregateTask t = new AggregateTask(aggId, key, "/eco/" + service, "feat/" + service, "p", List.of(deps), false, null, "done", child.id(),
				mapper.readTree("{\"status\":\"done\",\"summary\":\"" + summary + "\",\"contractChanges\":\"Order.currency\",\"testStatus\":\"green\"}"));
		tasks.rows.add(t);
		when(sessions.find(child.id())).thenReturn(Optional.of(child));
		return t;
	}

	private void aheadOfBase(SessionEntity child, int commits) {
		when(gitOps.status(Path.of(child.worktreePath()), "main")).thenReturn(new GitOpsService.GitStatus(child.branch(), List.of(), null, 0, 0, commits));
	}

	@BeforeEach
	void setUp() {
		tasks = new AggregateServiceTest.MemoryTasks();
		sessions = mock(SessionRepository.class);
		gitOps = mock(GitOpsService.class);
		aggregate = SessionEntity.builder().id(aggId).name("currency rollout").provider("claude").sessionType("aggregate").repoPath("(aggregate)")
				.servicePath("/eco").branch("").baseBranch("").worktreePath("/scratch").state(SessionState.IDLE).kind("user")
				.contextDirs(List.of()).allowedTools(List.of()).disallowedTools(List.of()).tools(List.of()).pluginDirs(List.of()).build();
		when(sessions.get(aggId)).thenReturn(aggregate);
		service = new AggregatePrService(tasks, sessions, gitOps);
	}

	@Test
	void opensOnePrPerFinishedChildThenCrossLinksEveryBodyInMergeOrder() throws Exception {
		SessionEntity lib = child("lib", null, SessionState.IDLE);
		SessionEntity app = child("app", null, SessionState.IDLE);
		done("app", "app", app, "Uses the field", "lib");        // listed first on purpose: merge order must still put lib first
		done("lib", "lib", lib, "Adds the field");
		aheadOfBase(lib, 2);
		aheadOfBase(app, 1);
		when(gitOps.createPullRequest(any(), eq("feat/lib"), anyString(), anyString())).thenReturn("https://gh/o/lib/pull/1");
		when(gitOps.createPullRequest(any(), eq("feat/app"), anyString(), anyString())).thenReturn("https://gh/o/app/pull/7");
		when(gitOps.headSha(any())).thenReturn("abc123");

		List<AggregatePrService.PrResult> results = service.openPrs(aggId, "Add currency");

		assertThat(results).extracting(AggregatePrService.PrResult::key, AggregatePrService.PrResult::status)
				.containsExactly(org.assertj.core.groups.Tuple.tuple("app", "opened"), org.assertj.core.groups.Tuple.tuple("lib", "opened"));
		verify(gitOps).createPullRequest(eq(Path.of("/wt/lib")), eq("feat/lib"), eq("Add currency"), anyString());
		verify(sessions).attachPr(lib.id(), "https://gh/o/lib/pull/1", "abc123");   // the CI poller tracks it from here
		verify(sessions).attachPr(app.id(), "https://gh/o/app/pull/7", "abc123");

		ArgumentCaptor<String> libBody = ArgumentCaptor.forClass(String.class);
		verify(gitOps).editPullRequestBody(eq(Path.of("/wt/lib")), eq("https://gh/o/lib/pull/1"), libBody.capture());
		assertThat(libBody.getValue()).contains("Adds the field", "Contract changes:", "Order.currency", "Tests:", "currency rollout",
				"merge in this order", "1. lib \u2014 https://gh/o/lib/pull/1  \u2190 this PR", "2. app \u2014 https://gh/o/app/pull/7");
		ArgumentCaptor<String> appBody = ArgumentCaptor.forClass(String.class);
		verify(gitOps).editPullRequestBody(eq(Path.of("/wt/app")), eq("https://gh/o/app/pull/7"), appBody.capture());
		assertThat(appBody.getValue()).contains("1. lib \u2014 https://gh/o/lib/pull/1", "2. app \u2014 https://gh/o/app/pull/7  \u2190 this PR");
	}

	@Test
	void newCommitsOnABranchThatAlreadyHasAPrArePushedForTheChild() throws Exception {
		// H1: a Docker child fixed CI by committing — it cannot push, so the backend does, and re-arms the CI poller
		SessionEntity lib = SessionEntity.builder().id(UUID.randomUUID()).name("lib").provider("claude").repoPath("/eco/lib")
				.servicePath("/eco/lib").branch("feat/lib").baseBranch("main").worktreePath("/wt/lib").state(SessionState.IDLE)
				.kind("user").parentSessionId(aggId).contextDirs(List.of()).allowedTools(List.of()).disallowedTools(List.of())
				.tools(List.of()).pluginDirs(List.of()).prUrl("https://gh/o/lib/pull/1").prHeadSha("old").build();
		AggregateTask t = done("lib", "lib", lib, "Adds the field");
		when(gitOps.headSha(Path.of("/wt/lib"))).thenReturn("new");

		AggregatePrService.PrResult r = service.openForTask(aggregate, t);

		assertThat(r.status()).isEqualTo("existing");
		verify(gitOps).push(Path.of("/wt/lib"), "feat/lib");
		verify(sessions).attachPr(lib.id(), "https://gh/o/lib/pull/1", "new");
		verify(gitOps, never()).createPullRequest(any(), anyString(), anyString(), anyString());
	}

	@Test
	void anUnchangedHeadIsNotPushedAgain_AndAFailedPushIsReported() throws Exception {
		SessionEntity lib = SessionEntity.builder().id(UUID.randomUUID()).name("lib").provider("claude").repoPath("/eco/lib")
				.servicePath("/eco/lib").branch("feat/lib").baseBranch("main").worktreePath("/wt/lib").state(SessionState.IDLE)
				.kind("user").parentSessionId(aggId).contextDirs(List.of()).allowedTools(List.of()).disallowedTools(List.of())
				.tools(List.of()).pluginDirs(List.of()).prUrl("https://gh/o/lib/pull/1").prHeadSha("same").build();
		AggregateTask t = done("lib", "lib", lib, "Adds the field");
		when(gitOps.headSha(Path.of("/wt/lib"))).thenReturn("same");
		assertThat(service.openForTask(aggregate, t).status()).isEqualTo("existing");
		verify(gitOps, never()).push(any(), anyString());

		when(gitOps.headSha(Path.of("/wt/lib"))).thenReturn("newer");
		when(gitOps.push(any(), anyString())).thenThrow(new IllegalStateException("rejected"));
		AggregatePrService.PrResult r = service.openForTask(aggregate, t);
		assertThat(r.status()).isEqualTo("failed");
		assertThat(r.reason()).contains("pushing the new commits failed", "rejected");
	}

	@Test
	void aChildThatAlreadyHasAPrKeepsItAndOnlyItsBodyIsRefreshed() throws Exception {
		SessionEntity lib = child("lib", "https://gh/o/lib/pull/1", SessionState.IDLE);
		SessionEntity app = child("app", null, SessionState.IDLE);
		done("lib", "lib", lib, "Adds the field");
		done("app", "app", app, "Uses it", "lib");
		aheadOfBase(app, 1);
		when(gitOps.createPullRequest(any(), eq("feat/app"), anyString(), anyString())).thenReturn("https://gh/o/app/pull/2");

		List<AggregatePrService.PrResult> results = service.openPrs(aggId, "T");

		assertThat(results.get(0)).isEqualTo(new AggregatePrService.PrResult("lib", "existing", "https://gh/o/lib/pull/1", null));
		verify(gitOps, never()).createPullRequest(any(), eq("feat/lib"), anyString(), anyString());
		verify(gitOps).editPullRequestBody(eq(Path.of("/wt/lib")), eq("https://gh/o/lib/pull/1"), anyString());   // re-linked
		verify(sessions, never()).attachPr(eq(lib.id()), anyString(), anyString());
	}

	@Test
	void skipsWhatCannotHaveAPrAndExplainsWhy() throws Exception {
		SessionEntity noCommits = child("lib", null, SessionState.IDLE);
		SessionEntity closed = child("app", null, SessionState.CLOSED);
		done("lib", "lib", noCommits, "x");
		done("app", "app", closed, "y");
		tasks.rows.add(new AggregateTask(aggId, "web", "/eco/web", "feat/web", "p", List.of(), false, null, "blocked", null, null));
		aheadOfBase(noCommits, 0);

		List<AggregatePrService.PrResult> results = service.openPrs(aggId, "T");

		assertThat(results).extracting(AggregatePrService.PrResult::status).containsExactly("skipped", "skipped", "skipped");
		assertThat(results.get(0).reason()).contains("no commits");
		assertThat(results.get(1).reason()).contains("closed");
		assertThat(results.get(2).reason()).contains("blocked, not done");
		verify(gitOps, never()).createPullRequest(any(), anyString(), anyString(), anyString());
		verify(gitOps, never()).editPullRequestBody(any(), anyString(), anyString());        // fewer than two PRs: nothing to link
	}

	@Test
	void oneChildsFailureDoesNotStopTheOthers() throws Exception {
		SessionEntity lib = child("lib", null, SessionState.IDLE);
		SessionEntity app = child("app", null, SessionState.IDLE);
		SessionEntity web = child("web", null, SessionState.IDLE);
		done("lib", "lib", lib, "a");
		done("app", "app", app, "b");
		done("web", "web", web, "c");
		for (SessionEntity c : List.of(lib, app, web)) {
			aheadOfBase(c, 1);
		}
		when(gitOps.createPullRequest(any(), eq("feat/lib"), anyString(), anyString())).thenThrow(new IllegalStateException("gh pr create failed: no auth"));
		when(gitOps.createPullRequest(any(), eq("feat/app"), anyString(), anyString())).thenReturn("https://gh/o/app/pull/2");
		when(gitOps.createPullRequest(any(), eq("feat/web"), anyString(), anyString())).thenReturn("https://gh/o/web/pull/3");

		List<AggregatePrService.PrResult> results = service.openPrs(aggId, "T");

		assertThat(results).extracting(AggregatePrService.PrResult::status).containsExactly("failed", "opened", "opened");
		assertThat(results.get(0).reason()).contains("no auth");
		ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
		verify(gitOps).editPullRequestBody(eq(Path.of("/wt/app")), anyString(), body.capture());
		assertThat(body.getValue()).contains("app", "web").doesNotContain("lib \u2014");   // only the PRs that exist are linked
	}

	@Test
	void aFailedCrossLinkIsReportedButTheOtherPrsAreStillUpdated() throws Exception {
		SessionEntity lib = child("lib", null, SessionState.IDLE);
		SessionEntity app = child("app", null, SessionState.IDLE);
		done("lib", "lib", lib, "a");
		done("app", "app", app, "b", "lib");
		aheadOfBase(lib, 1);
		aheadOfBase(app, 1);
		when(gitOps.createPullRequest(any(), eq("feat/lib"), anyString(), anyString())).thenReturn("https://gh/o/lib/pull/1");
		when(gitOps.createPullRequest(any(), eq("feat/app"), anyString(), anyString())).thenReturn("https://gh/o/app/pull/2");
		org.mockito.Mockito.doThrow(new IllegalStateException("rate limited")).when(gitOps)
				.editPullRequestBody(eq(Path.of("/wt/lib")), anyString(), anyString());

		List<AggregatePrService.PrResult> results = service.openPrs(aggId, "T");

		assertThat(results.get(0).status()).isEqualTo("opened");
		assertThat(results.get(0).reason()).contains("linking it to the others failed", "rate limited");
		verify(gitOps, times(1)).editPullRequestBody(eq(Path.of("/wt/app")), anyString(), anyString());
	}

	@Test
	void childWrittenMentionsAreDefangedBecauseThePrIsPostedAsTheUser() throws Exception {
		assertThat(AggregatePrService.defang("ping @someone and @org/team, mail a@b.com, @@x")).isEqualTo("ping @\u200bsomeone and @\u200borg/team, mail a@b.com, @@\u200bx"); // @@x too: defanging is never harmful
		SessionEntity lib = child("lib", null, SessionState.IDLE);
		done("lib", "lib", lib, "thanks @octocat");
		aheadOfBase(lib, 1);
		when(gitOps.createPullRequest(any(), anyString(), anyString(), anyString())).thenReturn("https://gh/o/lib/pull/1");

		service.openPrs(aggId, "T");

		ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
		verify(gitOps).createPullRequest(any(), anyString(), anyString(), body.capture());
		assertThat(body.getValue()).contains("thanks @\u200boctocat").doesNotContain("@octocat");
	}

	@Test
	void mergeOrderPutsDependenciesFirstAndNeverLoopsOnADamagedPlan() {
		AggregateTask a = new AggregateTask(aggId, "a", "/e/a", "b", "p", List.of("b"), false, null, "done", null, null);
		AggregateTask b = new AggregateTask(aggId, "b", "/e/b", "b", "p", List.of("c"), false, null, "done", null, null);
		AggregateTask c = new AggregateTask(aggId, "c", "/e/c", "b", "p", List.of(), false, null, "done", null, null);
		assertThat(AggregatePrService.inMergeOrder(List.of(a, b, c))).extracting(AggregateTask::key).containsExactly("c", "b", "a");
		AggregateTask x = new AggregateTask(aggId, "x", "/e/x", "b", "p", List.of("y"), false, null, "done", null, null);
		AggregateTask y = new AggregateTask(aggId, "y", "/e/y", "b", "p", List.of("x"), false, null, "done", null, null);
		assertThat(AggregatePrService.inMergeOrder(List.of(x, y))).hasSize(2);   // a cycle cannot pass validation, but must not hang
	}

	@Test
	void onlyAnAggregateWithATitleMayOpenPrs() {
		SessionEntity notAggregate = child("lib", null, SessionState.IDLE);
		when(sessions.get(notAggregate.id())).thenReturn(notAggregate);
		assertThatThrownBy(() -> service.openPrs(notAggregate.id(), "T")).isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> service.openPrs(aggId, " ")).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("title");
	}

	// ---- phase 28 track X

	@Test
	void everyPrItOpensStartsItsChildsPrBotLoopAndAFailureThereNeverFailsThePr() throws Exception {
		ReviewLoopService loop = mock(ReviewLoopService.class);
		service.setReview(loop);
		SessionEntity lib = child("lib", null, SessionState.IDLE);
		SessionEntity app = child("app", null, SessionState.IDLE);
		done("lib", "lib", lib, "Adds the field");
		done("app", "app", app, "Uses it");
		aheadOfBase(lib, 1);
		aheadOfBase(app, 1);
		when(gitOps.createPullRequest(any(), anyString(), anyString(), anyString())).thenReturn("https://gh/o/x/pull/1");
		when(gitOps.headSha(any())).thenReturn("abc");
		org.mockito.Mockito.doThrow(new IllegalStateException("no bot configured")).when(loop).startStageB(app.id());

		List<AggregatePrService.PrResult> results = service.openPrs(aggId, "Add currency");

		verify(loop).startStageB(lib.id());
		verify(loop).startStageB(app.id());
		assertThat(results).extracting(AggregatePrService.PrResult::status).containsOnly("opened");
	}

	@Test
	void anAlreadyOpenPrDoesNotStartAnotherLoop() throws Exception {
		ReviewLoopService loop = mock(ReviewLoopService.class);
		service.setReview(loop);
		SessionEntity lib = child("lib", "https://gh/o/lib/pull/1", SessionState.IDLE);
		done("lib", "lib", lib, "Adds the field");
		when(gitOps.headSha(any())).thenReturn("abc");
		service.openPrs(aggId, "t");
		verify(loop, never()).startStageB(any());
	}

	@Test
	void theOutstandingFindingsOfACappedReviewAreListedPerServiceWithTheCrossServiceOnesInEveryPr() throws Exception {
		SessionEntity lib = child("lib", null, SessionState.IDLE);
		SessionEntity app = child("app", null, SessionState.IDLE);
		AggregateTask libTask = done("lib", "lib", lib, "Adds the field");
		AggregateTask appTask = done("app", "app", app, "Uses it");
		var outstanding = mapper.readTree("[{\"id\":\"R2-1\",\"service\":\"lib\",\"severity\":\"major\",\"path\":\"A.java\",\"line\":4,\"body\":\"hi @octocat\"},"
				+ "{\"id\":\"R2-2\",\"service\":\"cross-service\",\"severity\":\"blocker\",\"body\":\"cents vs euros\"},"
				+ "{\"id\":\"R2-3\",\"service\":\"app\",\"severity\":\"minor\",\"body\":\"app only\"}]");

		String libBody = AggregatePrService.body(aggregate, libTask, null, null, outstanding);
		String appBody = AggregatePrService.body(aggregate, appTask, null, null, outstanding);

		assertThat(libBody).contains("Cross-service review — not re-reviewed", "R2-1", "`A.java:4`", "R2-2", "cents vs euros").doesNotContain("R2-3", "@octocat");
		assertThat(appBody).contains("R2-2", "R2-3").doesNotContain("R2-1");
		assertThat(AggregatePrService.body(aggregate, libTask, null, null, null)).doesNotContain("not re-reviewed");
	}

	@Test
	void anAutomaticTitleDescribesTheChildsOwnChangeWithTheTicketPrefixAndNoServiceSuffix() {
		SessionEntity coordinator = aggregate.toBuilder().name("ERP-384").ticketRef("ERP-384").build();
		var log = List.of(new GitOpsService.LogEntry("h", "Expose compliance status messages", "a", "d"));

		assertThat(AggregatePrService.prTitle(coordinator, "ERP-384", null, log)).isEqualTo("ERP-384: Expose compliance status messages");
		var prefixed = List.of(new GitOpsService.LogEntry("h", "erp-384: already prefixed", "a", "d"));
		assertThat(AggregatePrService.prTitle(coordinator, "ERP-384", null, prefixed)).isEqualTo("erp-384: already prefixed");
		assertThat(AggregatePrService.prTitle(coordinator, "ERP-384", null, List.of())).isEqualTo("ERP-384"); // no commit to describe
		// the model's title, written from all commits, beats the newest commit (which may be a small fix on a bigger change)
		assertThat(AggregatePrService.prTitle(coordinator, "ERP-384", "Add compliance messages to expense tools", log)).isEqualTo("ERP-384: Add compliance messages to expense tools");
		assertThat(AggregatePrService.prTitle(coordinator, "Currency rollout", "drafted", log)).isEqualTo("Currency rollout"); // the aggregate's own choice
	}
}
