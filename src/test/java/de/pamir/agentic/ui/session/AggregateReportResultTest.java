package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.config.SettingsService;
import de.pamir.agentic.ui.git.GitWorktreeService;
import de.pamir.agentic.ui.journal.EventJournal;
import de.pamir.agentic.ui.journal.JournalPublisher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** report_result / spawn_child_session behaviour that depends on the parent being an aggregate (phase 27 track B). */
class AggregateReportResultTest {

	private SessionRepository sessions;
	private SessionService sessionService;
	private GitWorktreeService worktrees;
	private AggregateService aggregates;
	private OrchestrationMcpTools tools;
	private SessionEntity aggregate;
	private SessionEntity child;
	private SessionEntity ordinaryParent;
	private SessionEntity ordinaryChild;

	private static SessionEntity.Builder base(String name) {
		return SessionEntity.builder().id(UUID.randomUUID()).name(name).provider("claude").repoPath("/repo/svc").servicePath("/repo/svc")
				.branch("b").baseBranch("main").worktreePath("/wt/" + name).state(SessionState.IDLE).kind("user")
				.contextDirs(List.of()).allowedTools(List.of()).disallowedTools(List.of()).tools(List.of()).pluginDirs(List.of());
	}

	@BeforeEach
	void setUp() {
		sessions = mock(SessionRepository.class);
		sessionService = mock(SessionService.class);
		when(sessionService.deliverOrHold(any(UUID.class), anyString())).thenReturn(true); // delivered (H4 holds are tested in SessionService)
		worktrees = mock(GitWorktreeService.class);
		aggregates = mock(AggregateService.class);
		aggregate = base("agg").sessionType("aggregate").repoPath("(aggregate)").servicePath("/eco").ecosystemPath("/eco").build();
		child = base("child").parentSessionId(aggregate.id()).build();
		ordinaryParent = base("parent").ecosystemPath("/eco").build();
		ordinaryChild = base("kid").parentSessionId(ordinaryParent.id()).build();
		for (SessionEntity s : List.of(aggregate, child, ordinaryParent, ordinaryChild)) {
			when(sessions.get(s.id())).thenReturn(s);
		}
		when(worktrees.dirtyFiles(any(Path.class))).thenReturn(List.of());
		tools = new OrchestrationMcpTools(mock(SettingsService.class), sessions, sessionService, worktrees, mock(EventJournal.class),
				mock(JournalPublisher.class), new ObjectMapper(), aggregates);
	}

	@Test
	void aCleanChildReportsAStructuredHandoverToTheSchedulerAndDoesNotInterruptTheAggregate() {
		when(aggregates.onChildReported(any(), any())).thenReturn(true);

		String result = tools.reportResult(child.id().toString(), "added the endpoint", "done", List.of("orders-client"),
				"POST /orders now takes a currency", "flaky retry in OrderIT", "mvn verify green");

		assertThat(result).contains("reported to aggregate");
		ArgumentCaptor<AggregateService.Handover> h = ArgumentCaptor.forClass(AggregateService.Handover.class);
		verify(aggregates).onChildReported(org.mockito.ArgumentMatchers.eq(child.id()), h.capture());
		assertThat(h.getValue()).isEqualTo(new AggregateService.Handover("done", "added the endpoint", List.of("orders-client"),
				"POST /orders now takes a currency", "flaky retry in OrderIT", "mvn verify green"));
		verify(sessionService, never()).sendUserMessage(any(), anyString());
	}

	@Test
	void doneIsRefusedWhileTheChildHasUncommittedChangesAndNamesTheFiles() {
		when(worktrees.dirtyFiles(Path.of(child.worktreePath()))).thenReturn(List.of("src/A.java", "README.md"));

		assertThatThrownBy(() -> tools.reportResult(child.id().toString(), "done", "done", null, null, null, null))
				.isInstanceOf(IllegalStateException.class).hasMessageContaining("uncommitted").hasMessageContaining("src/A.java")
				.hasMessageContaining("README.md");
		verify(aggregates, never()).onChildReported(any(), any());
	}

