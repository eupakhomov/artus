package de.pamir.agentic.ui.docker;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class CodexConfigSubsetTest {

	private static final String HOST = """
			model = "gpt-6-sol"
			model_reasoning_effort = "medium"
			personality = "pragmatic"
			model_provider = "litellm"

			notify = [
			    "/Users/someone/hook.app/Contents/MacOS/client",
			    "turn-ended",
			]

			[model_providers.litellm]
			name = "LiteLLM"
			base_url = "https://gateway.example.com/v1"
			env_key = "OPENAI_API_KEY"
			wire_api = "responses"
			supports_websockets = false

			[projects."/Users/someone/work"]
			trust_level = "trusted"

			[mcp_servers.secretish]
			command = "/usr/local/bin/thing"
			""";

	@Test
	void keepsTheModelProviderAndItsTablesOnly() {
		String out = CodexConfigSubset.of(HOST);

		assertThat(out).contains("model = \"gpt-6-sol\"", "model_reasoning_effort = \"medium\"", "model_provider = \"litellm\"")
				.contains("[model_providers.litellm]", "base_url = \"https://gateway.example.com/v1\"", "env_key = \"OPENAI_API_KEY\"",
						"wire_api = \"responses\"", "supports_websockets = false");
		assertThat(out).doesNotContain("notify", "personality", "projects", "trust_level", "mcp_servers", "/Users/someone", "command");
	}

	@Test
	void aLoopbackGatewayIsReachedThroughTheHostName() {
		String out = CodexConfigSubset.of("model_provider = \"p\"\n[model_providers.p]\nbase_url = \"http://localhost:4000/v1\"\n");

		assertThat(out).contains("base_url = \"http://host.docker.internal:4000/v1\"");
	}

	@Test
	void aTopLevelKeyAfterATableIsNotMistakenForOne() {
		String out = CodexConfigSubset.of("[projects.\"/x\"]\nmodel = \"not-top-level\"\n");

		assertThat(out).isEmpty();
	}

	@Test
	void nothingWorthCarryingOverGivesAnEmptyFile() {
		assertThat(CodexConfigSubset.of("personality = \"x\"\n[projects.\"/a\"]\ntrust_level = \"trusted\"\n")).isEmpty();
		assertThat(CodexConfigSubset.of("")).isEmpty();
		assertThat(CodexConfigSubset.of(null)).isEmpty();
	}
}
