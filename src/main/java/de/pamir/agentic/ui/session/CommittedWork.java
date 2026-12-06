package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.git.GitCommandRunner;
import de.pamir.agentic.ui.git.GitWorktreeService;

import java.nio.file.Path;
import java.util.List;

/**
 * The git questions a review loop asks about a developer's work (phase 28 decision 1: reviews see committed work only) and the one git
 * change it makes — moving a reused reviewer's scratch checkout to the next commit. All of it runs in session worktrees, so through
 * {@link GitCommandRunner} (which guards Docker worktrees).
 */
final class CommittedWork {

	private static final int MAX_LISTED = 15;

	private final GitWorktreeService worktrees;
	private final GitCommandRunner git;

	CommittedWork(GitWorktreeService worktrees, GitCommandRunner git) {
		this.worktrees = worktrees;
		this.git = git;
	}

	/** Refuses a dirty worktree (file list in the error) and returns the HEAD commit. */
	String requireCommitted(SessionEntity dev) {
		Path worktree = Path.of(dev.worktreePath());
		List<String> dirty = worktrees.dirtyFiles(worktree);
		if (!dirty.isEmpty()) {
			throw new IllegalStateException("you have uncommitted changes — the review sees committed work only. Commit "
					+ "them, then call request_review again. Uncommitted: "
					+ String.join(", ", dirty.size() > MAX_LISTED ? dirty.subList(0, MAX_LISTED) : dirty)
					+ (dirty.size() > MAX_LISTED ? " … (+" + (dirty.size() - MAX_LISTED) + " more)" : ""));
		}
		return git.runOrThrow(worktree, "rev-parse", "HEAD").stdout().strip();
	}

	/** Merge base of HEAD with {@code base} (tried as given, then {@code origin/<base>}). */
	String mergeBase(Path worktree, String base) {
		for (String ref : List.of(base, "origin/" + base)) {
			var r = git.run(worktree, "merge-base", ref, "HEAD");
			if (r.ok() && !r.stdout().isBlank()) {
				return r.stdout().strip();
			}
		}
		throw new IllegalStateException("cannot find the merge base with " + base + " — is the base branch present?");
	}

	/** Commits in {@code range} ({@code a..b}). */
	long count(Path worktree, String range) {
		return Long.parseLong(git.runOrThrow(worktree, "rev-list", "--count", range).stdout().strip());
	}

	/** Whether {@code older} is still an ancestor of {@code newer} (false after an amend / rebase). */
	boolean isAncestor(Path worktree, String older, String newer) {
		return git.run(worktree, "merge-base", "--is-ancestor", older, newer).ok();
	}

	/** Moves a reviewer's scratch checkout (a detached snapshot, never a branch) to {@code sha}. */
	void moveSnapshot(Path reviewerWorktree, String sha) {
		git.runOrThrow(reviewerWorktree, "reset", "--hard", sha);
		git.runOrThrow(reviewerWorktree, "clean", "-fd");
	}
}
