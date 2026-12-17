package de.pamir.agentic.ui.docker;

import tools.jackson.databind.JsonNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * The environment a Docker session's container gets (docs/plan/phase-27-docker-and-aggregate-sessions.md
 * decision 6): the allowlisted backend variables, then {@code docker.env-overrides}, then the session's own
 * {@code envVars}. Values are handed to the docker client through its process environment and passed with
 * {@code -e NAME} — they never reach a command line, the DB or a log.
 */
public final class DockerEnv {

	private static final Pattern LOOPBACK_URL = Pattern.compile("^(https?://)(localhost|127\\.0\\.0\\.1|\\[::1])([:/].*)?$");
	private static final List<String> CLAUDE_CREDENTIALS = List.of("ANTHROPIC_AUTH_TOKEN", "ANTHROPIC_API_KEY", "CLAUDE_CODE_OAUTH_TOKEN");

	private DockerEnv() {
	}

	public static Map<String, String> resolve(DockerSettings d, Function<String, String> hostEnv, JsonNode sessionEnvVars) {
		Map<String, String> env = new LinkedHashMap<>();
		for (String entry : d.envPassthrough()) {
			// NAME passes the host's NAME; INNER=HOST passes the host's HOST under the name INNER (one secret, a repo that wants another name for it)
			int eq = entry.indexOf('=');
			String name = eq < 0 ? entry : entry.substring(0, eq);
			String source = eq < 0 ? entry : entry.substring(eq + 1);
			String value = hostEnv.apply(source);
			if (value != null && !value.isEmpty()) {
				env.put(name, rewriteLoopback(value));
			}
		}
		for (String pair : d.envOverrides()) {
			int eq = pair.indexOf('=');
			env.put(pair.substring(0, eq), pair.substring(eq + 1));
		}
		if (sessionEnvVars != null && sessionEnvVars.isObject()) {
			sessionEnvVars.properties().forEach(e -> env.put(e.getKey(), e.getValue().asText()));
		}
		return env;
	}

	/** A gateway on the host's loopback is not reachable from the container under that name. */
	static String rewriteLoopback(String value) {
		var m = LOOPBACK_URL.matcher(value.strip());
		return m.matches() ? m.group(1) + "host.docker.internal" + (m.group(3) == null ? "" : m.group(3)) : value;
	}

	/** A human-readable reason when the provider has no credential inside the container, else null. */
	public static String missingCredentials(String provider, Map<String, String> env, Path codexAuthFile) {
		if ("codex".equals(provider)) {
			boolean ok = env.containsKey("OPENAI_API_KEY") || (codexAuthFile != null && Files.isRegularFile(codexAuthFile));
			return ok ? null : "Codex has no credential for Docker: run `codex login` on the host (its auth.json is copied "
					+ "into the session's home) or add OPENAI_API_KEY to Settings → Docker → environment passthrough";
		}
		boolean ok = CLAUDE_CREDENTIALS.stream().anyMatch(env::containsKey);
		return ok ? null : "Claude has no credential for Docker: export ANTHROPIC_AUTH_TOKEN (or ANTHROPIC_API_KEY / "
				+ "CLAUDE_CODE_OAUTH_TOKEN) in the environment Artus runs in and keep it in Settings → Docker → "
				+ "environment passthrough (a login stored in the macOS Keychain is not visible to a container)";
	}
}
