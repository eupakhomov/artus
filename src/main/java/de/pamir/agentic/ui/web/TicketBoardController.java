package de.pamir.agentic.ui.web;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import de.pamir.agentic.ui.integration.TicketImportService;
import de.pamir.agentic.ui.integration.TicketLaunchRepository.Launch;
import de.pamir.agentic.ui.integration.TicketLaunchService;
import de.pamir.agentic.ui.journal.EventJournal;
import de.pamir.agentic.ui.session.SessionEntity;
import de.pamir.agentic.ui.session.SessionRepository;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import de.pamir.agentic.ui.review.ReviewConfig;
import de.pamir.agentic.ui.review.ReviewRoundRepository;
import de.pamir.agentic.ui.review.ReviewWait;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/** Phase 28 track T: the ticket board — my assigned Linear tickets joined with their sessions, and the batch launch queue. */
@RestController
@RequestMapping("/api/tickets")
public class TicketBoardController {

	/** One session started for a ticket, as the board's row shows it. */
	public record SessionCell(UUID id, String name, String sessionType, String state, String reviewState, String prUrl, String prCheckStatus,
							  BigDecimal costUsd, Instant closedAt, boolean hidden,
							  /** why the review loop is waiting for the user, when the cause is a failed round */ String reviewNote) {
	}

	public record Board(List<TicketImportService.TicketSummary> tickets, Instant fetchedAt, boolean cached,
						Map<String, List<SessionCell>> sessions, List<Launch> launches, Map<String, List<String>> teamServices) {
	}

	@JsonIgnoreProperties(ignoreUnknown = true)
	public record LaunchRequest(List<TicketLaunchService.Item> items, JsonNode overrides, UUID templateId) {
	}

	private final TicketImportService tickets;
	private final SessionRepository sessions;
	private final EventJournal journal;
	private final TicketLaunchService launches;
	private final ReviewRoundRepository rounds;

	public TicketBoardController(TicketImportService tickets, SessionRepository sessions, EventJournal journal, TicketLaunchService launches,
								 ReviewRoundRepository rounds) {
		this.rounds = rounds;
		this.tickets = tickets;
		this.sessions = sessions;
		this.journal = journal;
		this.launches = launches;
	}

	@GetMapping("/board")
	public Board board(@RequestParam(defaultValue = "false") boolean refresh) {
		TicketImportService.TicketList list = tickets.listMyTickets(refresh);
		List<String> refs = list.tickets().stream().map(t -> t.ref().toUpperCase(Locale.ROOT)).toList();
		Map<String, List<SessionCell>> bySession = new LinkedHashMap<>();
		for (SessionEntity s : sessions.findByTicketRefs(refs)) {
			bySession.computeIfAbsent(s.ticketRef().toUpperCase(Locale.ROOT), k -> new java.util.ArrayList<>()).add(cell(s));
		}
		return new Board(list.tickets(), list.fetchedAt(), list.cached(), bySession, launches.pending(), launches.teamServices());
	}

	private SessionCell cell(SessionEntity s) {
		return new SessionCell(s.id(), s.name(), s.sessionType(), s.state().name(), s.reviewState(), s.prUrl(), s.prCheckStatus(),
				journal.costToDate(s.id()), s.closedAt(), s.hidden(), reviewNote(s));
	}

	/**
	 * One line on the board under the review chip: why the loop waits for the user when a round failed, or what a loop in
	 * bot_waiting is waiting on ("bot: done (found nothing) · CI: running").
	 */
	private String reviewNote(SessionEntity s) {
		if ("awaiting_user".equals(s.reviewState())) {
			return rounds.latestAny(s.id()).filter(r -> ReviewRoundRepository.FAILED.equals(r.state())).map(r -> r.summary()).orElse(null);
		}
		if ("bot_waiting".equals(s.reviewState()) && s.reviewConfig() != null) {
			return ReviewWait.describe(rounds.listStage(s.id(), ReviewRoundRepository.STAGE_BOT), ReviewConfig.botEnabled(s.reviewConfig()),
					ReviewConfig.ciFix(s.reviewConfig()), s.prCheckStatus());
		}
		return null;
	}

	@PostMapping("/launch")
	@ResponseStatus(HttpStatus.ACCEPTED)
	public List<Launch> launch(@RequestBody LaunchRequest request) {
		return launches.enqueue(request.items(), request.overrides(), request.templateId());
	}

	@GetMapping("/launches")
	public List<Launch> pending() {
		return launches.pending();
	}

	@PostMapping("/launches/{id}/retry")
	public Launch retry(@PathVariable UUID id) {
		return launches.retry(id);
	}

	@DeleteMapping("/launches/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void dismiss(@PathVariable UUID id) {
		launches.dismiss(id);
	}
}
