package de.pamir.agentic.ui.docker;

import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The part of the host's {@code ~/.codex/config.toml} a Docker session's Codex needs to reach the same model gateway: which
 * provider and model to use plus the {@code [model_providers.*]} tables (base URL, env key name, wire API) — for example a LiteLLM
 * proxy. Everything else (notify hooks that run host binaries, trusted project paths, MCP servers, plugins) stays on the host.
 * A loopback base URL is rewritten to the host gateway name, like the Claude gateway URL ({@link DockerEnv#rewriteLoopback}).
 */
public final class CodexConfigSubset {

	private static final Set<String> TOP_LEVEL_KEYS = Set.of("model", "model_reasoning_effort", "model_provider");
	private static final Pattern HEADER = Pattern.compile("^\\s*\\[\\[?\\s*([^\\]]+?)\\s*]]?\\s*(#.*)?$");
	private static final Pattern KEY_VALUE = Pattern.compile("^\\s*([A-Za-z0-9_.\\-\"]+)\\s*=\\s*(.*)$");
	private static final Pattern BASE_URL = Pattern.compile("^(\\s*base_url\\s*=\\s*\")([^\"]*)(\".*)$");

	private CodexConfigSubset() {
	}

	/** @return the container's {@code config.toml}, or an empty string when the host file defines nothing worth carrying over */
	public static String of(String hostToml) {
		if (hostToml == null || hostToml.isBlank()) {
			return "";
		}
		StringBuilder top = new StringBuilder();
		StringBuilder tables = new StringBuilder();
		boolean inKeptTable = false;
		boolean inTable = false;
		boolean any = false;
		for (String line : hostToml.split("\\R", -1)) {
			Matcher header = HEADER.matcher(line);
			if (header.matches() && !line.stripLeading().startsWith("#")) {
				inTable = true;
				String name = header.group(1).strip();
				inKeptTable = name.equals("model_providers") || name.startsWith("model_providers.");
				if (inKeptTable) {
					tables.append(line).append('\n');
					any = true;
				}
				continue;
			}
			if (!inTable) {
				Matcher kv = KEY_VALUE.matcher(line);
				if (kv.matches() && TOP_LEVEL_KEYS.contains(kv.group(1))) {
					top.append(line).append('\n');
					any = true;
				}
			} else if (inKeptTable) {
				tables.append(rewriteBaseUrl(line)).append('\n');
			}
		}
		return any ? top + (top.length() > 0 && tables.length() > 0 ? "\n" : "") + tables : "";
	}

	private static String rewriteBaseUrl(String line) {
		Matcher m = BASE_URL.matcher(line);
		return m.matches() ? m.group(1) + DockerEnv.rewriteLoopback(m.group(2)) + m.group(3) : line;
	}
}
