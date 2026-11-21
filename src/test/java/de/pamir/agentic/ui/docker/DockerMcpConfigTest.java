package de.pamir.agentic.ui.docker;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

class DockerMcpConfigTest {

	private final ObjectMapper mapper = new ObjectMapper();

	private JsonNode rewrite(String json) {
		return DockerMcpConfig.forContainer(mapper.readTree(json), 8080, "mcp_scoped", mapper);
	}

	@Test
	void theBackendEntryMovesToTheHostGatewayAndGetsOnlyTheScopedToken() {
		JsonNode out = rewrite("{\"memory\":{\"type\":\"http\",\"url\":\"http://127.0.0.1:8080/api/mcp/memory\","
				+ "\"headers\":{\"Authorization\":\"Bearer DASHBOARD\",\"X-Other\":\"keep\"}}}");
		assertThat(out.at("/memory/url").asText()).isEqualTo("http://host.docker.internal:8080/api/mcp/memory");
		assertThat(out.at("/memory/headers/Authorization").asText()).isEqualTo("Bearer mcp_scoped");
		assertThat(out.at("/memory/headers/X-Other").asText()).isEqualTo("keep");
		assertThat(out.toString()).doesNotContain("DASHBOARD");
	}

	@Test
	void anEntryWithoutHeadersGetsTheTokenHeader() {
		JsonNode out = rewrite("{\"memory\":{\"type\":\"http\",\"url\":\"http://localhost:8080/api/mcp/memory\"}}");
		assertThat(out.at("/memory/url").asText()).startsWith("http://host.docker.internal:8080/");
		assertThat(out.at("/memory/headers/Authorization").asText()).isEqualTo("Bearer mcp_scoped");
	}

	@Test
	void otherLoopbackServicesAreRewrittenButNeverGetTheToken() {
		JsonNode out = rewrite("{\"mine\":{\"type\":\"http\",\"url\":\"http://127.0.0.1:9000/mcp?x=1\"}}");
		assertThat(out.at("/mine/url").asText()).isEqualTo("http://host.docker.internal:9000/mcp?x=1");
		assertThat(out.at("/mine/headers").isMissingNode()).isTrue();
	}

	@Test
	void aLoopbackUrlOnTheBackendPortOutsideTheMcpPathIsNotGivenTheToken() {
		JsonNode out = rewrite("{\"x\":{\"type\":\"http\",\"url\":\"http://127.0.0.1:8080/api/sessions\"}}");
		assertThat(out.at("/x/headers").isMissingNode()).isTrue();
	}

	@Test
	void remoteAndStdioEntriesAreUntouched() {
		JsonNode out = rewrite("{\"linear\":{\"type\":\"http\",\"url\":\"https://mcp.linear.app/mcp\",\"headers\":{\"Authorization\":\"Bearer L\"}},"
				+ "\"pw\":{\"command\":\"npx\",\"args\":[\"playwright\"]}}");
		assertThat(out.at("/linear/url").asText()).isEqualTo("https://mcp.linear.app/mcp");
		assertThat(out.at("/linear/headers/Authorization").asText()).isEqualTo("Bearer L");
		assertThat(out.at("/pw/command").asText()).isEqualTo("npx");
	}
}
