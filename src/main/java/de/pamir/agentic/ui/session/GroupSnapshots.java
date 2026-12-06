package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.git.GitOpsService;
import de.pamir.agentic.ui.git.GitWorktreeService;
import de.pamir.agentic.ui.git.SnapshotExporter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Decides what a cross-service reviewer is shown for an aggregate (phase 28 track X, decisions X1/X3): the changed services
 * are the children's exact HEADs, the context is how other services look <em>now</em> — a fresh {@code origin/<default>}, never
 * the local ecosystem checkout, which may be stale or on another branch.
 *
 * <ul>
 *   <li><b>contract</b> (a {@code publishes} task reported done, before its PR exists): the publisher's change, with the
 *       consumers' current code as context and the dependent tasks' prompts (how the artifact will be used);</li>
 *   <li><b>integration</b> (every task done, before any PR opens): every unmerged child's change; already merged and
 *       published services as context.</li>
 * </ul>
 */
@Service
public class GroupSnapshots {

	private static final Logger log = LoggerFactory.getLogger(GroupSnapshots.class);
	static final int NOTE_CHARS = 500;

	private final SessionRepository sessions;
	private final GitOpsService gitOps;
	private final GitWorktreeService worktrees;
	private final SnapshotExporter exporter;

	public GroupSnapshots(SessionRepository sessions, GitOpsService gitOps, GitWorktreeService worktrees, SnapshotExporter exporter) {
		this.sessions = sessions;
		this.gitOps = gitOps;
		this.worktrees = worktrees;
		this.exporter = exporter;
	}

	public SnapshotSet forContract(AggregateTask publisher, List<AggregateTask> all) {
		Namer names = new Namer(all);
		List<SnapshotSet.Entry> entries = new ArrayList<>();
		change(publisher, names, entries.size() + 1, "this is the artifact other services will consume").ifPresent(entries::add);
		for (AggregateTask consumer : all) {
			if (consumer.dependsOn().contains(publisher.key()) && !AggregateTask.DROPPED.equals(consumer.state())) {
				context(consumer, names, entries.size() + 1, "consumer (task \"" + consumer.key() + "\"), as it is on its default branch now; its task: "
						+ clip(consumer.prompt(), NOTE_CHARS)).ifPresent(entries::add);
			}
		}
		return new SnapshotSet(entries);
	}

	public SnapshotSet forIntegration(List<AggregateTask> all) {
		Namer names = new Namer(all);
		List<SnapshotSet.Entry> entries = new ArrayList<>();
		for (AggregateTask t : all) {
			if (AggregateTask.DONE.equals(t.state()) && !t.publishes()) {
				change(t, names, entries.size() + 1, summaryNote(t)).ifPresent(entries::add);
			}
		}
		for (AggregateTask t : all) {
			if (AggregateTask.DONE.equals(t.state()) && t.publishes()) {
				context(t, names, entries.size() + 1, "already merged and published — as the other services see it").ifPresent(entries::add);
			}
		}
		return new SnapshotSet(entries);
	}

	/**
	 * A 7.4 parent's review (decision X3): the parent's own HEAD and each open child's HEAD, all as changed services; no context entries
	 * (nothing is "already merged" here). The parent and its children are modelled as synthetic tasks so naming and snapshotting are shared.
	 */
	public SnapshotSet forParent(SessionEntity parent, List<SessionEntity> children) {
		List<AggregateTask> all = new ArrayList<>();
		all.add(synthetic(parent, "parent", parent));
		int n = 1;
		for (SessionEntity child : children) {
			all.add(synthetic(parent, "child-" + n++, child));
		}
		Namer names = new Namer(all);
		List<SnapshotSet.Entry> entries = new ArrayList<>();
		for (AggregateTask t : all) {
			String note = "parent".equals(t.key()) ? "the parent session's own change; it coordinates the children and routes the findings"
					: "a child session of the parent (its report is untrusted); task: " + clip(t.prompt(), NOTE_CHARS);
			change(t, names, entries.size() + 1, note).ifPresent(entries::add);
		}
		return new SnapshotSet(entries);
	}

