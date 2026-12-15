package de.pamir.agentic.ui.tools;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The {@code bridge} block of a catalog entry (phase 29, managed bridges): parsing and the loopback-only rule. */
class ToolCatalogBridgeTest {

	private final ObjectMapper mapper = new JsonMapper();

	private static String entry(String url, String bridge) {
		return "[{\"name\":\"bq\",\"kind\":\"mcp\",\"server\":{\"type\":\"http\",\"url\":\"" + url + "\"},\"bridge\":" + bridge + "}]";
	}

	@Test
	void aBridgeEntryParsesWithItsDefaults() {
		List<ToolEntry> parsed = ToolCatalog.parse(entry("http://127.0.0.1:{port}/mcp",
				"{\"command\":\"uvx\",\"args\":[\"mcp-proxy\",\"--host\",\"127.0.0.1\",\"--port\",\"{port}\"],\"env\":{\"A\":\"b\"},\"autostart\":true}"), mapper);

		BridgeSpec b = parsed.getFirst().bridge();
		assertThat(b.command()).isEqualTo("uvx");
		assertThat(b.args()).containsExactly("mcp-proxy", "--host", "127.0.0.1", "--port", "{port}");
		assertThat(b.env()).containsEntry("A", "b");
		assertThat(b.autostart()).isTrue();
		assertThat(b.port()).isNull();
		assertThat(b.substitute("--port={port}", 4711)).isEqualTo("--port=4711");
	}

	@Test
	void anEntryWithoutABridgeKeepsNullAndTheProgramNameIsTheCommandsLastSegment() {
		assertThat(ToolCatalog.parse("[{\"name\":\"x\",\"kind\":\"mcp\",\"server\":{\"url\":\"https://h\"}}]", mapper).getFirst().bridge()).isNull();
		assertThat(new BridgeSpec("/opt/homebrew/bin/uvx", null, null, null, false, null).program()).isEqualTo("uvx");
	}

	@Test
	void aBridgeMustServeOnLoopback() {
		assertThatThrownBy(() -> ToolCatalog.parse(entry("http://0.0.0.0:{port}/mcp", "{\"command\":\"uvx\"}"), mapper)).hasMessageContaining("loopback");
		assertThatThrownBy(() -> ToolCatalog.parse(entry("http://example.com:9000/mcp", "{\"command\":\"uvx\"}"), mapper)).hasMessageContaining("loopback");
		assertThatThrownBy(() -> ToolCatalog.parse(entry("http://127.0.0.1:{port}/mcp", "{\"command\":\"uvx\",\"args\":[\"--host\",\"0.0.0.0\"]}"), mapper))
				.hasMessageContaining("--host must be loopback");
		assertThatThrownBy(() -> ToolCatalog.parse(entry("http://127.0.0.1:{port}/mcp", "{\"command\":\"uvx\",\"args\":[\"--bind=10.0.0.1\"]}"), mapper))
				.hasMessageContaining("--bind must be loopback");
		assertThat(ToolCatalog.parse(entry("http://localhost:{port}/mcp", "{\"command\":\"uvx\",\"args\":[\"--host=localhost\"]}"), mapper)).hasSize(1);
	}

	@Test
	void aBridgeNeedsACommandAPortAndAnHttpServer() {
		assertThatThrownBy(() -> ToolCatalog.parse(entry("http://127.0.0.1:{port}/mcp", "{\"command\":\" \"}"), mapper)).hasMessageContaining("needs a command");
		assertThatThrownBy(() -> ToolCatalog.parse(entry("http://127.0.0.1/mcp", "{\"command\":\"uvx\"}"), mapper)).hasMessageContaining("port");
		assertThat(ToolCatalog.parse(entry("http://127.0.0.1:8765/mcp", "{\"command\":\"uvx\"}"), mapper)).hasSize(1);
		assertThatThrownBy(() -> ToolCatalog.parse(entry("http://127.0.0.1:{port}/mcp", "{\"command\":\"uvx\",\"port\":80}"), mapper)).hasMessageContaining("1024-65535");
		assertThatThrownBy(() -> ToolCatalog.parse("[{\"name\":\"x\",\"kind\":\"mcp\",\"server\":{\"command\":\"npx\"},\"bridge\":{\"command\":\"uvx\"}}]", mapper))
				.hasMessageContaining("serves HTTP");
		assertThatThrownBy(() -> ToolCatalog.parse(entry("http://127.0.0.1:{port}/mcp", "{\"command\":\"uvx\",\"signInPattern\":\"(\"}"), mapper)).hasMessageContaining("regex");
	}

	@Test
	void aMalformedVariableInTheBridgeIsRejectedLikeAnywhereElse() {
		assertThatThrownBy(() -> ToolCatalog.parse(entry("http://127.0.0.1:{port}/mcp", "{\"command\":\"uvx\",\"args\":[\"${oops\"]}"), mapper)).hasMessageContaining("malformed");
	}
}
