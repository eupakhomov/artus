package de.pamir.agentic.ui.web;

import de.pamir.agentic.ui.docker.DockerEngine;
import de.pamir.agentic.ui.docker.DockerSettings;
import de.pamir.agentic.ui.docker.DockerSettingsService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** Settings → Docker and the create dialog's "is Docker usable" probe (docs/plan/phase-27-docker-and-aggregate-sessions.md). */
@RestController
@RequestMapping("/api/docker")
public class DockerController {

	/** {@code imagePresent} is null when the engine is unreachable (the question has no answer). */
	public record StatusView(boolean available, String version, String error, String image, Boolean imagePresent) {
	}

	private final DockerSettingsService settings;
	private final DockerEngine engine;

	public DockerController(DockerSettingsService settings, DockerEngine engine) {
		this.settings = settings;
		this.engine = engine;
	}

	@GetMapping("/settings")
	public DockerSettings get() {
		return settings.current();
	}

	/** Invalid input is an {@link IllegalArgumentException}, which the shared handler turns into a 400 problem+json. */
	@PutMapping("/settings")
	public DockerSettings put(@RequestBody JsonNode patch) {
		return settings.patch(patch);
	}

	/** Engine reachability and whether {@code image} (default: the configured one) is present locally. */
	@GetMapping("/status")
	public StatusView status(@RequestParam(required = false) String image) {
		DockerEngine.Status status = engine.status();
		String img = image == null || image.isBlank() ? settings.current().image() : image.strip();
		return new StatusView(status.available(), status.version(), status.error(), img,
				status.available() ? engine.imagePresent(img) : null);
	}
}
