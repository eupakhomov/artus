package de.pamir.agentic.ui.auto;

import de.pamir.agentic.ui.auto.TicketTriageRepository.Triage;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link TicketTriageRepository} against a live Postgres (V30): the conditional updates the poller and the router rely on, and the
 * JSONB history that mocks cannot check. Each test rolls back, so nothing persists.
 */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Transactional
class TicketTriageRepositoryDbTest {

	@Autowired
	private TicketTriageRepository repo;

	private final ObjectMapper mapper = new JsonMapper();

	private String ref() {
		return "TST-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
	}

	@Test
	void aTicketIsQueuedOnceAndTheFirstContentWins() {
		String ref = ref();
		repo.insertQueued(ref, "lin-1", "team-1", "Title", "hash-1");
		repo.insertQueued(ref, "lin-1", "team-1", "Other title", "hash-2"); // a second poll must not overwrite

		Triage t = repo.find(ref).orElseThrow();
		assertThat(t.state()).isEqualTo("queued");
		assertThat(t.title()).isEqualTo("Title");
		assertThat(t.contentHash()).isEqualTo("hash-1");
		assertThat(t.costUsd()).isEqualByComparingTo("0");
		assertThat(t.runs()).isEmpty();
	}

	@Test
	void aVerdictIsRecordedOnlyFromTriagingAndKeepsTheHistory() {
		String ref = ref();
		UUID router = UUID.randomUUID();
		repo.insertQueued(ref, "lin-1", "team-1", "T", "h");
		repo.setRouter(ref, router);
		assertThat(repo.recordVerdict(ref, "ready", mapper.readTree("{\"verdict\":\"ready\"}"), new BigDecimal("0.5"))).isFalse(); // still queued

		assertThat(repo.transition(ref, "queued", "triaging", null)).isTrue();
		assertThat(repo.transition(ref, "queued", "triaging", null)).isFalse(); // somebody else already moved it
		assertThat(repo.recordVerdict(ref, "needs_info", mapper.readTree("{\"verdict\":\"needs_info\",\"questions\":[\"why?\"]}"), new BigDecimal("0.5"))).isTrue();
		assertThat(repo.recordVerdict(ref, "ready", mapper.readTree("{\"verdict\":\"ready\"}"), new BigDecimal("0.5"))).isFalse(); // already settled

		Triage t = repo.find(ref).orElseThrow();
		assertThat(t.state()).isEqualTo("needs_info");
		assertThat(t.verdict().path("questions").get(0).asText()).isEqualTo("why?");
		assertThat(t.costUsd()).isEqualByComparingTo("0.5");
		assertThat(repo.findByRouter(router)).isPresent();

		// the ticket changed: queued again, and a second verdict is appended to the history, cost adds up
		assertThat(repo.requeue(ref, "T2", "h2", "needs_info")).isTrue();
		assertThat(repo.requeue(ref, "T2", "h2", "needs_info")).isFalse(); // no longer needs_info
		repo.transition(ref, "queued", "triaging", null);
		repo.recordVerdict(ref, "ready", mapper.readTree("{\"verdict\":\"ready\"}"), new BigDecimal("0.25"));
		Triage again = repo.find(ref).orElseThrow();
		assertThat(again.state()).isEqualTo("ready");
		assertThat(again.contentHash()).isEqualTo("h2");
		assertThat(again.costUsd()).isEqualByComparingTo("0.75");
		assertThat(again.runs()).hasSize(2);
		assertThat(again.runs().get(0).path("state").asText()).isEqualTo("needs_info");
	}

	@Test
	void retriageAndSkipOnlyTouchSettledRows() {
		String ref = ref();
		repo.insertQueued(ref, "lin-1", "team-1", "T", "h");
		repo.transition(ref, "queued", "triaging", null);
		assertThat(repo.skip(ref)).isFalse();  // a router is running
		assertThat(repo.reset(ref)).isFalse();

		repo.transition(ref, "triaging", "failed", "boom");
		assertThat(repo.skip(ref)).isTrue();
		assertThat(repo.find(ref).orElseThrow().state()).isEqualTo("skipped");
		assertThat(repo.reset(ref)).isTrue();
		assertThat(repo.find(ref).orElseThrow().state()).isEqualTo("queued");
		assertThat(repo.reset(ref)).isFalse(); // queued is not "settled"
	}
}
