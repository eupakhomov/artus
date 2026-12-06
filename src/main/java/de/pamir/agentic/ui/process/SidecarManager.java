package de.pamir.agentic.ui.process;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import de.pamir.agentic.ui.config.AppProperties;
import de.pamir.agentic.ui.config.SettingsService;
import de.pamir.agentic.ui.docker.DockerCommandBuilder;
import de.pamir.agentic.ui.session.ProviderCapabilities;
import de.pamir.agentic.ui.session.ProviderCatalog;
import de.pamir.agentic.ui.session.SessionEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import de.pamir.agentic.ui.tools.PluginPaths;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Spawns and tracks one sidecar per session, building CLI args from the session row.
 *
 * <p>Also a {@link SmartLifecycle} so the sidecars stop <em>before</em> the web server's graceful phase. A live sidecar's MCP client
 * holds long-lived streams to {@code /api/mcp/**}; Tomcat's graceful shutdown waits for in-flight requests, those streams only end
 * when the sidecars exit, and with the sidecars stopped in a {@code @PreDestroy} (which runs after the web server) each side waited
 * for the other until the phase timeout — longer than {@code stop.sh} waits, hence the SIGKILLs.
 */
@Component
public class SidecarManager implements SmartLifecycle {

	private static final Path USER_HOME = Path.of(System.getProperty("user.home"));

	private static final Logger log = LoggerFactory.getLogger(SidecarManager.class);

	private final AppProperties props;
	private final ObjectMapper mapper;
	private final ProviderCatalog catalog;
	private final Map<UUID, SidecarHandle> handles = new ConcurrentHashMap<>();
	private volatile boolean running;
	/** Set once shutdown began: a sidecar spawned now would outlive the backend (a background tick can still fire while the web phase drains). */
	private volatile boolean stopping;
	/** Phase 27: null in unit tests that build the manager without Docker support. */
	private final DockerLauncher dockerLauncher;

	public SidecarManager(AppProperties props, ObjectMapper mapper, ProviderCatalog catalog) {
		this(props, mapper, catalog, null);
	}

	@Autowired
	public SidecarManager(AppProperties props, ObjectMapper mapper, ProviderCatalog catalog, DockerLauncher dockerLauncher) {
		this.props = props;
		this.mapper = mapper;
		this.catalog = catalog;
		this.dockerLauncher = dockerLauncher;
	}

	public SidecarHandle spawn(SessionEntity session, Path mcpConfigFile, boolean resume,
							   Consumer<JsonNode> onEvent, BiConsumer<SidecarHandle, Integer> onExit) {
		return spawn(session, mcpConfigFile, resume, null, onEvent, onExit);
	}

	/**
	 * @param extraSystemPrompt appended alongside the session's own {@code instructions} in
	 *                          {@code --append-system-prompt} — used for the memory episodic
	 *                          window (docs/plan/phase-5.3-memory-reflection.md), computed fresh
	 *                          on every spawn (including resume/wake) rather than stored, so a
	 *                          park→wake picks up episodes reflected meanwhile for free.
	 */
	public SidecarHandle spawn(SessionEntity session, Path mcpConfigFile, boolean resume, String extraSystemPrompt,
							   Consumer<JsonNode> onEvent, BiConsumer<SidecarHandle, Integer> onExit) {
		if (stopping) {
			throw new IllegalStateException("the backend is shutting down — not starting a sidecar");
		}
		AppProperties.Provider provider = props.providers().get(session.provider());
		if (provider == null) {
			throw new IllegalArgumentException("unknown provider: " + session.provider());
		}
		List<String> command = new ArrayList<>();
		Map<String, String> dockerEnv = null;
		if (session.dockerEnabled()) {
			// phase 27 track A: the same sidecar command, run by `docker run -i` with identity-path mounts; the
			// launcher swaps in a container MCP config (scoped token) and owns the home / uid / env
			if (dockerLauncher == null) {
				throw new IllegalStateException("session " + session.id() + " is a Docker session but Docker support is not available");
			}
			dockerLauncher.clearStale(session.id());
			Path containerMcp = dockerLauncher.containerMcpConfig(session, mcpConfigFile);
			List<String> inner = new ArrayList<>(DockerCommandBuilder.containerCommand(provider.command()));
			inner.addAll(buildArgs(session, containerMcp, resume, extraSystemPrompt));
			Map<String, String> sidecarEnv = new LinkedHashMap<>();
			applySidecarEnvironment(session, sidecarEnv);
			DockerLauncher.Plan plan = dockerLauncher.plan(session, inner, containerMcp, sidecarEnv);
			command.addAll(plan.argv());
			dockerEnv = plan.env();
		} else {
			command.addAll(hostCommand(session.provider(), provider));
			command.addAll(buildArgs(session, mcpConfigFile, resume, extraSystemPrompt));
		}

		ProcessBuilder builder = new ProcessBuilder(command).directory(Path.of(session.worktreePath()).toFile());
		if (dockerEnv != null) {
			// values reach the container through the docker client's own environment (`-e NAME`), never the argv
			builder.environment().putAll(dockerEnv);
		} else {
			applySidecarEnvironment(session, builder.environment());
		}
		try {
			Process process = builder.start();
			Path stderrLog = Path.of(props.logDir(), "sidecar", session.id() + ".log");
			SidecarHandle handle = new SidecarHandle(session.id(), process, mapper, stderrLog, onEvent, (h, code) -> {
				handles.remove(session.id(), h);
				deletePidFile(session);
				if (session.dockerEnabled() && dockerLauncher != null) {
					dockerLauncher.onExit(session.id()); // revoke the scoped token, kill a container the client left behind
				}
				onExit.accept(h, code);
			});
			// handles.put before watchExit: a process that's already dead on arrival must not be
			// able to fire the exit callback (removing an entry that was never inserted) before
			// the entry actually exists — see docs/plan/phase-10-review-followups.md R5.
			handles.put(session.id(), handle);
			handle.watchExit();
			writePidFile(session, handle.pid());
			log.info("session {}: sidecar pid {} spawned{} ({})", session.id(), handle.pid(),
					session.dockerEnabled() ? " in docker" : "", String.join(" ", command));
			return handle;
		} catch (IOException e) {
			throw new IllegalStateException("failed to start sidecar: " + e.getMessage()
					+ " (is node on the backend's PATH?)", e);
		}
	}

	/** PID file inside the worktree lets a restarted backend kill orphans from a kill -9'd predecessor. */
	private void writePidFile(SessionEntity session, long pid) {
		try {
			Files.writeString(pidFile(session), Long.toString(pid));
		} catch (IOException e) {
			log.warn("session {}: cannot write pid file: {}", session.id(), e.getMessage());
		}
	}

	private void deletePidFile(SessionEntity session) {
		try {
			Files.deleteIfExists(pidFile(session));
		} catch (IOException ignored) {
			// worktree may already be gone
		}
	}

	public static Path pidFile(SessionEntity session) {
		return Path.of(session.worktreePath(), ".artus.pid");
	}

	/** Startup sweep: a kill -9'd backend leaves the container running even after its docker client is reaped. */
	public void killOrphanContainer(SessionEntity session) {
		if (session.dockerEnabled() && dockerLauncher != null) {
			dockerLauncher.onExit(session.id());
		}
	}

	/** Close: drop the Docker session's home dir and container MCP copy (no-op for a host session). */
	public void removeDockerFiles(SessionEntity session) {
		if (session.dockerEnabled() && dockerLauncher != null) {
			dockerLauncher.removeSessionFiles(session.id());
		}
	}

	public SidecarHandle handle(UUID sessionId) {
		SidecarHandle handle = handles.get(sessionId);
		if (handle == null || !handle.isAlive()) {
			throw new IllegalStateException("no live sidecar for session " + sessionId);
		}
		return handle;
	}

	public boolean hasLiveHandle(UUID sessionId) {
		SidecarHandle handle = handles.get(sessionId);
		return handle != null && handle.isAlive();
	}

	public void terminate(UUID sessionId) {
		SidecarHandle handle = handles.remove(sessionId);
		if (handle != null) {
			handle.terminate();
		}
	}

	/** Test seam: registers an already-running handle as if {@link #spawn} had started it. */
	void adopt(UUID sessionId, SidecarHandle handle) {
		handles.put(sessionId, handle);
	}

	/**
	 * Stops every sidecar at once: each {@link SidecarHandle#terminate()} may block up to 5 s (+2 s) for a sidecar that is finishing
	 * a turn, so one after another N sessions could outlast any sensible stop timeout.
	 */
	void terminateAll() {
		List<UUID> ids = List.copyOf(handles.keySet());
		log.info("terminating {} sidecar(s)", ids.size());
		List<Thread> workers = ids.stream().map(id -> Thread.ofVirtual().name("sidecar-stop-" + id).start(() -> {
			try {
				terminate(id);
			} catch (RuntimeException e) {
				log.warn("session {}: terminating the sidecar failed: {}", id, e.getMessage());
			}
		})).toList();
		for (Thread worker : workers) {
			try {
				worker.join();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return; // the shutdown phase gave up on us: whatever is left is cleaned up by stop.sh / the startup sweep
			}
		}
	}

	@Override
	public void start() {
		running = true;
	}

	@Override
	public void stop() {
		stopping = true;
		running = false;
		terminateAll();
	}

	@Override
	public boolean isRunning() {
		return running;
	}

	/** Highest phase = stopped first, ahead of the web server's graceful phase ({@code DEFAULT_PHASE - 1024}). */
	@Override
	public int getPhase() {
		return SmartLifecycle.DEFAULT_PHASE;
	}

	/**
	 * The provider's sidecar command with {@code --probe-models}: it prints the provider's models as one
	 * {@code models_available} line and exits, without a session, a worktree or a prompt ({@code ModelProbeService}).
	 */
	public List<String> probeCommand(String providerId) {
		AppProperties.Provider provider = props.providers().get(providerId);
		if (provider == null) {
			throw new IllegalArgumentException("unknown provider: " + providerId);
		}
		List<String> command = new ArrayList<>(hostCommand(providerId, provider));
		command.add("--probe-models");
		return command;
	}

	/** The launch command as run on the host: relative launcher paths resolved, the built script checked. */
	private static List<String> hostCommand(String providerId, AppProperties.Provider provider) {
		List<String> command = new ArrayList<>();
		for (String part : provider.command()) {
			// relative launcher paths (e.g. sidecar/dist/index.js) resolve against the app's cwd
			command.add(part.contains("/") && !Path.of(part).isAbsolute()
					? Path.of(part).toAbsolutePath().normalize().toString()
					: part);
		}
		// Fail with an actionable message instead of letting node die with MODULE_NOT_FOUND on a
		// fresh clone (dist/ is gitignored, and `mvn package` doesn't build the sidecars).
		command.stream().filter(part -> part.endsWith(".js")).findFirst().ifPresent(script -> {
			if (!Files.isRegularFile(Path.of(script))) {
				throw new IllegalStateException("provider '" + providerId + "': sidecar not built — "
						+ script + " is missing; run `npm install && npm run build` in its package directory "
						+ "(see docs/DEPLOY.md §5)");
			}
		});
		return command;
	}

	/**
	 * Environment defaults for a session's sidecar, then the session's own {@code envVars} on top
	 * so any of them can be overridden per session. Package-private: unit-tested directly.
	 */
	void applySidecarEnvironment(SessionEntity session, Map<String, String> env) {
		// Defer MCP tool schemas behind the SDK's tool search instead of loading every tool
		// definition into the first request (Linear alone is ~80 tools, tens of thousands of tokens
		// of a 200k window). A Claude Code setting; the Codex sidecar and its child ignore it, so
		// no per-provider gate. Override per session with envVars ENABLE_TOOL_SEARCH=auto|false.
		env.put("ENABLE_TOOL_SEARCH", "true");
		// ...but only if experimental betas aren't suppressed: a backend launched from a shell that
		// exports CLAUDE_CODE_DISABLE_EXPERIMENTAL_BETAS=1 (typical for LiteLLM/gateway setups) makes
		// the CLI silently ignore ENABLE_TOOL_SEARCH, and measured ~37k extra tokens per session
		// (verified through a LiteLLM proxy on Opus 4.6, Sonnet and Haiku 4.5). Drop the inherited
		// value for sidecars only; a session's own envVars below can set it back.
		env.remove("CLAUDE_CODE_DISABLE_EXPERIMENTAL_BETAS");
		if (SettingsService.CODE_INTEL_SERENA.equals(session.codeIntel())) {
			// Serena's language server can take minutes to download on a cold cache (docs/plan/
			// phase-12-linear-cache-serena-context.md Step B0) — a generous, conservative default
			// the client's own MCP handshake timeout should honor, so it doesn't give up on Serena
			// as a dead server mid-download. Serena-only: graphify's stdio server initializes in
			// under a second (phase-13 Step 0) and the graph is built out of band.
			env.put("MCP_TIMEOUT", "300000");
		}
		if (session.envVars() != null && session.envVars().isObject()) {
			session.envVars().properties().forEach(e -> env.put(e.getKey(), e.getValue().asText()));
		}
	}

	// package-private (not private): unit-tested directly — see SidecarManagerTest /
	// docs/plan/phase-10-review-followups.md R1's DoD.
	List<String> buildArgs(SessionEntity s, Path mcpConfigFile, boolean resume, String extraSystemPrompt) {
		// Not every adapter understands every flag — see the provider's own capabilities.json
		// (docs/plan/phase-10-review-followups.md R1). SessionConfigFactory.prepare already
		// rejects a session that explicitly set a field its provider doesn't support, so these
		// guards are defense-in-depth, not the primary enforcement point. --mcp-config and
		// --append-system-prompt are supported by every adapter today, so they're passed through
		// unconditionally below.
		ProviderCapabilities caps = catalog.get(s.provider());

		// --cwd is the service's own subfolder (equal to the worktree root for a polyrepo
		// session); --writable-root is unconditionally the worktree root — both adapters honor
		// it (docs/plan/phase-11-monorepo.md Step 4), no capability gate needed.
		List<String> args = new ArrayList<>(List.of("--cwd", s.cwdPath(), "--writable-root", s.worktreePath()));
		if (resume && s.providerSessionId() != null) {
			args.addAll(List.of("--resume", s.providerSessionId()));
		}
		if (s.model() != null) {
			args.addAll(List.of("--model", s.model()));
		}
		if (caps.supports("fallbackModel") && s.fallbackModel() != null) {
			args.addAll(List.of("--fallback-model", s.fallbackModel()));
		}
		if (s.permissionMode() != null) {
			args.addAll(List.of("--permission-mode", s.permissionMode()));
		}
		if (caps.supports("allowedTools") && !s.allowedTools().isEmpty()) {
			args.addAll(List.of("--allowed-tools", String.join(",", s.allowedTools())));
		}
		if (caps.supports("disallowedTools") && !s.disallowedTools().isEmpty()) {
			args.addAll(List.of("--disallowed-tools", String.join(",", s.disallowedTools())));
		}
		if (caps.supports("pluginDirs")) {
			for (String dir : s.pluginDirs()) {
				args.addAll(List.of("--plugin-dir", PluginPaths.current(dir, USER_HOME)));
			}
		}
		if (mcpConfigFile != null && Files.exists(mcpConfigFile)) {
			args.addAll(List.of("--mcp-config", mcpConfigFile.toString()));
		}
		String systemPrompt = Stream.of(s.instructions(), extraSystemPrompt)
				.filter(p -> p != null && !p.isBlank()).collect(Collectors.joining("\n\n"));
		if (!systemPrompt.isBlank()) {
			args.addAll(List.of("--append-system-prompt", systemPrompt));
		}
		if (caps.contextDirs()) {
			// Monorepo (docs/plan/phase-11-monorepo.md Step 4): the worktree is this session's own
			// fresh checkout of the service's repo, so it always replaces (layout (a): ecosystem
			// root IS that repo) or joins (layout (b): ecosystem root is a wider folder) the
			// ecosystem context — using the ecosystem path alone in layout (a) would attach the
			// *original, stale* checkout of the very code this session is editing.
			boolean monorepo = !s.servicePath().equals(s.repoPath());
			boolean ecosystemConfigured = s.ecosystemPath() != null && !s.ecosystemPath().isBlank();
			if (monorepo) {
				args.addAll(List.of("--context-dir", s.worktreePath()));
				if (ecosystemConfigured && !Path.of(s.ecosystemPath()).equals(Path.of(s.repoPath()))) {
					args.addAll(List.of("--context-dir", s.ecosystemPath()));
				}
			} else if (ecosystemConfigured) {
				args.addAll(List.of("--context-dir", s.ecosystemPath()));
			}
			for (String dir : s.contextDirs()) {
				args.addAll(List.of("--context-dir", dir));
			}
		}
		if (caps.supports("thinking") && s.thinking() != null) {
			args.addAll(List.of("--thinking", s.thinking()));
		}
		if (s.effort() != null) {
			args.addAll(List.of("--effort", s.effort()));
		}
		if (caps.supports("maxTurns") && s.maxTurns() != null) {
			args.addAll(List.of("--max-turns", s.maxTurns().toString()));
		}
		return args;
	}
}
