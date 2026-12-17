package de.pamir.agentic.ui.session;

import java.util.UUID;

/** Decides whether an aggregate's {@code plan_children} approval prompt is answered by the backend instead of a person (phase 29, proposal 19). */
public interface AutoPlanGate {

	/** True when {@code aggregateId} was started by auto mode and the mode is {@code auto} right now. */
	boolean approves(UUID aggregateId);

	/**
	 * True when {@code aggregateId} is such an aggregate and {@code toolName} is one of the read-only Linear tools it needs to read its own
	 * ticket. An aggregate cannot run in {@code bypassPermissions}, so without this an unattended one would wait at the first
	 * {@code get_issue} for a click nobody gives.
	 */
	default boolean approvesTool(UUID aggregateId, String toolName) {
		return false;
	}
}
