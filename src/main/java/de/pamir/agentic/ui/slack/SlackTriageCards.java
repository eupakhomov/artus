package de.pamir.agentic.ui.slack;

import de.pamir.agentic.ui.auto.AutoActions;
import de.pamir.agentic.ui.auto.AutoConfig;
import de.pamir.agentic.ui.auto.AutoEvents;
import de.pamir.agentic.ui.auto.AutoModeService;
import de.pamir.agentic.ui.auto.AutoSettingsService;
import de.pamir.agentic.ui.auto.TicketTriageRepository;
import de.pamir.agentic.ui.auto.TicketTriageRepository.Triage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Phase 29: a card in the Slack channel for every triage verdict — with Start / Post questions / Start anyway / Skip buttons in
 * {@code approve} mode, information only in {@code shadow} and {@code auto} — and a thread reply for whatever is then done about the ticket.
 * Clicks arrive through {@link SlackInbound} (allowlisted users only) and run the same {@link AutoActions} as the board. The card is a
 * mirror: the board and Slack are both views of the same row, so a verdict acted on in one shows as settled in the other the next time it
 * is touched.
 */
@Component
@ConditionalOnProperty(prefix = "artus.slack", name = "enabled", havingValue = "true")
public class SlackTriageCards {

	private static final Logger log = LoggerFactory.getLogger(SlackTriageCards.class);

	private final SlackOutbox outbox;
	private final SlackProperties props;
	private final AutoSettingsService settings;
	private final TicketTriageRepository triage;
	private final AutoActions actions;
	private final AutoModeService auto;
	/** ticket → ts of its latest card, for thread replies (lost on restart: later replies then go to the channel). */
	private final Map<String, String> cards = new ConcurrentHashMap<>();

	public SlackTriageCards(SlackOutbox outbox, SlackProperties props, AutoSettingsService settings, TicketTriageRepository triage,
							AutoActions actions, AutoModeService auto) {
		this.outbox = outbox;
		this.props = props;
		this.settings = settings;
		this.triage = triage;
		this.actions = actions;
		this.auto = auto;
	}

	@EventListener
	void onVerdict(AutoEvents.VerdictRecorded event) {
		AutoConfig config = settings.current();
		if (!config.enabled() || props.channel().isBlank()) {
			return;
		}
		Triage row = triage.find(event.ticketRef()).orElse(null);
		if (row == null || row.verdict() == null) {
			return;
		}
		boolean critical = !buttonsFor(row, config.mode()).isEmpty();
		outbox.post(props.channel(), null, critical, () -> render(row, config.mode(), null)).thenAccept(ts -> {
			if (ts != null) {
				cards.put(row.ticketRef(), ts);
			}
		});
	}

	@EventListener
	void onActed(AutoEvents.TicketActed event) {
		if (props.channel().isBlank() || !settings.current().enabled()) {
			return;
		}
		String text = ":gear: *" + SlackBlocks.esc(event.ticketRef()) + "* — " + SlackBlocks.esc(event.text());
		outbox.post(props.channel(), cards.get(event.ticketRef()), false, () -> SlackBlocks.notice(event.ticketRef(), text));
	}

	/**
	 * A button click from an allowlisted user. Returns the one-line answer for the clicker; throws {@link IllegalStateException} with the
	 * reason when the action is not possible (the caller shows it privately).
	 */
	String handle(String user, String actionId, String ticketRef, String messageTs) {
		String ref = ticketRef.toUpperCase(Locale.ROOT);
		String done;
		switch (actionId) {
			case SlackBlocks.TRIAGE_START -> {
				actions.start(ref, false);
				done = "Start approved";
			}
			case SlackBlocks.TRIAGE_START_ANYWAY -> {
				actions.start(ref, true);
				done = "Started anyway";
			}
			case SlackBlocks.TRIAGE_QUESTIONS -> {
				actions.postQuestions(ref);
				done = "Questions posted";
			}
			case SlackBlocks.TRIAGE_SKIP -> {
				auto.skip(ref);
				done = "Skipped";
			}
			default -> throw new IllegalStateException("unknown action");
		}
		log.info("slack: {} on {} by {}", actionId, ref, user);
		if (messageTs != null && !messageTs.isBlank()) {
			cards.put(ref, messageTs);
			Triage row = triage.find(ref).orElse(null);
			if (row != null && row.verdict() != null) {
				String footer = done + " by <@" + user + ">";
				outbox.update("triage:" + ref, props.channel(), messageTs, () -> render(row, settings.current().mode(), footer));
			}
		}
		return done;
	}

	private SlackMessaging.SlackMessage render(Triage row, String mode, String settledFooter) {
		JsonNode v = row.verdict();
		List<String> dod = new ArrayList<>();
		v.path("dod").forEach(d -> dod.add(d.path("item").asText("")));
		List<String> questions = new ArrayList<>();
		v.path("questions").forEach(q -> questions.add(q.asText("")));
		List<String> buttons = settledFooter != null ? List.of() : buttonsFor(row, mode);
		String footer = settledFooter != null ? settledFooter
				: AutoConfig.AUTO.equals(mode) ? "auto mode acts on this by itself when the verdict is confident enough"
				: AutoConfig.SHADOW.equals(mode) ? "shadow mode — nothing is written to Linear and nothing is started" : null;
		return SlackBlocks.triageCard(new SlackBlocks.TriageCard(row.ticketRef(), row.title(), "https://linear.app/issue/" + row.ticketRef(), row.state(),
				v.path("confidence").asDouble(0), v.path("summary").asText(""), dod, questions, mode, buttons, footer));
	}

	/** What the board offers for this verdict, only while a person decides (approve mode). */
	static List<String> buttonsFor(Triage row, String mode) {
		if (!AutoConfig.APPROVE.equals(mode)) {
			return List.of();
		}
		return switch (row.state()) {
			case TicketTriageRepository.READY -> List.of("start", "skip");
			case TicketTriageRepository.NEEDS_INFO -> List.of("questions", "start_anyway", "skip");
			case TicketTriageRepository.REJECTED -> List.of("start_anyway", "skip");
			default -> List.of();
		};
	}
}
