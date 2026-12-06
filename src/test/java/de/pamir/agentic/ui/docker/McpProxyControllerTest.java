package de.pamir.agentic.ui.docker;

import com.sun.net.httpserver.HttpServer;
import de.pamir.agentic.ui.config.AppProperties;
import de.pamir.agentic.ui.config.McpScopeFilter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.ObjectMapper;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/** The credential proxy against a real local HTTP server standing in for a remote MCP server (Linear). */
class McpProxyControllerTest {

	@TempDir
	Path root;
	private HttpServer upstream;
	private final List<Map<String, String>> seen = new CopyOnWriteArrayList<>();
	private final List<String> bodies = new CopyOnWriteArrayList<>();
	private McpProxyController proxy;
	private final UUID session = UUID.randomUUID();
	private final ObjectMapper mapper = new ObjectMapper();

	@BeforeEach
	void setUp() throws Exception {
		upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		upstream.createContext("/mcp", exchange -> {
			seen.add(Map.of(
					"authorization", String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")),
					"session", String.valueOf(exchange.getRequestHeaders().getFirst("Mcp-Session-Id")),
					"method", exchange.getRequestMethod()));
			bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
			exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
			exchange.getResponseHeaders().add("Mcp-Session-Id", "upstream-session-1");
			exchange.sendResponseHeaders(200, 0);
			try (OutputStream out = exchange.getResponseBody()) {
				out.write("event: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}\n\n".getBytes(StandardCharsets.UTF_8));
				out.flush();
				out.write("event: message\ndata: {\"second\":true}\n\n".getBytes(StandardCharsets.UTF_8));
			}
		});
		upstream.start();
		String url = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/mcp";
		Files.createDirectories(root.resolve(".mcp"));
		Files.writeString(root.resolve(".mcp").resolve(session + ".json"), "{"
				+ "\"linear\":{\"type\":\"http\",\"url\":\"" + url + "\",\"headers\":{\"Authorization\":\"lin_api_SECRET\"},"
				+ "\"enabledTools\":[\"get_issue\",\"list_issues\"]},"
				+ "\"open\":{\"type\":\"http\",\"url\":\"" + url + "\"},"
				+ "\"self\":{\"type\":\"http\",\"url\":\"http://127.0.0.1:8080/api/sessions\"},"
				+ "\"old\":{\"type\":\"sse\",\"url\":\"" + url + "\"}}");
		AppProperties props = new AppProperties(root.toString(), root.toString(), "/skills", "/memory", 4, "t", "", "", "logs", 30,
				65536, 1048576, Map.of());
		proxy = new McpProxyController(props, mapper, 8080);
	}

	@AfterEach
	void tearDown() {
		upstream.stop(0);
	}

	private MockHttpServletResponse call(String name, String body, UUID scoped) throws Exception {
		MockHttpServletRequest req = new MockHttpServletRequest("POST", DockerMcpConfig.PROXY_PATH + name);
		req.setContent(body.getBytes(StandardCharsets.UTF_8));
		req.addHeader("Content-Type", "application/json");
		req.addHeader("Accept", "application/json, text/event-stream");
		req.addHeader("Mcp-Session-Id", "client-session-7");
		req.addHeader("Authorization", "Bearer mcp_scoped_token");
		if (scoped != null) {
			req.setAttribute(McpScopeFilter.ATTRIBUTE, scoped);
		}
		MockHttpServletResponse resp = new MockHttpServletResponse();
		proxy.proxy(name, req, resp);
		return resp;
	}

	private static String toolCall(String tool) {
		return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool + "\",\"arguments\":{}}}";
	}

	@Test
	void forwardsWithTheHostSideCredentialAndStreamsTheAnswerBack() throws Exception {
		MockHttpServletResponse resp = call("linear", toolCall("get_issue"), session);

		assertThat(resp.getStatus()).isEqualTo(200);
		assertThat(resp.getContentAsString()).contains("\"result\":{}", "\"second\":true");
		assertThat(resp.getHeader("Content-Type")).isEqualTo("text/event-stream");
		assertThat(resp.getHeader("Mcp-Session-Id")).isEqualTo("upstream-session-1");
		assertThat(seen).hasSize(1);
		assertThat(seen.get(0)).containsEntry("authorization", "lin_api_SECRET")   // the real key, added on the host
				.containsEntry("session", "client-session-7");
		assertThat(bodies.get(0)).contains("get_issue");
	}

	@Test
	void theContainersOwnTokenNeverReachesTheUpstreamServer() throws Exception {
		call("open", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}", session);
		assertThat(seen.get(0).get("authorization")).isEqualTo("null"); // dropped, and the entry has none of its own
	}

	@Test
	void aToolOutsideTheEntrysAllowListIsRefusedHereNotOnlyInTheContainer() throws Exception {
		MockHttpServletResponse resp = call("linear", "[" + toolCall("get_issue") + "," + toolCall("delete_issue") + "]", session);
		assertThat(resp.getStatus()).isEqualTo(403);
		assertThat(resp.getContentAsString()).contains("delete_issue");
		assertThat(seen).isEmpty();
	}

	@Test
	void onlyAScopedContainerTokenMayUseItAndOnlyForItsOwnRemoteEntries() throws Exception {
		assertThat(call("linear", toolCall("get_issue"), null).getStatus()).isEqualTo(403);                 // no scoped token
		assertThat(call("linear", toolCall("get_issue"), UUID.randomUUID()).getStatus()).isEqualTo(404);    // another session: no file
		assertThat(call("nope", toolCall("x"), session).getStatus()).isEqualTo(404);
		assertThat(call("self", toolCall("x"), session).getStatus()).isEqualTo(404);                       // never Artus itself
		assertThat(call("old", toolCall("x"), session).getStatus()).isEqualTo(404);                        // legacy SSE: not proxied
		assertThat(call("..%2Fx", toolCall("x"), session).getStatus()).isEqualTo(404);
		assertThat(seen).isEmpty();
	}
}
