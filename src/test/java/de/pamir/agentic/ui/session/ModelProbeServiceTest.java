package de.pamir.agentic.ui.session;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ModelProbeServiceTest {

	private final ModelProbeService service = new ModelProbeService(null, null, null, JsonMapper.builder().build());

	@Test
	void readsTheModelsAvailableLineAndIgnoresEverythingElse() {
		assertThat(service.parseLine("not json")).isNull();
		assertThat(service.parseLine("{\"type\":\"ready\"}")).isNull();
		assertThat(service.parseLine("""
				{"type":"models_available","models":[{"id":"gpt-5.6-luna","label":"GPT-5.6-Luna","tier":"standard"},\
				{"id":"gpt-5.6-terra","label":"GPT-5.6-Terra","tier":"standard","hidden":true},{"label":"no id"}]}"""))
				.isEqualTo(List.of(
						new ModelCatalog.ModelInfo("gpt-5.6-luna", "GPT-5.6-Luna", "standard"),
						new ModelCatalog.ModelInfo("gpt-5.6-terra", "GPT-5.6-Terra", "standard", true)));
	}
}
