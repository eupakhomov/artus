package de.pamir.agentic.ui.git;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Phase 28 track X: what a cross-service reviewer looks at. A snapshot is a plain <b>export</b> of one exact commit
 * ({@code git archive}, no {@code .git}) plus diff and log files the backend computed — so a reviewer container needs
 * only its scratch dir (no repository mounts, no layout validation, no host git run in a directory a container
 * controls) and never executes anything from a git config (docs/plan/phase-28, decision X6 revised).
 *
 * <p>All git here runs in the user's own repositories with the diff/textconv/external-diff machinery switched off.
 */
@Service
public class SnapshotExporter {

	private static final Logger log = LoggerFactory.getLogger(SnapshotExporter.class);
	private static final Pattern SHA = Pattern.compile("[0-9a-f]{7,64}");
	/** A diff larger than this is cut (the reviewer is told, and can read the exported files instead). */
	public static final int MAX_DIFF_BYTES = 2_000_000;
	public static final int MAX_LOG_BYTES = 200_000;

	private final GitCommandRunner git;

	public SnapshotExporter(GitCommandRunner git) {
		this.git = git;
	}

	/** The commit {@code ref} (a branch name, {@code origin/x}, …) points at in {@code repo}, or empty. */
	public Optional<String> resolve(Path repo, String ref) {
		var r = git.run(repo, "rev-parse", "--verify", "--quiet", "--end-of-options", ref + "^{commit}");
		return r.ok() && !r.stdout().isBlank() ? Optional.of(r.stdout().strip()) : Optional.empty();
	}

	/** Merge base of {@code sha} with {@code base} (tried as given, then {@code origin/<base>}); throws when neither exists. */
	public String mergeBase(Path repo, String base, String sha) {
		requireSha(sha);
		for (String ref : List.of(base, "origin/" + base)) {
			var r = git.run(repo, "merge-base", "--end-of-options", ref, sha);
			if (r.ok() && !r.stdout().isBlank()) {
				return r.stdout().strip();
			}
		}
		throw new GitException("cannot find the merge base of " + sha + " with " + base);
	}

	/**
	 * The tip of {@code branch} as other services see it: a best-effort {@code fetch origin <branch>} first (a stale local
	 * checkout must not leak into a review — decision X1), then {@code origin/<branch>}, else the local branch.
	 */
	public Optional<String> defaultBranchTip(Path repo, String branch) {
		git.run(repo, "fetch", "--quiet", "origin", "--", branch);
		return resolve(repo, "origin/" + branch).or(() -> resolve(repo, branch));
	}

	/** {@code git diff <mergeBase>..<sha>} with the external-diff / textconv machinery off, capped. */
	public String diff(Path repo, String mergeBase, String sha) {
		requireSha(mergeBase);
		requireSha(sha);
		var r = git.run(repo, "diff", "--no-ext-diff", "--no-textconv", "--no-color", "-U8", "--end-of-options", mergeBase + ".." + sha);
		if (!r.ok()) {
			throw new GitException("git diff failed: " + r.stderr());
		}
		return cap(r.stdout(), MAX_DIFF_BYTES, "diff");
	}

	/** The commits and the files each touched. */
	public String log(Path repo, String mergeBase, String sha) {
		requireSha(mergeBase);
		requireSha(sha);
		var r = git.run(repo, "log", "--no-color", "--stat", "--format=commit %H%n%an <%ae>%n%ad%n%n    %s%n%b", "--end-of-options", mergeBase + ".." + sha);
		if (!r.ok()) {
			throw new GitException("git log failed: " + r.stderr());
		}
		return cap(r.stdout(), MAX_LOG_BYTES, "log");
	}

	/**
	 * Writes the tree of {@code sha} into {@code dest} (created if absent): {@code git archive | tar -x}, no shell, no
	 * interpolation. {@code tar} drops absolute and {@code ..} member names by default; symbolic links are extracted
	 * as links and never followed here. Anything {@code export-ignore}d in .gitattributes is not part of the export.
	 */
	public void export(Path repo, String sha, Path dest) {
		requireSha(sha);
		try {
			Files.createDirectories(dest);
			ProcessBuilder archive = new ProcessBuilder("git", "-C", repo.toString(), "archive", "--format=tar", sha);
			ProcessBuilder extract = new ProcessBuilder("tar", "-x", "-C", dest.toString(), "--no-same-owner", "--no-same-permissions", "-f", "-");
			archive.redirectError(ProcessBuilder.Redirect.DISCARD);
			extract.redirectError(ProcessBuilder.Redirect.DISCARD);
			List<Process> pipeline = ProcessBuilder.startPipeline(List.of(archive, extract));
			boolean ok = true;
			for (Process p : pipeline) {
				if (!p.waitFor(120, java.util.concurrent.TimeUnit.SECONDS)) {
					p.destroyForcibly();
					throw new GitException("exporting " + sha + " timed out");
				}
				ok &= p.exitValue() == 0;
			}
			if (!ok) {
				throw new GitException("could not export " + sha + " from " + repo);
			}
		} catch (IOException e) {
			throw new GitException("could not export " + sha + ": " + e.getMessage());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new GitException("interrupted while exporting " + sha);
		}
	}

	/** Writes a text file (UTF-8), creating parents. */
	public static void write(Path file, String content) {
		try {
			Files.createDirectories(file.getParent());
			Files.writeString(file, content, StandardCharsets.UTF_8);
		} catch (IOException e) {
			log.warn("could not write {}: {}", file, e.getMessage());
			throw new GitException("could not write " + file + ": " + e.getMessage());
		}
	}

	private static void requireSha(String sha) {
		if (sha == null || !SHA.matcher(sha).matches()) {
			throw new GitException("invalid commit id: " + sha);
		}
	}

	private static String cap(String text, int maxBytes, String what) {
		byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
		if (bytes.length <= maxBytes) {
			return text;
		}
		String head = new String(bytes, 0, maxBytes, StandardCharsets.UTF_8);
		return head + "\n\n[... the " + what + " is longer than " + maxBytes / 1000 + " kB and was cut here — read the exported files for the rest ...]\n";
	}
}
