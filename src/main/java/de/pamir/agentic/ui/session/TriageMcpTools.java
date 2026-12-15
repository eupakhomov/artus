package de.pamir.agentic.ui.session;

import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/**
 * The auto-mode router's one tool (docs/plan/phase-29-auto-mode.md proposal 13), on the same in-process MCP server as memory and
 * orchestration. Answered without a prompt: the Claude router has it in {@code allowedTools}, and the backend approves it for the router
 * regardless ({@code SessionService.autoApproveLoopTool}). Refused for every other session.
 */
@Component
public class TriageMcpTools {

	public record DodParam(String item, String check) {
	}

	public record ServiceParam(String path, String why) {
	}

	private final TriageService triage;

	public TriageMcpTools(TriageService triage) {
		this.triage = triage;
	}

	@McpTool(name = "submit_triage",
			annotations = @McpTool.McpAnnotations(title = "Submit triage verdict", readOnlyHint = false, destructiveHint = false, idempotentHint = false, openWorldHint = false),
			description = "Triage sessions only: report your decision about the ticket you were asked to triage. verdict is 'ready' (enough "
					+ "information to start; needs dod), 'needs_info' (needs questions) or 'rejected' (not code work, a duplicate or out of "
					+ "scope). Call exactly once, then end your turn.")
	public String submitTriage(
			@McpToolParam(required = true, description = "Your session id, given in your system prompt")
			String sessionId,
			@McpToolParam(required = true, description = "ready | needs_info | rejected")
			String verdict,
			@McpToolParam(required = true, description = "What you checked and why you decided so. No query results, identifiers or personal data")
			String summary,
			@McpToolParam(required = true, description = "0 to 1: how sure you are")
			Double confidence,
			@McpToolParam(required = false, description = "ready: the definition of done, [{item: what must be true, check: how a reviewer verifies it}], 1 to 12 entries")
			List<DodParam> dod,
			@McpToolParam(required = false, description = "ready: services the work touches, [{path, why}] — optional, not knowing is fine")
			List<ServiceParam> services,
			@McpToolParam(required = false, description = "needs_info: 1 to 5 specific questions for the ticket's author")
			List<String> questions,
			@McpToolParam(required = false, description = "ready: a suggested git branch name")
			String branchName,
			@McpToolParam(required = false, description = "ready: what the developer session should be told beyond the definition of done")
			String kickoffPrompt,
			@McpToolParam(required = false, description = "ready: cheap | standard | premium")
			String recommendedModel) {
		UUID id;
		try {
			id = UUID.fromString(sessionId);
		} catch (IllegalArgumentException | NullPointerException e) {
			throw new IllegalArgumentException("sessionId is not a valid session id: " + sessionId);
		}
		return triage.submit(id, new TriageService.VerdictInput(verdict, summary,
				dod == null ? null : dod.stream().map(d -> new TriageService.Dod(d.item(), d.check())).toList(),
				services == null ? null : services.stream().map(s -> new TriageService.ServiceHint(s.path(), s.why())).toList(),
				questions, confidence, branchName, kickoffPrompt, recommendedModel));
	}
}
