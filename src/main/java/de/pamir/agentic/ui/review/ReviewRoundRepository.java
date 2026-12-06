package de.pamir.agentic.ui.review;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** {@code review_round} rows (V28): one per review round of a loop; the loop's lifecycle lives in {@code ReviewLoopService}. */
@Repository
public class ReviewRoundRepository {

	public static final String STAGE_SELF = "A";
	/** Stage B: a PR-bot round (it may also carry CI failures). */
	public static final String STAGE_BOT = "B";
	/** Stage B: a CI-only round — failing checks went back to the developer without a bot round. */
	public static final String STAGE_CI = "C";
	public static final String WAITING = "waiting";
	public static final String TIMEOUT = "timeout";
	public static final String QUEUED = "queued";
	public static final String REVIEWING = "reviewing";
	public static final String COMPLETED = "completed";
	public static final String FAILED = "failed";
	public static final String HELD = "held";
	public static final String STOPPED = "stopped";

	public record Round(UUID id, UUID sessionId, String stage, int round, String state, String headSha,
						UUID reviewerSessionId, String verdict, String summary, JsonNode findings, JsonNode heldFindings,
						JsonNode snapshots, String notes, String answer, Instant startedAt, Instant completedAt) {
	}

	private final JdbcClient jdbc;
	private final ObjectMapper mapper;
	private final RowMapper<Round> rowMapper = this::map;

	public ReviewRoundRepository(JdbcClient jdbc, ObjectMapper mapper) {
		this.jdbc = jdbc;
		this.mapper = mapper;
	}

	/** True once any round exists for the session — from then on its {@code review} block is frozen. */
	public boolean anyRound(UUID sessionId) {
		return jdbc.sql("SELECT EXISTS (SELECT 1 FROM review_round WHERE session_id = ?)")
				.param(sessionId).query(Boolean.class).single();
	}

	public Round insert(UUID sessionId, String stage, int round, String headSha, JsonNode snapshots, String notes) {
		UUID id = UUID.randomUUID();
		jdbc.sql("""
						INSERT INTO review_round (id, session_id, stage, round, state, head_sha, snapshots, notes)
						VALUES (?, ?, ?, ?, 'queued', ?, ?::jsonb, ?)
						""")
				.params(id, sessionId, stage, round, headSha, json(snapshots), notes).update();
		return get(id);
	}

	/** A stage B round that waits for the bot; {@code startedAt} is when the bot was triggered (round 1: the PR's creation). */
	public Round insertWaiting(UUID sessionId, int round, String headSha, Instant startedAt) {
		UUID id = UUID.randomUUID();
		jdbc.sql("INSERT INTO review_round (id, session_id, stage, round, state, head_sha, started_at) VALUES (?, ?, 'B', ?, 'waiting', ?, ?)")
				.params(id, sessionId, round, headSha, java.sql.Timestamp.from(startedAt)).update();
		return get(id);
	}

	/** A round that is finished on arrival (a CI-only delivery). */
	public Round insertCompleted(UUID sessionId, String stage, int round, String headSha, JsonNode findings, String summary) {
		UUID id = UUID.randomUUID();
		jdbc.sql("INSERT INTO review_round (id, session_id, stage, round, state, head_sha, findings, summary, completed_at) "
				+ "VALUES (?, ?, ?, ?, 'completed', ?, ?::jsonb, ?, now())")
				.params(id, sessionId, stage, round, headSha, json(findings), summary).update();
		return get(id);
	}

	/** Separates an archived stage from its loop number: round {@code 2} of an earlier loop's stage {@code A} is stage {@code A~1}. */
	public static final String ARCHIVE_MARK = "~";

	/** Stages of a single-session loop (and a 7.4 parent's integration review) that start over when the loop does. */
	static final List<String> LOOP_STAGES = List.of(STAGE_SELF, STAGE_BOT, STAGE_CI, "I");

	/**
	 * A finished loop is started again: its rounds move to an archived stage ({@code A} → {@code A~1}, then {@code A~2} …) so the new
	 * loop's caps, "nothing new = declined" and round numbers start fresh, while the history stays readable.
	 */
	public void archiveLoop(UUID sessionId) {
		int generation = jdbc.sql("SELECT count(DISTINCT split_part(stage, '" + ARCHIVE_MARK + "', 2)) FROM review_round "
						+ "WHERE session_id = ? AND stage LIKE '%" + ARCHIVE_MARK + "%'")
				.param(sessionId).query(Integer.class).single() + 1;
		jdbc.sql("UPDATE review_round SET stage = stage || ? WHERE session_id = ? AND stage = ANY(?::text[])")
				.params(ARCHIVE_MARK + generation, sessionId, (Object) LOOP_STAGES.toArray(String[]::new)).update();
	}

	/** True for a round of an earlier, archived loop. */
	public static boolean archived(String stage) {
		return stage != null && stage.contains(ARCHIVE_MARK);
	}

	public List<Round> listStage(UUID sessionId, String stage) {
		return jdbc.sql("SELECT * FROM review_round WHERE session_id = ? AND stage = ? ORDER BY round")
				.params(sessionId, stage).query(rowMapper).list();
	}

	public Optional<Round> findHeld(UUID sessionId) {
		return jdbc.sql("SELECT * FROM review_round WHERE session_id = ? AND state = 'held' ORDER BY started_at DESC LIMIT 1")
				.param(sessionId).query(rowMapper).optional();
	}

	/** Stage B round finished: findings (possibly empty) collected. */
	public void completeBot(UUID id, JsonNode findings, String summary) {
		jdbc.sql("UPDATE review_round SET state = 'completed', findings = ?::jsonb, summary = ?, completed_at = now() WHERE id = ?")
				.params(json(findings), summary, id).update();
	}

