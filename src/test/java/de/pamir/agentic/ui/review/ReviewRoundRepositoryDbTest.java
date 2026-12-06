package de.pamir.agentic.ui.review;

import de.pamir.agentic.ui.review.ReviewRoundRepository.Round;
import de.pamir.agentic.ui.session.SessionEntity;
import de.pamir.agentic.ui.session.SessionRepository;
import de.pamir.agentic.ui.session.SessionState;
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

/** V28 against a live Postgres: the new session columns and the review_round table round-trip (rolled back per test). */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Transactional
class ReviewRoundRepositoryDbTest {

	@Autowired
	private SessionRepository sessions;
	@Autowired
	private ReviewRoundRepository rounds;

	private final ObjectMapper mapper = new JsonMapper();

	private SessionEntity insert(UUID reviewOf, String reviewJson) {
		UUID id = UUID.randomUUID();
		SessionEntity.Builder b = SessionEntity.builder().id(id).name("t-" + id).provider("claude").repoPath("/repo")
				.branch("b-" + id).baseBranch("main").worktreePath("/wt/" + id)
				.skillSources(mapper.createArrayNode()).agentSources(mapper.createArrayNode()).state(SessionState.IDLE)
				.reviewOf(reviewOf);
		if (reviewJson != null) {
			b.reviewConfig(mapper.readTree(reviewJson));
		}
		SessionEntity e = b.build();
		sessions.insert(e);
		return e;
	}

	@Test
	void sessionReviewColumnsRoundTripAndReviewersAreFoundAndExcludedFromHistory() {
		SessionEntity dev = insert(null, "{\"self\":{\"enabled\":true}}");
		SessionEntity reviewer = insert(dev.id(), null);

		assertThat(sessions.get(dev.id()).reviewConfig().path("self").path("enabled").asBoolean()).isTrue();
		assertThat(sessions.get(reviewer.id()).reviewOf()).isEqualTo(dev.id());
		assertThat(sessions.findReviewersOf(dev.id())).extracting(SessionEntity::id).containsExactly(reviewer.id());

		sessions.updateReviewState(dev.id(), "self_queued");
		assertThat(sessions.get(dev.id()).reviewState()).isEqualTo("self_queued");
		assertThat(sessions.findByReviewState(List.of("self_queued"))).extracting(SessionEntity::id).contains(dev.id());

		sessions.markClosed(reviewer.id());
		assertThat(sessions.findRecentlyClosed(50)).extracting(SessionEntity::id).doesNotContain(reviewer.id());

		sessions.updateReviewConfig(dev.id(), null);
		assertThat(sessions.get(dev.id()).reviewConfig()).isNull();
	}

	@Test
	void aRoundLivesThroughQueuedReviewingCompletedHeldReleasedAndAnswered() {
		SessionEntity dev = insert(null, "{\"self\":{\"enabled\":true}}");
		SessionEntity reviewer = insert(dev.id(), null);
		assertThat(rounds.anyRound(dev.id())).isFalse();

		Round r = rounds.insert(dev.id(), "A", 1, "abc1234", mapper.readTree("[{\"service\":\"x\"}]"), "look at X");
		assertThat(r.state()).isEqualTo("queued");
		assertThat(rounds.anyRound(dev.id())).isTrue();
		assertThat(rounds.latest(dev.id(), "A")).get().extracting(Round::id).isEqualTo(r.id());

		rounds.markReviewing(r.id(), reviewer.id());
		assertThat(rounds.findReviewing(reviewer.id())).get().extracting(Round::round).isEqualTo(1);

		rounds.complete(r.id(), "changes_requested", "bad", mapper.readTree("[{\"id\":\"R1-1\"}]"));
		assertThat(rounds.findReviewing(reviewer.id())).isEmpty();
		assertThat(rounds.get(r.id()).findings().get(0).path("id").asText()).isEqualTo("R1-1");

		rounds.hold(r.id(), mapper.readTree("[{\"id\":\"R1-1\"}]"));
		assertThat(rounds.get(r.id()).state()).isEqualTo("held");
		rounds.release(r.id(), mapper.readTree("[]"));
		assertThat(rounds.get(r.id()).state()).isEqualTo("completed");
		assertThat(rounds.get(r.id()).heldFindings()).isNull();

		rounds.setAnswer(r.id(), "declined R1-1: intended");
		assertThat(rounds.get(r.id()).answer()).isEqualTo("declined R1-1: intended");
		assertThat(rounds.find(dev.id(), "A", 1)).isPresent();
		assertThat(rounds.list(dev.id())).hasSize(1);
	}

	@Test
	void archivingALoopMovesItsRoundsToNumberedStagesAndFreesTheRoundNumbers() {
		SessionEntity dev = insert(null, "{\"self\":{\"enabled\":true}}");
		rounds.insert(dev.id(), "A", 1, "a1", null, null);
		rounds.insertWaiting(dev.id(), 1, "b1", java.time.Instant.now());
		rounds.insert(dev.id(), "K:lib", 1, "k1", null, null); // an aggregate's contract stage is never archived

		rounds.archiveLoop(dev.id());
		assertThat(rounds.list(dev.id())).extracting(Round::stage).containsExactlyInAnyOrder("A~1", "B~1", "K:lib");
		assertThat(rounds.latest(dev.id(), "A")).isEmpty();
		assertThat(rounds.latestAny(dev.id()).map(Round::stage)).contains("K:lib"); // archived rounds are not "the current loop"

		rounds.insert(dev.id(), "A", 1, "a2", null, null); // round 1 again: no unique-key clash
		rounds.archiveLoop(dev.id());
		assertThat(rounds.list(dev.id())).extracting(Round::stage).containsExactlyInAnyOrder("A~1", "B~1", "A~2", "K:lib");
	}

	@Test
	void aFailedRoundIsRequeuedAsTheSameRoundAndOnlyWhileItIsFailed() {
		SessionEntity dev = insert(null, "{\"self\":{\"enabled\":true}}");
		SessionEntity reviewer = insert(dev.id(), null);
		Round r = rounds.insert(dev.id(), "A", 1, "a1", null, null);
		rounds.markReviewing(r.id(), reviewer.id());
		assertThat(rounds.requeue(r.id())).isFalse(); // not failed: untouched

		rounds.finish(r.id(), ReviewRoundRepository.FAILED);
		assertThat(rounds.requeue(r.id())).isTrue();
		Round again = rounds.get(r.id());
		assertThat(again.state()).isEqualTo(ReviewRoundRepository.QUEUED);
		assertThat(again.round()).isEqualTo(1);
		assertThat(again.reviewerSessionId()).isNull();
		assertThat(again.completedAt()).isNull();
	}
}
