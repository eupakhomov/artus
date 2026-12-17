package de.pamir.agentic.ui.tools;

import de.pamir.agentic.ui.config.SettingsRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Persisted tool catalog (docs/plan/phase-26-tool-catalog.md): the {@code tools.catalog} setting,
 * its test probe and the read-only import scan. Non-secret only — secrets are {@code ${VAR}}
 * references expanded from this process's environment (see {@link ToolCatalog}).
 */
@Service
public class ToolCatalogService {

	private static final Logger log = LoggerFactory.getLogger(ToolCatalogService.class);
	static final String KEY = "tools.catalog";
	private static final Duration TEST_BUDGET = Duration.ofSeconds(30);

	private final SettingsRepository repo;
	private final ObjectMapper mapper;
	private final Function<String, String> env;
	private final Path home;

	@Autowired
	public ToolCatalogService(SettingsRepository repo, ObjectMapper mapper) {
		this(repo, mapper, System::getenv, Path.of(System.getProperty("user.home")));
	}

	ToolCatalogService(SettingsRepository repo, ObjectMapper mapper, Function<String, String> env, Path home) {
		this.repo = repo;
		this.mapper = mapper;
		this.env = env;
		this.home = home;
	}

	private org.springframework.beans.factory.ObjectProvider<BridgeSupervisor> bridgeSupervisor;

	public Function<String, String> env() {
		return env;
	}

	public List<ToolEntry> entries() {
		String raw = repo.get(KEY).orElse("");
		try {
			return ToolCatalog.parse(raw, mapper);
		} catch (IllegalArgumentException e) {
			log.warn("stored tool catalog is invalid, treating as empty: {}", e.getMessage());
			return List.of();
		}
	}

	/** Replaces the catalog; throws {@link IllegalArgumentException} (400) on any invalid entry. */
	public List<ToolEntry> replace(JsonNode json) {
		List<ToolEntry> parsed = ToolCatalog.parse(json.toString(), mapper);
		repo.set(KEY, mapper.valueToTree(parsed).toString());
		return parsed;
	}

	/** Names of environment variables an entry references that this host has not set. */
	public List<String> missingEnv(ToolEntry e) {
		if (e.isPlugin() || e.server() == null) {
			return List.of();
		}
		return ToolCatalog.missingVars(e.server(), env);
	}

	/**
	 * Names among {@code selected} that cannot run in a Docker session (phase 27 decision 13): a plugin, or an
	 * {@code mcp} entry started by a {@code command}, whose entry is not flagged {@code docker}. {@code url}
	 * entries always work (a loopback URL is rewritten to the host gateway when the config is written).
	 */
	public List<String> dockerIncompatible(List<String> selected) {
		List<ToolEntry> all = entries();
		List<String> out = new ArrayList<>();
		for (String name : selected) {
			all.stream().filter(e -> e.name().equals(name)).findFirst().ifPresent(e -> {
				boolean stdio = e.isPlugin() || (e.server() != null && e.server().hasNonNull("command"));
				if (stdio && !e.docker()) {
					out.add(name);
				}
			});
		}
		return out;
	}

	/** Usage notes of the selected entries that have any, as one prompt block (null when none): "## <name>\n<notes>" per entry. */
	public String notesBlock(List<String> selected) {
		if (selected == null || selected.isEmpty()) {
			return null;
		}
		StringBuilder sb = new StringBuilder();
		for (String name : selected) {
			entries().stream().filter(e -> e.name().equals(name) && !e.notes().isBlank()).findFirst()
					.ifPresent(e -> sb.append(sb.isEmpty() ? "" : "\n\n").append("Notes for the '").append(e.name()).append("' tools (mcp__")
							.append(e.name()).append("__*):\n").append(e.notes()));
		}
		return sb.isEmpty() ? null : sb.toString();
	}

