package de.pamir.agentic.ui.slack;

import de.pamir.agentic.ui.auto.AutoActions;
import de.pamir.agentic.ui.auto.AutoConfig;
import de.pamir.agentic.ui.auto.AutoEvents;
import de.pamir.agentic.ui.auto.AutoModeService;
import de.pamir.agentic.ui.auto.AutoSettingsService;
import de.pamir.agentic.ui.auto.TicketTriageRepository;
import de.pamir.agentic.ui.auto.TicketTriageRepository.Triage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Phase 29: the Slack verdict cards — what they offer per mode, and that a click does what the board button does. */
class SlackTriageCardsTest {

	private final JsonMapper mapper = new JsonMapper();
	private SlackOutbox outbox;
	private AutoSettingsService settings;
	private TicketTriageRepository triage;
	private AutoActions actions;
	private AutoModeService auto;
	private SlackTriageCards cards;

	@BeforeEach
	void setUp() {
		outbox = mock(SlackOutbox.class);
		settings = mock(AutoSettingsService.class);
		triage = mock(TicketTriageRepository.class);
		actions = mock(AutoActions.class);
		auto = mock(AutoModeService.class);
		SlackProperties props = new SlackProperties(true, "xoxb", "xapp", "C1", List.of("U1"), false, "", false);
		cards = new SlackTriageCards(outbox, props, settings, triage, actions, auto);
	}

	private void mode(String mode) {
		AutoConfig d = AutoConfig.defaults();
		when(settings.current()).thenReturn(new AutoConfig(mode, d.filters(), 10, d.rubric(), 0.75, d.router(), d.session(), d.linear(), d.limits()));
	}

	private Triage row(String state) {
		JsonNode verdict = mapper.readTree("{\"verdict\":\"" + state + "\",\"summary\":\"Looks <fine> & small\",\"confidence\":0.9,"
				+ "\"dod\":[{\"item\":\"count is posted\",\"check\":\"c\"}],\"questions\":[\"which service?\"]}");
		return new Triage("TES-4", "id", "t", "Verify claims", "h", state, verdict, null, null, null, null, BigDecimal.ZERO, mapper.createArrayNode(),
				Instant.now(), Instant.now());
	}

	@Test
	void buttonsExistOnlyWhileAPersonDecides() {
		assertThat(SlackTriageCards.buttonsFor(row("ready"), "approve")).containsExactly("start", "skip");
		assertThat(SlackTriageCards.buttonsFor(row("needs_info"), "approve")).containsExactly("questions", "start_anyway", "skip");
		assertThat(SlackTriageCards.buttonsFor(row("rejected"), "approve")).containsExactly("start_anyway", "skip");
		assertThat(SlackTriageCards.buttonsFor(row("ready"), "shadow")).isEmpty();
		assertThat(SlackTriageCards.buttonsFor(row("ready"), "auto")).isEmpty();
	}

	@Test
	void theCardEscapesRouterTextAndCarriesTheTicketInItsButtons() {
		SlackMessaging.SlackMessage m = SlackBlocks.triageCard(new SlackBlocks.TriageCard("TES-4", "T <x>", "https://linear.app/issue/TES-4", "ready", 0.9,
				"Looks <fine> & small", List.of("count is posted"), List.of(), "approve", List.of("start", "skip"), null));

		String json = m.blocks().toString();
		assertThat(json).contains("&lt;fine&gt; &amp; small").doesNotContain("<fine>");
		assertThat(json).contains("\"block_id\":\"triage:TES-4\"").contains("auto_start").contains("auto_skip").contains("\"value\":\"TES-4\"");
		assertThat(json).contains("count is posted");
	}

	@Test
	void aVerdictPostsACardToTheChannelAndOnlyWhenAutoModeIsOn() {
		when(triage.find("TES-4")).thenReturn(Optional.of(row("ready")));
		when(outbox.post(any(), any(), anyBoolean(), any())).thenReturn(CompletableFuture.completedFuture("111.1"));

		mode("off");
		cards.onVerdict(new AutoEvents.VerdictRecorded("TES-4"));
		verify(outbox, never()).post(any(), any(), anyBoolean(), any());

		mode("approve");
		cards.onVerdict(new AutoEvents.VerdictRecorded("TES-4"));
		verify(outbox).post(eq("C1"), eq(null), eq(true), any()); // buttons = somebody is waiting: a critical post

		cards.onActed(new AutoEvents.TicketActed("TES-4", "start approved"));
		verify(outbox).post(eq("C1"), eq("111.1"), eq(false), any()); // the follow-up goes into the card's thread
	}

	@Test
	void aClickRunsTheSameActionAsTheBoardAndSettlesTheCard() {
		mode("approve");
		when(triage.find("TES-4")).thenReturn(Optional.of(row("ready")));

		String answer = cards.handle("U1", SlackBlocks.TRIAGE_START, "tes-4", "222.2");

		assertThat(answer).isEqualTo("Start approved");
		verify(actions).start("TES-4", false);
		verify(outbox).update(eq("triage:TES-4"), eq("C1"), eq("222.2"), any(Supplier.class));

		cards.handle("U1", SlackBlocks.TRIAGE_START_ANYWAY, "TES-4", "222.2");
		verify(actions).start("TES-4", true);
		cards.handle("U1", SlackBlocks.TRIAGE_QUESTIONS, "TES-4", "222.2");
		verify(actions).postQuestions("TES-4");
		cards.handle("U1", SlackBlocks.TRIAGE_SKIP, "TES-4", "");
		verify(auto).skip("TES-4");
	}

	@Test
	void aRefusedActionReachesTheClickerAndLeavesTheCardAlone() {
		mode("approve");
		org.mockito.Mockito.doThrow(new IllegalStateException("the ticket changed meanwhile — look at it again")).when(actions).start("TES-4", false);

		assertThatThrownBy(() -> cards.handle("U1", SlackBlocks.TRIAGE_START, "TES-4", "222.2")).hasMessageContaining("changed meanwhile");
		verify(outbox, never()).update(any(), any(), any(), any());
	}
}
