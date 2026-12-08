package de.pamir.agentic.ui.git;

import de.pamir.agentic.ui.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Keeps host-side git (and {@code gh}, which runs git) from executing anything a Docker session's container planted in
 * its worktree (docs/plan/phase-27-docker-and-aggregate-sessions.md, handover H0).
 * <p>
 * The container may write the worktree and its own index, so it can create a nested repository ({@code sub/.git} with
 * its own config) and record it as a gitlink. Every host git command that looks at the worktree — status, diff, add,
 * stash, plumbing like {@code diff-files} — then starts a child {@code git} inside {@code sub}, which reads that
 * config and runs its {@code core.fsmonitor}, clean filters, hooks… Pinning config cannot close that: a nested repo can
 * name any filter, and a {@code .gitmodules} {@code ignore = none} overrides {@code diff.ignoreSubmodules} (both
 * reproduced on git 2.50). What every variant needs is that child process, and git starts it from its exec path. So a
 * guarded process gets {@code GIT_EXEC_PATH} pointing at a directory where {@code git} refuses to run anywhere but the
 * session's worktree root, and every other helper is a symlink to the real one. Legitimate children (pack-objects for a
 * push, fetch/merge for a pull, gc) run in the worktree root and pass; a nested repository's child does not.
 * <p>
 * Only Docker sessions' worktrees are guarded: a host session's agent can run anything on the host anyway, and guarding
 * it would change how its real submodules show. Fails closed: if the guard cannot be built, git in a guarded worktree
 * is refused, never run unguarded.
 */
@Component
public class GitGuard {

	private static final Logger log = LoggerFactory.getLogger(GitGuard.class);

	/** Never guards anything — for unit tests and tools that build a runner by hand. */
	public static final GitGuard NONE = new GitGuard(null, null, List::of);

	/** Exported to the wrapper: the only directory a guarded git may run in. */
	static final String TOPLEVEL_VAR = "ARTUS_GIT_TOPLEVEL";

	/**
	 * Command-scope config for guarded processes (outranks repo config): no recursion where git can be told not to
	 * recurse, so an ordinary planted gitlink does not even make the wrapper refuse; and no fsmonitor in the top level.
	 */
	static final List<Map.Entry<String, String>> PINNED = List.of(
			Map.entry("core.fsmonitor", "false"),
			Map.entry("diff.ignoreSubmodules", "all"),
			Map.entry("submodule.recurse", "false"),
			Map.entry("push.recurseSubmodules", "no"),
			Map.entry("fetch.recurseSubmodules", "false"));

	private final Path worktreeRoot;
	private final Path guardDir;
	/** Worktree paths of every Docker session that is not closed. Queried per call: correct the moment a session exists. */
	private final Supplier<List<String>> dockerWorktrees;
	private volatile Path built;
	private volatile String problem;

	@Autowired
	public GitGuard(AppProperties props, JdbcClient jdbc) {
		this(Path.of(props.worktreeRoot()), Path.of(props.worktreeRoot()).resolve(".git-guard"),
				() -> jdbc.sql("SELECT worktree_path FROM session WHERE docker_enabled AND state <> 'CLOSED' "
						+ "AND worktree_path IS NOT NULL").query(String.class).list());
	}

	GitGuard(Path worktreeRoot, Path guardDir, Supplier<List<String>> dockerWorktrees) {
		this.worktreeRoot = worktreeRoot == null ? null : real(worktreeRoot);
		this.guardDir = guardDir;
		this.dockerWorktrees = dockerWorktrees;
	}

	/**
	 * What to add to the environment of a git/gh process started in {@code cwd}; empty when {@code cwd} is not in a
	 * Docker session's worktree.
	 *
	 * @param inherited the process's environment as it stands ({@code GIT_CONFIG_COUNT} is appended to, not replaced)
	 * @throws GitException when {@code cwd} must be guarded but the guard is unavailable
	 */
	public Map<String, String> envFor(Path cwd, Map<String, String> inherited) {
		Path root = guardedRoot(cwd);
		if (root == null) {
			return Map.of();
		}
		Path dir = ensureBuilt();
		Map<String, String> env = new LinkedHashMap<>();
		env.put("GIT_EXEC_PATH", dir.toString());
		env.put(TOPLEVEL_VAR, root.toString());
		int base = 0;
		try {
			base = Math.max(0, Integer.parseInt(inherited.getOrDefault("GIT_CONFIG_COUNT", "0").strip()));
		} catch (NumberFormatException ignored) {
			// an unparsable inherited count: git rejects it anyway; start at 0 and overwrite it
		}
		for (int i = 0; i < PINNED.size(); i++) {
			env.put("GIT_CONFIG_KEY_" + (base + i), PINNED.get(i).getKey());
			env.put("GIT_CONFIG_VALUE_" + (base + i), PINNED.get(i).getValue());
		}
		env.put("GIT_CONFIG_COUNT", String.valueOf(base + PINNED.size()));
		return env;
	}

	/** Null when Docker sessions' git can be guarded on this host, else why not (refused at creation). */
	public String problem() {
		if (guardDir == null) {
			return null;
		}
		try {
			ensureBuilt();
			return null;
		} catch (GitException e) {
			return e.getMessage();
		}
	}