	public ToolCatalog.Resolution resolve(List<String> selected, boolean pluginDirsSupported, boolean allowedToolsSupported) {
		List<ToolEntry> all = entries();
		ToolCatalog.Resolution r = ToolCatalog.resolve(selected, all, pluginDirsSupported, allowedToolsSupported, env, mapper,
				stored -> PluginPaths.current(stored, home));
		// a bridge entry's url holds {port}: make sure its process serves, then write the real address
		for (ToolEntry e : all) {
			if (e.bridge() != null && selected.contains(e.name()) && r.servers().path(e.name()).isObject()) {
				try {
					((ObjectNode) r.servers().get(e.name())).put("url", supervisor().ensure(e));
				} catch (IllegalStateException ex) {
					throw new IllegalArgumentException(ex.getMessage()); // a session cannot start without its tool: a 400, never a silent drop
				}
			}
		}
		return r;
	}

	/** Why the bridge behind {@code name} cannot serve right now (program missing, failed, needs sign-in), else null; null for a non-bridge tool. */
	public String bridgeProblem(String name) {
		BridgeSupervisor sup = bridgeSupervisor == null ? null : bridgeSupervisor.getIfAvailable();
		if (sup == null) {
			return null;
		}
		ToolEntry e = entries().stream().filter(x -> x.name().equals(name) && x.bridge() != null).findFirst().orElse(null);
		if (e == null) {
			return null;
		}
		String missing = sup.missingProgram(e);
		if (missing != null) {
			return "tool '" + name + "' needs '" + missing + "' on this host (its bridge cannot start)";
		}
		return sup.status(name).map(s -> switch (s.state()) {
			case FAILED -> "tool '" + name + "': its bridge failed (" + s.error() + ") — restart it in Settings → Tools";
			case NEEDS_SIGN_IN -> "tool '" + name + "' needs a sign-in: " + s.signInUrl();
			default -> null;
		}).orElse(null);
	}

	public record BridgeView(String name, BridgeSupervisor.Status status, String missingProgram, boolean autostart) {
	}

	public List<BridgeView> bridges() {
		BridgeSupervisor sup = bridgeSupervisor == null ? null : bridgeSupervisor.getIfAvailable();
		if (sup == null) {
			return List.of();
		}
		return entries().stream().filter(e -> e.bridge() != null)
				.map(e -> new BridgeView(e.name(), sup.status(e.name()).orElse(null), sup.missingProgram(e), e.bridge().autostart())).toList();
	}

	public void restartBridge(String name) {
		bridges().stream().filter(b -> b.name().equals(name)).findFirst().orElseThrow(() -> new IllegalArgumentException("no bridge entry '" + name + "'"));
		supervisor().restart(name);
	}

	public void stopBridge(String name) {
		bridges().stream().filter(b -> b.name().equals(name)).findFirst().orElseThrow(() -> new IllegalArgumentException("no bridge entry '" + name + "'"));
		supervisor().stop(name);
	}

	/** Bridges are started lazily by the first session that selects them; absent in unit tests that never select one. */
	private BridgeSupervisor supervisor() {
		BridgeSupervisor b = bridgeSupervisor == null ? null : bridgeSupervisor.getIfAvailable();
		if (b == null) {
			throw new IllegalStateException("tool bridges are not available in this context");
		}
		return b;
	}

	@Autowired(required = false)
	void setBridgeSupervisor(org.springframework.beans.factory.ObjectProvider<BridgeSupervisor> provider) {
		this.bridgeSupervisor = provider;
	}

