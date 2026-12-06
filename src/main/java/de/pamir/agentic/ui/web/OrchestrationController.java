package de.pamir.agentic.ui.web;

import de.pamir.agentic.ui.session.OrchestrationSettingsService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Settings → Orchestration: the child cap for aggregates and 7.4's spawn_child_session. */
@RestController
@RequestMapping("/api/orchestration")
public class OrchestrationController {

	public record Limits(int maxChildren) {
	}

	private final OrchestrationSettingsService settings;

	public OrchestrationController(OrchestrationSettingsService settings) {
		this.settings = settings;
	}

	@GetMapping("/settings")
	public Limits get() {
		return new Limits(settings.maxChildren());
	}

	@PutMapping("/settings")
	public Limits put(@RequestBody Limits body) {
		return new Limits(settings.setMaxChildren(body.maxChildren()));
	}
}
