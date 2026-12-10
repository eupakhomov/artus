package de.pamir.agentic.ui.process;

import de.pamir.agentic.ui.config.AppProperties;
import de.pamir.agentic.ui.config.McpSessionTokens;
import de.pamir.agentic.ui.docker.CodexConfigSubset;
import de.pamir.agentic.ui.docker.DockerCommandBuilder;
import de.pamir.agentic.ui.docker.DockerEngine;
import de.pamir.agentic.ui.docker.DockerEnv;
import de.pamir.agentic.ui.docker.DockerMcpConfig;
import de.pamir.agentic.ui.docker.DockerSettings;
import de.pamir.agentic.ui.docker.DockerSettingsService;
import de.pamir.agentic.ui.session.SessionEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import de.pamir.agentic.ui.tools.PluginPaths;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Everything a Docker session needs at spawn that the pure {@link DockerCommandBuilder} cannot do
 * (docs/plan/phase-27-docker-and-aggregate-sessions.md Track A): the container copy of the MCP config with a freshly
 * minted scoped token, the per-session CLI home (and Codex's auth copy), the host uid/gid, and the final argv +
 * environment for the docker client.
 */
@Component
public class DockerLauncher {

	private static final Path USER_HOME = Path.of(System.getProperty("user.home"));

	private static final Logger log = LoggerFactory.getLogger(DockerLauncher.class);

	/** The argv to start and the environment to put on the docker client's process (values never on the argv). */
	public record Plan(List<String> argv, Map<String, String> env) {
	}

	private final DockerSettingsService settings;
	private final DockerEngine engine;
	private final McpSessionTokens tokens;
	private final ObjectMapper mapper;
	private final AppProperties props;
	private final int serverPort;
	private final Function<String, String> hostEnv;
	private final Path userHome;
	/** The whitelisted host git settings the container's {@code ~/.gitconfig} is generated from (see {@link #GIT_KEYS}). */
	private final Supplier<Map<String, String>> hostGitConfig;

	/**
	 * The only host git settings a container gets: who commits, and how line endings are handled (the worktree was
	 * checked out under the host's {@code core.autocrlf}, so a container without it sees phantom whole-file diffs).
	 * Never the whole file — credential helpers, signing programs and includes stay on the host.
	 */
	static final List<String> GIT_KEYS = List.of("user.name", "user.email", "core.autocrlf", "core.eol");

	@Autowired
	public DockerLauncher(DockerSettingsService settings, DockerEngine engine, McpSessionTokens tokens,
						  ObjectMapper mapper, AppProperties props, @Value("${server.port:8080}") int serverPort) {
		this(settings, engine, tokens, mapper, props, serverPort, System::getenv, Path.of(System.getProperty("user.home")),
				DockerLauncher::readHostGitConfig);
	}

	DockerLauncher(DockerSettingsService settings, DockerEngine engine, McpSessionTokens tokens, ObjectMapper mapper,
				   AppProperties props, int serverPort, Function<String, String> hostEnv, Path userHome,
				   Supplier<Map<String, String>> hostGitConfig) {
		this.hostGitConfig = hostGitConfig;
		this.settings = settings;
		this.engine = engine;
		this.tokens = tokens;
		this.mapper = mapper;
		this.props = props;
		this.serverPort = serverPort;
		this.hostEnv = hostEnv;
		this.userHome = userHome;
	}

	public Path homeDir(UUID sessionId) {
		return settings.homeRoot().resolve(sessionId.toString());
	}

	/**
	 * Writes {@code <worktree-root>/.mcp/<id>.docker.json}: the session's MCP file with loopback URLs re-pointed at
	 * the host and the scoped token swapped in. A new token per spawn (the previous one is revoked).
	 */
	public Path containerMcpConfig(SessionEntity s, Path hostMcpFile) {
		if (hostMcpFile == null || !Files.isRegularFile(hostMcpFile)) {
			return hostMcpFile;
		}
		try {
			JsonNode original = mapper.readTree(Files.readString(hostMcpFile));
			JsonNode rewritten = DockerMcpConfig.forContainer(original, serverPort, tokens.mint(s.id()), mapper);
			Path file = hostMcpFile.resolveSibling(s.id() + ".docker.json");
			Files.writeString(file, rewritten.toString());
			setOwnerOnly(file);
			return file;
		} catch (IOException e) {
			throw new IllegalStateException("failed to write the container MCP config: " + e.getMessage(), e);
		}
	}

	/** @param command the container-side launcher command plus the sidecar args (host paths are identical inside) */
	public Plan plan(SessionEntity s, List<String> command, Path mcpFile, Map<String, String> sidecarEnv) {
		DockerSettings d = settings.current();
		Path worktree = Path.of(s.worktreePath());
		Path home = homeDir(s.id());
		prepareHome(s, home);

		Map<String, String> all = new LinkedHashMap<>(sidecarEnv);
		all.putAll(DockerEnv.resolve(d, hostEnv, s.envVars()));
		all.put("HOME", home.toString());
		all.put("CLAUDE_CONFIG_DIR", home.resolve(".claude").toString());
		all.put("CODEX_HOME", home.resolve(".codex").toString());
		// never rely on /tmp inside the container: Docker creates the parents of a mount point as root, and the Claude
		// CLI refuses a /tmp/claude-<uid> it does not own (found live when a worktree root lived under /tmp/claude-1000)
		all.put("TMPDIR", home.resolve("tmp").toString());
		all.put("CLAUDE_CODE_TMPDIR", home.resolve("tmp").toString());
		// The docker CLIENT runs on the host with this environment. The session home is container-writable, so
		// anything that steers the client (HOME -> ~/.docker config/contexts/credential helpers, DOCKER_*, ssh, the
		// loader ...) must never reach it: those travel inside the argv instead (non-secret by nature).
		Map<String, String> env = new LinkedHashMap<>();
		Map<String, String> literal = new LinkedHashMap<>();
		all.forEach((name, value) -> (clientSensitive(name) ? literal : env).put(name, value));

		Set<Path> readOnly = new LinkedHashSet<>();
		if (mcpFile != null) {
			readOnly.add(mcpFile);
		}
		addIfPresent(readOnly, s.ecosystemPath());
		s.contextDirs().forEach(dir -> addIfPresent(readOnly, dir));
		s.pluginDirs().forEach(dir -> addIfPresent(readOnly, PluginPaths.current(dir, USER_HOME)));

		// an aggregate has no checkout: just its scratch dir (rw) and the ecosystem (ro, mounted above) — no git plumbing;
		// a system session (decision 14) has only its scratch dir
		boolean scratchOnly = s.scratchOnly() || "system".equals(s.kind());
		Path gitDir = scratchOnly ? null : Path.of(s.repoPath(), ".git");
		GitLayout layout = new GitLayout(null, null);
		if (gitDir != null) {
			if (!Files.isDirectory(gitDir)) {
				throw new IllegalStateException("Docker sessions need a regular git checkout; " + gitDir + " is not a directory");
			}
			// a fresh clone may lack hooks/ — mounting a missing source is an error, and we want it host-owned
			try {
				Files.createDirectories(gitDir.resolve("hooks"));
			} catch (IOException e) {
				throw new IllegalStateException("cannot prepare " + gitDir + ": " + e.getMessage(), e);
			}
			layout = validateGitLayout(worktree, gitDir);
			// H0: the gitdirs of the main checkout's own submodules live here, and the user's (and the backend's) git in
			// the main checkout reads their config — a container must not be able to plant an fsmonitor/filter there.
			// This worktree's own submodules (if any) live under its admin dir, which stays writable.
			Path modules = gitDir.resolve("modules");
			if (Files.isDirectory(modules, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
				readOnly.add(modules.toAbsolutePath().normalize());
			}
		}
		List<DockerSettings.Mount> extra = d.extraMounts().stream().map(DockerSettings::parseMount).toList();
		DockerCommandBuilder.Spec spec = new DockerCommandBuilder.Spec(s.id(),
				s.dockerImage() == null ? d.image() : s.dockerImage(), owner(worktree), d.network(), d.cpus(), d.memory(),
				worktree, gitDir, layout.gitFile(), layout.adminDir(), home, Path.of(s.cwdPath()), new ArrayList<>(readOnly), List.of(), extra,
				new LinkedHashSet<>(env.keySet()), literal, command);
		return new Plan(DockerCommandBuilder.build(spec), env);
	}

	/** True for variable names that change how the host-side docker client (or ssh / the loader it may start) behaves. */
	static boolean clientSensitive(String name) {
		String n = name.toUpperCase(java.util.Locale.ROOT);
		return n.equals("HOME") || n.equals("PATH") || n.equals("TMPDIR") || n.equals("TMP") || n.equals("TEMP")
				|| n.equals("USERPROFILE") || n.equals("APPDATA") || n.startsWith("DOCKER_") || n.startsWith("XDG_")
				|| n.startsWith("SSH_") || n.startsWith("LD_") || n.startsWith("DYLD_") || n.startsWith("BUILDX_")
				|| n.startsWith("BUILDKIT_") || n.startsWith("COMPOSE_");
	}

	/** The worktree's {@code .git} file and its admin dir under the shared git dir. */
	record GitLayout(Path gitFile, Path adminDir) {
	}

	/**
	 * Checks, on the host and on every spawn, that the worktree's git plumbing is the standard {@code git worktree}
	 * layout and untouched — the backend runs git in this worktree, so anything a container could have redirected (the
	 * {@code .git} file, the admin dir's {@code commondir}/{@code gitdir}, a worktree-specific config) would otherwise
	 * make host git read an attacker-controlled config and execute it (reproduced live with {@code core.fsmonitor}).
	 * Refuses rather than repairs: a tampered session is not started again.
	 */
	static GitLayout validateGitLayout(Path worktree, Path gitDir) {
		try {
			Path gitFile = worktree.resolve(".git");
			if (!Files.isRegularFile(gitFile, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
				throw refuse("the worktree's .git is not a regular file");
			}
			String pointer = Files.readString(gitFile).strip();
			if (!pointer.startsWith("gitdir:") || pointer.indexOf('\n') >= 0) {
				throw refuse("the worktree's .git file does not hold a single 'gitdir:' line");
			}
			Path admin = Path.of(pointer.substring("gitdir:".length()).strip()).toAbsolutePath().normalize();
			if (!Files.isDirectory(admin, java.nio.file.LinkOption.NOFOLLOW_LINKS)
					|| !admin.toRealPath().getParent().equals(gitDir.toRealPath().resolve("worktrees"))) {
				throw refuse("the worktree's .git file points outside " + gitDir.resolve("worktrees"));
			}
			if (!"../..".equals(Files.readString(admin.resolve("commondir")).strip())) {
				throw refuse("the worktree admin dir's commondir was changed");
			}
			Path back = Path.of(Files.readString(admin.resolve("gitdir")).strip());
			if (!Files.exists(back) || !back.toRealPath().equals(gitFile.toRealPath())) {
				throw refuse("the worktree admin dir's gitdir does not point back at this worktree");
			}
			// config.worktree is only read when the (read-only, shared) config enables it — never allow that here
			if (Files.readString(gitDir.resolve("config")).toLowerCase(java.util.Locale.ROOT).contains("worktreeconfig")) {
				throw refuse("the repository enables extensions.worktreeConfig");
			}
			return new GitLayout(gitFile.toAbsolutePath().normalize(), admin);
		} catch (IOException e) {
			throw refuse("cannot read the git layout: " + e.getMessage());
		}
	}

	private static IllegalStateException refuse(String why) {
		return new IllegalStateException("refusing to start this session in Docker: " + why
				+ " (host-side git would run code from a directory the container controls)");
	}

	/** Called before a (re)spawn: a leftover container of the same name would make {@code docker run} fail. */
	public void clearStale(UUID sessionId) {
		engine.kill(DockerCommandBuilder.containerName(sessionId));
	}

	/** Process-exit housekeeping: the scoped token dies with the sidecar, the container is killed if still around. */
	public void onExit(UUID sessionId) {
		tokens.revoke(sessionId);
		engine.kill(DockerCommandBuilder.containerName(sessionId));
	}

	/** Close: also drops the container copy of the MCP file and the per-session home. */
	public void removeSessionFiles(UUID sessionId) {
		tokens.revoke(sessionId);
		try {
			Files.deleteIfExists(Path.of(props.worktreeRoot()).resolve(".mcp").resolve(sessionId + ".docker.json"));
			deleteRecursively(homeDir(sessionId));
		} catch (IOException e) {
			log.warn("session {}: could not remove docker files: {}", sessionId, e.getMessage());
		}
	}

	/**
	 * Orphan sweep ({@code POST /api/maintenance/orphans/clean}, H7): every per-session home — and container MCP copy —
	 * whose session is not in {@code activeIds} (closed, failed, gone). A Codex home holds a copy of {@code auth.json}.
	 * Links a container planted in a home are removed as links, never followed.
	 */
	public List<String> cleanOrphanHomes(Set<UUID> activeIds) {
		List<String> removed = new ArrayList<>();
		Path root = settings.homeRoot();
		if (!Files.isDirectory(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
			return removed;
		}
		try (var children = Files.list(root)) {
			for (Path home : children.toList()) {
				UUID id;
				try {
					id = UUID.fromString(home.getFileName().toString());
				} catch (IllegalArgumentException notASessionHome) {
					continue;
				}
				if (!activeIds.contains(id)) {
					removeSessionFiles(id);
					removed.add(home.toString());
				}
			}
		} catch (IOException e) {
			log.warn("could not sweep docker homes under {}: {}", root, e.getMessage());
		}
		return removed;
	}

	private void prepareHome(SessionEntity s, Path home) {
		try {
			// The home is mounted read-write, so everything in it is container-controlled: a previous run may have
			// planted symlinks. Nothing here may follow one (it would write or chmod a host file with our rights).
			ensureRealDir(home);
			ensureRealDir(home.resolve(".claude"));
			ensureRealDir(home.resolve(".codex"));
			ensureRealDir(home.resolve("tmp"));
			writeGitConfig(home.resolve(".gitconfig"));
			if ("codex".equals(s.provider())) {
				Path auth = userHome.resolve(".codex").resolve("auth.json");
				if (Files.isRegularFile(auth)) {
					writeOwnerOnly(home.resolve(".codex").resolve("auth.json"), Files.readAllBytes(auth));
				}
				// the model gateway (e.g. a LiteLLM provider) lives in the host's config.toml; carry only that part over
				Path hostConfig = userHome.resolve(".codex").resolve("config.toml");
				if (Files.isRegularFile(hostConfig)) {
					String subset = CodexConfigSubset.of(Files.readString(hostConfig));
					if (!subset.isEmpty()) {
						writeOwnerOnly(home.resolve(".codex").resolve("config.toml"), subset.getBytes(java.nio.charset.StandardCharsets.UTF_8));
					}
				}
			}
		} catch (IOException e) {
			throw new IllegalStateException("cannot prepare the session home " + home + ": " + e.getMessage(), e);
		}
	}

	/** {@code <home>/.gitconfig} from the whitelisted host settings; values are never logged (identity). */
	private void writeGitConfig(Path file) throws IOException {
		Map<String, String> host = hostGitConfig.get();
		StringBuilder ini = new StringBuilder();
		for (String section : List.of("user", "core")) {
			StringBuilder body = new StringBuilder();
			for (String key : GIT_KEYS) {
				String value = host.get(key);
				if (key.startsWith(section + ".") && value != null && !value.isBlank()) {
					body.append('\t').append(key.substring(section.length() + 1)).append(" = \"")
							.append(value.replace("\\", "\\\\").replace("\"", "\\\"")).append("\"\n");
				}
			}
			if (!body.isEmpty()) {
				ini.append('[').append(section).append("]\n").append(body);
			}
		}
		writeOwnerOnly(file, ini.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
	}

	/** A real directory at {@code dir}: a planted symlink or file there is removed itself, never followed. */
	private static void ensureRealDir(Path dir) throws IOException {
		if (Files.exists(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
			Files.delete(dir); // deletes the link/file entry only
		}
		Files.createDirectories(dir);
	}

	/**
	 * Creates {@code file} fresh, owner-only, without following links: any existing entry (including a planted
	 * symlink) is removed itself first, then {@code CREATE_NEW} + {@code NOFOLLOW_LINKS} guarantees the open cannot
	 * land on a link. The old container is already dead when this runs, so there is no race with it.
	 */
	private static void writeOwnerOnly(Path file, byte[] content) throws IOException {
		Files.deleteIfExists(file);
		Set<java.nio.file.OpenOption> options = Set.of(java.nio.file.StandardOpenOption.CREATE_NEW,
				java.nio.file.StandardOpenOption.WRITE, java.nio.file.LinkOption.NOFOLLOW_LINKS);
		try (var channel = Files.newByteChannel(file, options, java.nio.file.attribute.PosixFilePermissions
				.asFileAttribute(PosixFilePermissions.fromString("rw-------")))) {
			channel.write(java.nio.ByteBuffer.wrap(content));
		} catch (UnsupportedOperationException nonPosix) {
			Files.write(file, content, java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE);
		}
	}

	/** {@code git config --global} restricted to {@link #GIT_KEYS}; empty when git or the file is absent. */
	static Map<String, String> readHostGitConfig() {
		Map<String, String> out = new LinkedHashMap<>();
		try {
			Process p = new ProcessBuilder("git", "config", "--global", "--list").redirectErrorStream(true).start();
			p.getOutputStream().close();
			String all = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
			if (!p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
				p.destroyForcibly();
				return out;
			}
			for (String line : all.split("\\R")) {
				int eq = line.indexOf('=');
				if (eq > 0 && GIT_KEYS.contains(line.substring(0, eq).toLowerCase(java.util.Locale.ROOT))) {
					out.put(line.substring(0, eq).toLowerCase(java.util.Locale.ROOT), line.substring(eq + 1));
				}
			}
		} catch (IOException e) {
			// no git on the host PATH: the container simply gets no identity
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		return out;
	}

	private static void setOwnerOnly(Path file) {
		try {
			Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
		} catch (IOException | UnsupportedOperationException ignored) {
			// non-POSIX file system: nothing to tighten
		}
	}

	/** {@code uid:gid} of the worktree's owner — the host user — so files written in the container stay ours. */
	private static String owner(Path worktree) {
		try {
			Object uid = Files.getAttribute(worktree, "unix:uid");
			Object gid = Files.getAttribute(worktree, "unix:gid");
			return uid + ":" + gid;
		} catch (IOException | UnsupportedOperationException | IllegalArgumentException e) {
			throw new IllegalStateException("cannot determine the owner of " + worktree + " for the container user: " + e.getMessage(), e);
		}
	}

	private static void addIfPresent(Set<Path> into, String path) {
		if (path != null && !path.isBlank() && Files.exists(Path.of(path))) {
			into.add(Path.of(path).toAbsolutePath().normalize());
		}
	}

	private static void deleteRecursively(Path dir) throws IOException {
		if (!Files.exists(dir)) {
			return;
		}
		try (var walk = Files.walk(dir)) {
			for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
				Files.deleteIfExists(p);
			}
		}
	}
}
