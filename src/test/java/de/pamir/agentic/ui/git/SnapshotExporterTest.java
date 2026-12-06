package de.pamir.agentic.ui.git;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Against real throw-away git repositories: what a reviewer is actually handed. */
class SnapshotExporterTest {

	@TempDir
	Path tmp;
	private final GitCommandRunner git = new GitCommandRunner();
	private final SnapshotExporter exporter = new SnapshotExporter(git);
	private Path repo;
	private String base;
	private String head;

	@BeforeEach
	void repo() throws IOException {
		repo = tmp.resolve("svc");
		Files.createDirectories(repo);
		git.runOrThrow(repo, "init", "-q", "-b", "main");
		git.runOrThrow(repo, "config", "user.email", "t@example.com");
		git.runOrThrow(repo, "config", "user.name", "t");
		git.runOrThrow(repo, "config", "core.autocrlf", "false");
		Files.writeString(repo.resolve("a.txt"), "one\n");
		git.runOrThrow(repo, "add", "-A");
		git.runOrThrow(repo, "commit", "-q", "-m", "base");
		base = git.runOrThrow(repo, "rev-parse", "HEAD").stdout().strip();
		git.runOrThrow(repo, "checkout", "-q", "-b", "feat");
		Files.writeString(repo.resolve("a.txt"), "one\ntwo\n");
		Files.createDirectories(repo.resolve("sub"));
		Files.writeString(repo.resolve("sub/b.txt"), "b\n");
		git.runOrThrow(repo, "add", "-A");
		git.runOrThrow(repo, "commit", "-q", "-m", "change things");
		head = git.runOrThrow(repo, "rev-parse", "HEAD").stdout().strip();
	}

	@Test
	void exportsTheExactCommitWithoutAnyGitMetadata() throws IOException {
		Path dest = tmp.resolve("out/1-svc");
		exporter.export(repo, head, dest);

		assertThat(Files.readString(dest.resolve("a.txt"))).isEqualTo("one\ntwo\n");
		assertThat(Files.readString(dest.resolve("sub/b.txt"))).isEqualTo("b\n");
		assertThat(dest.resolve(".git")).doesNotExist();
		// an earlier commit exports as it was then
		Path old = tmp.resolve("out/old");
		exporter.export(repo, base, old);
		assertThat(Files.readString(old.resolve("a.txt"))).isEqualTo("one\n");
		assertThat(old.resolve("sub")).doesNotExist();
	}

	@Test
	void diffAndLogCoverTheRangeFromTheMergeBase() {
		String mb = exporter.mergeBase(repo, "main", head);
		assertThat(mb).isEqualTo(base);
		String diff = exporter.diff(repo, mb, head);
		assertThat(diff).contains("+two", "b/sub/b.txt");
		String log = exporter.log(repo, mb, head);
		assertThat(log).contains("change things").doesNotContain("    base").contains("sub/b.txt");
	}

	@Test
	void aRefThatDoesNotExistIsRefusedAndOnlyShasAreAcceptedWhereACommitIsMeant() {
		assertThat(exporter.resolve(repo, "main")).contains(base);
		assertThat(exporter.resolve(repo, "nonesuch")).isEmpty();
		assertThatThrownBy(() -> exporter.mergeBase(repo, "nonesuch", head)).isInstanceOf(GitException.class);
		assertThatThrownBy(() -> exporter.export(repo, "--upload-pack=evil", tmp.resolve("x"))).isInstanceOf(GitException.class).hasMessageContaining("invalid commit id");
		assertThatThrownBy(() -> exporter.diff(repo, "main", head)).isInstanceOf(GitException.class);
	}

	@Test
	void theDefaultBranchTipFallsBackToTheLocalBranchWithoutARemote() {
		assertThat(exporter.defaultBranchTip(repo, "main")).contains(base);
		assertThat(exporter.defaultBranchTip(repo, "nope")).isEmpty();
	}

	@Test
	void aHugeDiffIsCutWithANoteInsteadOfBlowingUpThePrompt() throws IOException {
		Files.writeString(repo.resolve("big.txt"), "x".repeat(2_500_000) + "\n");
		git.runOrThrow(repo, "add", "-A");
		git.runOrThrow(repo, "commit", "-q", "-m", "big");
		String big = git.runOrThrow(repo, "rev-parse", "HEAD").stdout().strip();
		String diff = exporter.diff(repo, base, big);
		assertThat(diff.length()).isLessThan(2_100_000);
		assertThat(diff).contains("was cut here");
	}
}
