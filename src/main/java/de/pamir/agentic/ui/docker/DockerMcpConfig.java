package de.pamir.agentic.ui.docker;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Rewrites a session's MCP config for use inside its container (docs/plan/phase-27-docker-and-aggregate-sessions.md
 * decisions A7/A13, and the credential proxy of 2026-11-23). The container must never hold a credential it could use
 * outside Artus's control, so:
 * <ul>
 *   <li>the entry that is this backend's own in-process MCP server is re-pointed at {@code host.docker.internal} and
 *       gets the session's scoped token instead of the dashboard token;</li>
 *   <li>every other {@code http} entry (Linear, catalog tools — their headers carry API keys) is replaced by a pointer
 *       to {@link McpProxyController} ({@code /api/mcp/proxy/<name>}) carrying only the scoped token: the backend looks
 *       the real URL and headers up in the session's host-side MCP file and forwards the request;</li>
 *   <li>a legacy {@code sse} entry cannot be proxied (its transport hands out its own endpoint URLs), so it keeps its URL
 *       (loopback re-pointed at the host gateway) but loses its headers — it works only if it needs no credential;</li>
 *   <li>stdio entries are untouched (they run inside the container by design, catalog {@code docker: true}).</li>
 * </ul>
 * Pure.
 */
public final class DockerMcpConfig {

	public static final String HOST = "host.docker.internal";
	public static final String PROXY_PATH = "/api/mcp/proxy/";
	/** Entry names that may appear in the proxy path as-is; any other http entry is left out of the container copy. */
	public static final Pattern PROXY_NAME = Pattern.compile("[A-Za-z0-9_.-]{1,64}");
	private static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1", "[::1]", "::1");

	private DockerMcpConfig() {
	}

	/** @param backendPort the port this backend listens on; an entry on it under {@code /api/mcp/} is "ours" */
	public static JsonNode forContainer(JsonNode config, int backendPort, String scopedToken, ObjectMapper mapper) {
		if (!(config instanceof ObjectNode servers)) {
			return config;
		}
		ObjectNode out = mapper.createObjectNode();
		for (var entry : servers.properties()) {
			JsonNode server = entry.getValue();
			JsonNode rewritten = server instanceof ObjectNode block && block.hasNonNull("url")
					? rewriteUrlEntry(entry.getKey(), block, backendPort, scopedToken) : server;
			if (rewritten != null) {
				out.set(entry.getKey(), rewritten);
			}
		}
		return out;
	}

	/** True when {@code url} is this backend's own in-process MCP endpoint (never proxied, never a proxy target). */
	public static boolean isOwnEndpoint(String url, int backendPort) {
		try {
			URI uri = new URI(url);
			return isLoopback(uri) && uri.getPort() == backendPort && uri.getRawPath() != null
					&& uri.getRawPath().startsWith("/api/mcp/");
		} catch (URISyntaxException e) {
			return false;
		}
	}

	/** True when {@code url} is this backend itself (any path) — the proxy never forwards there. */
	public static boolean pointsAtBackend(String url, int backendPort) {
		try {
			URI uri = new URI(url);
			return isLoopback(uri) && uri.getPort() == backendPort;
		} catch (URISyntaxException e) {
			return true;
		}
	}

	private static ObjectNode rewriteUrlEntry(String name, ObjectNode block, int backendPort, String scopedToken) {
		ObjectNode copy = block.deepCopy();
		URI uri;
		try {
			uri = new URI(block.get("url").asText());
		} catch (URISyntaxException e) {
			copy.remove("headers");
			return copy;
		}
		String path = uri.getRawPath() == null ? "" : uri.getRawPath();
		if (isLoopback(uri) && uri.getPort() == backendPort && path.startsWith("/api/mcp/")) {
			copy.put("url", toGateway(uri));
			ObjectNode headers = copy.has("headers") && copy.get("headers") instanceof ObjectNode h ? h : copy.putObject("headers");
			headers.put("Authorization", "Bearer " + scopedToken);
			return copy;
		}
		if ("sse".equalsIgnoreCase(block.path("type").asText(""))) {
			copy.remove("headers");
			if (isLoopback(uri)) {
				copy.put("url", toGateway(uri));
			}
			return copy;
		}
		if (!PROXY_NAME.matcher(name).matches()) {
			return null; // cannot be addressed through the proxy; never hand its credential to the container
		}
		copy.put("url", "http://" + HOST + ":" + backendPort + PROXY_PATH + name);
		copy.remove("headers");
		copy.putObject("headers").put("Authorization", "Bearer " + scopedToken);
		return copy;
	}

	private static boolean isLoopback(URI uri) {
		String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase();
		return LOOPBACK.contains(host) || LOOPBACK.contains("[" + host + "]");
	}

	private static String toGateway(URI uri) {
		int port = uri.getPort();
		return uri.getScheme() + "://" + HOST + (port < 0 ? "" : ":" + port) + (uri.getRawPath() == null ? "" : uri.getRawPath())
				+ (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
	}
}
