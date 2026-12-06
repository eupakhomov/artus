package de.pamir.agentic.ui.session;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ModelCatalogTest {

	// what the Claude CLI reported live on 2026-12-06 (sidecar --probe-models)
	private static final List<ModelCatalog.ModelInfo> CLAUDE = List.of(
			new ModelCatalog.ModelInfo("sonnet", "Sonnet", "standard"),
			new ModelCatalog.ModelInfo("claude-fable-5-2[1m]", "Fable", "extended"),
			new ModelCatalog.ModelInfo("opus", "Opus", "premium"),
			new ModelCatalog.ModelInfo("haiku", "Haiku", "cheap"));
	// and codex-cli 0.151.0's model/list (includeHidden)
	private static final List<ModelCatalog.ModelInfo> CODEX = List.of(
			new ModelCatalog.ModelInfo("gpt-5.6-luna", "GPT-5.6-Luna", "standard"),
			new ModelCatalog.ModelInfo("gpt-5.6-terra", "GPT-5.6-Terra", "standard", true));

	@BeforeEach
	void fill() {
		ModelCatalog.clear();
		ModelCatalog.updateLive("claude", CLAUDE);
		ModelCatalog.updateLive("codex", CODEX);
	}

	@AfterEach
	void reset() {
		ModelCatalog.clear();
	}

	@Test
	void tiersComeFromTheReportedList() {
		assertThat(ModelCatalog.byTier("claude", "cheap")).contains("haiku");
		assertThat(ModelCatalog.byTier("claude", "standard")).contains("sonnet");
		assertThat(ModelCatalog.byTier("claude", "premium")).contains("opus");
		assertThat(ModelCatalog.byTier("codex", "standard")).contains("gpt-5.6-luna");
		assertThat(ModelCatalog.byTier("codex", "premium")).isEmpty(); // → the provider's default
	}

	@Test
	void hiddenModelsAreAcceptedButNeverOfferedNorPickedByTier() {
		assertThat(ModelCatalog.visible("codex")).extracting(ModelCatalog.ModelInfo::id).containsExactly("gpt-5.6-luna");
		assertThat(ModelCatalog.models("codex")).hasSize(2);
		assertThat(ModelCatalog.normalize("codex", "gpt-5.6-terra")).contains("gpt-5.6-terra");
		assertThat(ModelCatalog.normalize("codex", "gpt-9")).isEmpty();
	}

	@Test
	void anUnknownListIsEmptyAndAcceptsAnything() {
		ModelCatalog.clear();
		assertThat(ModelCatalog.models("claude")).isEmpty();
		assertThat(ModelCatalog.byTier("claude", "cheap")).isEmpty();
		assertThat(ModelCatalog.normalize("claude", "anything")).contains("anything");
	}

	@Test
	void anEmptyReportKeepsTheKnownListAndAChangeIsReported() {
		assertThat(ModelCatalog.updateLive("claude", List.of())).isFalse();
		assertThat(ModelCatalog.models("claude")).isEqualTo(CLAUDE);
		assertThat(ModelCatalog.updateLive("claude", CLAUDE)).isFalse();
		assertThat(ModelCatalog.updateLive("claude", CLAUDE.subList(0, 2))).isTrue();
	}

	@Test
	void byTierIsCaseInsensitiveAndTolerantOfWhitespace() {
		assertThat(ModelCatalog.byTier("claude", " Cheap ")).contains("haiku");
	}

	@Test
	void byTierMissesOnAnUnknownTier() {
		assertThat(ModelCatalog.byTier("claude", "ultra")).isEmpty();
	}

	@Test
	void normalizeMapsAResolvedIdBackToItsAliasAndRejectsUnknowns() {
		assertThat(ModelCatalog.normalize("claude", "opus")).contains("opus");
		assertThat(ModelCatalog.normalize("claude", "claude-opus-4-6")).contains("opus");
		assertThat(ModelCatalog.normalize("claude", "gpt-9")).isEmpty();
	}

	@Test
	void normalizeKeepsTheExtendedContextFlavour() {
		assertThat(ModelCatalog.normalize("claude", "claude-fable-5-2[1m]")).contains("claude-fable-5-2[1m]");
		assertThat(ModelCatalog.normalize("claude", "claude-sonnet-5")).contains("sonnet");
	}
}
