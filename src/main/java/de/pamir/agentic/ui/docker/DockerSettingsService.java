package de.pamir.agentic.ui.docker;

import de.pamir.agentic.ui.config.SettingsRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;

/**
 * The {@code docker.config} setting: one JSON document (the tool catalog's pattern, phase 26) instead of ten more
 * fields on {@code Settings}. Read on every use, so a change applies to the next spawn with no restart.
 */
@Service
public class DockerSettingsService {

	private static final Logger log = LoggerFactory.getLogger(DockerSettingsService.class);
	static final String KEY = "docker.config";

	private final SettingsRepository repo;
	private final ObjectMapper mapper;
	private final String serverAddress;

	public DockerSettingsService(SettingsRepository repo, ObjectMapper mapper) {
		this(repo, mapper, "");
	}

	@Autowired
	public DockerSettingsService(SettingsRepository repo, ObjectMapper mapper,
								 @Value("${server.address:}") String serverAddress) {
		this.repo = repo;
		this.mapper = mapper;
		this.serverAddress = serverAddress == null ? "" : serverAddress.strip();
	}

	/**
	 * Null when a container can reach this backend, else why not. A container reaches the host through the gateway
	 * address, never through the host's loopback — so a backend bound to {@code 127.0.0.1} (the shipped default;
	 * {@code start.sh} passes {@code --server.address=0.0.0.0}) would start Docker sessions whose memory/orchestration
	 * MCP tools silently fail. Refused at creation instead.
	 */
	public String backendProblem() {
		String a = serverAddress.toLowerCase(java.util.Locale.ROOT);
		if (a.equals("127.0.0.1") || a.equals("localhost") || a.equals("::1") || a.equals("[::1]")) {
			return "Docker sessions reach Artus through the host gateway, but it is bound to " + serverAddress
					+ " — start it with --server.address=0.0.0.0 (start.sh does) and keep the access token on";
		}
		return null;
	}

	public DockerSettings current() {
		String raw = repo.get(KEY).orElse("");
		if (raw.isBlank()) {
			return DockerSettings.defaults();
		}
		try {
			return mapper.readValue(raw, DockerSettings.class).validated();
		} catch (RuntimeException e) {
			log.warn("stored docker settings are invalid, using defaults: {}", e.getMessage());
			return DockerSettings.defaults();
		}
	}

	/** Validates and persists; throws {@link IllegalArgumentException} (400) on invalid input. */
	public DockerSettings replace(DockerSettings next) {
		DockerSettings valid = next.validated();
		repo.set(KEY, mapper.writeValueAsString(valid));
		return valid;
	}

	/**
	 * Applies the fields present in {@code patch} on top of the current settings (so a client may send only what it
	 * changes), then validates and persists like {@link #replace}. A non-object patch or a wrongly typed field is a 400.
	 */
	public DockerSettings patch(JsonNode patch) {
		if (!(patch instanceof ObjectNode fields)) {
			throw new IllegalArgumentException("docker settings must be a JSON object");
		}
		ObjectNode merged = mapper.valueToTree(current());
		merged.setAll(fields);
		DockerSettings next;
		try {
			next = mapper.treeToValue(merged, DockerSettings.class);
		} catch (RuntimeException e) {
			throw new IllegalArgumentException("invalid docker settings: " + e.getMessage());
		}
		return replace(next);
	}

	/** Parent of the per-session CLI homes. */
	public Path homeRoot() {
		String configured = current().homeRoot();
		return configured.isBlank() ? Path.of(System.getProperty("user.home"), "agentic-docker-home") : Path.of(configured);
	}
}
