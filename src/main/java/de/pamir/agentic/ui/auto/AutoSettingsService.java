package de.pamir.agentic.ui.auto;

import de.pamir.agentic.ui.config.SettingsRepository;
import de.pamir.agentic.ui.docker.DockerSettingsService;
import de.pamir.agentic.ui.integration.LinearApiClient;
import de.pamir.agentic.ui.review.ReviewConfig;
import de.pamir.agentic.ui.tools.ToolCatalogService;
import de.pamir.agentic.ui.tools.ToolEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/**
 * Settings → Auto mode (docs/plan/phase-29-auto-mode.md proposal 10): the {@code auto.config} setting, one JSON document like the tool
 * catalog's and Docker's. Read on every use, so a change applies at the next tick with no restart. A hand-edited bad value reads as
 * "off" rather than taking the poller down; saving a bad one is a 400 with the reason.
 */
@Service
public class AutoSettingsService {

	private static final Logger log = LoggerFactory.getLogger(AutoSettingsService.class);
	static final String KEY = "auto.config";
	/** The modes that exist so far: shadow triages and shows verdicts, approve adds the board's Start / Post questions. Gate A adds auto. */
	static final java.util.Set<String> IMPLEMENTED_MODES = java.util.Set.of(AutoConfig.OFF, AutoConfig.SHADOW, AutoConfig.APPROVE, AutoConfig.AUTO);

	/** What the Settings dialog renders: the stored config plus why auto mode cannot run right now (empty = it can). */
	public record View(AutoConfig config, List<String> problems, List<String> toolNames) {
	}

	private final SettingsRepository repo;
	private final ObjectMapper mapper;
	private final DockerSettingsService docker;
	private final ToolCatalogService tools;
	private final LinearApiClient linear;

	public AutoSettingsService(SettingsRepository repo, ObjectMapper mapper, DockerSettingsService docker, ToolCatalogService tools,
							   LinearApiClient linear) {
		this.repo = repo;
		this.mapper = mapper;
		this.docker = docker;
		this.tools = tools;
		this.linear = linear;
	}

	public AutoConfig current() {
		String raw = repo.get(KEY).orElse("");
		if (raw.isBlank()) {
			return AutoConfig.defaults();
		}
		try {
			return mapper.readValue(raw, AutoConfig.class).validated();
		} catch (RuntimeException e) {
			log.warn("stored auto mode settings are invalid, auto mode stays off: {}", e.getMessage());
			return AutoConfig.defaults();
		}
	}

	public View view() {
		AutoConfig config = current();
		return new View(config, problems(config), tools.entries().stream().map(ToolEntry::name).toList());
	}

	private org.springframework.context.ApplicationEventPublisher events;

	@org.springframework.beans.factory.annotation.Autowired(required = false)
	void setEvents(org.springframework.context.ApplicationEventPublisher events) {
		this.events = events;
	}

	/** Applies the fields present in {@code patch} on top of the current config, validates (shape, then the environment) and persists. */
	public View patch(JsonNode patch) {
		if (!(patch instanceof ObjectNode fields)) {
			throw new IllegalArgumentException("auto mode settings must be a JSON object");
		}
		String before = current().mode();
		ObjectNode merged = mapper.valueToTree(current());
		merge(merged, fields);
		AutoConfig next;
		try {
			next = mapper.treeToValue(merged, AutoConfig.class).validated();
		} catch (IllegalArgumentException e) {
			throw e;
		} catch (RuntimeException e) {
			throw new IllegalArgumentException("invalid auto mode settings: " + e.getMessage());
		}
		if (next.session().review() != null) {
			// a full ReviewConfig block: unknown keys, wrong types and out-of-range numbers are refused here, not at the first launch
			ObjectNode review = ReviewConfig.normalize(next.session().review(), mapper);
			next = new AutoConfig(next.mode(), next.filters(), next.pollMinutes(), next.rubric(), next.confidence(), next.router(),
					new AutoConfig.Session(next.session().templateId(), next.session().tools(), review, next.session().dockerImage(),
							next.session().costBudgetUsd(), next.session().permissionMode()),
					next.linear(), next.limits());
		}
		if (!IMPLEMENTED_MODES.contains(next.mode())) {
			throw new IllegalArgumentException("unknown auto mode '" + next.mode() + "'");
		}
		if (next.enabled()) {
			List<String> problems = problems(next);
			if (!problems.isEmpty()) {
				throw new IllegalArgumentException(String.join("; ", problems));
			}
		}
		// a rubric equal to the shipped default is stored blank, so installs that never edited it get a better default later
		repo.set(KEY, mapper.writeValueAsString(AutoConfig.DEFAULT_RUBRIC.equals(next.rubric()) ? next.withRubric("") : next));
		if (!before.equals(next.mode()) && events != null) {
			events.publishEvent(new AutoModeChanged(before, next.mode()));
		}
		return new View(next, problems(next), tools.entries().stream().map(ToolEntry::name).toList());
	}

	/** Objects merge key by key (a client may send just {@code limits.maxInFlight}); everything else — arrays, scalars, null — replaces. */
	private static void merge(ObjectNode target, ObjectNode patch) {
		patch.properties().forEach(e -> {
			JsonNode current = target.get(e.getKey());
			if (e.getValue() instanceof ObjectNode incoming && current instanceof ObjectNode existing) {
				merge(existing, incoming);
			} else {
				target.set(e.getKey(), e.getValue());
			}
		});
	}

	/**
	 * Why {@code config} cannot run in this environment (empty when it can). Checked for every mode but off, because the router is
	 * a session too and sessions run in Docker (D1). Whether the engine and the image are really there is only known when a session
	 * is created, and shows then; here only what is known without starting anything.
	 */
	List<String> problems(AutoConfig config) {
		List<String> out = new ArrayList<>();
		if (!config.enabled()) {
			return out;
		}
		if (!linear.configured()) {
			out.add("auto mode needs ARTUS_LINEAR_API_KEY — it reads and writes tickets through the Linear API, which OAuth mode cannot do");
		}
		String unreachable = docker.backendProblem();
		if (unreachable != null) {
			out.add(unreachable);
		}
		if (docker.current().image().isBlank()) {
			out.add("auto mode runs in Docker — set the image in Settings → Docker");
		}
		List<String> known = tools.entries().stream().map(ToolEntry::name).toList();
		for (String name : concat(config.router().tools(), config.session().tools())) {
			if (!known.contains(name)) {
				out.add("tool '" + name + "' is not in the tool catalog (Settings → Tools)");
			}
		}
		for (String name : tools.dockerIncompatible(concat(config.router().tools(), config.session().tools()))) {
			out.add("tool '" + name + "' starts a local command that is not in the Docker image — expose it as an HTTP endpoint instead");
		}
		for (String name : concat(config.router().tools(), config.session().tools())) {
			String bridge = tools.bridgeProblem(name);
			if (bridge != null) {
				out.add(bridge);
			}
		}
		return out.stream().distinct().toList();
	}

	private static List<String> concat(List<String> a, List<String> b) {
		List<String> all = new ArrayList<>(a);
		all.addAll(b);
		return all;
	}
}