	/** Starts one catalog server and lists its tools; a plugin tests each of its servers. */
	public Map<String, McpProbe.Result> test(String name) {
		ToolEntry e = entries().stream().filter(x -> x.name().equals(name)).findFirst()
				.orElseThrow(() -> new IllegalArgumentException("unknown tool '" + name + "'"));
		McpProbe probe = new McpProbe(mapper, TEST_BUDGET);
		Map<String, McpProbe.Result> out = new java.util.LinkedHashMap<>();
		if (e.isPlugin()) {
			ObjectNode servers;
			try {
				servers = ToolCatalog.pluginServers(Path.of(PluginPaths.current(e.path(), home)), mapper);
			} catch (IllegalArgumentException ex) {
				out.put(e.name(), new McpProbe.Result(false, List.of(), ex.getMessage()));
				return out;
			}
			if (servers.isEmpty()) {
				// a skills/commands-only plugin: nothing to start, but the click still needs a visible outcome
				out.put(e.name(), new McpProbe.Result(false, List.of(), "no MCP servers in " + e.path()
						+ " (the plugin brings skills/commands only)"));
				return out;
			}
			for (var s : servers.properties()) {
				out.put(s.getKey(), probeExpanded(probe, s.getValue(), Path.of(PluginPaths.current(e.path(), home))));
			}
			return out;
		}
		List<String> missing = missingEnv(e);
		if (!missing.isEmpty()) {
			out.put(e.name(), new McpProbe.Result(false, List.of(), "environment variable "
					+ String.join(", ", missing) + " is not set on the Artus host"));
			return out;
		}
		JsonNode server = e.server();
		if (e.bridge() != null) {
			try {
				ObjectNode withUrl = ((ObjectNode) server).deepCopy();
				withUrl.put("url", supervisor().ensure(e)); // starts the bridge when it is not running, like a session would
				server = withUrl;
			} catch (IllegalStateException ex) {
				out.put(e.name(), new McpProbe.Result(false, List.of(), ex.getMessage()));
				return out;
			}
		}
		out.put(e.name(), probe.probe(ToolCatalog.expand(server, env, mapper)));
		return out;
	}

	private McpProbe.Result probeExpanded(McpProbe probe, JsonNode server, Path pluginDir) {
		JsonNode withRoot = ToolCatalog.expand(server, v -> "CLAUDE_PLUGIN_ROOT".equals(v) ? pluginDir.toString() : env.apply(v), mapper);
		return probe.probe(withRoot);
	}

	/** One importable thing found on this host: a user-level MCP server or an installed plugin. */
	public record Candidate(String name, String kind, String source, String path, JsonNode server, List<String> servers,
							String origin,
							/** {@code ${VAR}} placeholders that replaced literal {@code env}/{@code headers} values (decision 2) */
							List<String> redacted) {
	}

	/**
	 * Read-only scan (decision 3): {@code ~/.claude.json} {@code mcpServers}, Claude plugins from
	 * {@code ~/.claude/plugins/installed_plugins.json}, Codex plugins under {@code ~/.codex/.tmp/plugins/plugins}
	 * (the marketplace snapshot, one folder per plugin) and {@code ~/.codex/plugins/cache} (installed:
	 * {@code <marketplace>/<plugin>/<version>/}). Nothing is written. Literal {@code env}/{@code headers}
	 * values in a user-level server are the user's real secrets — they are replaced by {@code ${VAR}}
	 * placeholders, never copied (decision 2).
	 */
	public List<Candidate> scan() {
		List<Candidate> out = new ArrayList<>();
		scanClaudeUserServers(out);
		scanClaudePlugins(out);
		scanCodexPlugins(out, home.resolve(".codex/.tmp/plugins/plugins"), "codex marketplace");
		scanCodexCache(out, home.resolve(".codex/plugins/cache"));
		return out;
	}

