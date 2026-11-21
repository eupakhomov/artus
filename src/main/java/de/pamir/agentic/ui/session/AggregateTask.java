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
	/** The child reported {@code blocked}, crashed or was closed unreported; dependents keep waiting. */
	public static final String BLOCKED = "blocked";
	/** The child reported {@code failed}; dependents keep waiting. */
	public static final String FAILED = "failed";

	public AggregateTask {
		dependsOn = dependsOn == null ? List.of() : List.copyOf(dependsOn);
	}

	/** Only a task that has not started may be replaced by a plan amendment. */
	public boolean started() {
		return !WAITING.equals(state);
	}
}
