package de.pamir.agentic.ui.web;

import de.pamir.agentic.ui.auto.AutoActions;
import de.pamir.agentic.ui.auto.AutoModeService;
import de.pamir.agentic.ui.auto.TicketTriageRepository;
import de.pamir.agentic.ui.auto.TicketTriageRepository.Triage;
import de.pamir.agentic.ui.integration.LinearApiClient.TriageTicket;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Auto mode's runtime view (docs/plan/phase-29-auto-mode.md): status, what was triaged, and the board's actions. Settings are in {@link AutoSettingsController}. */
@RestController
@RequestMapping("/api/auto")
public class AutoController {

	/** One ticket a filter matches, for "Test filters" — no comments, no description. */
	public record Matched(String ref, String title, String state, String team, String project, List<String> labels, boolean assignedToOther) {
	}

	public record StartRequest(boolean anyway) {
	}

	private final AutoModeService auto;
	private final AutoActions actions;
	private final TicketTriageRepository triage;

	public AutoController(AutoModeService auto, AutoActions actions, TicketTriageRepository triage) {
		this.auto = auto;
		this.actions = actions;
		this.triage = triage;
	}

	@GetMapping("/status")
	public AutoModeService.Status status() {
		return auto.status();
	}

	/** Every ticket auto mode has looked at, with its verdict (the ticket board joins this by {@code ticketRef}). */
	@GetMapping("/triage")
	public List<Triage> triage() {
		return triage.all();
	}

	/** What the configured filters match right now; queues nothing. */
	@GetMapping("/preview")
	public List<Matched> preview() {
		var listing = auto.preview();
		return listing.tickets().stream().map(t -> matched(t, listing.viewerId())).toList();
	}

	@PostMapping("/poll")
	@ResponseStatus(HttpStatus.ACCEPTED)
	public void poll() {
		auto.pollNow();
	}

	@PostMapping("/triage/{ticketRef}/retriage")
	@ResponseStatus(HttpStatus.ACCEPTED)
	public void retriage(@PathVariable String ticketRef) {
		auto.retriage(ticketRef);
	}

	/** Approve mode: queue the ticket's launch. {@code anyway} overrides a needs_info / rejected verdict. */
	@PostMapping("/triage/{ticketRef}/start")
	@ResponseStatus(HttpStatus.ACCEPTED)
	public Triage start(@PathVariable String ticketRef, @RequestBody(required = false) StartRequest request) {
		return actions.start(ticketRef, request != null && request.anyway());
	}

	/** Approve mode: label the ticket and post the router's questions as one comment (edited in place next time). */
	@PostMapping("/triage/{ticketRef}/post-questions")
	@ResponseStatus(HttpStatus.ACCEPTED)
	public void postQuestions(@PathVariable String ticketRef) {
		actions.postQuestions(ticketRef);
	}

	@PostMapping("/triage/{ticketRef}/skip")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void skip(@PathVariable String ticketRef) {
		auto.skip(ticketRef);
	}

	/** Assigned to somebody OTHER than the API key's owner: those tickets are not ours to start. */
	static Matched matched(TriageTicket t, String viewerId) {
		boolean other = t.assigneeId() != null && viewerId != null && !t.assigneeId().equals(viewerId);
		return new Matched(t.identifier(), t.title(), t.stateName(), t.teamKey(), t.project(), t.labels(), other);
	}
}