	/** "Retry" after a timeout: the bot was triggered again, the clock starts over. */
	public void restart(UUID id, Instant startedAt) {
		jdbc.sql("UPDATE review_round SET state = 'waiting', started_at = ?, completed_at = NULL WHERE id = ?")
				.params(java.sql.Timestamp.from(startedAt), id).update();
	}

	public Round get(UUID id) {
		return jdbc.sql("SELECT * FROM review_round WHERE id = ?").param(id).query(rowMapper).single();
	}

	public List<Round> list(UUID sessionId) {
		return jdbc.sql("SELECT * FROM review_round WHERE session_id = ? ORDER BY stage, round")
				.param(sessionId).query(rowMapper).list();
	}

	public Optional<Round> latest(UUID sessionId, String stage) {
		return jdbc.sql("SELECT * FROM review_round WHERE session_id = ? AND stage = ? ORDER BY round DESC LIMIT 1")
				.params(sessionId, stage).query(rowMapper).optional();
	}

	/** The newest round of any stage of the current loop (a coordinator has stage A, integration and contract rounds side by side). */
	public Optional<Round> latestAny(UUID sessionId) {
		return jdbc.sql("SELECT * FROM review_round WHERE session_id = ? AND stage NOT LIKE '%" + ARCHIVE_MARK + "%' "
						+ "ORDER BY started_at DESC, round DESC LIMIT 1")
				.param(sessionId).query(rowMapper).optional();
	}

	public Optional<Round> find(UUID sessionId, String stage, int round) {
		return jdbc.sql("SELECT * FROM review_round WHERE session_id = ? AND stage = ? AND round = ?")
				.params(sessionId, stage, round).query(rowMapper).optional();
	}

	/** The round a reviewer session is currently asked to report on. */
	public Optional<Round> findReviewing(UUID reviewerSessionId) {
		return jdbc.sql("SELECT * FROM review_round WHERE reviewer_session_id = ? AND state = 'reviewing' "
				+ "ORDER BY round DESC LIMIT 1").param(reviewerSessionId).query(rowMapper).optional();
	}

	/** Any round of this reviewer, newest first (to tell "reported" from "never asked"). */
	public Optional<Round> findLatestOfReviewer(UUID reviewerSessionId) {
		return jdbc.sql("SELECT * FROM review_round WHERE reviewer_session_id = ? ORDER BY round DESC LIMIT 1")
				.param(reviewerSessionId).query(rowMapper).optional();
	}

	public void markReviewing(UUID id, UUID reviewerSessionId) {
		jdbc.sql("UPDATE review_round SET state = 'reviewing', reviewer_session_id = ? WHERE id = ?")
				.params(reviewerSessionId, id).update();
	}

	public void complete(UUID id, String verdict, String summary, JsonNode findings) {
		jdbc.sql("UPDATE review_round SET state = 'completed', verdict = ?, summary = ?, findings = ?::jsonb, "
				+ "completed_at = now() WHERE id = ?").params(verdict, summary, json(findings), id).update();
	}

	/** pauseBeforeFix: the findings wait for the user's release. */
	public void hold(UUID id, JsonNode held) {
		jdbc.sql("UPDATE review_round SET state = 'held', held_findings = ?::jsonb WHERE id = ?")
				.params(json(held), id).update();
	}

	public void release(UUID id, JsonNode delivered) {
		jdbc.sql("UPDATE review_round SET state = 'completed', findings = ?::jsonb, held_findings = NULL WHERE id = ?")
				.params(json(delivered), id).update();
	}

	/** The developer's answer to this round's findings (the notes of the request that ended the stage). */
	public void setAnswer(UUID id, String answer) {
		jdbc.sql("UPDATE review_round SET answer = ? WHERE id = ?").params(answer, id).update();
	}

	/**
	 * Continue after a failed reviewer round: the same row goes back to the queue (same commit, same round number), so a failure neither
	 * counts toward the cap nor turns "the same commit" into "declined everything". False when the round is no longer failed.
	 */
	public boolean requeue(UUID id) {
		return jdbc.sql("UPDATE review_round SET state = 'queued', reviewer_session_id = NULL, completed_at = NULL WHERE id = ? AND state = 'failed'")
				.param(id).update() == 1;
	}

	/** Why a round failed (shown in the review panel and on the ticket board); the summary of a failed round is otherwise empty. */
	public void setSummary(UUID id, String summary) {
		jdbc.sql("UPDATE review_round SET summary = ? WHERE id = ?").params(summary, id).update();
	}

	public void finish(UUID id, String state) {
		jdbc.sql("UPDATE review_round SET state = ?, completed_at = now() WHERE id = ?").params(state, id).update();
	}

	private String json(JsonNode node) {
		return node == null || node.isNull() ? null : mapper.writeValueAsString(node);
	}

	private JsonNode node(String raw) {
		return raw == null ? null : mapper.readTree(raw);
	}

	private Round map(ResultSet rs, int row) throws SQLException {
		return new Round(rs.getObject("id", UUID.class), rs.getObject("session_id", UUID.class), rs.getString("stage"),
				rs.getInt("round"), rs.getString("state"), rs.getString("head_sha"),
				rs.getObject("reviewer_session_id", UUID.class), rs.getString("verdict"), rs.getString("summary"),
				node(rs.getString("findings")), node(rs.getString("held_findings")), node(rs.getString("snapshots")),
				rs.getString("notes"), rs.getString("answer"), rs.getTimestamp("started_at").toInstant(),
				rs.getTimestamp("completed_at") == null ? null : rs.getTimestamp("completed_at").toInstant());
	}
}
