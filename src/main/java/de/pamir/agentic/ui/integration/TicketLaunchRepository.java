package de.pamir.agentic.ui.integration;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** {@code ticket_launch} rows (V29): the ticket board's launch queue. State changes are conditional so a restart or a retry cannot double-start. */
@Repository
public class TicketLaunchRepository {

	public static final String QUEUED = "queued";
	public static final String IMPORTING = "importing";
	public static final String STARTING = "starting";
	public static final String STARTED = "started";
	public static final String FAILED = "failed";

	public static final String ORIGIN_BOARD = "board";
	public static final String ORIGIN_AUTO = "auto";

	/** {@code origin}: who queued it (the board, or auto mode — phase 29); {@code dod}: the router's definition of done, [{item, check}], or null. */
	public record Launch(UUID id, String ticketRef, String title, String team, List<String> servicePaths, String baseBranch, String branch,
						 String prompt, String model, JsonNode overrides, UUID templateId, String state, String note, UUID sessionId,
						 String error, Instant createdAt, Instant updatedAt, String origin, JsonNode dod) {

		public Launch(UUID id, String ticketRef, String title, String team, List<String> servicePaths, String baseBranch, String branch,
					  String prompt, String model, JsonNode overrides, UUID templateId, String state, String note, UUID sessionId,
					  String error, Instant createdAt, Instant updatedAt) {
			this(id, ticketRef, title, team, servicePaths, baseBranch, branch, prompt, model, overrides, templateId, state, note, sessionId,
					error, createdAt, updatedAt, ORIGIN_BOARD, null);
		}

		public boolean auto() {
			return ORIGIN_AUTO.equals(origin);
		}
	}

	private final JdbcClient jdbc;
	private final ObjectMapper mapper;
	private final RowMapper<Launch> rowMapper = this::map;

	public TicketLaunchRepository(JdbcClient jdbc, ObjectMapper mapper) {
		this.jdbc = jdbc;
		this.mapper = mapper;
	}

	public Launch insert(String ticketRef, String title, String team, List<String> servicePaths, String baseBranch, String branch, String prompt,
						 String model, JsonNode overrides, UUID templateId) {
		return insert(ticketRef, title, team, servicePaths, baseBranch, branch, prompt, model, overrides, templateId, ORIGIN_BOARD, null);
	}

	public Launch insert(String ticketRef, String title, String team, List<String> servicePaths, String baseBranch, String branch, String prompt,
						 String model, JsonNode overrides, UUID templateId, String origin, JsonNode dod) {
		UUID id = UUID.randomUUID();
		jdbc.sql("""
						INSERT INTO ticket_launch (id, ticket_ref, title, team, service_paths, base_branch, branch, prompt, model, overrides, template_id, state,
							origin, dod)
						VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?::jsonb, ?, 'queued', ?, ?::jsonb)
						""")
				.params(id, ticketRef, title, team, mapper.writeValueAsString(servicePaths), baseBranch, branch, prompt, model,
						mapper.writeValueAsString(overrides == null ? mapper.createObjectNode() : overrides), templateId, origin,
						dod == null || dod.isNull() ? null : mapper.writeValueAsString(dod)).update();
		return get(id);
	}

	/** Auto-origin launches still waiting to start (the "working ahead" queue of proposal 18). */
	public int countQueuedAuto() {
		return jdbc.sql("SELECT count(*) FROM ticket_launch WHERE origin = 'auto' AND state IN ('queued', 'importing', 'starting')")
				.query(Integer.class).single();
	}

	/** Sessions started by auto-origin launches (to count the ones that have not opened a PR yet). */
	public List<UUID> autoSessionIds() {
		return jdbc.sql("SELECT session_id FROM ticket_launch WHERE origin = 'auto' AND state = 'started' AND session_id IS NOT NULL")
				.query(UUID.class).list();
	}

	public Launch get(UUID id) {
		return find(id).orElseThrow(() -> new java.util.NoSuchElementException("no launch " + id));
	}

	public Optional<Launch> find(UUID id) {
		return jdbc.sql("SELECT * FROM ticket_launch WHERE id = ?").param(id).query(rowMapper).optional();
	}

	/** Everything the board shows: not yet started, or failed. Oldest first (the queue order). */
	public List<Launch> pending() {
		return jdbc.sql("SELECT * FROM ticket_launch WHERE state <> 'started' ORDER BY created_at").query(rowMapper).list();
	}

	public List<Launch> inState(String state) {
		return jdbc.sql("SELECT * FROM ticket_launch WHERE state = ? ORDER BY created_at").param(state).query(rowMapper).list();
	}

	/** {@code from → to}; false when the row was not in {@code from} (somebody else moved it). */
	public boolean transition(UUID id, String from, String to, String note, String error) {
		return jdbc.sql("UPDATE ticket_launch SET state = ?, note = ?, error = ?, updated_at = now() WHERE id = ? AND state = ?")
				.params(to, note, error, id, from).update() == 1;
	}

	public void setNote(UUID id, String note) {
		jdbc.sql("UPDATE ticket_launch SET note = ?, updated_at = now() WHERE id = ?").params(note, id).update();
	}

	public void fill(UUID id, String branch, String prompt, String model) {
		jdbc.sql("UPDATE ticket_launch SET branch = ?, prompt = ?, model = ?, updated_at = now() WHERE id = ?").params(branch, prompt, model, id).update();
	}

	public boolean started(UUID id, UUID sessionId) {
		return jdbc.sql("UPDATE ticket_launch SET state = 'started', session_id = ?, note = NULL, error = NULL, updated_at = now() WHERE id = ? AND state = 'starting'")
				.params(sessionId, id).update() == 1;
	}

	public void delete(UUID id) {
		jdbc.sql("DELETE FROM ticket_launch WHERE id = ?").param(id).update();
	}

	private Launch map(ResultSet rs, int i) throws SQLException {
		List<String> paths = new ArrayList<>();
		mapper.readTree(rs.getString("service_paths")).forEach(n -> paths.add(n.asText()));
		return new Launch(rs.getObject("id", UUID.class), rs.getString("ticket_ref"), rs.getString("title"), rs.getString("team"), paths,
				rs.getString("base_branch"), rs.getString("branch"), rs.getString("prompt"), rs.getString("model"),
				mapper.readTree(rs.getString("overrides")), rs.getObject("template_id", UUID.class), rs.getString("state"), rs.getString("note"),
				rs.getObject("session_id", UUID.class), rs.getString("error"), rs.getTimestamp("created_at").toInstant(),
				rs.getTimestamp("updated_at").toInstant(), rs.getString("origin"),
				rs.getString("dod") == null ? null : mapper.readTree(rs.getString("dod")));
	}
}
