package de.pamir.agentic.ui.web;

import de.pamir.agentic.ui.session.AggregateService;
import de.pamir.agentic.ui.session.AggregateTask;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/** The user's side of an aggregate's publish chain (docs/plan/phase-27-docker-and-aggregate-sessions.md decision 5a). */
@RestController
@RequestMapping("/api/sessions/{id}/tasks")
public class AggregateController {

	public record VersionsRequest(Map<String, String> versions) {
	}

	public record TaskState(String key, String state) {
	}

	private final AggregateService aggregates;

	public AggregateController(AggregateService aggregates) {
		this.aggregates = aggregates;
	}

	/**
	 * "Which version was published?" — one entry per artifact. May be sent as soon as the PR exists (while CI still runs); the task
	 * completes once CI is green and every artifact has a version. Bad input is a 400, a task not in the chain a 409.
	 */
	@PostMapping("/{key}/versions")
	public TaskState versions(@PathVariable UUID id, @PathVariable String key, @RequestBody VersionsRequest body) {
		if (body == null || body.versions() == null || body.versions().isEmpty()) {
			throw new IllegalArgumentException("versions is required");
		}
		AggregateTask task = aggregates.submitVersions(id, key, body.versions());
		return new TaskState(task.key(), task.state());
	}
}
