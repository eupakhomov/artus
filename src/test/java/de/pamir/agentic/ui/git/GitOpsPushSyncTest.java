package de.pamir.agentic.ui.git;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The push step rebases the agent's unpushed commits onto a remote branch that moved (real git, a bare remote and two clones). */
class GitOpsPushSyncTest {

	private final GitCommandRunner git = new GitCommandRunner();
	private final GitOpsService ops = new GitOpsService(git, null, new JsonMapper());

	@TempDir
	Path tmp;
	private Path remote;
	private Path agent;
	private Path other;

	@BeforeEach
	void repos() throws Exception {
		remote = tmp.resolve("remote.git");
		Files.createDirectories(remote);
		git.runOrThrow(remote, "init", "--bare", "-b", "main");
		agent = clone("agent");
		other = clone("other");
		write(agent, "A.txt", "a1\n");
		commit(agent, "initial");
		git.runOrThrow(agent, "push", "origin", "main");
		git.runOrThrow(agent, "checkout", "-b", "feat/x");
		git.runOrThrow(agent, "push", "-u", "origin", "feat/x");
		git.runOrThrow(other, "fetch", "origin");
		git.runOrThrow(other, "checkout", "-b", "feat/x", "origin/feat/x");
	}

	private Path clone(String name) {
		Path dir = tmp.resolve(name);
		git.runOrThrow(tmp, "clone", remote.toString(), dir.toString());
		git.runOrThrow(dir, "config", "user.email", "t@example.com");
		git.runOrThrow(dir, "config", "user.name", "t");
		git.runOrThrow(dir, "config", "commit.gpgsign", "false");
		return dir;
	}

	private static void write(Path repo, String file, String text) throws Exception {
		Files.writeString(repo.resolve(file), text);
	}

	private void commit(Path repo, String msg) {
		git.runOrThrow(repo, "add", "-A");
		git.runOrThrow(repo, "commit", "-m", msg);
	}

	private String remoteHead() {
		return git.runOrThrow(remote, "rev-parse", "feat/x").stdout().strip();
	}

	@Test
	void aBranchThatMovedOnTheRemoteIsRebasedAndThePushGoesThrough() throws Exception {
		write(other, "fmt.txt", "formatted\n"); // e.g. CI's "add formatting changes"
		commit(other, "formatting");
		git.runOrThrow(other, "push", "origin", "feat/x");
		write(agent, "B.txt", "fix\n");
		commit(agent, "agent fix");

		String result = ops.push(agent, "feat/x");

		assertThat(result).contains("rebased 1 local commit(s) onto 1 newer commit(s)");
		assertThat(remoteHead()).isEqualTo(git.runOrThrow(agent, "rev-parse", "HEAD").stdout().strip());
		assertThat(git.runOrThrow(agent, "log", "--format=%s", "-3").stdout().lines().toList()).containsExactly("agent fix", "formatting", "initial");
	}

	@Test
	void aBranchThatDidNotMoveIsPushedAsBefore() throws Exception {
		write(agent, "B.txt", "fix\n");
		commit(agent, "agent fix");

		assertThat(ops.push(agent, "feat/x")).isEqualTo("pushed feat/x to origin");
		assertThat(remoteHead()).isEqualTo(git.runOrThrow(agent, "rev-parse", "HEAD").stdout().strip());
	}

	@Test
	void aConflictLeavesTheWorktreeUntouchedAndNamesTheFiles() throws Exception {
		write(other, "A.txt", "from the remote\n");
		commit(other, "remote edit");
		git.runOrThrow(other, "push", "origin", "feat/x");
		write(agent, "A.txt", "from the agent\n");
		commit(agent, "agent edit");
		String before = git.runOrThrow(agent, "rev-parse", "HEAD").stdout().strip();
		String remoteBefore = remoteHead();

		assertThatThrownBy(() -> ops.push(agent, "feat/x")).isInstanceOf(GitException.class)
				.hasMessageContaining("conflicts").hasMessageContaining("A.txt").hasMessageContaining("Nothing was changed");

		assertThat(git.runOrThrow(agent, "rev-parse", "HEAD").stdout().strip()).isEqualTo(before);
		assertThat(git.runOrThrow(agent, "status", "--porcelain").stdout()).isBlank();
		assertThat(Files.exists(agent.resolve(".git/rebase-merge"))).isFalse();
		assertThat(remoteHead()).isEqualTo(remoteBefore); // never forced
	}

	@Test
	void aDirtyWorktreeSkipsTheRebaseAndKeepsTheOldBehaviour() throws Exception {
		write(other, "fmt.txt", "formatted\n");
		commit(other, "formatting");
		git.runOrThrow(other, "push", "origin", "feat/x");
		write(agent, "B.txt", "fix\n");
		commit(agent, "agent fix");
		write(agent, "scratch.txt", "uncommitted\n");

		assertThatThrownBy(() -> ops.push(agent, "feat/x")).isInstanceOf(GitException.class); // plain push is rejected, as before
	}

	@Test
	void aBranchNotYetOnTheRemoteIsJustPushed() throws Exception {
		git.runOrThrow(agent, "checkout", "-b", "feat/new");
		write(agent, "C.txt", "c\n");
		commit(agent, "new");

		assertThat(ops.push(agent, "feat/new")).isEqualTo("pushed feat/new to origin");
	}
}
