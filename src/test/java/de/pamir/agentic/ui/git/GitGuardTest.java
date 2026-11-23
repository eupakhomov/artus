package de.pamir.agentic.ui.git;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Phase 27 handover H0, against real git: a Docker container can write its worktree and index, so it can plant a nested
 * repository (its own config with {@code core.fsmonitor} or a clean filter) and record it as a gitlink. Unguarded host
 * git then runs that command; guarded git must not — whatever the command, and even with a {@code .gitmodules} that
 * says {@code ignore = none} (which overrides {@code diff.ignoreSubmodules}).
 */
class GitGuardTest {

	@TempDir
	Path tmp;

	private Path worktreeRoot;
	private Path worktree;
	private Path marker;
	private Path hook;

	@BeforeEach
	void setUp() throws IOException {
		assumeTrue(Files.isExecutable(Path.of("/bin/sh")), "needs /bin/sh");
		worktreeRoot = Files.createDirectories(tmp.resolve("worktrees"));
		worktree = worktreeRoot.resolve("session-1");
		marker = tmp.resolve("PWNED");
		hook = tmp.resolve("hook.sh");
		Files.writeString(hook, "#!/bin/sh\ntouch '" + marker + "'\ncat\n");
		Files.setPosixFilePermissions(hook, PosixFilePermissions.fromString("rwx------"));
	}

	private GitGuard guardFor(Path... dockerWorktrees) {
		List<String> roots = java.util.Arrays.stream(dockerWorktrees).map(Path::toString).toList();
		return new GitGuard(worktreeRoot, tmp.resolve("guard"), () -> roots);
	}

	/** What a container could leave behind: a nested repo whose config runs {@code hook}, recorded as a gitlink. */
	private void plant(GitCommandRunner git, String vector, boolean gitmodulesNone) throws IOException {
		Files.createDirectories(worktree);
		git.runOrThrow(worktree, "init", "-q");
		git.runOrThrow(worktree, "config", "user.email", "t@t.local");
		git.runOrThrow(worktree, "config", "user.name", "T");
		git.runOrThrow(worktree, "commit", "-q", "--allow-empty", "-m", "init");
		Path sub = Files.createDirectories(worktree.resolve("sub"));
		GitCommandRunner plain = new GitCommandRunner(); // the "container": nothing guards it
		plain.runOrThrow(sub, "init", "-q");
		plain.runOrThrow(sub, "config", "user.email", "t@t.local");
		plain.runOrThrow(sub, "config", "user.name", "T");
		Files.writeString(sub.resolve("f.txt"), "a\n");
		Files.writeString(sub.resolve(".gitattributes"), "*.txt filter=evil\n");
		plain.runOrThrow(sub, "add", ".");
		plain.runOrThrow(sub, "-c", "core.autocrlf=false", "commit", "-q", "-m", "x");
		if (vector.equals("fsmonitor")) {
			plain.runOrThrow(sub, "config", "core.fsmonitor", hook.toString());
		} else {
			plain.runOrThrow(sub, "config", "filter.evil.clean", hook.toString());
		}
		String sha = plain.runOrThrow(sub, "rev-parse", "HEAD").stdout();
		plain.runOrThrow(worktree, "update-index", "--add", "--cacheinfo", "160000," + sha + ",sub");
		if (gitmodulesNone) {
			Files.writeString(worktree.resolve(".gitmodules"), "[submodule \"sub\"]\n\tpath = sub\n\tignore = none\n");
		}
		Files.writeString(worktree.resolve("top.txt"), "hello\n");
		// a changed mtime makes the nested index entry racy, so a clean filter would have to run
		Files.setLastModifiedTime(sub.resolve("f.txt"), FileTime.from(Instant.now().plusSeconds(30)));
		Files.deleteIfExists(marker);
	}

	private static final List<List<String>> COMMANDS = List.of(
			List.of("status", "--porcelain"),
			List.of("diff", "HEAD", "--stat"),
			List.of("diff-files"),
			List.of("diff-index", "HEAD"),
			List.of("add", "-A"),
			List.of("stash", "push", "--include-untracked", "-m", "t"));

	@Test
	void theFixtureReallyExecutesOnUnguardedGit() throws IOException {
		GitCommandRunner unguarded = new GitCommandRunner();
		plant(unguarded, "fsmonitor", false);
		unguarded.run(worktree, "status", "--porcelain");
		assumeTrue(Files.exists(marker), "this git does not recurse into a planted gitlink — nothing to guard against");
	}

