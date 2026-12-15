package de.pamir.agentic.ui.tools;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * How Artus runs the host process behind an {@code http} catalog entry (docs/plan/phase-29-auto-mode.md, "Managed bridges"):
 * a command that serves MCP over streamable HTTP on loopback — {@code mcp-proxy} around a stdio server, with
 * {@code mcp-remote} in between for an OAuth remote. {@code {port}} in {@code args} and in the entry's {@code server.url} is
 * replaced with the port Artus picked (or {@code port}, when fixed). {@code autostart} starts it with the backend, otherwise it
 * starts when a session first selects the tool. {@code signInPattern} (regex, optional) finds the authorisation URL in the
 * bridge's output; blank uses a default that matches an {@code https://…authorize…} link.
 */
public record BridgeSpec(String command, List<String> args, Map<String, String> env, Integer port, boolean autostart, String signInPattern) {

	public static final String PORT = "{port}";
	static final Set<String> LOOPBACK = Set.of("127.0.0.1", "localhost", "[::1]", "::1");
	private static final Set<String> BIND_FLAGS = Set.of("--host", "--bind", "--address", "--listen", "-H");

	public BridgeSpec {
		command = command == null ? "" : command.strip();
		args = args == null ? List.of() : List.copyOf(args);
		env = env == null ? Map.of() : Map.copyOf(env);
		signInPattern = signInPattern == null ? "" : signInPattern.strip();
	}

	/** The command's first word without its path — what must be installed on the host ({@code uvx}, {@code npx}). */
	public String program() {
		int slash = Math.max(command.lastIndexOf('/'), command.lastIndexOf('\\'));
		return slash >= 0 ? command.substring(slash + 1) : command;
	}

	public String substitute(String text, int actualPort) {
		return text.replace(PORT, Integer.toString(actualPort));
	}

	/** Throws {@link IllegalArgumentException} naming the entry when the spec could expose the bridge beyond loopback or cannot work. */
	public void validate(String entry, String url) {
		if (command.isEmpty()) {
			throw new IllegalArgumentException("tool '" + entry + "': a bridge needs a command");
		}
		if (url == null || url.isBlank()) {
			throw new IllegalArgumentException("tool '" + entry + "': a bridge entry needs an http server url (the address the bridge serves on)");
		}
		if (port != null && (port < 1024 || port > 65535)) {
			throw new IllegalArgumentException("tool '" + entry + "': bridge port must be 1024-65535");
		}
		boolean placeholder = url.contains(PORT);
		if (!placeholder && port == null && URI.create(url.replace(PORT, "1")).getPort() < 0) {
			throw new IllegalArgumentException("tool '" + entry + "': the bridge url needs a port or {port}");
		}
		String host = hostOf(url);
		if (host == null || !LOOPBACK.contains(host.toLowerCase(Locale.ROOT))) {
			throw new IllegalArgumentException("tool '" + entry + "': a bridge must serve on loopback (127.0.0.1 or localhost), not '" + host + "'");
		}
		for (int i = 0; i < args.size(); i++) {
			String a = args.get(i);
			String flag = a.contains("=") ? a.substring(0, a.indexOf('=')) : a;
			if (BIND_FLAGS.contains(flag)) {
				String value = a.contains("=") ? a.substring(a.indexOf('=') + 1) : i + 1 < args.size() ? args.get(i + 1) : "";
				if (!LOOPBACK.contains(value.toLowerCase(Locale.ROOT))) {
					throw new IllegalArgumentException("tool '" + entry + "': bridge argument " + flag + " must be loopback (127.0.0.1), not '" + value + "'");
				}
			}
		}
		if (!signInPattern.isEmpty()) {
			try {
				java.util.regex.Pattern.compile(signInPattern);
			} catch (RuntimeException e) {
				throw new IllegalArgumentException("tool '" + entry + "': bridge signInPattern is not a valid regex");
			}
		}
	}

	private static String hostOf(String url) {
		try {
			return URI.create(url.replace(PORT, "1")).getHost();
		} catch (RuntimeException e) {
			return null;
		}
	}
}
