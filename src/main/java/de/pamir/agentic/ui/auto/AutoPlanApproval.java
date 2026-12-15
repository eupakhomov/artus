package de.pamir.agentic.ui.auto;

import de.pamir.agentic.ui.integration.TicketLaunchRepository;
import de.pamir.agentic.ui.session.AutoPlanGate;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * An aggregate that an auto-mode launch started may have its plan approved by the backend — only while the mode is {@code auto} at the
 * moment the prompt arrives. In {@code approve} (or after the mode was lowered or switched off) the prompt stays a person's decision.
 */
@Component
public class AutoPlanApproval implements AutoPlanGate {

	private final AutoSettingsService settings;
	private final TicketLaunchRepository launches;

	public AutoPlanApproval(AutoSettingsService settings, TicketLaunchRepository launches) {
		this.settings = settings;
		this.launches = launches;
	}

	@Override
	public boolean approves(UUID aggregateId) {
		return AutoConfig.AUTO.equals(settings.current().mode()) && launches.autoSessionIds().contains(aggregateId);
	}
}
