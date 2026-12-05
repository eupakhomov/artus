package de.pamir.agentic.ui.web;

import de.pamir.agentic.ui.session.AggregateService;
import de.pamir.agentic.ui.session.ReviewLoopService;
import de.pamir.agentic.ui.session.SessionRepository;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.UUID;

/** A development session's review loop (phase 28 track R, proposal 19). */
@RestController
@RequestMapping("/api/sessions/{id}/review")
public class ReviewLoopController {

	public record ReleaseRequest(JsonNode findings) {
	}

	private final ReviewLoopService loop;
	private final AggregateService aggregates;
	private final SessionRepository sessions;

	public ReviewLoopController(ReviewLoopService loop, AggregateService aggregates, SessionRepository sessions) {
		this.loop = loop;
		this.aggregates = aggregates;
		this.sessions = sessions;
	}

	@GetMapping
	public ObjectNode get(@PathVariable UUID id) {
		return loop.view(id);
	}

	/** "Request review now" — also with the loop off (stored block, else the Settings defaults). */
	@PostMapping("/start")
	public ObjectNode start(@PathVariable UUID id) {
		if (sessions.get(id).isAggregate()) {
			aggregates.requestIntegrationReview(id); // an aggregate's review is the cross-service one, over its finished tasks
		} else {
			loop.start(id);
		}
		return loop.view(id);
	}

	@PostMapping("/continue")
	public ObjectNode continueLoop(@PathVariable UUID id) {
		loop.continueLoop(id);
		return loop.view(id);
	}

	/** Retries the pull request step after a failed push / PR creation. */
	@PostMapping("/retry")
	public ObjectNode retry(@PathVariable UUID id) {
		loop.retry(id);
		return loop.view(id);
	}

	@PostMapping("/stop")
	public ResponseEntity<Void> stop(@PathVariable UUID id) {
		loop.stop(id);
		return ResponseEntity.noContent().build();
	}

	/** Releases a held round; {@code findings} (a trimmed/edited list of the held ones) is optional — absent = all of them. */
	@PostMapping("/rounds/{round}/release")
	public ObjectNode release(@PathVariable UUID id, @PathVariable int round, @RequestBody(required = false) ReleaseRequest body) {
		loop.release(id, round, body == null ? null : body.findings());
		return loop.view(id);
	}
}
