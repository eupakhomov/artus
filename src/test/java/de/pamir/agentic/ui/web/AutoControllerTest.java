package de.pamir.agentic.ui.web;

import de.pamir.agentic.ui.integration.LinearApiClient.TriageTicket;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AutoControllerTest {

	private static TriageTicket ticket(String assignee) {
		return new TriageTicket("id", "TES-1", "t", "d", null, null, "Backlog", "backlog", "team", "TES", "P", assignee, List.of(), List.of());
	}

	@Test
	void onlyATicketAssignedToSomebodyElseIsFlaggedNotYourOwnOrAnUnassignedOne() {
		assertThat(AutoController.matched(ticket("me"), "me").assignedToOther()).isFalse();
		assertThat(AutoController.matched(ticket(null), "me").assignedToOther()).isFalse();
		assertThat(AutoController.matched(ticket("bob"), "me").assignedToOther()).isTrue();
	}
}