	@Test
	void blockedAndFailedMayBeReportedWithDirtyWork() {
		when(worktrees.dirtyFiles(any(Path.class))).thenReturn(List.of("wip.txt"));
		when(aggregates.onChildReported(any(), any())).thenReturn(true);

		assertThat(tools.reportResult(child.id().toString(), "need the schema", "blocked", null, null, null, null)).contains("reported");
		assertThat(tools.reportResult(child.id().toString(), "cannot be done", "failed", null, null, null, null)).contains("reported");
	}

	@Test
	void anUnknownStatusIsRejected() {
		assertThatThrownBy(() -> tools.reportResult(child.id().toString(), "x", "finished-ish", null, null, null, null))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("status must be one of");
	}

	@Test
	void anOrdinaryChildStillWakesItsParentWithTheSummaryExactlyAsBefore() {
		String result = tools.reportResult(ordinaryChild.id().toString(), "finished");

		assertThat(result).contains("reported to parent");
		verify(aggregates, never()).onChildReported(any(), any());
		verify(worktrees, never()).dirtyFiles(any()); // the clean-worktree rule is for aggregate children only
		verify(sessionService).unhide(ordinaryParent.id());
		verify(sessionService).sendUserMessage(org.mockito.ArgumentMatchers.eq(ordinaryParent.id()), org.mockito.ArgumentMatchers.contains("finished"));
	}

	@Test
	void aChildWhoseTaskIsAlreadySettledIsRefusedBeforeAnythingIsJournaled() {
		// S1: a late report must not rewrite a done / publishing / dropped task — and must not show up as a report either
		JournalPublisher journal = mock(JournalPublisher.class);
		OrchestrationMcpTools t = new OrchestrationMcpTools(mock(SettingsService.class), sessions, sessionService, worktrees,
				mock(EventJournal.class), journal, new ObjectMapper(), aggregates);
		when(aggregates.reportProblem(child.id())).thenReturn("your task \"lib\" is already done — there is nothing left to report");

		assertThatThrownBy(() -> t.reportResult(child.id().toString(), "again", "done", null, null, null, null))
				.isInstanceOf(IllegalStateException.class).hasMessageContaining("already done");
		verify(aggregates, never()).onChildReported(any(), any());
		verify(journal, never()).record(any(), anyString(), any());
	}

	@Test
	void aChildSpawnedByADockerSessionIsADockerSessionToo() {
		// H6: its prompt was written inside a container — it must not start on the host
		SessionEntity dockerParent = base("sandboxed").ecosystemPath("/eco").dockerEnabled(true).dockerImage("artus-sidecar:7").build();
		when(sessions.get(dockerParent.id())).thenReturn(dockerParent);
		SettingsService settings = mock(SettingsService.class);
		de.pamir.agentic.ui.config.Settings current = mock(de.pamir.agentic.ui.config.Settings.class);
		when(settings.current()).thenReturn(current);
		when(current.monorepoServiceGlobs()).thenReturn("");
		when(worktrees.repoRootOf(any(Path.class))).thenAnswer(inv -> java.util.Optional.of(inv.getArgument(0)));
		when(worktrees.isKnownService(any(), any(), org.mockito.ArgumentMatchers.anyBoolean(), any(), any())).thenReturn(true);
		when(worktrees.defaultBranch(any())).thenReturn("main");
		when(sessionService.create(any())).thenAnswer(inv -> base("kid").parentSessionId(dockerParent.id()).build());
		OrchestrationMcpTools t = new OrchestrationMcpTools(settings, sessions, sessionService, worktrees, mock(EventJournal.class),
				mock(JournalPublisher.class), new ObjectMapper(), aggregates);

		t.spawnChildSession(dockerParent.id().toString(), "/eco/svc", "feat/x", "do it", null);

		ArgumentCaptor<SessionService.CreateOptions> created = ArgumentCaptor.forClass(SessionService.CreateOptions.class);
		verify(sessionService).create(created.capture());
		assertThat(created.getValue().overrides().path("dockerEnabled").asBoolean()).isTrue();
		assertThat(created.getValue().overrides().path("dockerImage").asText()).isEqualTo("artus-sidecar:7");
	}

	@Test
	void anAggregateMustPlanInsteadOfSpawning() {
		assertThatThrownBy(() -> tools.spawnChildSession(aggregate.id().toString(), "/eco/svc", "feat/x", "do it", null))
				.isInstanceOf(IllegalStateException.class).hasMessageContaining("plan_children");
		verify(sessionService, never()).create(any());
	}
}
