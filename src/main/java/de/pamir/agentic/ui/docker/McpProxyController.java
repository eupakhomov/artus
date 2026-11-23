package de.pamir.agentic.ui.docker;

import de.pamir.agentic.ui.config.AppProperties;
import de.pamir.agentic.ui.config.McpScopeFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Credential proxy for a Docker session's remote MCP servers (Linear, catalog http tools; decided 2026-11-23, phase 27).
 * The container's MCP copy points such an entry at {@code /api/mcp/proxy/<name>} with only its scoped token
 * ({@link DockerMcpConfig}); here the session is taken from that token (never from the request), the real URL and
 * headers come from the session's host-side MCP file (written by Artus, never mounted into the container), and the MCP
 * streamable-HTTP exchange is forwarded both ways — SSE responses are streamed, not buffered. The API key therefore
 * never enters the container, and the entry's {@code enabledTools} allow-list is enforced here too, not only by the
 * sidecar inside the container.
 */
@RestController
public class McpProxyController {

	private static final Logger log = LoggerFactory.getLogger(McpProxyController.class);
	/** Request headers of the MCP transport passed upstream; Authorization and everything else is dropped. */
	private static final List<String> FORWARD_REQUEST = List.of("Content-Type", "Accept", "Mcp-Session-Id", "Mcp-Protocol-Version",
			"Last-Event-ID");
	private static final List<String> FORWARD_RESPONSE = List.of("Content-Type", "Mcp-Session-Id", "Cache-Control");

	private final AppProperties props;
	private final ObjectMapper mapper;
	private final int serverPort;
	private final HttpClient http;

	@org.springframework.beans.factory.annotation.Autowired
	public McpProxyController(AppProperties props, ObjectMapper mapper, @Value("${server.port:8080}") int serverPort) {
		this(props, mapper, serverPort, HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
				.connectTimeout(Duration.ofSeconds(10)).build());
	}

	McpProxyController(AppProperties props, ObjectMapper mapper, int serverPort, HttpClient http) {
		this.props = props;
		this.mapper = mapper;
		this.serverPort = serverPort;
		this.http = http;
	}

	@RequestMapping(value = DockerMcpConfig.PROXY_PATH + "{name}", method = {RequestMethod.POST, RequestMethod.GET, RequestMethod.DELETE})
	public void proxy(@PathVariable String name, HttpServletRequest request, HttpServletResponse response) throws IOException {
		if (!(request.getAttribute(McpScopeFilter.ATTRIBUTE) instanceof UUID session)) {
			fail(response, HttpServletResponse.SC_FORBIDDEN, "the MCP proxy serves Docker sessions only (scoped token required)");
			return;
		}
		JsonNode entry = entry(session, name);
		if (entry == null) {
			fail(response, HttpServletResponse.SC_NOT_FOUND, "no proxied MCP server '" + name + "' for this session");
			return;
		}
		byte[] body = "POST".equalsIgnoreCase(request.getMethod()) ? request.getInputStream().readAllBytes() : new byte[0];
		String refused = refusedTool(body, entry.get("enabledTools"));
		if (refused != null) {
			fail(response, HttpServletResponse.SC_FORBIDDEN, "MCP tool '" + refused + "' of '" + name + "' is not enabled for this session");
			return;
		}
		HttpRequest.Builder upstream = HttpRequest.newBuilder(URI.create(entry.get("url").asText()))
				.method(request.getMethod().toUpperCase(), body.length == 0 && !"POST".equalsIgnoreCase(request.getMethod())
						? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
		for (String h : FORWARD_REQUEST) {
			String v = request.getHeader(h);
			if (v != null) {
				upstream.header(h, v);
			}
		}
		if (entry.get("headers") instanceof tools.jackson.databind.node.ObjectNode headers) {
			for (var e : headers.properties()) {
				upstream.setHeader(e.getKey(), e.getValue().asText());
			}
		}
		HttpResponse<InputStream> answer;
		try {
			answer = http.send(upstream.build(), HttpResponse.BodyHandlers.ofInputStream());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			fail(response, HttpServletResponse.SC_BAD_GATEWAY, "interrupted");
			return;
		} catch (IOException | IllegalArgumentException e) {
			log.warn("session {}: MCP proxy to '{}' failed: {}", session, name, e.getMessage());
			fail(response, HttpServletResponse.SC_BAD_GATEWAY, "upstream MCP server '" + name + "' unreachable");
			return;
		}
		response.setStatus(answer.statusCode());
		for (String h : FORWARD_RESPONSE) {
			answer.headers().firstValue(h).ifPresent(v -> response.setHeader(h, v));
		}
		// stream chunk by chunk: an SSE response (tool progress, server notifications) must reach the client as it arrives
		try (InputStream in = answer.body()) {
			OutputStream out = response.getOutputStream();
			byte[] buf = new byte[8192];
			int n;
			while ((n = in.read(buf)) >= 0) {
				out.write(buf, 0, n);
				out.flush();
			}
		} catch (IOException e) {
			log.debug("session {}: MCP proxy stream to '{}' ended: {}", session, name, e.getMessage()); // client went away
		}
	}

	/** The session's own host-side entry {@code name}: an http entry that does not point at this backend, else null. */
	private JsonNode entry(UUID session, String name) {
		if (!DockerMcpConfig.PROXY_NAME.matcher(name).matches()) {
			return null;
		}
		Path file = Path.of(props.worktreeRoot()).resolve(".mcp").resolve(session + ".json");
		JsonNode entry;
		try {
			entry = mapper.readTree(Files.readString(file)).get(name);
		} catch (IOException | RuntimeException e) {
			return null;
		}
		if (entry == null || !entry.hasNonNull("url") || "sse".equalsIgnoreCase(entry.path("type").asText(""))) {
			return null;
		}
		String url = entry.get("url").asText();
		if (!(url.startsWith("http://") || url.startsWith("https://")) || DockerMcpConfig.pointsAtBackend(url, serverPort)) {
			return null;
		}
		return entry;
	}

	/** The first {@code tools/call} in the JSON-RPC body (object or batch) naming a tool outside {@code enabledTools}, or null. */
	String refusedTool(byte[] body, JsonNode enabledTools) {
		if (body.length == 0 || enabledTools == null || !enabledTools.isArray()) {
			return null;
		}
		Set<String> allowed = new HashSet<>();
		enabledTools.forEach(t -> allowed.add(t.asText()));
		JsonNode root;
		try {
			root = mapper.readTree(body);
		} catch (RuntimeException e) {
			return null; // not JSON-RPC: the upstream server rejects it, nothing can be called
		}
		for (JsonNode message : root.isArray() ? root : List.of(root)) {
			if ("tools/call".equals(message.path("method").asText(""))) {
				String tool = message.path("params").path("name").asText("");
				if (!allowed.contains(tool)) {
					return tool;
				}
			}
		}
		return null;
	}

	private static void fail(HttpServletResponse response, int status, String detail) throws IOException {
		response.setStatus(status);
		response.setContentType("application/problem+json");
		response.getWriter().write("{\"status\":" + status + ",\"detail\":\"" + detail.replace("\"", "'") + "\"}");
	}
}
