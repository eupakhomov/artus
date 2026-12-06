package de.pamir.agentic.ui.review;

import de.pamir.agentic.ui.review.ReviewRoundRepository.Round;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class ReviewWaitTest {

	private final ObjectMapper mapper = new ObjectMapper();

	private Round round(int n, String state, boolean findings) {
		var f = mapper.createArrayNode();
		if (findings) {
			f.addObject().put("id", "gh-1");
		}
		return new Round(UUID.randomUUID(), UUID.randomUUID(), "B", n, state, "sha", null, null, null, f, null, null, null, null, Instant.now(), null);
	}

	@Test
	void aFinishedBotAndRunningCiReadsAsHalfDone() {
		assertThat(ReviewWait.describe(List.of(round(1, "completed", false)), true, true, "PENDING")).isEqualTo("bot: done (found nothing) · CI: running");
		assertThat(ReviewWait.describe(List.of(round(1, "completed", true)), true, true, null)).isEqualTo("bot: done · CI: running");
	}

	@Test
	void aWaitingBotRoundAndTheCiOutcomesAreNamed() {
		assertThat(ReviewWait.describe(List.of(round(2, "waiting", false)), true, true, "SUCCESS")).isEqualTo("bot: waiting for round 2 · CI: passed");
		assertThat(ReviewWait.describe(List.of(), true, true, "FAILURE")).isEqualTo("bot: not started · CI: failing");
	}

	@Test
	void partsThatAreNotInTheLoopAreLeftOut() {
		assertThat(ReviewWait.describe(List.of(), false, true, "PENDING")).isEqualTo("CI: running");
		assertThat(ReviewWait.describe(List.of(round(1, "completed", false)), true, false, "PENDING")).isEqualTo("bot: done (found nothing)");
		assertThat(ReviewWait.describe(List.of(), false, false, null)).isNull();
	}
}
