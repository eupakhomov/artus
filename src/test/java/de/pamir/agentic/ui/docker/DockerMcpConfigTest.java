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
	void otherHttpEntriesGoThroughTheCredentialProxyAndLoseTheirHeaders() {
		JsonNode out = rewrite("{\"linear\":{\"type\":\"http\",\"url\":\"https://mcp.linear.app/mcp\",\"headers\":{\"Authorization\":\"lin_api_SECRET\"},"
				+ "\"enabledTools\":[\"get_issue\"]},"
				+ "\"mine\":{\"type\":\"http\",\"url\":\"http://127.0.0.1:9000/mcp?x=1\",\"headers\":{\"X-Key\":\"LOCALSECRET\"}},"
				+ "\"pw\":{\"command\":\"npx\",\"args\":[\"playwright\"]}}");
		assertThat(out.at("/linear/url").asText()).isEqualTo("http://host.docker.internal:8080/api/mcp/proxy/linear");
		assertThat(out.at("/linear/headers/Authorization").asText()).isEqualTo("Bearer mcp_scoped");
		assertThat(out.at("/linear/enabledTools/0").asText()).isEqualTo("get_issue"); // the sidecar still filters too
		assertThat(out.at("/mine/url").asText()).isEqualTo("http://host.docker.internal:8080/api/mcp/proxy/mine");
		assertThat(out.at("/pw/command").asText()).isEqualTo("npx");
		assertThat(out.toString()).doesNotContain("SECRET");
	}

	@Test
	void aLegacySseEntryCannotBeProxiedSoItKeepsItsUrlButNeverItsHeaders() {
		JsonNode out = rewrite("{\"old\":{\"type\":\"sse\",\"url\":\"http://localhost:7000/sse\",\"headers\":{\"Authorization\":\"SECRET\"}}}");
		assertThat(out.at("/old/url").asText()).isEqualTo("http://host.docker.internal:7000/sse");
		assertThat(out.at("/old/headers").isMissingNode()).isTrue();
	}

	@Test
	void anEntryWhoseNameCannotBeAProxyPathIsLeftOut() {
		JsonNode out = rewrite("{\"we ird/name\":{\"type\":\"http\",\"url\":\"https://x.example/mcp\",\"headers\":{\"A\":\"SECRET\"}}}");
		assertThat(out.size()).isZero();
	}

	@Test
	void ownEndpointDetection() {
		assertThat(DockerMcpConfig.isOwnEndpoint("http://127.0.0.1:8080/api/mcp/memory", 8080)).isTrue();
		assertThat(DockerMcpConfig.isOwnEndpoint("http://127.0.0.1:9000/api/mcp/memory", 8080)).isFalse();
		assertThat(DockerMcpConfig.isOwnEndpoint("https://mcp.linear.app/mcp", 8080)).isFalse();
		assertThat(DockerMcpConfig.pointsAtBackend("http://localhost:8080/api/sessions", 8080)).isTrue();
		assertThat(DockerMcpConfig.pointsAtBackend("https://mcp.linear.app/mcp", 8080)).isFalse();
	}
}
