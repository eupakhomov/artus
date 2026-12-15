package de.pamir.agentic.ui.session;

import java.util.UUID;

/** Decides whether an aggregate's {@code plan_children} approval prompt is answered by the backend instead of a person (phase 29, proposal 19). */
public interface AutoPlanGate {

	/** True when {@code aggregateId} was started by auto mode and the mode is {@code auto} right now. */
	boolean approves(UUID aggregateId);
}
