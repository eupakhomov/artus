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

	/** What an unattended aggregate may call without a prompt: reading Linear. Never a write (save_comment, save_issue, …). */
	static final java.util.Set<String> LINEAR_READ_TOOLS = java.util.Set.of("mcp__linear__get_issue", "mcp__linear__list_issues",
			"mcp__linear__list_comments", "mcp__linear__get_attachment", "mcp__linear__extract_images");

	@Override
	public boolean approvesTool(UUID aggregateId, String toolName) {
		return LINEAR_READ_TOOLS.contains(toolName) && approves(aggregateId);
	}

	@Override
	public boolean approves(UUID aggregateId) {
		return AutoConfig.AUTO.equals(settings.current().mode()) && launches.autoSessionIds().contains(aggregateId);
	}
}
