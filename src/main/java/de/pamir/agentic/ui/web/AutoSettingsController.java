package de.pamir.agentic.ui.web;

import de.pamir.agentic.ui.auto.AutoSettingsService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** Settings → Auto mode (docs/plan/phase-29-auto-mode.md): the mode, the Linear filters, the router, the limits. */
@RestController
@RequestMapping("/api/auto/settings")
public class AutoSettingsController {

	private final AutoSettingsService settings;

	public AutoSettingsController(AutoSettingsService settings) {
		this.settings = settings;
	}

	@GetMapping
	public AutoSettingsService.View get() {
		return settings.view();
	}

	/** Only the fields present change; invalid input is an {@link IllegalArgumentException} → 400 problem+json. */
	@PatchMapping
	public AutoSettingsService.View patch(@RequestBody JsonNode patch) {
		return settings.patch(patch);
	}
}
