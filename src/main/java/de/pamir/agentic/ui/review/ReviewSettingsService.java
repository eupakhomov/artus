package de.pamir.agentic.ui.review;

import de.pamir.agentic.ui.config.SettingsRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Settings → Review (docs/plan/phase-28 proposal 8/9): {@code review.defaults} (seeds the create dialog; a session
 * snapshots its own block at creation) and {@code review.bot-profiles}. Read on every use; a hand-edited bad value
 * falls back to the defaults rather than taking session creation down.
 */
@Service
public class ReviewSettingsService {

	private static final Logger log = LoggerFactory.getLogger(ReviewSettingsService.class);
	static final String DEFAULTS_KEY = "review.defaults";
	static final String PROFILES_KEY = "review.bot-profiles";

	/** What the Settings dialog edits and the create dialog seeds from. */
	public record View(JsonNode defaults, List<BotProfile> botProfiles, List<BotTemplate> templates, List<StrategyInfo> strategies) {
		public View(JsonNode defaults, List<BotProfile> botProfiles) {
			this(defaults, botProfiles, BotTemplate.all(), FindingsStrategies.all().stream()
					.map(s -> new StrategyInfo(s.id(), s.label(), s.description(), s.params())).toList());
		}
	}

	/** What the Settings editor needs to render a strategy picker. */
	public record StrategyInfo(String id, String label, String description, List<FindingsStrategy.Param> params) {
	}

	private final SettingsRepository repo;
	private final ObjectMapper mapper;

	public ReviewSettingsService(SettingsRepository repo, ObjectMapper mapper) {
		this.repo = repo;
		this.mapper = mapper;
	}

	public View current() {
		return new View(defaults(), botProfiles());
	}

	/** The stored defaults block, normalised; an empty object (all off) when nothing is stored. */
	public JsonNode defaults() {
		String raw = repo.get(DEFAULTS_KEY).orElse("");
		if (!raw.isBlank()) {
			try {
				ObjectNode normalized = ReviewConfig.normalize(mapper.readTree(raw), mapper);
				if (normalized != null) {
					return normalized;
				}
			} catch (RuntimeException e) {
				log.warn("stored review defaults are invalid, using none: {}", e.getMessage());
			}
		}
		return mapper.createObjectNode();
	}

	public List<BotProfile> botProfiles() {
		String raw = repo.get(PROFILES_KEY).orElse("");
		if (raw.isBlank()) {
			return List.of(BotProfile.mossReview());
		}
		try {
			List<BotProfile> stored = mapper.readValue(raw, new TypeReference<List<BotProfile>>() { });
			return validatedProfiles(stored);
		} catch (RuntimeException e) {
			log.warn("stored bot profiles are invalid, using the default: {}", e.getMessage());
			return List.of(BotProfile.mossReview());
		}
	}

	public Optional<BotProfile> profile(String name) {
		return botProfiles().stream().filter(p -> p.name().equals(name)).findFirst();
	}

	/**
	 * Applies the fields present in {@code patch} ({@code defaults}, {@code botProfiles}), validates and persists.
	 * A defaults block that references an unknown profile is refused.
	 */
	public View patch(JsonNode patch) {
		if (!(patch instanceof ObjectNode fields)) {
			throw new IllegalArgumentException("review settings must be a JSON object");
		}
		List<BotProfile> profiles = botProfiles();
		if (fields.has("botProfiles")) {
			try {
				profiles = validatedProfiles(mapper.readValue(mapper.writeValueAsString(fields.get("botProfiles")),
						new TypeReference<List<BotProfile>>() { }));
			} catch (IllegalArgumentException e) {
				throw e;
			} catch (RuntimeException e) {
				throw new IllegalArgumentException("invalid botProfiles: " + e.getMessage());
			}
		}
		JsonNode defaults = defaults();
		if (fields.has("defaults")) {
			ObjectNode normalized = ReviewConfig.normalize(fields.get("defaults"), mapper);
			defaults = normalized == null ? mapper.createObjectNode() : normalized;
		}
		String botProfile = defaults.path("bot").path("profile").asText("");
		if (defaults.path("bot").path("enabled").asBoolean(false)
				&& profiles.stream().noneMatch(p -> p.name().equals(botProfile))) {
			throw new IllegalArgumentException("the default bot profile '" + botProfile + "' does not exist");
		}
		if (fields.has("botProfiles")) {
			repo.set(PROFILES_KEY, mapper.writeValueAsString(profiles));
		}
		if (fields.has("defaults")) {
			repo.set(DEFAULTS_KEY, mapper.writeValueAsString(defaults));
		}
		return new View(defaults, profiles);
	}

	private static List<BotProfile> validatedProfiles(List<BotProfile> in) {
		Set<String> names = new HashSet<>();
		List<BotProfile> out = new ArrayList<>();
		for (BotProfile p : in) {
			BotProfile valid = p.validated();
			if (!names.add(valid.name())) {
				throw new IllegalArgumentException("duplicate bot profile name '" + valid.name() + "'");
			}
			out.add(valid);
		}
		return List.copyOf(out);
	}
}