	/**
	 * The Docker worktree {@code cwd} lies in (its real path), or null. Anything under the worktree root is checked
	 * against the database; a failed lookup guards (fail closed — guarding a host session only hides submodule state).
	 */
	Path guardedRoot(Path cwd) {
		if (worktreeRoot == null || cwd == null) {
			return null;
		}
		Path dir = real(cwd);
		if (!dir.startsWith(worktreeRoot)) {
			return null; // repo roots, library caches, …: never a container's tree
		}
		List<String> roots;
		try {
			roots = dockerWorktrees.get();
		} catch (RuntimeException e) {
			log.warn("git guard: could not list Docker sessions ({}); guarding {} to be safe", e.getMessage(), dir);
			return topOf(dir);
		}
		for (String r : roots) {
			Path root = real(Path.of(r));
			if (dir.startsWith(root)) {
				return root;
			}
		}
		return null;
	}

	/** {@code <worktree-root>/<first segment>} — a session's worktree, when we could not ask the database. */
	private Path topOf(Path dir) {
		Path rel = worktreeRoot.relativize(dir);
		return rel.getNameCount() == 0 ? dir : worktreeRoot.resolve(rel.getName(0));
	}

	private synchronized Path ensureBuilt() {
		if (built != null) {
			return built;
		}
		if (problem != null) {
			throw new GitException(problem);
		}
		try {
			built = build();
			return built;
		} catch (IOException | RuntimeException e) {
			problem = "refusing to run git in a Docker session's worktree: the git guard could not be set up (" + e.getMessage() + ")";
			log.error(problem);
			throw new GitException(problem);
		}
	}

	/** {@code <guardDir>}: symlinks to everything in the real exec path, except {@code git}, which is the wrapper. */
	private Path build() throws IOException {
		Path realExec = realExecPath();
		deleteRecursively(guardDir);
		Files.createDirectories(guardDir);
		setMode(guardDir, "rwx------");
		try (Stream<Path> entries = Files.list(realExec)) {
			for (Path entry : (Iterable<Path>) entries::iterator) {
				String name = entry.getFileName().toString();
				if (!name.equals("git")) {
					Files.createSymbolicLink(guardDir.resolve(name), entry);
				}
			}
		}
		Path wrapper = guardDir.resolve("git");
		Files.writeString(wrapper, wrapperScript(realExec.resolve("git")), StandardCharsets.UTF_8);
		setMode(wrapper, "rwx------");
		log.info("git guard ready at {} (real exec path {})", guardDir, realExec);
		return guardDir;
	}

	/** Package-private for tests. {@code pwd -P} and the exported root are both real paths. */
	static String wrapperScript(Path realGit) {
		return "#!/bin/sh\n"
				+ "# Artus git guard (phase 27 H0): git started from the exec path may run only in the Docker session's\n"
				+ "# worktree root. A nested repository inside it (a planted gitlink) would run its own config's commands.\n"
				+ "if [ -z \"$" + TOPLEVEL_VAR + "\" ] || [ \"$(pwd -P)\" != \"$" + TOPLEVEL_VAR + "\" ]; then\n"
				+ "  echo \"artus: refusing to run git in $(pwd -P): a nested repository inside a Docker session's worktree\" >&2\n"
				+ "  exit 128\n"
				+ "fi\n"
				+ "exec " + shellQuote(realGit.toString()) + " \"$@\"\n";
	}

	private static String shellQuote(String s) {
		return "'" + s.replace("'", "'\\''") + "'";
	}

	private static Path realExecPath() throws IOException {
		Process p = new ProcessBuilder("git", "--exec-path").redirectErrorStream(true).start();
		p.getOutputStream().close();
		String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
		try {
			if (!p.waitFor(10, TimeUnit.SECONDS) || p.exitValue() != 0) {
				p.destroyForcibly();
				throw new IOException("`git --exec-path` failed: " + out);
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IOException("interrupted");
		}
		Path dir = Path.of(out).toRealPath();
		if (!Files.isExecutable(dir.resolve("git"))) {
			throw new IOException("no git binary in the exec path " + dir);
		}
		return dir;
	}

	/**
	 * The real path of {@code p}. A path that does not exist (yet) is resolved through its nearest existing ancestor, so a symlinked
	 * parent (macOS: {@code /var} → {@code /private/var}) cannot make it look like it lies outside the worktree root it is in.
	 */
	private static Path real(Path p) {
		Path abs = p.toAbsolutePath().normalize();
		Path existing = abs;
		while (existing != null && !Files.exists(existing)) {
			existing = existing.getParent();
		}
		if (existing == null) {
			return abs;
		}
		try {
			return existing.toRealPath().resolve(existing.relativize(abs)).normalize();
		} catch (IOException e) {
			return abs;
		}
	}

	private static void setMode(Path p, String mode) {
		try {
			Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(mode));
		} catch (IOException | UnsupportedOperationException ignored) {
			// non-POSIX file system: nothing to tighten
		}
	}

	private static void deleteRecursively(Path dir) throws IOException {
		if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
			return;
		}
		try (Stream<Path> walk = Files.walk(dir)) { // does not follow links: removes the link entries themselves
			for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
				Files.deleteIfExists(p);
			}
		}
	}
}
