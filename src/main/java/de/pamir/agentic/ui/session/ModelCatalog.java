package de.pamir.agentic.ui.session;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Optional;

/**
 * Per-provider model catalog. Nothing is hardcoded: every list comes from the provider itself — each adapter reports
 * a {@code models_available} event (Claude: the SDK's {@code supportedModels()}, Codex: {@code model/list}), from every
 * session and from {@link ModelProbeService}'s startup probe, which also saves the last list so it is known before
 * any probe finishes. {@link de.pamir.agentic.ui.web.ProviderController} exposes it over {@code GET /api/providers};
 * {@link #byTier} lets backend-initiated system turns pick a model by role ("cheap"/"standard"/"premium").
 * A provider with no known list yet has an empty catalog: pickers fall back to free text, {@link #byTier} misses
 * (the provider's own default model is used) and {@link #normalize} accepts any model.
 */
public final class ModelCatalog {

	private ModelCatalog() {
	}

	/** {@code hidden}: accepted when named (validation), never offered in a picker nor picked by tier (Codex's hidden models). */
	public record ModelInfo(String id, String label, String tier, boolean hidden) {
		public ModelInfo(String id, String label, String tier) {
			this(id, label, tier, false);
		}
	}

	/** The lists the adapters reported, by provider id. */
	private static final Map<String, List<ModelInfo>> LIVE = new ConcurrentHashMap<>();

	/** Every model the provider reported, hidden ones included; empty while none is known. */
	public static List<ModelInfo> models(String provider) {
		return LIVE.getOrDefault(provider, List.of());
	}

	/** What a picker offers: {@link #models} without the hidden ones. */
	public static List<ModelInfo> visible(String provider) {
		return models(provider).stream().filter(m -> !m.hidden()).toList();
	}

	/** @return whether the list changed */
	public static boolean updateLive(String provider, List<ModelInfo> models) {
		if (models.isEmpty()) {
			return false; // an empty report says nothing: keep what is known
		}
		List<ModelInfo> copy = List.copyOf(models);
		return !copy.equals(LIVE.put(provider, copy));
	}

	/** Every provider's known list (for persisting it). */
	public static Map<String, List<ModelInfo>> snapshot() {
		return Map.copyOf(LIVE);
	}

	/** Test hook: forget everything. */
	static void clear() {
		LIVE.clear();
	}

	/**
	 * Resolves a tier name ("cheap"/"standard"/"premium") to a concrete model id for a provider (hidden models never).
	 * Empty when the provider's list is not known yet or has no model of that tier — callers
	 * should treat that as "no override", same as an unspecified model today (the provider picks
	 * its own default).
	 */
	public static Optional<String> byTier(String provider, String tier) {
		String t = tier == null ? "" : tier.strip().toLowerCase(Locale.ROOT);
		return visible(provider).stream().filter(m -> m.tier().equals(t)).map(ModelInfo::id).findFirst();
	}

	/**
	 * Maps a requested model onto this provider's catalog: an exact id passes through, a concrete
	 * resolved id the provider reported ("claude-opus-4-6") maps back to the alias covering it
	 * ("opus"). Empty when the provider has a catalog and nothing in it matches. A provider
	 * whose list is not known yet accepts anything as-is.
	 */
	public static Optional<String> normalize(String provider, String model) {
		List<ModelInfo> catalog = models(provider);
		if (catalog.isEmpty()) {
			return Optional.of(model);
		}
		String m = model.strip().toLowerCase(Locale.ROOT);
		Optional<String> exact = catalog.stream().map(ModelInfo::id).filter(m::equals).findFirst();
		if (exact.isPresent()) {
			return exact;
		}
		// a resolved id ("claude-sonnet-5[1m]") maps to the longest alias it contains, keeping the 1M flavour
		boolean extended = m.contains("[1m]");
		return catalog.stream().map(ModelInfo::id)
				.filter(id -> id.endsWith("[1m]") == extended)
				.filter(id -> m.contains(id.replace("[1m]", "")))
				.max(java.util.Comparator.comparingInt(String::length));
	}
}
