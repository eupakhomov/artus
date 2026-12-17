package de.pamir.agentic.ui.auto;

import de.pamir.agentic.ui.auto.TicketTriageRepository.Triage;
import de.pamir.agentic.ui.auto.TriageDecisions.Action;
import de.pamir.agentic.ui.integration.LinearApiClient.TriageComment;
import de.pamir.agentic.ui.integration.LinearApiClient.TriageTicket;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TriageDecisionsTest {

	private static final String ME = "user-me";

	private static TriageTicket ticket(String description, String assignee, List<TriageComment> comments, String updatedAt) {
		return new TriageTicket("id-1", "PAY-1", "Title", description, "https://linear.app/x/issue/PAY-1/t", updatedAt, "Todo", "unstarted",
				"team-1", "PAY", "Checkout", assignee, List.of("artus"), comments);
	}

	private static Triage row(String state, TriageTicket t) {
		return new Triage("PAY-1", "id-1", "team-1", "Title", TriageDecisions.contentHash(t, ME), state, null, null, null, null, null,
				BigDecimal.ZERO, null, Instant.now(), Instant.now());
	}

	private static TriageComment comment(String author, String body) {
		return new TriageComment("c-" + body.hashCode(), author, author, "2026-12-15T10:00:00Z", body);
	}

	@Test
	void aNewTicketIsQueuedUnlessItIsSomebodyElsesOrAlreadyHasASession() {
		TriageTicket t = ticket("desc", null, List.of(), "2026-12-15T10:00:00Z");
		assertThat(TriageDecisions.decide(null, t, ME, false)).isEqualTo(Action.QUEUE);
		assertThat(TriageDecisions.decide(null, ticket("desc", ME, List.of(), "x"), ME, false)).isEqualTo(Action.QUEUE);
		assertThat(TriageDecisions.decide(null, ticket("desc", "someone-else", List.of(), "x"), ME, false)).isEqualTo(Action.IGNORE);
		assertThat(TriageDecisions.decide(null, t, ME, true)).isEqualTo(Action.IGNORE);
	}

	@Test
	void aChangedDescriptionOrSomeoneElsesCommentRequeuesButPriorityAndOurOwnCommentDoNot() {
		TriageTicket before = ticket("desc", null, List.of(), "2026-12-15T10:00:00Z");
		Triage needsInfo = row(TicketTriageRepository.NEEDS_INFO, before);

		// only updatedAt moved (our label write, a priority edit): same content
		assertThat(TriageDecisions.decide(needsInfo, ticket("desc", null, List.of(), "2026-12-15T11:00:00Z"), ME, false)).isEqualTo(Action.IGNORE);
		// our own question comment is not an answer
		assertThat(TriageDecisions.decide(needsInfo, ticket("desc", null, List.of(comment(ME, "What is X?")), "x"), ME, false)).isEqualTo(Action.IGNORE);
		// somebody answered, or the description changed
		assertThat(TriageDecisions.decide(needsInfo, ticket("desc", null, List.of(comment("bob", "X is Y")), "x"), ME, false)).isEqualTo(Action.REQUEUE);
		assertThat(TriageDecisions.decide(needsInfo, ticket("desc, more", null, List.of(), "x"), ME, false)).isEqualTo(Action.REQUEUE);
	}

	@Test
	void onlyAVerdictThatCanGoStaleIsRequeued() {
		TriageTicket before = ticket("desc", null, List.of(), "x");
		TriageTicket after = ticket("changed", null, List.of(), "x");
		for (String state : List.of(TicketTriageRepository.NEEDS_INFO, TicketTriageRepository.REJECTED, TicketTriageRepository.FAILED,
				TicketTriageRepository.READY)) {
			assertThat(TriageDecisions.decide(row(state, before), after, ME, false)).as(state).isEqualTo(Action.REQUEUE);
		}
		for (String state : List.of(TicketTriageRepository.QUEUED, TicketTriageRepository.TRIAGING, TicketTriageRepository.APPROVED,
				TicketTriageRepository.LAUNCHED, TicketTriageRepository.SKIPPED)) {
			assertThat(TriageDecisions.decide(row(state, before), after, ME, false)).as(state).isEqualTo(Action.IGNORE);
		}
	}
}
