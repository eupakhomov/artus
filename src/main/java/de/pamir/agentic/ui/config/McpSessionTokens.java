package de.pamir.agentic.ui.config;

import org.springframework.stereotype.Component;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-session credentials for the in-process MCP server (docs/plan/phase-27-docker-and-aggregate-sessions.md
 * decision A7). A Docker session must not hold the dashboard token — that would let a {@code
 * bypassPermissions} agent call the whole REST API (e.g. create a host session and escape). Its MCP entry carries
 * one of these instead: random, in memory only (a backend restart invalidates them; the MCP file is rewritten at
 * every spawn), valid solely on {@code /api/mcp/**} and solely for its own {@code sessionId}
 * (see {@link McpScopeFilter}).
 */
@Component
public class McpSessionTokens {

	private static final SecureRandom RANDOM = new SecureRandom();

	private final Map<String, UUID> bySecret = new ConcurrentHashMap<>();
	private final Map<UUID, String> bySession = new ConcurrentHashMap<>();

	/** Issues a fresh token for the session, revoking any earlier one. */
	public String mint(UUID sessionId) {
		byte[] bytes = new byte[32];
		RANDOM.nextBytes(bytes);
		String secret = "mcp_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
		String previous = bySession.put(sessionId, secret);
		if (previous != null) {
			bySecret.remove(previous);
		}
		bySecret.put(secret, sessionId);
		return secret;
	}

	public Optional<UUID> sessionFor(String secret) {
		return secret == null ? Optional.empty() : Optional.ofNullable(bySecret.get(secret));
	}

	public void revoke(UUID sessionId) {
		String secret = bySession.remove(sessionId);
		if (secret != null) {
			bySecret.remove(secret);
		}
	}
}
