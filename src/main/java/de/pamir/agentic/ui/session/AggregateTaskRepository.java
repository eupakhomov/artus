package de.pamir.agentic.ui.session;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Persistence for {@link AggregateTask} ({@code aggregate_task}, V27). */
@Repository
public class AggregateTaskRepository {

	private final JdbcClient jdbc;
	private final ObjectMapper mapper;

	public AggregateTaskRepository(JdbcClient jdbc, ObjectMapper mapper) {
		this.jdbc = jdbc;
		this.mapper = mapper;
	}

	public List<AggregateTask> findByAggregate(UUID aggregateId) {
		return jdbc.sql("SELECT * FROM aggregate_task WHERE aggregate_id = ? ORDER BY created_at, task_key")
				.param(aggregateId).query(this::map).list();
	}

	/** Aggregate states whose tasks nobody works on any more (H8: no scheduling, no CI polling for them). */
	private static final String OPEN_AGGREGATE = "EXISTS (SELECT 1 FROM session s WHERE s.id = aggregate_task.aggregate_id "
			+ "AND s.state NOT IN ('CLOSED', 'CLOSING', 'FAILED'))";

	/** Open aggregates that still have a task to start — what the scheduler tick works through. */
	public List<UUID> aggregatesWithWaitingTasks() {
		return jdbc.sql("SELECT DISTINCT aggregate_id FROM aggregate_task WHERE state = 'waiting' AND " + OPEN_AGGREGATE)
				.query((rs, i) -> rs.getObject("aggregate_id", UUID.class)).list();
	}

	/** Tasks of open aggregates in these states — what the scheduler tick polls CI for (publish chain). */
	public List<AggregateTask> findInStates(List<String> states) {
		return jdbc.sql("SELECT * FROM aggregate_task WHERE state = ANY(?::text[]) AND " + OPEN_AGGREGATE + " ORDER BY created_at")
				.params((Object) states.toArray(String[]::new)).query(this::map).list();
	}

	/**
	 * {@code from -> to} in one statement; {@code patch} (when non-null) is merged into the handover's top-level keys, never
	 * replacing it — so a slow CI check can never wipe a version the user typed in meanwhile (H3). False = it was not in
	 * {@code from} any more.
	 */
	public boolean transition(UUID aggregateId, String key, String from, String to, JsonNode patch) {
		return jdbc.sql("UPDATE aggregate_task SET state = ?, handover = CASE WHEN ?::jsonb IS NULL THEN handover "
						+ "ELSE COALESCE(handover, '{}'::jsonb) || ?::jsonb END, updated_at = now() "
						+ "WHERE aggregate_id = ? AND task_key = ? AND state = ?")
				.params(to, json(patch), json(patch), aggregateId, key, from).update() == 1;
	}

	/**
	 * Merges {@code patch} into the handover's top-level keys (the state is untouched): published versions, PR url, CI
	 * bookkeeping. Each writer sends only the keys it owns, so concurrent writers never undo each other (H3).
	 */
	public void mergeHandover(UUID aggregateId, String key, JsonNode patch) {
		jdbc.sql("UPDATE aggregate_task SET handover = COALESCE(handover, '{}'::jsonb) || ?::jsonb, updated_at = now() "
						+ "WHERE aggregate_id = ? AND task_key = ?")
				.params(json(patch), aggregateId, key).update();
	}

	/** Like {@link #transition} from whatever state it is in: the publish chain giving up (blocked), keeping versions/PR url. */
	public void finishMerging(UUID aggregateId, String key, String state, JsonNode patch) {
		jdbc.sql("UPDATE aggregate_task SET state = ?, handover = COALESCE(handover, '{}'::jsonb) || ?::jsonb, updated_at = now() "
						+ "WHERE aggregate_id = ? AND task_key = ?")
				.params(state, json(patch), aggregateId, key).update();
	}

