package de.pamir.agentic.ui.auto;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** {@code ticket_triage} rows (V30): what auto mode knows about each ticket it picked up. State changes are conditional, like the launch queue's. */
@Repository
public class TicketTriageRepository {

	public static final String QUEUED = "queued";
	public static final String TRIAGING = "triaging";
	public static final String READY = "ready";
	public static final String NEEDS_INFO = "needs_info";
	public static final String REJECTED = "rejected";
	public static final String APPROVED = "approved";
	public static final String LAUNCHED = "launched";
	public static final String SKIPPED = "skipped";
	public static final String FAILED = "failed";

	public record Triage(String ticketRef, String linearId, String teamId, String title, String contentHash, String state, JsonNode verdict,
						 UUID routerSessionId, UUID launchId, String commentId, String note, BigDecimal costUsd, JsonNode runs,
						 Instant createdAt, Instant updatedAt, int actedRuns) {

		public Triage(String ticketRef, String linearId, String teamId, String title, String contentHash, String state, JsonNode verdict,
					  UUID routerSessionId, UUID launchId, String commentId, String note, BigDecimal costUsd, JsonNode runs, Instant createdAt,
					  Instant updatedAt) {
			this(ticketRef, linearId, teamId, title, contentHash, state, verdict, routerSessionId, launchId, commentId, note, costUsd, runs, createdAt,
					updatedAt, 0);
		}

		/** Verdicts of this ticket (router runs) so far. */
		public int runCount() {
			return runs == null || !runs.isArray() ? 0 : runs.size();
		}

		/** A verdict exists that auto mode has not yet acted on. */
		public boolean hasUnactedVerdict() {
			return runCount() > actedRuns;
		}
	}

	private final JdbcClient jdbc;
	private final ObjectMapper mapper;
	private final RowMapper<Triage> rowMapper = this::map;

	public TicketTriageRepository(JdbcClient jdbc, ObjectMapper mapper) {
		this.jdbc = jdbc;
		this.mapper = mapper;
	}

	public Optional<Triage> find(String ticketRef) {
		return jdbc.sql("SELECT * FROM ticket_triage WHERE ticket_ref = ?").param(ticketRef).query(rowMapper).optional();
	}

	public Optional<Triage> findByRouter(UUID routerSessionId) {
		return jdbc.sql("SELECT * FROM ticket_triage WHERE router_session_id = ?").param(routerSessionId).query(rowMapper).optional();
	}

	public List<Triage> all() {
		return jdbc.sql("SELECT * FROM ticket_triage ORDER BY updated_at DESC").query(rowMapper).list();
	}

	public List<Triage> inState(String state) {
		return jdbc.sql("SELECT * FROM ticket_triage WHERE state = ? ORDER BY created_at").param(state).query(rowMapper).list();
	}

	public int count(String state) {
		return jdbc.sql("SELECT count(*) FROM ticket_triage WHERE state = ?").param(state).query(Integer.class).single();
	}

	/** A ticket seen for the first time: queued for triage. */
	public void insertQueued(String ticketRef, String linearId, String teamId, String title, String contentHash) {
		jdbc.sql("""
						INSERT INTO ticket_triage (ticket_ref, linear_id, team_id, title, content_hash, state)
						VALUES (?, ?, ?, ?, ?, 'queued') ON CONFLICT (ticket_ref) DO NOTHING
						""")
				.params(ticketRef, linearId, teamId, title, contentHash).update();
	}

	/** The ticket changed since its last verdict: queue it again, remembering what it looks like now. The old verdict stays in {@code runs}. */
	public boolean requeue(String ticketRef, String title, String contentHash, String fromState) {
		return jdbc.sql("""
						UPDATE ticket_triage SET state = 'queued', title = ?, content_hash = ?, note = NULL, updated_at = now()
						WHERE ticket_ref = ? AND state = ?
						""")
				.params(title, contentHash, ticketRef, fromState).update() == 1;
	}

	/** {@code from → to}; false when the row was not in {@code from} (somebody else moved it). */
	public boolean transition(String ticketRef, String from, String to, String note) {
		return jdbc.sql("UPDATE ticket_triage SET state = ?, note = ?, updated_at = now() WHERE ticket_ref = ? AND state = ?")
				.params(to, note, ticketRef, from).update() == 1;
	}