	/**
	 * {@code env} values become {@code ${KEY}} (the variable the user most likely already exports),
	 * {@code headers} values {@code ${<SERVER>_<HEADER>}}; a value that is already a single {@code
	 * ${VAR}} reference is kept. Returns the placeholders introduced, in order.
	 */
	static List<String> redactSecrets(String serverName, ObjectNode server) {
		List<String> placeholders = new ArrayList<>();
		String prefix = serverName.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "_");
		for (String section : List.of("env", "headers")) {
			if (!(server.get(section) instanceof ObjectNode values)) {
				continue;
			}
			for (String key : new ArrayList<>(values.propertyNames())) {
				String value = values.path(key).asText("");
				if (REFERENCE.matcher(value).matches()) {
					continue;
				}
				String var = section.equals("env") ? key : prefix + "_" + key.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "_");
				values.put(key, "${" + var + "}");
				placeholders.add(var);
			}
		}
		return placeholders;
	}

	private static final java.util.regex.Pattern REFERENCE = java.util.regex.Pattern.compile("\\$\\{[A-Za-z_][A-Za-z0-9_]*}");

	private JsonNode readJson(Path file) {
		try {
			return Files.isRegularFile(file) ? mapper.readTree(Files.readString(file)) : null;
		} catch (IOException | RuntimeException e) {
			log.warn("import scan: cannot read {}: {}", file, e.getMessage());
			return null;
		}
	}

	private void scanClaudeUserServers(List<Candidate> out) {
		JsonNode root = readJson(home.resolve(".claude.json"));
		if (root == null) {
			return;
		}
		root.path("mcpServers").properties().forEach(e -> {
			if (e.getValue() instanceof ObjectNode s && (s.hasNonNull("command") || s.hasNonNull("url"))) {
				ObjectNode copy = s.deepCopy();
				List<String> redacted = redactSecrets(e.getKey(), copy);
				out.add(new Candidate(e.getKey(), ToolEntry.MCP, "claude", null, copy, List.of(e.getKey()), "~/.claude.json",
						redacted));
			}
		});
	}

	private void scanClaudePlugins(List<Candidate> out) {
		JsonNode root = readJson(home.resolve(".claude/plugins/installed_plugins.json"));
		if (root == null) {
			return;
		}
		root.path("plugins").properties().forEach(e -> {
			String name = e.getKey().contains("@") ? e.getKey().substring(0, e.getKey().indexOf('@')) : e.getKey();
			for (JsonNode install : e.getValue()) {
				String path = install.path("installPath").asText("");
				if (path.isEmpty() || !Files.isDirectory(Path.of(path))) {
					continue;
				}
				List<String> servers = serverNames(Path.of(path));
				// a plugin without an MCP server still brings skills/commands, which is why it is listed
				out.add(new Candidate(name, ToolEntry.PLUGIN, "claude", path, null, servers, e.getKey(), List.of()));
				break;
			}
		});
	}

	private void scanCodexPlugins(List<Candidate> out, Path dir, String origin) {
		if (!Files.isDirectory(dir)) {
			return;
		}
		try (Stream<Path> children = Files.list(dir)) {
			children.sorted().filter(Files::isDirectory).forEach(p -> {
				List<String> servers = serverNames(p);
				if (!servers.isEmpty()) {
					out.add(new Candidate(p.getFileName().toString(), ToolEntry.PLUGIN, "codex", p.toString(), null,
							servers, origin, List.of()));
				}
			});
		} catch (IOException e) {
			log.warn("import scan: cannot list {}: {}", dir, e.getMessage());
		}
	}

	/** Installed Codex plugins: {@code cache/<marketplace>/<plugin>/<version>/} — the newest version folder with an {@code .mcp.json}. */
	private void scanCodexCache(List<Candidate> out, Path cache) {
		if (!Files.isDirectory(cache)) {
			return;
		}
		try (Stream<Path> marketplaces = Files.list(cache)) {
			for (Path marketplace : marketplaces.filter(Files::isDirectory).sorted().toList()) {
				try (Stream<Path> plugins = Files.list(marketplace)) {
					for (Path plugin : plugins.filter(Files::isDirectory).sorted().toList()) {
						try (Stream<Path> versions = Files.list(plugin)) {
							versions.filter(Files::isDirectory).sorted(java.util.Comparator.reverseOrder())
									.filter(v -> !serverNames(v).isEmpty()).findFirst()
									.ifPresent(v -> out.add(new Candidate(plugin.getFileName().toString(), ToolEntry.PLUGIN,
											"codex", v.toString(), null, serverNames(v),
											"codex plugin " + plugin.getFileName() + "@" + marketplace.getFileName(), List.of())));
						}
					}
				}
			}
		} catch (IOException e) {
			log.warn("import scan: cannot list {}: {}", cache, e.getMessage());
		}
	}

	private List<String> serverNames(Path pluginDir) {
		try {
			return new ArrayList<>(ToolCatalog.pluginServers(pluginDir, mapper).propertyNames());
		} catch (IllegalArgumentException e) {
			return List.of();
		}
	}
}
