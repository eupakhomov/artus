package de.pamir.agentic.ui.session;

import java.util.List;

/**
 * What a cross-service reviewer is handed (phase 28 track X, decision X3/X9): exports of exact commits — the services
 * under review ({@code change}) and read-only {@code context} (e.g. the default branch of a service whose change was
 * already merged) — in a scratch dir, with the backend-computed diffs next to them. One entry per service; {@code folder}
 * is {@code <n>-<basename>} so equal basenames from different repos never collide.
 */
public record SnapshotSet(List<Entry> entries) {

	public static final String CHANGE = "change";
	public static final String CONTEXT = "context";

	/**
	 * @param folder      directory name in the scratch dir (under {@code context/} for a context entry)
	 * @param service     what findings name ({@code service} field of submit_review)
	 * @param servicePath the service's path on this machine (a monorepo package: the package folder)
	 * @param subPath     the package subfolder inside the exported repo, or null for a repo-root service
	 * @param baseBranch  the branch the change is measured against (change entries)
	 * @param sessionId   the session whose HEAD this is (change entries), else null
	 * @param note        extra text for the prompt (e.g. how a dependent task will use an artifact)
	 */
	public record Entry(String role, String folder, String service, String servicePath, String repoPath, String subPath,
						String branch, String baseBranch, String sha, String sessionId, String note) {
	}

	public SnapshotSet {
		entries = entries == null ? List.of() : List.copyOf(entries);
	}

	public List<Entry> changes() {
		return entries.stream().filter(e -> CHANGE.equals(e.role())).toList();
	}

	public List<Entry> context() {
		return entries.stream().filter(e -> CONTEXT.equals(e.role())).toList();
	}

	/** Names a finding's {@code service} may carry: a change service, or {@code cross-service}. */
	public List<String> findingServices() {
		List<String> names = new java.util.ArrayList<>(changes().stream().map(Entry::service).toList());
		names.add("cross-service");
		return names;
	}
}
