package de.pamir.agentic.ui.session;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link AggregateTaskRepository} against a live Postgres (V27): the conditional updates the scheduler's correctness rests on
 * (a slow automatic handover must never overwrite a real report; the publish chain moves a task only from the state it expects),
 * and the JSONB / array handling that mocks cannot check. Each test rolls back, so nothing persists.
 */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Transactional
class AggregateTaskRepositoryDbTest {

	@Autowired
	private SessionRepository sessions;
	@Autowired
	private AggregateTaskRepository tasks;

	private final ObjectMapper mapper = new JsonMapper();

	private UUID aggregate() {
		UUID id = UUID.randomUUID();
		sessions.insert(SessionEntity.builder().id(id).name("agg-" + id).provider("claude").sessionType("aggregate")
				.repoPath("(aggregate)").branch("(aggregate)").baseBranch("(aggregate)").worktreePath("/scratch/" + id)
				.skillSources(mapper.createArrayNode()).agentSources(mapper.createArrayNode())
				.childConfig(mapper.readTree("{\"model\":\"sonnet\",\"dockerEnabled\":false}")).state(SessionState.IDLE).build());
		return id;
	}

	private UUID child(UUID parent) {
		UUID id = UUID.randomUUID();
		sessions.insert(SessionEntity.builder().id(id).name("child-" + id).provider("claude").repoPath("/repo").branch("b-" + id)
				.baseBranch("main").worktreePath("/wt/" + id).parentSessionId(parent)
				.skillSources(mapper.createArrayNode()).agentSources(mapper.createArrayNode()).state(SessionState.IDLE).build());
		return id;
	}

	private AggregateTask waiting(UUID agg, String key, boolean publishes, String... deps) {
		AggregateTask t = new AggregateTask(agg, key, "/eco/" + key, "feat/" + key, "do " + key, List.of(deps), publishes, null, "waiting", null, null);
		tasks.upsertWaiting(t);
		return t;
	}

	private AggregateTask get(UUID agg, String key) {
		return tasks.findByAggregate(agg).stream().filter(t -> t.key().equals(key)).findFirst().orElseThrow();
	}

	@Test
	void anAggregateKeepsItsChildConfigAndAPlanRoundTripsThroughTheRow() {
		UUID agg = aggregate();
		assertThat(sessions.get(agg).childConfig().path("model").asText()).isEqualTo("sonnet");
		assertThat(sessions.get(agg).isAggregate()).isTrue();

		waiting(agg, "lib", true);
		waiting(agg, "app", false, "lib");

		AggregateTask app = get(agg, "app");
		assertThat(app.dependsOn()).containsExactly("lib");
		assertThat(app.publishes()).isFalse();
		assertThat(get(agg, "lib").publishes()).isTrue();
		assertThat(tasks.aggregatesWithWaitingTasks()).contains(agg);
	}

	@Test
	void aWaitingTaskCanBeReplacedButAStartedOneCannot() {
		UUID agg = aggregate();
		UUID kid = child(agg);
		waiting(agg, "lib", false);
		tasks.upsertWaiting(new AggregateTask(agg, "lib", "/eco/other", "feat/changed", "new prompt", List.of(), false, "opus", "waiting", null, null));
		assertThat(get(agg, "lib")).extracting(AggregateTask::servicePath, AggregateTask::model).containsExactly("/eco/other", "opus");

		assertThat(tasks.markRunning(agg, "lib", kid)).isTrue();
		assertThat(tasks.markRunning(agg, "lib", kid)).isFalse();                         // a second scheduler pass cannot start it again
		tasks.upsertWaiting(new AggregateTask(agg, "lib", "/eco/hijack", "x", "x", List.of(), false, null, "waiting", null, null));
		assertThat(get(agg, "lib").servicePath()).isEqualTo("/eco/other");                // a started task is never rewritten
		tasks.deleteWaiting(agg, "lib");
		assertThat(tasks.findByAggregate(agg)).hasSize(1);                                // ...nor deleted
		assertThat(tasks.findByChild(kid)).get().extracting(AggregateTask::key).isEqualTo("lib");
	}

	@Test
	void finishIfRunningOnlyAppliesWhileTheTaskIsStillRunning() {
		UUID agg = aggregate();
		UUID kid = child(agg);
		waiting(agg, "lib", false);
		tasks.markRunning(agg, "lib", kid);

		assertThat(tasks.finishIfRunning(agg, "lib", "done", mapper.readTree("{\"status\":\"done\",\"summary\":\"real\"}"))).isTrue();
		// the automatic handover arrives late: it must lose
		assertThat(tasks.finishIfRunning(agg, "lib", "blocked", mapper.readTree("{\"status\":\"blocked\",\"summary\":\"auto\"}"))).isFalse();
		assertThat(get(agg, "lib").state()).isEqualTo("done");
		assertThat(get(agg, "lib").handover().path("summary").asText()).isEqualTo("real");
	}

	@Test
	void transitionMovesATaskOnlyFromTheStateItExpects_andKeepsTheHandoverWhenNoneIsGiven() {
		UUID agg = aggregate();
		UUID kid = child(agg);
		waiting(agg, "lib", true);
		tasks.markRunning(agg, "lib", kid);
		tasks.finish(agg, "lib", "pushing", mapper.readTree("{\"status\":\"done\",\"artifacts\":[\"orders-client\"]}"));

		assertThat(tasks.transition(agg, "lib", "running", "awaiting_merge", null)).isFalse();      // wrong "from": nothing happens
		assertThat(get(agg, "lib").state()).isEqualTo("pushing");

		assertThat(tasks.transition(agg, "lib", "pushing", "awaiting_merge", mapper.readTree("{\"status\":\"done\",\"prUrl\":\"https://gh/o/r/pull/1\"}"))).isTrue();
		assertThat(get(agg, "lib").handover().path("prUrl").asText()).isEqualTo("https://gh/o/r/pull/1");

		assertThat(tasks.transition(agg, "lib", "awaiting_merge", "publishing", null)).isTrue();    // null handover = keep the stored one
		assertThat(get(agg, "lib").handover().path("prUrl").asText()).isEqualTo("https://gh/o/r/pull/1");
	}

