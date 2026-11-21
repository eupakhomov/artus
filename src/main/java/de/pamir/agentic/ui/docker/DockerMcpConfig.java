package de.pamir.agentic.ui.docker;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Set;

/**
 * Rewrites a session's MCP config for use inside its container (docs/plan/phase-27-docker-and-aggregate-sessions.md
 * decisions A7/A13): an {@code http} entry pointing at the host's loopback is re-pointed at {@code
 * host.docker.internal}, and the entry that is this backend's own in-process MCP server gets the session's scoped
 * token instead of whatever credential it carried (the dashboard token). Entries that are not URLs (stdio) and
 * remote URLs (Linear) are untouched. Pure.
 */
public final class DockerMcpConfig {

	public static final String HOST = "host.docker.internal";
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
			out.set(entry.getKey(), server instanceof ObjectNode block && block.hasNonNull("url")
					? rewriteUrlEntry(block, backendPort, scopedToken) : server);
		}
		return out;
	}

	private static ObjectNode rewriteUrlEntry(ObjectNode block, int backendPort, String scopedToken) {
		ObjectNode copy = block.deepCopy();
		URI uri;
		try {
			uri = new URI(block.get("url").asText());
		} catch (URISyntaxException e) {
			return copy;
		}
		String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase();
		if (!LOOPBACK.contains(host) && !LOOPBACK.contains("[" + host + "]")) {
			return copy;
		}
		int port = uri.getPort();
		String path = uri.getRawPath() == null ? "" : uri.getRawPath();
		copy.put("url", uri.getScheme() + "://" + HOST + (port < 0 ? "" : ":" + port) + path
				+ (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery()));
		if (port == backendPort && path.startsWith("/api/mcp/")) {
			ObjectNode headers = copy.has("headers") && copy.get("headers") instanceof ObjectNode h ? h : copy.putObject("headers");
			headers.put("Authorization", "Bearer " + scopedToken);
		}
		return copy;
	}
}
