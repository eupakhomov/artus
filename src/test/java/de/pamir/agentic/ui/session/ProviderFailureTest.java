package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.journal.EventJournal.JournalEvent;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class ProviderFailureTest {

	private final ObjectMapper mapper = new ObjectMapper();

	private Optional<JournalEvent> turn(long seq, String stopReason) {
		return Optional.of(new JournalEvent(seq, Instant.now(), "turn_complete", mapper.createObjectNode().put("stopReason", stopReason)));
	}

	private Optional<JournalEvent> error(long seq, String message) {
		return Optional.of(new JournalEvent(seq, Instant.now(), "error", mapper.createObjectNode().put("message", message)));
	}

	@Test
	void aCodexSpendCapIsUnwrappedFromItsJsonEnvelope() {
		var out = ProviderFailure.describe(turn(14, "failed: You hit your spend cap"),
				error(13, "{\"error\":{\"message\":\"You hit your spend cap set by the owner. Ask an owner to raise it.\",\"codexErrorInfo\":\"usageLimitExceeded\"}}"));

		assertThat(out).contains("You hit your spend cap set by the owner. Ask an owner to raise it.");
	}

	@Test
	void withoutAnErrorEventTheStopReasonCarriesTheMessage() {
		assertThat(ProviderFailure.describe(turn(5, "failed: 401 unauthorized"), Optional.empty())).contains("401 unauthorized");
		assertThat(ProviderFailure.describe(turn(5, "error_during_execution"), Optional.empty())).contains("error_during_execution");
	}

	@Test
	void anOrdinaryFinishIsNotAProviderFailure() {
		assertThat(ProviderFailure.describe(turn(5, "success"), error(4, "old unrelated error"))).isEmpty();
		assertThat(ProviderFailure.describe(turn(5, "completed"), Optional.empty())).isEmpty();
		assertThat(ProviderFailure.describe(Optional.empty(), Optional.empty())).isEmpty();
	}

	@Test
	void anErrorFromALaterTurnIsNotAttributedToAnEarlierOne() {
		assertThat(ProviderFailure.describe(turn(5, "failed: boom"), error(9, "later error"))).contains("boom");
	}

	@Test
	void aLongMessageIsCappedToOneLine() {
		var out = ProviderFailure.describe(turn(5, "failed"), error(4, "x\n".repeat(400))).orElseThrow();

		assertThat(out).hasSizeLessThanOrEqualTo(300).doesNotContain("\n");
	}
}