	/** S4: a failed/blocked task leaves the plan (its row and child session stay for the record). False = not droppable any more. */
	public boolean markDropped(UUID aggregateId, String key, JsonNode patch) {
		return jdbc.sql("UPDATE aggregate_task SET state = 'dropped', handover = COALESCE(handover, '{}'::jsonb) || ?::jsonb, "
						+ "updated_at = now() WHERE aggregate_id = ? AND task_key = ? AND state IN ('failed', 'blocked')")
				.params(json(patch), aggregateId, key).update() == 1;
	}

	public Optional<AggregateTask> findByChild(UUID childId) {
		return jdbc.sql("SELECT * FROM aggregate_task WHERE child_id = ?").param(childId).query(this::map).optional();
	}

	/** Inserts or replaces a task that has not started (callers have checked that); keeps its creation time. */
	public void upsertWaiting(AggregateTask t) {
		jdbc.sql("""
						INSERT INTO aggregate_task (aggregate_id, task_key, service_path, branch, prompt, depends_on,
							publishes, model, state)
						VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, 'waiting')
						ON CONFLICT (aggregate_id, task_key) DO UPDATE SET service_path = excluded.service_path,
							branch = excluded.branch, prompt = excluded.prompt, depends_on = excluded.depends_on,
							publishes = excluded.publishes, model = excluded.model, updated_at = now()
						WHERE aggregate_task.state = 'waiting'
						""")
				.params(t.aggregateId(), t.key(), t.servicePath(), t.branch(), t.prompt(), json(t.dependsOn()),
						t.publishes(), t.model())
				.update();
	}

	/** Removes a not-yet-started task dropped by a plan amendment. */
	public void deleteWaiting(UUID aggregateId, String key) {
		jdbc.sql("DELETE FROM aggregate_task WHERE aggregate_id = ? AND task_key = ? AND state = 'waiting'")
				.params(aggregateId, key).update();
	}

	/** waiting -> running, atomically: false if another scheduler pass already started it. */
	public boolean markRunning(UUID aggregateId, String key, UUID childId) {
		return jdbc.sql("UPDATE aggregate_task SET state = 'running', child_id = ?, updated_at = now() "
						+ "WHERE aggregate_id = ? AND task_key = ? AND state = 'waiting'")
				.params(childId, aggregateId, key).update() == 1;
	}

	/**
	 * Like {@link #finish} but only while the task is still {@code running}, in one statement — so a slow automatic handover can
	 * never overwrite the child's own report that arrived while it was being written. False = someone else settled it first.
	 */
	public boolean finishIfRunning(UUID aggregateId, String key, String state, JsonNode handover) {
		return jdbc.sql("UPDATE aggregate_task SET state = ?, handover = ?::jsonb, updated_at = now() "
						+ "WHERE aggregate_id = ? AND task_key = ? AND state = 'running'")
				.params(state, json(handover), aggregateId, key).update() == 1;
	}

	public void finish(UUID aggregateId, String key, String state, JsonNode handover) {
		jdbc.sql("UPDATE aggregate_task SET state = ?, handover = ?::jsonb, updated_at = now() "
						+ "WHERE aggregate_id = ? AND task_key = ?")
				.params(state, json(handover), aggregateId, key).update();
	}

	private AggregateTask map(ResultSet rs, int row) throws SQLException {
		return new AggregateTask(rs.getObject("aggregate_id", UUID.class), rs.getString("task_key"),
				rs.getString("service_path"), rs.getString("branch"), rs.getString("prompt"),
				readList(rs.getString("depends_on")), rs.getBoolean("publishes"), rs.getString("model"),
				rs.getString("state"), rs.getObject("child_id", UUID.class), readNode(rs.getString("handover")));
	}

	private String json(Object value) {
		if (value == null) {
			return null;
		}
		try {
			return mapper.writeValueAsString(value);
		} catch (JacksonException e) {
			throw new IllegalStateException("JSON serialization failed", e);
		}
	}

	private JsonNode readNode(String value) {
		if (value == null) {
			return null;
		}
		try {
			return mapper.readTree(value);
		} catch (JacksonException e) {
			throw new IllegalStateException("bad JSONB payload", e);
		}
	}

	private List<String> readList(String value) {
		JsonNode node = readNode(value);
		return node == null || !node.isArray() ? List.of() : node.valueStream().map(JsonNode::asText).toList();
	}
}
