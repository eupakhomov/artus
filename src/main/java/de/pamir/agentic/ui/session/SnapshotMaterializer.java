package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.git.SnapshotExporter;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.regex.Pattern;

/**
 * Lays a {@link SnapshotSet} out in a reviewer's scratch dir (phase 28 track X):
 * <pre>
 * INDEX.md                      what is where
 * 1-orders/  2-billing/         exports of the changed services (no .git)
 * changes/1-orders.diff         merge-base..sha, full context; changes/1-orders.log = the commits
 * context/3-lib/                read-only exports (e.g. a merged service, as other services see it)
 * </pre>
 * Called again for each later round: the changed folders are replaced by the new commits, nothing else is touched.
 */
@Service
public class SnapshotMaterializer {

	private static final Pattern FOLDER = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,80}");

	private final SnapshotExporter exporter;

	public SnapshotMaterializer(SnapshotExporter exporter) {
		this.exporter = exporter;
	}

	public void materialize(SnapshotSet set, Path root) {
		for (SnapshotSet.Entry e : set.entries()) {
			if (!FOLDER.matcher(e.folder()).matches() || e.folder().contains("..")) {
				throw new IllegalArgumentException("unsafe snapshot folder name: " + e.folder());
			}
		}
		deleteTree(root.resolve("changes"));
		for (SnapshotSet.Entry e : set.entries()) {
			boolean change = SnapshotSet.CHANGE.equals(e.role());
			Path dest = change ? root.resolve(e.folder()) : root.resolve("context").resolve(e.folder());
			deleteTree(dest);
			Path repo = Path.of(e.repoPath());
			exporter.export(repo, e.sha(), dest);
			if (change) {
				String mergeBase = exporter.mergeBase(repo, e.baseBranch(), e.sha());
				SnapshotExporter.write(root.resolve("changes").resolve(e.folder() + ".diff"), exporter.diff(repo, mergeBase, e.sha()));
				SnapshotExporter.write(root.resolve("changes").resolve(e.folder() + ".log"), exporter.log(repo, mergeBase, e.sha()));
			}
		}
		SnapshotExporter.write(root.resolve("INDEX.md"), index(set));
	}

	/** The reviewer's map of its scratch dir (also summarised in the kickoff message). */
	static String index(SnapshotSet set) {
		StringBuilder sb = new StringBuilder("# Snapshots under review\n\nEvery folder is an export of one exact commit — no `.git`, no history. "
				+ "Read the diffs in `changes/`; the exported files show the code as it is after the change.\n");
		for (SnapshotSet.Entry e : set.changes()) {
			sb.append("\n## ").append(e.service()).append(" — `").append(e.folder()).append("/`\n- branch `").append(e.branch()).append("` at `")
					.append(e.sha(), 0, Math.min(10, e.sha().length())).append("`, measured against `").append(e.baseBranch()).append("`\n");
			if (e.subPath() != null) {
				sb.append("- the service is the package `").append(e.subPath()).append("/` of this repository (the diff covers the whole repository)\n");
			}
			sb.append("- diff: `changes/").append(e.folder()).append(".diff`, commits: `changes/").append(e.folder()).append(".log`\n");
			if (e.note() != null && !e.note().isBlank()) {
				sb.append("- ").append(e.note()).append('\n');
			}
		}
		if (!set.context().isEmpty()) {
			sb.append("\n## Context (read-only, not under review)\n");
			for (SnapshotSet.Entry e : set.context()) {
				sb.append("- ").append(e.service()).append(" — `context/").append(e.folder()).append("/` (`").append(e.branch()).append("` at `")
						.append(e.sha(), 0, Math.min(10, e.sha().length())).append("`)");
				if (e.note() != null && !e.note().isBlank()) {
					sb.append(": ").append(e.note());
				}
				sb.append('\n');
			}
		}
		return sb.toString();
	}

	/** Removes a tree without ever following a link (a link is deleted as a link). */
	static void deleteTree(Path dir) {
		if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
			return;
		}
		try {
			Files.walkFileTree(dir, new SimpleFileVisitor<>() {
				@Override
				public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
					Files.delete(file);
					return FileVisitResult.CONTINUE;
				}

				@Override
				public FileVisitResult postVisitDirectory(Path d, IOException exc) throws IOException {
					Files.delete(d);
					return FileVisitResult.CONTINUE;
				}
			});
		} catch (IOException e) {
			throw new IllegalStateException("could not clear " + dir + ": " + e.getMessage(), e);
		}
	}
}