	@Test
	void findInStatesReturnsExactlyTheTasksInTheGivenStates_andMergeHandoverLeavesTheStateAlone() {
		UUID agg = aggregate();
		waiting(agg, "a", true);
		waiting(agg, "b", true);
		waiting(agg, "c", false);
		tasks.finish(agg, "a", "awaiting_merge", mapper.readTree("{\"prUrl\":\"u\"}"));
		tasks.finish(agg, "b", "publishing", mapper.readTree("{\"prUrl\":\"v\"}"));
		tasks.finish(agg, "c", "done", mapper.readTree("{}"));

		assertThat(tasks.findInStates(List.of("awaiting_merge", "publishing", "awaiting_version"))).extracting(AggregateTask::key)
				.containsExactlyInAnyOrder("a", "b");
		assertThat(tasks.findInStates(List.of("done"))).extracting(AggregateTask::key).containsExactly("c");

		tasks.mergeHandover(agg, "a", mapper.readTree("{\"versions\":{\"x\":\"1.0\"}}"));
		assertThat(get(agg, "a").state()).isEqualTo("awaiting_merge");
		assertThat(get(agg, "a").handover().path("versions").path("x").asText()).isEqualTo("1.0");
		assertThat(get(agg, "a").handover().path("prUrl").asText()).isEqualTo("u"); // merged, not replaced
	}

	@Test
	void handoverWritesMergeSoASlowCiCheckCannotWipeATypedInVersion() {
		// H3: the tick read the row, called gh for seconds, then wrote; the user's version must survive that write
		UUID agg = aggregate();
		waiting(agg, "lib", true);
		tasks.finish(agg, "lib", "publishing", mapper.readTree("{\"prUrl\":\"u\",\"artifacts\":[\"x\"]}"));
		tasks.mergeHandover(agg, "lib", mapper.readTree("{\"versions\":{\"x\":\"2.0\"}}"));     // the user, meanwhile
		tasks.mergeHandover(agg, "lib", mapper.readTree("{\"noCheckTicks\":1}"));                  // the tick's own key only
		assertThat(tasks.transition(agg, "lib", "publishing", "awaiting_version", mapper.readTree("{\"ciGreen\":true}"))).isTrue();
		var h = get(agg, "lib").handover();
		assertThat(h.path("versions").path("x").asText()).isEqualTo("2.0");
		assertThat(h.path("noCheckTicks").asInt()).isEqualTo(1);
		assertThat(h.path("ciGreen").asBoolean()).isTrue();
		assertThat(h.path("prUrl").asText()).isEqualTo("u");

		tasks.finishMerging(agg, "lib", "blocked", mapper.readTree("{\"status\":\"blocked\",\"summary\":\"publish run failed\"}"));
		assertThat(get(agg, "lib").state()).isEqualTo("blocked");
		assertThat(get(agg, "lib").handover().path("versions").path("x").asText()).isEqualTo("2.0");
	}

	@Test
	void onlyAFailedOrBlockedTaskCanBeDropped() {
		UUID agg = aggregate();
		waiting(agg, "a", false);
		waiting(agg, "b", false);
		tasks.finish(agg, "a", "done", mapper.readTree("{}"));
		tasks.finish(agg, "b", "failed", mapper.readTree("{\"summary\":\"nope\"}"));
		assertThat(tasks.markDropped(agg, "a", mapper.readTree("{}"))).isFalse();
		assertThat(tasks.markDropped(agg, "b", mapper.readTree("{\"droppedBy\":\"c\"}"))).isTrue();
		assertThat(get(agg, "b").state()).isEqualTo("dropped");
		assertThat(get(agg, "b").handover().path("summary").asText()).isEqualTo("nope");
		assertThat(get(agg, "b").handover().path("droppedBy").asText()).isEqualTo("c");
	}

	@Test
	void aClosedAggregatesTasksAreNeitherScheduledNorPolled() {
		// H8: a closed aggregate with a PR still open would otherwise cost a gh call every 30 s until it is merged
		UUID agg = aggregate();
		waiting(agg, "a", true);
		waiting(agg, "b", false);
		tasks.finish(agg, "a", "awaiting_merge", mapper.readTree("{\"prUrl\":\"u\"}"));
		assertThat(tasks.findInStates(List.of("awaiting_merge"))).extracting(AggregateTask::aggregateId).contains(agg);
		assertThat(tasks.aggregatesWithWaitingTasks()).contains(agg);
		sessions.updateState(agg, SessionState.CLOSED, null);
		assertThat(tasks.findInStates(List.of("awaiting_merge"))).extracting(AggregateTask::aggregateId).doesNotContain(agg);
		assertThat(tasks.aggregatesWithWaitingTasks()).doesNotContain(agg);
	}

	@Test
	void deletingTheAggregateRemovesItsTasks_andAClosedChildLeavesItsTaskWithoutAChildId() {
		UUID agg = aggregate();
		UUID kid = child(agg);
		waiting(agg, "lib", false);
		tasks.markRunning(agg, "lib", kid);
		assertThat(tasks.findByChild(kid)).isPresent();
		assertThat(tasks.findByChild(UUID.randomUUID())).isEmpty();
	}
}