	public void setRouter(String ticketRef, UUID routerSessionId) {
		jdbc.sql("UPDATE ticket_triage SET router_session_id = ?, updated_at = now() WHERE ticket_ref = ?").params(routerSessionId, ticketRef).update();
	}

	/** The router's verdict: stores it, appends it to the history and moves the row to {@code state} (ready / needs_info / rejected). */
	public boolean recordVerdict(String ticketRef, String state, JsonNode verdict, BigDecimal costUsd) {
		JsonNode current = find(ticketRef).map(Triage::runs).orElse(mapper.createArrayNode());
		ArrayNode runs = current instanceof ArrayNode a ? a.deepCopy() : mapper.createArrayNode();
		runs.addObject().put("at", Instant.now().toString()).put("state", state).set("verdict", verdict);
		return jdbc.sql("""
						UPDATE ticket_triage SET state = ?, verdict = ?::jsonb, runs = ?::jsonb, cost_usd = cost_usd + ?, note = NULL, updated_at = now()
						WHERE ticket_ref = ? AND state = 'triaging'
						""")
				.params(state, mapper.writeValueAsString(verdict), mapper.writeValueAsString(runs), costUsd == null ? BigDecimal.ZERO : costUsd,
						ticketRef).update() == 1;
	}

	public void addCost(String ticketRef, BigDecimal costUsd) {
		jdbc.sql("UPDATE ticket_triage SET cost_usd = cost_usd + ?, updated_at = now() WHERE ticket_ref = ?").params(costUsd, ticketRef).update();
	}

	/** The user asks for a fresh look (Re-triage, un-skip): any settled row goes back to the queue; the old verdicts stay in {@code runs}. */
	public boolean reset(String ticketRef) {
		return jdbc.sql("""
						UPDATE ticket_triage SET state = 'queued', note = NULL, updated_at = now()
						WHERE ticket_ref = ? AND state IN ('ready', 'needs_info', 'rejected', 'failed', 'skipped')
						""")
				.param(ticketRef).update() == 1;
	}

	/** "Skip forever": the poller leaves the ticket alone until the user asks for a fresh look. A router still running is not interrupted. */
	public boolean skip(String ticketRef) {
		return jdbc.sql("UPDATE ticket_triage SET state = 'skipped', note = NULL, updated_at = now() WHERE ticket_ref = ? AND state <> 'triaging'")
				.param(ticketRef).update() == 1;
	}

	/** The launch queued for this ticket, remembered on its row. */
	public void setLaunch(String ticketRef, UUID launchId) {
		jdbc.sql("UPDATE ticket_triage SET launch_id = ?, updated_at = now() WHERE ticket_ref = ?").params(launchId, ticketRef).update();
	}

	/** The questions comment auto mode posted (edited in place on a later verdict), with a note the board shows. */
	public void setComment(String ticketRef, String commentId, String note) {
		jdbc.sql("UPDATE ticket_triage SET comment_id = ?, note = ?, updated_at = now() WHERE ticket_ref = ?").params(commentId, note, ticketRef).update();
	}

	/** Auto mode is done with the verdicts up to {@code runs} (acted on, or deliberately left to a click). */
	public void markActed(String ticketRef, int runs) {
		jdbc.sql("UPDATE ticket_triage SET acted_runs = ? WHERE ticket_ref = ?").params(runs, ticketRef).update();
	}

	public void setNote(String ticketRef, String note) {
		jdbc.sql("UPDATE ticket_triage SET note = ?, updated_at = now() WHERE ticket_ref = ?").params(note, ticketRef).update();
	}

	public void delete(String ticketRef) {
		jdbc.sql("DELETE FROM ticket_triage WHERE ticket_ref = ?").param(ticketRef).update();
	}

	private Triage map(ResultSet rs, int i) throws SQLException {
		String verdict = rs.getString("verdict");
		return new Triage(rs.getString("ticket_ref"), rs.getString("linear_id"), rs.getString("team_id"), rs.getString("title"),
				rs.getString("content_hash"), rs.getString("state"), verdict == null ? null : mapper.readTree(verdict),
				rs.getObject("router_session_id", UUID.class), rs.getObject("launch_id", UUID.class), rs.getString("comment_id"),
				rs.getString("note"), rs.getBigDecimal("cost_usd"), mapper.readTree(rs.getString("runs")),
				rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant(), rs.getInt("acted_runs"));
	}
}