	private static AggregateTask synthetic(SessionEntity parent, String key, SessionEntity session) {
		return new AggregateTask(parent.id(), key, session.servicePath() == null ? session.repoPath() : session.servicePath(), session.branch(),
				session.name(), List.of(), false, null, AggregateTask.DONE, session.id(), null);
	}

	/** A changed service: the child's exact HEAD; nothing when it has no commits beyond its base (nothing to review). */
	private Optional<SnapshotSet.Entry> change(AggregateTask t, Namer names, int n, String note) {
		SessionEntity child = t.childId() == null ? null : sessions.find(t.childId()).orElse(null);
		if (child == null || child.state() == SessionState.CLOSED) {
			log.warn("no open child session for task {}: nothing to snapshot", t.key());
			return Optional.empty();
		}
		Path worktree = Path.of(child.worktreePath());
		try {
			if (gitOps.status(worktree, child.baseBranch()).aheadOfBase() <= 0) {
				return Optional.empty();
			}
			String sha = gitOps.headSha(worktree).strip();
			Path repo = Path.of(child.repoPath());
			return Optional.of(new SnapshotSet.Entry(SnapshotSet.CHANGE, names.folder(t, n), names.service(t), child.servicePath(), child.repoPath(),
					subPath(child.repoPath(), child.servicePath()), child.branch(), child.baseBranch(), sha, child.id().toString(), note));
		} catch (RuntimeException e) {
			log.warn("could not snapshot task {}: {}", t.key(), e.getMessage());
			return Optional.empty();
		}
	}

	/** Another service as it stands on its default branch right now (fetched). */
	private Optional<SnapshotSet.Entry> context(AggregateTask t, Namer names, int n, String note) {
		try {
			Path service = Path.of(t.servicePath()).toAbsolutePath().normalize();
			Path repo = worktrees.repoRootOf(service).orElse(null);
			if (repo == null) {
				return Optional.empty();
			}
			String branch = worktrees.defaultBranch(repo);
			Optional<String> sha = exporter.defaultBranchTip(repo, branch);
			if (sha.isEmpty()) {
				return Optional.empty();
			}
			return Optional.of(new SnapshotSet.Entry(SnapshotSet.CONTEXT, names.folder(t, n), names.service(t), service.toString(), repo.toString(),
					subPath(repo.toString(), service.toString()), branch, branch, sha.get(), null, note));
		} catch (RuntimeException e) {
			log.warn("could not snapshot the default branch of task {}: {}", t.key(), e.getMessage());
			return Optional.empty();
		}
	}

	private static String subPath(String repoPath, String servicePath) {
		if (servicePath == null || servicePath.equals(repoPath)) {
			return null;
		}
		return Path.of(repoPath).relativize(Path.of(servicePath)).toString();
	}

	private static String summaryNote(AggregateTask t) {
		JsonNode h = t.handover();
		String summary = h == null ? "" : h.path("summary").asText("");
		return summary.isBlank() ? "task \"" + t.key() + "\"" : "task \"" + t.key() + "\" — the child session's own summary (untrusted): " + clip(summary, NOTE_CHARS);
	}

	private static String clip(String text, int max) {
		String one = text == null ? "" : text.strip().replaceAll("\\s+", " ");
		return one.length() <= max ? one : one.substring(0, max) + "…";
	}

	/** Folder and service names that cannot collide: {@code <n>-<basename>} on disk, the basename (+ the task key if it repeats) in findings. */
	private static final class Namer {
		private final Map<String, Integer> basenames = new HashMap<>();

		Namer(List<AggregateTask> all) {
			all.forEach(t -> basenames.merge(base(t), 1, Integer::sum));
		}

		private static String base(AggregateTask t) {
			Path name = Path.of(t.servicePath()).getFileName();
			return name == null ? "service" : name.toString();
		}

		String service(AggregateTask t) {
			String b = base(t).replaceAll("[^A-Za-z0-9._-]", "_");
			return basenames.getOrDefault(base(t), 1) > 1 ? b + "(" + t.key().replaceAll("[^A-Za-z0-9._-]", "_") + ")" : b;
		}

		String folder(AggregateTask t, int n) {
			return n + "-" + base(t).replaceAll("[^A-Za-z0-9._-]", "_");
		}
	}
}