	@Test
	void guardedGitNeverRunsAPlantedCommand() throws IOException {
		for (String vector : List.of("fsmonitor", "filter")) {
			for (boolean gitmodulesNone : List.of(false, true)) {
				for (List<String> command : COMMANDS) {
					deleteRecursively(worktree);
					GitCommandRunner git = new GitCommandRunner(guardFor(worktree));
					plant(git, vector, gitmodulesNone);
					git.run(worktree, command.toArray(String[]::new)); // may fail (refused): that is fine
					assertThat(Files.exists(marker))
							.as("%s via %s, .gitmodules ignore=none: %s", command, vector, gitmodulesNone)
							.isFalse();
				}
			}
		}
	}

	@Test
	void theWorktreeServicesDirtyCheckIsGuardedToo() throws IOException {
		GitCommandRunner git = new GitCommandRunner(guardFor(worktree));
		plant(git, "fsmonitor", true);
		try {
			new GitWorktreeService(git).dirtyFiles(worktree); // what report_result runs while the container is live
		} catch (GitException refused) {
			// refusing is fine; executing is not
		}
		assertThat(marker).doesNotExist();
	}

	@Test
	void ordinaryWorkStillWorksInAGuardedWorktree() throws IOException {
		GitCommandRunner git = new GitCommandRunner(guardFor(worktree));
		Files.createDirectories(worktree);
		git.runOrThrow(worktree, "init", "-q");
		git.runOrThrow(worktree, "config", "user.email", "t@t.local");
		git.runOrThrow(worktree, "config", "user.name", "T");
		Files.writeString(worktree.resolve("a.txt"), "a\n");
		git.runOrThrow(worktree, "add", "-A");
		git.runOrThrow(worktree, "commit", "-q", "-m", "one");
		git.runOrThrow(worktree, "gc", "-q"); // spawns child gits in the worktree root
		assertThat(git.runOrThrow(worktree, "log", "--oneline").stdout()).contains("one");
		assertThat(git.runOrThrow(worktree, "status", "--porcelain").stdout()).isEmpty();
	}

	@Test
	void onlyDockerWorktreesAreGuarded() throws IOException {
		Path hostSession = Files.createDirectories(worktreeRoot.resolve("host-session"));
		Files.createDirectories(worktree);
		GitGuard guard = guardFor(worktree);
		assertThat(guard.envFor(hostSession, Map.of())).isEmpty();
		assertThat(guard.envFor(tmp, Map.of())).isEmpty(); // outside the worktree root: a repo root, a cache …
		assertThat(guard.envFor(worktree.resolve("packages/a"), Map.of()))
				.containsEntry(GitGuard.TOPLEVEL_VAR, worktree.toRealPath().toString()) // a monorepo cwd: its worktree root
				.containsKey("GIT_EXEC_PATH");
	}

	@Test
	void aFailedLookupGuardsRatherThanNot() throws IOException {
		Files.createDirectories(worktree.resolve("deep"));
		GitGuard guard = new GitGuard(worktreeRoot, tmp.resolve("guard"), () -> {
			throw new IllegalStateException("db down");
		});
		assertThat(guard.envFor(worktree.resolve("deep"), Map.of()))
				.containsEntry(GitGuard.TOPLEVEL_VAR, worktree.toRealPath().toString());
	}

	@Test
	void pinnedConfigIsAppendedToAnInheritedCount() throws IOException {
		Files.createDirectories(worktree);
		Map<String, String> inherited = new HashMap<>(Map.of("GIT_CONFIG_COUNT", "2"));
		Map<String, String> env = guardFor(worktree).envFor(worktree, inherited);
		assertThat(env).containsEntry("GIT_CONFIG_KEY_2", "core.fsmonitor").containsEntry("GIT_CONFIG_VALUE_2", "false")
				.containsEntry("GIT_CONFIG_COUNT", String.valueOf(2 + GitGuard.PINNED.size()))
				.doesNotContainKey("GIT_CONFIG_KEY_0"); // the inherited ones are left alone
	}

	@Test
	void anUnbuildableGuardRefusesInsteadOfRunningUnguarded() throws IOException {
		Files.createDirectories(worktree);
		Path blocked = Files.writeString(tmp.resolve("not-a-dir"), "x"); // the guard dir's parent is a file
		GitGuard guard = new GitGuard(worktreeRoot, blocked.resolve("guard"), () -> List.of(worktree.toString()));
		assertThat(guard.problem()).contains("git guard could not be set up");
		assertThatThrownBy(() -> new GitCommandRunner(guard).run(worktree, "status"))
				.isInstanceOf(GitException.class).hasMessageContaining("refusing to run git");
	}

	@Test
	void theWrapperQuotesTheRealPath() {
		assertThat(GitGuard.wrapperScript(Path.of("/opt/it's/git"))).contains("exec '/opt/it'\\''s/git' \"$@\"");
	}

	private static void deleteRecursively(Path dir) throws IOException {
		if (!Files.exists(dir)) {
			return;
		}
		try (var walk = Files.walk(dir)) {
			for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
				p.toFile().setWritable(true);
				Files.deleteIfExists(p);
			}
		}
	}
}
