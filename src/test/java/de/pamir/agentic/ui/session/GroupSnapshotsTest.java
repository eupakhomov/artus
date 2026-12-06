package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.git.GitOpsService;
import de.pamir.agentic.ui.git.GitWorktreeService;
import de.pamir.agentic.ui.git.SnapshotExporter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GroupSnapshotsTest {

	private final ObjectMapper mapper = new ObjectMapper();
	private final SessionRepository sessions = mock(SessionRepository.class);
	private final GitOpsService gitOps = mock(GitOpsService.class);
	private final GitWorktreeService worktrees = mock(GitWorktreeService.class);
	private final SnapshotExporter exporter = mock(SnapshotExporter.class);
	private GroupSnapshots snapshots;

	@BeforeEach
	void setUp() {
		snapshots = new GroupSnapshots(sessions, gitOps, worktrees, exporter);
		when(worktrees.repoRootOf(any())).thenAnswer(i -> Optional.of(i.<Path>getArgument(0)));
		when(worktrees.defaultBranch(any())).thenReturn("main");
		when(exporter.defaultBranchTip(any(), eq("main"))).thenAnswer(i -> Optional.of("d".repeat(40)));
	}

	private AggregateTask task(String key, String service, String state, boolean publishes, List<String> deps, String prompt, UUID child, String summary) {
		return new AggregateTask(UUID.randomUUID(), key, "/eco/" + service, "feat/" + key, prompt, deps, publishes, null, state, child,
				summary == null ? null : mapper.createObjectNode().put("summary", summary));
	}

	private UUID child(String service, String sha, int ahead) {
		UUID id = UUID.randomUUID();
		SessionEntity c = SessionEntity.builder().id(id).name(service).provider("claude").repoPath("/eco/" + service).branch("feat/x").baseBranch("main")
				.worktreePath("/wt/" + id).state(SessionState.IDLE).build();
		when(sessions.find(id)).thenReturn(Optional.of(c));
		when(gitOps.status(eq(Path.of("/wt/" + id)), anyString())).thenReturn(new GitOpsService.GitStatus("feat/x", List.of(), null, 0, 0, ahead));
		when(gitOps.headSha(Path.of("/wt/" + id))).thenReturn(sha + "\n");
		return id;
	}

	@Test
	void anIntegrationSetHoldsEveryUnmergedChildAsAChangeAndEveryPublishedServiceAsContext() {
		UUID a = child("orders", "a".repeat(40), 2);
		UUID b = child("billing", "b".repeat(40), 1);
		List<AggregateTask> all = List.of(
				task("lib", "lib", AggregateTask.DONE, true, List.of(), "publish lib", UUID.randomUUID(), null),
				task("o", "orders", AggregateTask.DONE, false, List.of("lib"), "use lib in orders", a, "orders now calls the new endpoint\nsecond line"),
				task("b", "billing", AggregateTask.DONE, false, List.of("lib"), "use lib in billing", b, null));

		SnapshotSet set = snapshots.forIntegration(all);

		assertThat(set.changes()).extracting(SnapshotSet.Entry::service).containsExactly("orders", "billing");
		assertThat(set.changes()).extracting(SnapshotSet.Entry::folder).containsExactly("1-orders", "2-billing");
		assertThat(set.changes().get(0).sha()).isEqualTo("a".repeat(40)); // trimmed HEAD of the child
		assertThat(set.changes().get(0).note()).contains("untrusted").contains("orders now calls the new endpoint second line");
		assertThat(set.context()).extracting(SnapshotSet.Entry::service).containsExactly("lib");
		assertThat(set.context().get(0).folder()).isEqualTo("3-lib");
		assertThat(set.context().get(0).sha()).isEqualTo("d".repeat(40)); // the fetched default-branch tip, not a local checkout
		assertThat(set.findingServices()).containsExactly("orders", "billing", "cross-service");
	}

	@Test
	void aChildWithNothingAheadOfItsBaseOrNoSessionIsLeftOut() {
		UUID same = child("noop", "c".repeat(40), 0);
		List<AggregateTask> all = List.of(
				task("n", "noop", AggregateTask.DONE, false, List.of(), "p", same, null),
				task("g", "gone", AggregateTask.DONE, false, List.of(), "p", UUID.randomUUID(), null),
				task("w", "waiting", AggregateTask.WAITING, false, List.of(), "p", null, null));
		assertThat(snapshots.forIntegration(all).entries()).isEmpty();
	}

	@Test
	void aContractSetIsThePublishersChangeWithTheConsumersCurrentCodeAndTheirPrompts() {
		UUID lib = child("lib", "e".repeat(40), 3);
		AggregateTask publisher = task("lib", "lib", AggregateTask.IN_REVIEW, true, List.of(), "change the client", lib, null);
		List<AggregateTask> all = List.of(publisher,
				task("app", "app", AggregateTask.WAITING, false, List.of("lib"), "switch app to the new client, keep the old config key", null, null),
				task("other", "other", AggregateTask.WAITING, false, List.of(), "unrelated", null, null));

		SnapshotSet set = snapshots.forContract(publisher, all);

		assertThat(set.changes()).extracting(SnapshotSet.Entry::service).containsExactly("lib");
		assertThat(set.context()).extracting(SnapshotSet.Entry::service).containsExactly("app"); // not "other": it does not depend on lib
		assertThat(set.context().get(0).note()).contains("switch app to the new client", "task \"app\"");
	}

	@Test
	void sameNamedServicesFromDifferentReposDoNotCollide() {
		UUID a = child("api", "a".repeat(40), 1);
		UUID b = child("api", "b".repeat(40), 1);
		AggregateTask t1 = new AggregateTask(UUID.randomUUID(), "x", "/eco/one/api", "f", "p", List.of(), false, null, AggregateTask.DONE, a, null);
		AggregateTask t2 = new AggregateTask(UUID.randomUUID(), "y", "/eco/two/api", "f", "p", List.of(), false, null, AggregateTask.DONE, b, null);
		SnapshotSet set = snapshots.forIntegration(List.of(t1, t2));
		assertThat(set.changes()).extracting(SnapshotSet.Entry::folder).containsExactly("1-api", "2-api");
		assertThat(set.changes()).extracting(SnapshotSet.Entry::service).containsExactly("api(x)", "api(y)");
	}

	@Test
	void aMonorepoPackageRecordsItsSubpath() {
		UUID id = UUID.randomUUID();
		SessionEntity c = SessionEntity.builder().id(id).name("pkg").provider("claude").repoPath("/mono").servicePath("/mono/packages/web").branch("f")
				.baseBranch("main").worktreePath("/wt/" + id).state(SessionState.IDLE).build();
		when(sessions.find(id)).thenReturn(Optional.of(c));
		when(gitOps.status(any(), anyString())).thenReturn(new GitOpsService.GitStatus("f", List.of(), null, 0, 0, 1));
		when(gitOps.headSha(any())).thenReturn("f".repeat(40));
		AggregateTask t = new AggregateTask(UUID.randomUUID(), "w", "/mono/packages/web", "f", "p", List.of(), false, null, AggregateTask.DONE, id, null);

		SnapshotSet.Entry e = snapshots.forIntegration(List.of(t)).changes().get(0);

		assertThat(e.subPath()).isEqualTo("packages/web");
		assertThat(e.repoPath()).isEqualTo("/mono");
		assertThat(e.service()).isEqualTo("web");
	}

	@Test
	void aParentSetHoldsTheParentAndEveryChildAsAChangeWithNoContext() {
		UUID p = child("orders", "a".repeat(40), 2);
		UUID c1 = child("billing", "b".repeat(40), 1);
		UUID c2 = child("ui", "c".repeat(40), 0); // nothing committed: left out
		SessionEntity parent = sessions.find(p).orElseThrow().toBuilder().servicePath("/eco/orders").build();
		SessionEntity k1 = sessions.find(c1).orElseThrow().toBuilder().servicePath("/eco/billing").name("billing: feat/y").build();
		SessionEntity k2 = sessions.find(c2).orElseThrow().toBuilder().servicePath("/eco/ui").build();
		when(sessions.find(p)).thenReturn(Optional.of(parent));
		when(sessions.find(c1)).thenReturn(Optional.of(k1));

		SnapshotSet set = snapshots.forParent(parent, List.of(k1, k2));

		assertThat(set.changes()).extracting(SnapshotSet.Entry::service).containsExactly("orders", "billing");
		assertThat(set.changes()).extracting(SnapshotSet.Entry::folder).containsExactly("1-orders", "2-billing");
		assertThat(set.changes().get(0).note()).contains("parent session's own change");
		assertThat(set.changes().get(1).note()).contains("untrusted");
		assertThat(set.context()).isEmpty();
		assertThat(set.findingServices()).containsExactly("orders", "billing", "cross-service");
	}
}
