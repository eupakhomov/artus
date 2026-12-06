package de.pamir.agentic.ui.session;

import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.UUID;

/**
 * One planned child task of an aggregate session (docs/plan/phase-27-docker-and-aggregate-sessions.md track B).
 * {@code key} is the plan-local id other tasks name in {@code dependsOn}; {@code childId} is the development session
 * started for it (null while {@code waiting}); {@code handover} is the structured result its child reported.
 */
public record AggregateTask(UUID aggregateId, String key, String servicePath, String branch, String prompt,
							List<String> dependsOn, boolean publishes, String model, String state, UUID childId,
							JsonNode handover) {

	/** Not started: a dependency is unmet, or the session cap has no room yet. */
	public static final String WAITING = "waiting";
	/** A child session exists and works on it. */
	public static final String RUNNING = "running";
	/** The child reported {@code done}; its dependents may start. */
	public static final String DONE = "done";
	/**
	 * Phase 28 track X (contract review): a {@code publishes} task's child reported done; a reviewer checks the artifact's contract against
	 * its consumers before the pull request opens. The aggregate may {@code message_child} it back to {@code running} to fix findings.
	 */
	public static final String IN_REVIEW = "in_review";
	/** Publishing chain (a {@code publishes} task, decision 5a): the child reported done; the backend is pushing and opening its PR. */
	public static final String PUSHING = "pushing";
	/** The PR is open and its CI is watched; the user merges on GitHub (Artus never merges). */
	public static final String AWAITING_MERGE = "awaiting_merge";
	/** Merged; the default branch's CI run for the merge commit is being watched. */
	public static final String PUBLISHING = "publishing";
	/** CI is green but the user has not yet said which version was published. */
	public static final String AWAITING_VERSION = "awaiting_version";
	/** The child reported {@code blocked}, crashed or was closed unreported; dependents keep waiting. */
	public static final String BLOCKED = "blocked";
	/** The child reported {@code failed}; dependents keep waiting. */
	public static final String FAILED = "failed";
	/**
	 * S4: a failed/blocked task the aggregate took out of the plan (plan_children's {@code drop}, or a task that
	 * {@code supersedes} it). Counts neither for "every task is done" nor against the task cap; its row and child session
	 * stay for the record.
	 */
	public static final String DROPPED = "dropped";

	public AggregateTask {
		dependsOn = dependsOn == null ? List.of() : List.copyOf(dependsOn);
	}

	/** Phase 27 decision 5a: states of a {@code publishes} task between "the child is done" and "its artifact is out". */
	public boolean inPublishChain() {
		return PUSHING.equals(state) || AWAITING_MERGE.equals(state) || PUBLISHING.equals(state) || AWAITING_VERSION.equals(state);
	}

	/** Only a task that has not started may be replaced by a plan amendment. */
	public boolean started() {
		return !WAITING.equals(state);
	}
}
