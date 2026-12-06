package de.pamir.agentic.ui.web;

import de.pamir.agentic.ui.review.ReviewSettingsService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** Settings → Review: the defaults the create dialog seeds from, and the PR-bot profiles (phase 28 track R). */
@RestController
@RequestMapping("/api/review/settings")
public class ReviewSettingsController {

	private final ReviewSettingsService settings;

	public ReviewSettingsController(ReviewSettingsService settings) {
		this.settings = settings;
	}

	@GetMapping
	public ReviewSettingsService.View get() {
		return settings.current();
	}

	/** Only the fields present change; invalid input is an {@link IllegalArgumentException} → 400 problem+json. */
	@PatchMapping
	public ReviewSettingsService.View patch(@RequestBody JsonNode patch) {
		return settings.patch(patch);
	}
}
