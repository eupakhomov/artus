package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.config.AppProperties;
import de.pamir.agentic.ui.config.SettingsRepository;
import de.pamir.agentic.ui.process.SidecarManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Keeps {@link ModelCatalog} filled without a hardcoded model list. At startup it first loads the lists saved last
 * time (setting {@value #SETTING_KEY}), then probes every configured provider in the background: the provider's own
 * sidecar run with {@code --probe-models} — no session, no worktree, no prompt (Claude: the SDK's
 * {@code supportedModels()}, Codex: {@code model/list}) — and saves what it got. A failed probe (CLI missing or not
 * logged in, offline) keeps the saved list and only logs a warning. A running session's own {@code models_available}
 * ({@link ModelsReported}) updates the list too, so a CLI upgrade shows without a restart; Settings can re-probe
 * on demand ({@link #refresh}).
 */
@Service
public class ModelProbeService {

	private static final Logger log = LoggerFactory.getLogger(ModelProbeService.class);
	static final String SETTING_KEY = "models.catalog";
	private static final long TIMEOUT_SECONDS = 90;

	private final AppProperties props;
	private final SidecarManager sidecars;
	private final SettingsRepository settingsStore;
	private final ObjectMapper mapper;

	public ModelProbeService(AppProperties props, SidecarManager sidecars, SettingsRepository settingsStore, ObjectMapper mapper) {
		this.props = props;
		this.sidecars = sidecars;
		this.settingsStore = settingsStore;
		this.mapper = mapper;
	}

	/** One provider's probe outcome: the number of models (hidden included), or the error. */
	public record Result(String provider, int models, String error) {
	}

	@EventListener(ApplicationReadyEvent.class)
	@Order(Ordered.HIGHEST_PRECEDENCE)
	public void onStartup() {
		loadSaved();
		Thread.ofVirtual().name("model-probe").start(this::refresh);
	}

	@EventListener
	public void onModelsReported(ModelsReported event) {
		if (ModelCatalog.updateLive(event.provider(), event.models())) {
			save();
		}
	}

	/** Probes every configured provider in parallel; returns when all have answered or timed out. */
	public List<Result> refresh() {
		List<CompletableFuture<Result>> running = new ArrayList<>();
		for (String provider : props.providers().keySet()) {
			running.add(CompletableFuture.supplyAsync(() -> probe(provider), r -> Thread.ofVirtual().start(r)));
		}
		List<Result> out = running.stream().map(CompletableFuture::join).toList();
		save();
		return out;
	}

	Result probe(String provider) {
		Path scratch = null;
		Process process = null;
		try {
			List<String> command = sidecars.probeCommand(provider);
			scratch = Files.createTempDirectory("artus-model-probe-");
			Path stderr = Path.of(props.logDir(), "sidecar", "model-probe-" + provider + ".log");
			Files.createDirectories(stderr.getParent());
			ProcessBuilder builder = new ProcessBuilder(command).directory(scratch.toFile())
					.redirectError(ProcessBuilder.Redirect.to(stderr.toFile()));
			builder.environment().remove("CLAUDE_CODE_DISABLE_EXPERIMENTAL_BETAS"); // same environment as a session's sidecar
			process = builder.start();
			process.getOutputStream().close();
			AtomicReference<List<ModelCatalog.ModelInfo>> found = new AtomicReference<>();
			Process p = process;
			Thread reader = Thread.ofVirtual().start(() -> found.set(readModels(p)));
			if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
				throw new IOException("no answer within " + TIMEOUT_SECONDS + " s");
			}
			reader.join(TimeUnit.SECONDS.toMillis(5));
			List<ModelCatalog.ModelInfo> models = found.get();
			if (models == null || models.isEmpty()) {
				throw new IOException("exit " + process.exitValue() + " without a model list — see " + stderr);
			}
			ModelCatalog.updateLive(provider, models);
			log.info("provider '{}': {} model(s) — {}", provider, models.size(),
					models.stream().filter(m -> !m.hidden()).map(ModelCatalog.ModelInfo::id).toList());
			return new Result(provider, models.size(), null);
		} catch (Exception e) {
			if (e instanceof InterruptedException) {
				Thread.currentThread().interrupt();
			}
			String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
			log.warn("provider '{}': model probe failed ({}); keeping {} known model(s)", provider, reason,
					ModelCatalog.models(provider).size());
			return new Result(provider, 0, reason);
		} finally {
			if (process != null && process.isAlive()) {
				process.destroyForcibly();
			}
			if (scratch != null) {
				try {
					Files.deleteIfExists(scratch);
				} catch (IOException ignored) {
					// an empty temp dir left behind is harmless
				}
			}
		}
	}

	private List<ModelCatalog.ModelInfo> readModels(Process process) {
		try (BufferedReader in = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
			for (String line; (line = in.readLine()) != null; ) {
				List<ModelCatalog.ModelInfo> models = parseLine(line);
				if (models != null) {
					return models;
				}
			}
		} catch (IOException e) {
			log.debug("model probe output: {}", e.getMessage());
		}
		return null;
	}

	/** A {@code models_available} line → its models; null for any other line. */
	List<ModelCatalog.ModelInfo> parseLine(String line) {
		try {
			JsonNode event = mapper.readTree(line);
			return "models_available".equals(event.path("type").asText()) ? parseModels(event.path("models")) : null;
		} catch (RuntimeException e) {
			return null;
		}
	}

	/** The protocol's {@code models: [{id, label, tier, hidden?}]}. */
	public static List<ModelCatalog.ModelInfo> parseModels(JsonNode models) {
		List<ModelCatalog.ModelInfo> out = new ArrayList<>();
		for (JsonNode m : models) {
			String id = m.path("id").asText("");
			if (!id.isBlank()) {
				out.add(new ModelCatalog.ModelInfo(id, m.path("label").asText(id), m.path("tier").asText("standard"),
						m.path("hidden").asBoolean(false)));
			}
		}
		return out;
	}

	void loadSaved() {
		try {
			settingsStore.get(SETTING_KEY).filter(s -> !s.isBlank()).ifPresent(s -> mapper.readTree(s).properties()
					.forEach(e -> ModelCatalog.updateLive(e.getKey(), parseModels(e.getValue()))));
		} catch (RuntimeException e) {
			log.warn("ignoring an unreadable {} setting: {}", SETTING_KEY, e.getMessage());
		}
	}

	private synchronized void save() {
		Map<String, List<ModelCatalog.ModelInfo>> all = new LinkedHashMap<>(ModelCatalog.snapshot());
		if (all.isEmpty()) {
			return;
		}
		ObjectNode root = mapper.createObjectNode();
		all.forEach((provider, models) -> {
			ArrayNode list = root.putArray(provider);
			for (ModelCatalog.ModelInfo m : models) {
				ObjectNode n = list.addObject().put("id", m.id()).put("label", m.label()).put("tier", m.tier());
				if (m.hidden()) {
					n.put("hidden", true);
				}
			}
		});
		try {
			settingsStore.set(SETTING_KEY, root.toString());
		} catch (RuntimeException e) {
			log.warn("could not save the model lists: {}", e.getMessage());
		}
	}
}
